package jp.yuta.slmpmonitor;

import android.os.Handler;
import android.os.Looper;

import java.util.ArrayList;
import java.util.List;

/**
 * アプリ全体で1つの通信状態（PLCとの通信・スマホ内デバイスメモリ・ハートビート）。
 * 一覧画面と操作画面の両方から使う。メインスレッドから呼ぶこと。
 */
public final class PlcLink {

    public interface Listener {
        /** 通信の開始・停止・失敗が変わったとき（error は失敗時のみ） */
        void onServerStateChanged(String error);
    }

    public static final DeviceMemory mem = new DeviceMemory();

    private static Link server;
    private static int serverPort;
    private static String serverPlcIp = "";
    private static boolean starting;
    private static String heartbeatDevice = "";
    private static short heartbeatCount;
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final List<Listener> listeners = new ArrayList<>();

    private static final Runnable heartbeat = new Runnable() {
        @Override
        public void run() {
            if (server != null && !heartbeatDevice.isEmpty()) {
                try {
                    Device d = Device.parse(heartbeatDevice);
                    heartbeatCount++;
                    if (d.bit) mem.writeBits(d.code, d.number, new boolean[]{(heartbeatCount & 1) != 0});
                    else mem.writeWords(d.code, d.number, new short[]{heartbeatCount});
                    // スマホから書きに行く方式では、PLCへ直接書込む
                    if (server instanceof PlcClient) {
                        PlcClient c = (PlcClient) server;
                        if (d.bit) c.queueQuiet(d.code, d.number, null, new boolean[]{(heartbeatCount & 1) != 0});
                        else c.queueQuiet(d.code, d.number, new short[]{heartbeatCount}, null);
                    }
                } catch (IllegalArgumentException ignored) {
                }
            }
            main.postDelayed(this, 1000);
        }
    };

    static {
        main.postDelayed(heartbeat, 1000);
    }

    private PlcLink() {
    }

    private static android.content.SharedPreferences prefs;
    private static android.content.Context app;
    private static android.net.wifi.WifiManager.WifiLock wifiLock;
    private static android.net.Network boundNetwork;
    private static String bindNote = "";

    /**
     * 通信をWi-Fiに固定する。
     * インターネットのないWi-Fi＋モバイルデータのとき、Androidは送信をモバイル側へ流すことがあり、
     * PLCからの要求は届くのに返事がPLCへ届かなくなるため。
     */
    @SuppressWarnings("deprecation")
    private static void bindToWifi(boolean on) {
        bindNote = "";
        if (app == null || android.os.Build.VERSION.SDK_INT < 23) return;
        android.net.ConnectivityManager cm =
                (android.net.ConnectivityManager) app.getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;
        try {
            if (!on) {
                cm.bindProcessToNetwork(null);
                boundNetwork = null;
                return;
            }
            android.net.Network wifi = ssidNetwork;   // 指定のWi-Fiにつないだなら、それを使う
            if (wifi == null) for (android.net.Network n : cm.getAllNetworks()) {
                android.net.NetworkCapabilities c = cm.getNetworkCapabilities(n);
                // VPNは下にあるWi-Fiの種別も名乗るので除外する（VPN側に固定するとPLCと話せない）
                if (c != null && !c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
                        && (c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                        || c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET))) {
                    wifi = n;
                    break;
                }
            }
            if (wifi != null && cm.bindProcessToNetwork(wifi)) {
                boundNetwork = wifi;
                bindNote = "Wi-Fiで送受信";
            } else {
                cm.bindProcessToNetwork(null);
                boundNetwork = null;
                bindNote = "Wi-Fiが見つかりません（モバイルデータで送信される可能性）";
            }
        } catch (RuntimeException e) {
            bindNote = "Wi-Fi固定に失敗: " + e.getMessage();
        }
    }

    private static android.net.ConnectivityManager.NetworkCallback wifiCallback;

    /** Wi-Fiがつなぎ直されたら、新しいWi-Fiで通信をやり直す */
    private static void watchWifi(boolean on) {
        if (app == null || android.os.Build.VERSION.SDK_INT < 24) return;
        android.net.ConnectivityManager cm =
                (android.net.ConnectivityManager) app.getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;
        try {
            if (!on) {
                if (wifiCallback != null) cm.unregisterNetworkCallback(wifiCallback);
                wifiCallback = null;
                return;
            }
            if (wifiCallback != null) return;
            wifiCallback = new android.net.ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(android.net.Network network) {
                    main.post(() -> {
                        if (server != null && !network.equals(boundNetwork)) {
                            final int port = serverPort;
                            final String ip = serverPlcIp;
                            final Link old = server;
                            old.note("Wi-Fiが切り替わったので通信をやり直します");
                            server = null;
                            starting = true;
                            new Thread(() -> {
                                old.stop();
                                main.post(() -> {
                                    starting = false;
                                    start(port, ip);
                                });
                            }, "slmp-wifi-restart").start();
                        }
                    });
                }

                @Override
                public void onCapabilitiesChanged(android.net.Network network, android.net.NetworkCapabilities nc) {
                    int r = rssiOf(nc);
                    if (r != 0) wifiRssi = r;
                }

                @Override
                public void onLost(android.net.Network network) {
                    main.post(() -> {
                        if (server != null) server.note("Wi-Fiが切れました（直前の電波 " + wifiSignal() + "）。つながり次第、自動で再開します");
                        wifiRssi = 0;
                    });
                }
            };
            // requestNetwork にすると、通信中はこのWi-Fiを「使用中」としてAndroidに伝えられる。
            // インターネットのないWi-Fi（PLC用の無線ルーター）でも、Androidが勝手に切ったり
            // モバイルデータへ切り替えたりしにくくなる。
            android.net.NetworkRequest req = new android.net.NetworkRequest.Builder()
                    .addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build();
            try {
                cm.requestNetwork(req, wifiCallback);
            } catch (RuntimeException e) {
                cm.registerNetworkCallback(req, wifiCallback);
            }
        } catch (RuntimeException ignored) {
        }
    }

    /** 最後にわかった電波の強さ dBm（0＝不明）。切れた原因を調べるためログに出す */
    private static volatile int wifiRssi = 0;

    private static int rssiOf(android.net.NetworkCapabilities nc) {
        if (android.os.Build.VERSION.SDK_INT < 29 || !(nc.getTransportInfo() instanceof android.net.wifi.WifiInfo)) return 0;
        int r = ((android.net.wifi.WifiInfo) nc.getTransportInfo()).getRssi();
        return r < 0 && r > -127 ? r : 0;
    }

    /** 電波の強さの表示（例: -72dBm 弱い） */
    static String wifiSignal() {
        int r = wifiRssi;
        if (r == 0) return "不明";
        return r + "dBm " + (r >= -60 ? "強い" : r >= -70 ? "普通" : r >= -78 ? "弱い" : "とても弱い");
    }

    /** 画面を消している間も省電力を止めるためのロック（LOW_LATENCY は画面が点いているときしか効かない） */
    private static android.net.wifi.WifiManager.WifiLock wifiLockBg;

    /** 通信中はWi-Fiの省電力を抑える（応答が数百ms遅れるのを防ぐ） */
    @SuppressWarnings("deprecation")
    private static void holdWifi(boolean on) {
        try {
            if (on) {
                if (wifiLock == null && app != null) {
                    android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) app.getSystemService(android.content.Context.WIFI_SERVICE);
                    if (wm == null) return;
                    int mode = android.os.Build.VERSION.SDK_INT >= 29
                            ? android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                            : android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                    wifiLock = wm.createWifiLock(mode, "slmp-monitor");
                    wifiLock.setReferenceCounted(false);
                    wifiLockBg = wm.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "slmp-monitor-bg");
                    wifiLockBg.setReferenceCounted(false);
                }
                if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
                if (wifiLockBg != null && !wifiLockBg.isHeld()) wifiLockBg.acquire();
                return;
            }
            if (wifiLockBg != null && wifiLockBg.isHeld()) wifiLockBg.release();
            if (wifiLock != null && wifiLock.isHeld()) {
                wifiLock.release();
            }
        } catch (RuntimeException ignored) {
        }
    }
    /** 起動時の準備。通信開始より前に呼ぶ */
    public static void init(android.content.Context c) {
        if (prefs != null) return;
        app = c.getApplicationContext();
        prefs = c.getApplicationContext().getSharedPreferences("slmp", android.content.Context.MODE_PRIVATE);
        // 画面から書いた値をPLCへ送る
        mem.setWriteHook(new DeviceMemory.WriteHook() {
            @Override
            public void words(int code, int no, short[] values) {
                PlcClient c = client();
                if (c != null) c.queueWords(code, no, values);
            }

            @Override
            public void bits(int code, int no, boolean[] values, boolean momentary) {
                PlcClient c = client();
                if (c != null) c.queueBits(code, no, values, momentary);
            }
        });
    }

    /** 今回入力したリモートパスワード（保存しない設定のとき。アプリを閉じると消える） */
    private static volatile String sessionPassword;

    /** 使うパスワード。使わない設定なら ""、入力が必要なら null */
    public static String password() {
        if (prefs == null || prefs.getInt("usePw", 0) != 1) return "";
        String saved = prefs.getString("pw", "");
        if (!saved.isEmpty()) return saved;
        return sessionPassword;
    }

    public static void setSessionPassword(String pw) {
        sessionPassword = pw;
    }

    /** パスワード違いのとき：次の開始で入力し直してもらう */
    static void forgetPassword() {
        sessionPassword = null;
        if (prefs != null && !prefs.getString("pw", "").isEmpty()) prefs.edit().putString("pw", "").apply();
    }

    /**
     * 通信開始。リモートパスワードの入力が必要なら先に聞く。
     */
    public static void startWithPassword(android.app.Activity a, int port, String plcIp) {
        if (password() != null) {
            start(port, plcIp);
            return;
        }
        final android.widget.EditText e = new android.widget.EditText(a);
        e.setSingleLine(true);
        e.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        e.setHint("6〜32文字");
        android.widget.LinearLayout box = new android.widget.LinearLayout(a);
        int pad = (int) (20 * a.getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(e, new android.widget.LinearLayout.LayoutParams(-1, -2));
        final android.app.AlertDialog d = new android.app.AlertDialog.Builder(a)
                .setTitle("リモートパスワード")
                .setMessage("PLCに設定したリモートパスワードを入力してください。\n（このスマホには保存しません）")
                .setView(box)
                .setPositiveButton("通信開始", null)
                .setNegativeButton("キャンセル", null)
                .create();
        d.setOnShowListener(x -> d.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String pw = e.getText().toString();
            if (pw.length() < 4 || pw.length() > 32 || !pw.matches("[\\x21-\\x7E]+")) {
                e.setError("半角英数字・記号で入力してください");
                return;
            }
            setSessionPassword(pw);
            d.dismiss();
            start(port, plcIp);
        }));
        d.setOnCancelListener(x -> notifyListeners(null));
        d.setOnDismissListener(x -> notifyListeners(null));
        d.show();
    }

    /** 停止処理中の通信（押しっぱなしのボタンのOFFを届けるため） */
    private static volatile PlcClient stopping;

    private static PlcClient client() {
        if (server instanceof PlcClient) return (PlcClient) server;
        return stopping;
    }

    public static void addListener(Listener l) {
        if (!listeners.contains(l)) listeners.add(l);
    }

    public static void removeListener(Listener l) {
        listeners.remove(l);
    }

    private static void notifyListeners(String error) {
        for (Listener l : new ArrayList<>(listeners)) l.onServerStateChanged(error);
    }

    public static Link server() {
        return server;
    }

    public static boolean isRunning() {
        return server != null;
    }

    public static boolean isStarting() {
        return starting;
    }

    public static int serverPort() {
        return serverPort;
    }

    public static String serverPlcIp() {
        return serverPlcIp;
    }

    public static void setHeartbeatDevice(String dev) {
        heartbeatDevice = dev == null ? "" : dev;
    }

    /** 直近 staleMs 以内にPLCから要求があれば true */
    public static boolean isFresh(long staleMs) {
        Link s = server;
        if (s == null || s.lastRequestMillis == 0) return false;
        return System.currentTimeMillis() - s.lastRequestMillis <= staleMs;
    }

    // ------------------------------------------------------------ 指定のWi-Fiにつなぐ
    // 設定のSSIDがあり、PLCと同じネットワークにまだつながっていなければ、
    // Androidの「このアプリがWi-Fiに接続しようとしています」の確認を出して、そのWi-Fiにつなぐ。
    // この接続はアプリ専用なので、インターネットがなくても切られにくい。

    private static android.net.ConnectivityManager.NetworkCallback ssidCallback;
    private static android.net.Network ssidNetwork;

    /** PLCと同じサブネットのネットワーク（VPN以外）にもうつながっていれば true */
    private static boolean onPlcSubnet(String ip) {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) app.getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
            byte[] t = java.net.InetAddress.getByName(ip).getAddress();
            if (cm == null || t.length != 4) return false;
            int ti = java.nio.ByteBuffer.wrap(t).getInt();
            for (android.net.Network n : cm.getAllNetworks()) {
                android.net.NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                android.net.LinkProperties lp = cm.getLinkProperties(n);
                if (lp == null || (nc != null && nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN))) continue;
                for (android.net.LinkAddress la : lp.getLinkAddresses()) {
                    byte[] a = la.getAddress().getAddress();
                    int pre = la.getPrefixLength();
                    if (a.length != 4 || pre <= 0 || pre > 32) continue;
                    int mask = pre == 32 ? -1 : ~((1 << (32 - pre)) - 1);
                    if ((java.nio.ByteBuffer.wrap(a).getInt() & mask) == (ti & mask)) return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private static void requestSsid(final String ssid, final String pass, final Runnable then) {
        android.net.ConnectivityManager cm = (android.net.ConnectivityManager) app.getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;
        android.net.wifi.WifiNetworkSpecifier.Builder sb = new android.net.wifi.WifiNetworkSpecifier.Builder().setSsid(ssid);
        if (!pass.isEmpty()) sb.setWpa2Passphrase(pass);
        android.net.NetworkRequest req = new android.net.NetworkRequest.Builder()
                .addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(sb.build())
                .build();
        final boolean[] done = {false};
        ssidCallback = new android.net.ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(android.net.Network network) {
                main.post(() -> {
                    ssidNetwork = network;
                    if (!done[0]) {
                        done[0] = true;
                        notifyListeners("Wi-Fi「" + ssid + "」に接続しました");
                        then.run();
                    }
                });
            }

            @Override
            public void onLost(android.net.Network network) {
                main.post(() -> {
                    if (!network.equals(ssidNetwork)) return;
                    ssidNetwork = null;
                    main.postDelayed(() -> rejoinSsid(ssid, pass, 1), 3000);
                });
            }

            @Override
            public void onUnavailable() {
                main.post(() -> {
                    ssidCallback = null;
                    notifyListeners("Wi-Fi「" + ssid + "」に接続できませんでした（近くにない・パスワード違い・接続を許可しなかった）");
                });
            }
        };
        try {
            cm.requestNetwork(req, ssidCallback, 60_000);
            notifyListeners("Wi-Fi「" + ssid + "」に接続しています…（確認が出たら「接続」を押してください）");
        } catch (RuntimeException e) {
            ssidCallback = null;
            notifyListeners("Wi-Fiに接続できません: " + e.getMessage());
        }
    }

    /** 通信中に指定のWi-Fiが切れたら、つなぎ直しを頼む（3回まで。確認の画面が出続けないように） */
    private static void rejoinSsid(final String ssid, final String pass, final int count) {
        final Link s = server;
        if (s == null || ssidNetwork != null || onPlcSubnet(serverPlcIp)) return;   // 止めた・もう戻っている
        if (count > 3) {
            s.note("Wi-Fi「" + ssid + "」に戻れません。右下（上）の●から「Wi-Fi再接続」を押してください");
            return;
        }
        s.note("Wi-Fi「" + ssid + "」へつなぎ直しています（" + count + "回目）");
        releaseSsid();
        requestSsid(ssid, pass, () -> bindToWifi(true));
        main.postDelayed(() -> rejoinSsid(ssid, pass, count + 1), 65_000);
    }

    private static void releaseSsid() {
        if (ssidCallback == null) return;
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) app.getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
            if (cm != null) cm.unregisterNetworkCallback(ssidCallback);
        } catch (RuntimeException ignored) {
        }
        ssidCallback = null;
        ssidNetwork = null;
    }

    /** 今、PLCと同じネットワークにつながっていれば true */
    public static boolean onPlcSubnetNow(String plcIp) {
        return plcIp != null && app != null && onPlcSubnet(plcIp);
    }

    /** Wi-Fiをつなぎ直して通信をやり直す（操作画面の●から）。指定のWi-Fiがあれば接続の確認からやり直す */
    public static void reconnect(final android.app.Activity a, final int port, final String plcIp) {
        stop();
        notifyListeners("Wi-Fiをつなぎ直しています…");
        main.postDelayed(() -> {
            if (!a.isFinishing()) startWithPassword(a, port, plcIp);
        }, 1000);
    }

    public static void start(final int port, final String plcIp) {
        if (server != null || starting) return;
        if (password() == null) {
            // パスワード未入力（Wi-Fi切替や設定変更でのやり直し時など）：開始ボタンで入力してもらう
            notifyListeners("リモートパスワードを入力するため、通信開始を押してください");
            return;
        }
        String ssid = prefs.getString("wifiSsid", "").trim();
        if (!ssid.isEmpty() && android.os.Build.VERSION.SDK_INT >= 29 && ssidNetwork == null
                && plcIp != null && !onPlcSubnet(plcIp)) {
            if (ssidCallback == null) requestSsid(ssid, prefs.getString("wifiPass", ""), () -> start(port, plcIp));
            return;
        }
        starting = true;
        final String sig = configSig(port, plcIp);
        final Link s = new PlcClient(app, mem, plcIp, prefs.getInt("plcPort", 5010),
                prefs.getInt("plcUdp", 1) == 1, prefs.getInt("pollMs", 200), password(),
                prefs.getInt("plcAscii", 0) == 1);
        bindToWifi(true);   // ソケットを作る前に（作ったソケットがWi-Fiに固定される）
        watchWifi(true);
        final String note = bindNote;
        new Thread(() -> {
            String err = null;
            try {
                s.start();
                if (!note.isEmpty()) s.note(note);
            } catch (Exception e) {
                err = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            }
            final String error = err;
            main.post(() -> {
                starting = false;
                if (error == null) {
                    holdWifi(true);
                    server = s;
                    serverPort = port;
                    serverPlcIp = plcIp == null ? "" : plcIp;
                    serverSig = sig;
                    if (app != null) PlcService.start(app);
                }
                notifyListeners(error == null ? null : "通信を開始できません: " + error);
            });
        }, "slmp-start").start();
    }

    public static void stop() {
        final Link s = server;
        server = null;
        holdWifi(false);
        watchWifi(false);
        bindToWifi(false);
        releaseSsid();
        if (app != null) PlcService.stop(app);
        if (s != null) {
            if (s instanceof PlcClient) stopping = (PlcClient) s;
            new Thread(() -> {
                s.stop();
                if (stopping == s) stopping = null;
            }, "slmp-stop").start();
        }
        notifyListeners(null);
    }

    private static String serverSig = "";

    /** 通信方式・ポート・IPなどをまとめた文字列（変わったらやり直す） */
    private static String configSig(int port, String plcIp) {
        String m = prefs == null ? "" : prefs.getInt("usePw", 0) + "/" + prefs.getString("pw", "").hashCode() + "/"
                + prefs.getInt("plcPort", 5010) + "/"
                + prefs.getInt("plcUdp", 1) + "/" + prefs.getInt("plcAscii", 0) + "/" + prefs.getInt("pollMs", 200);
        return port + "/" + plcIp + "/" + m;
    }

    /** 今の通信がスマホから読みに行く方式なら true */
    public static boolean isClient() {
        return server instanceof PlcClient;
    }

    /** 設定が変わっていれば通信をやり直す */
    public static void restartIfChanged(final int port, final String plcIp) {
        if (server == null) return;
        if (serverSig.equals(configSig(port, plcIp))) return;
        final Link old = server;
        server = null;
        starting = true;
        new Thread(() -> {
            old.stop();
            main.post(() -> {
                starting = false;
                start(port, plcIp);
            });
        }, "slmp-restart").start();
    }
}

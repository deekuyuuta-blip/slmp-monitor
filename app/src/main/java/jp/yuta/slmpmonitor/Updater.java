package jp.yuta.slmpmonitor;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * アプリの更新。GitHub の「latest」リリースから新しい版を取ってきてインストールする。
 * PLC用のWi-Fi（インターネットなし）につないだままでも、モバイルデータなどインターネットに
 * 出られる回線を探して使う。
 */
public final class Updater {
    private static final String BASE = "https://github.com/deekuyuuta-blip/slmp-monitor/releases/download/latest/";
    static final String ACTION_DONE = "jp.yuta.slmpmonitor.UPDATE_DONE";

    private Updater() {
    }

    /** 更新を確認し、新しい版があれば確認のうえインストールする */
    public static void check(Activity a) {
        AlertDialog wait = new AlertDialog.Builder(a).setTitle("アプリの更新")
                .setMessage("最新版を確認しています…").setCancelable(true).show();
        new Thread(() -> {
            try {
                String[] v = new String(get(a, BASE + "version.txt", null), StandardCharsets.UTF_8).trim().split("\\s+");
                int code = Integer.parseInt(v[0]);
                String name = v.length > 1 ? v[1] : "?";
                PackageInfo me = a.getPackageManager().getPackageInfo(a.getPackageName(), 0);
                int myCode = me.versionCode;
                a.runOnUiThread(() -> {
                    wait.dismiss();
                    if (a.isFinishing()) return;
                    if (code <= myCode) {
                        new AlertDialog.Builder(a).setTitle("アプリの更新")
                                .setMessage("最新版です（" + me.versionName + "）")
                                .setPositiveButton("OK", null).show();
                        return;
                    }
                    new AlertDialog.Builder(a).setTitle("アプリの更新")
                            .setMessage("新しい版があります。\n\n今: " + me.versionName + "\n新: " + name
                                    + "\n\n更新中はPLCとの通信が止まります。機械を操作していないときに行ってください。"
                                    + "\n（画面データ・設定はそのまま残ります）")
                            .setPositiveButton("更新する", (d, w) -> download(a))
                            .setNegativeButton("あとで", null).show();
                });
            } catch (Exception e) {
                a.runOnUiThread(() -> {
                    wait.dismiss();
                    if (!a.isFinishing()) fail(a, "最新版を確認できません", e);
                });
            }
        }).start();
    }

    private static void download(Activity a) {
        if (Build.VERSION.SDK_INT >= 26 && !a.getPackageManager().canRequestPackageInstalls()) {
            new AlertDialog.Builder(a).setTitle("許可が必要です")
                    .setMessage("次の画面で「この提供元のアプリを許可」をオンにして戻り、もう一度「アプリの更新」を押してください。")
                    .setPositiveButton("設定を開く", (d, w) -> a.startActivity(new Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + a.getPackageName()))))
                    .setNegativeButton("キャンセル", null).show();
            return;
        }
        AlertDialog prog = new AlertDialog.Builder(a).setTitle("アプリの更新")
                .setMessage("ダウンロード中…").setCancelable(false).show();
        new Thread(() -> {
            try {
                byte[] apk = get(a, BASE + "slmp-monitor.apk",
                        pct -> a.runOnUiThread(() -> prog.setMessage("ダウンロード中… " + pct + "%")));
                a.runOnUiThread(() -> prog.setMessage("インストールの準備中…"));
                install(a, apk);
                a.runOnUiThread(prog::dismiss);
            } catch (Exception e) {
                a.runOnUiThread(() -> {
                    prog.dismiss();
                    if (!a.isFinishing()) fail(a, "更新できませんでした", e);
                });
            }
        }).start();
    }

    private static void install(Context c, byte[] apk) throws IOException {
        PackageInstaller pi = c.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams sp = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        sp.setAppPackageName(c.getPackageName());
        int id = pi.createSession(sp);
        try (PackageInstaller.Session s = pi.openSession(id)) {
            try (OutputStream o = s.openWrite("app.apk", 0, apk.length)) {
                o.write(apk);
                s.fsync(o);
            }
            Intent i = new Intent(c, Receiver.class).setAction(ACTION_DONE);
            int fl = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            s.commit(PendingIntent.getBroadcast(c, id, i, fl).getIntentSender());
        }
    }

    /** インストーラーからの結果（確認画面を出す・失敗を知らせる） */
    public static class Receiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context c, Intent i) {
            int st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            if (st == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    c.startActivity(confirm);
                }
            } else if (st != PackageInstaller.STATUS_SUCCESS) {
                String m = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                Toast.makeText(c, "更新できませんでした" + (m != null ? "：" + m : ""), Toast.LENGTH_LONG).show();
            }
        }
    }

    private interface Progress {
        void on(int pct);
    }

    /** インターネットに出られる回線（PLC用Wi-Fiではなく）を選ぶ */
    private static Network internet(Context c) {
        ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return null;
        Network best = null;
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities nc = cm.getNetworkCapabilities(n);
            if (nc == null || !nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue;
            if (nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return n;
            if (best == null) best = n;
        }
        return best;
    }

    private static byte[] get(Context c, String url, Progress p) throws IOException {
        Network net = internet(c);
        for (int hop = 0; hop < 6; hop++) {
            URL u = new URL(url);
            HttpURLConnection h = (HttpURLConnection) (net != null ? net.openConnection(u) : u.openConnection());
            h.setInstanceFollowRedirects(false);
            h.setConnectTimeout(15000);
            h.setReadTimeout(30000);
            int rc = h.getResponseCode();
            if (rc >= 300 && rc < 400) {
                url = new URL(u, h.getHeaderField("Location")).toString();
                h.disconnect();
                continue;
            }
            if (rc != 200) throw new IOException("HTTP " + rc);
            int len = h.getContentLength();
            try (InputStream in = h.getInputStream()) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream(Math.max(len, 1024));
                byte[] buf = new byte[65536];
                int r, last = -1;
                while ((r = in.read(buf)) > 0) {
                    bo.write(buf, 0, r);
                    if (p != null && len > 0) {
                        int pct = (int) (bo.size() * 100L / len);
                        if (pct != last) p.on(last = pct);
                    }
                }
                return bo.toByteArray();
            } finally {
                h.disconnect();
            }
        }
        throw new IOException("転送先が多すぎます");
    }

    private static void fail(Activity a, String title, Exception e) {
        new AlertDialog.Builder(a).setTitle(title)
                .setMessage("インターネットにつながる回線（モバイルデータなど）があるか確認してください。\n\n" + e)
                .setPositiveButton("OK", null).show();
    }
}

package jp.yuta.slmpmonitor;

import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** 設定とモニタ一覧の保存。 */
final class ItemStore {
    private final SharedPreferences prefs;

    ItemStore(SharedPreferences prefs) {
        this.prefs = prefs;
    }

    int port() { return prefs.getInt("port", 5000); }
    void savePort(int port) { prefs.edit().putInt("port", port).apply(); }

    /** PLCのIPアドレス。空文字なら接続元を制限しない */
    String plcIp() { return prefs.getString("plcIp", ""); }
    void savePlcIp(String ip) { prefs.edit().putString("plcIp", ip).apply(); }

    /** この秒数PLCから要求がなければ「通信なし」 */
    int staleSec() { return prefs.getInt("staleSec", 3); }
    void saveStaleSec(int s) { prefs.edit().putInt("staleSec", s).apply(); }

    /** 空文字ならハートビートなし */
    String heartbeat() { return prefs.getString("heartbeat", ""); }
    void saveHeartbeat(String dev) { prefs.edit().putString("heartbeat", dev).apply(); }

    /** （旧）通信方式。今は常にスマホから読み書きしに行く */
    boolean clientMode() { return prefs.getInt("clientMode", 0) == 1; }
    void saveClientMode(boolean on) { prefs.edit().putInt("clientMode", on ? 1 : 0).apply(); }

    /** PLC側のSLMP受付ポート（スマホから読みに行く方式） */
    int plcPort() { return prefs.getInt("plcPort", 5010); }
    void savePlcPort(int p) { prefs.edit().putInt("plcPort", p).apply(); }

    boolean plcUdp() { return prefs.getInt("plcUdp", 1) == 1; }
    void savePlcUdp(boolean udp) { prefs.edit().putInt("plcUdp", udp ? 1 : 0).apply(); }
    boolean plcAscii() { return prefs.getInt("plcAscii", 0) == 1; }
    void savePlcAscii(boolean a) { prefs.edit().putInt("plcAscii", a ? 1 : 0).apply(); }

    /** 読出し周期（ms） */
    int pollMs() { return prefs.getInt("pollMs", 200); }
    /** 操作ロック：最後の操作からこの秒数で自動ロック（0＝自動でロックしない） */
    /** つなぐWi-Fi（空なら今つながっているWi-Fiをそのまま使う） */
    String wifiSsid() { return prefs.getString("wifiSsid", ""); }
    String wifiPass() { return prefs.getString("wifiPass", ""); }
    void saveWifi(String ssid, String pass) { prefs.edit().putString("wifiSsid", ssid).putString("wifiPass", pass).apply(); }
    int autoLockSec() { return prefs.getInt("autoLockSec", 120); }
    void saveAutoLockSec(int s) { prefs.edit().putInt("autoLockSec", s).apply(); }
    void savePollMs(int ms) { prefs.edit().putInt("pollMs", ms).apply(); }

    /** リモートパスワードを使う */
    boolean usePassword() { return prefs.getInt("usePw", 0) == 1; }
    void saveUsePassword(boolean on) { prefs.edit().putInt("usePw", on ? 1 : 0).apply(); }

    /** 保存したリモートパスワード（空なら毎回入力） */
    String savedPassword() { return prefs.getString("pw", ""); }
    void saveSavedPassword(String pw) { prefs.edit().putString("pw", pw).apply(); }

    boolean openPanelOnStart() { return prefs.getInt("openPanel", 0) == 1; }
    void saveOpenPanelOnStart(boolean on) { prefs.edit().putInt("openPanel", on ? 1 : 0).apply(); }

    boolean autoStart() { return prefs.getInt("autoStart", 0) == 1; }
    void saveAutoStart(boolean on) { prefs.edit().putInt("autoStart", on ? 1 : 0).apply(); }

    List<MonitorItem> loadItems() {
        List<MonitorItem> list = new ArrayList<>();
        String json = prefs.getString("items", null);
        if (json == null) {
            list.add(new MonitorItem("PLCから受信 例", "D0", MonitorItem.Format.S16, false));
            list.add(new MonitorItem("PLCへ送る値 例", "D100", MonitorItem.Format.S16, true));
            list.add(new MonitorItem("PLCへ送るビット 例", "M100", MonitorItem.Format.BIT, true));
            return list;
        }
        try {
            JSONArray a = new JSONArray(json);
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                try {
                    list.add(new MonitorItem(o.optString("name"), o.getString("dev"),
                            MonitorItem.Format.valueOf(o.optString("fmt", "S16")), o.optBoolean("w")));
                } catch (IllegalArgumentException ignored) {
                }
            }
        } catch (JSONException ignored) {
        }
        return list;
    }

    void saveItems(List<MonitorItem> items) {
        JSONArray a = new JSONArray();
        try {
            for (MonitorItem it : items) {
                JSONObject o = new JSONObject();
                o.put("name", it.name);
                o.put("dev", it.deviceText);
                o.put("fmt", it.format.name());
                o.put("w", it.writable);
                a.put(o);
            }
        } catch (JSONException ignored) {
        }
        prefs.edit().putString("items", a.toString()).apply();
    }
}

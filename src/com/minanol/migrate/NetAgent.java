package com.minanol.migrate;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 局域网连接管理：用 root 调 `cmd wifi` 开启/搜索专属热点，双方自动连到同一个网。
 *
 * 默认由接收端开热点，发送端打开 WiFi 搜索并连接热点；用户可在界面上切换为对方开热点。
 * 用 `cmd wifi start-softap` 开的热点只生效于本次会话，不会改动系统设置里用户保存的热点配置
 * （已实测 WifiConfigStoreSoftAp.xml / 厂商配置缓存字节级不变）。离开界面时会停掉本 App 开的热点，
 * 并尽量恢复用户原来的热点开关 / WiFi 开关状态，同时清掉本 App 临时保存的 WiFi 网络。
 */
public class NetAgent {

    public static final String SSID = "Baijuhuanji";
    public static final String PASS = "12345678";

    public interface Listener {
        /** ready=true 表示本机网络已经就绪（热点已开好 / 已连上热点） */
        void onNetState(String text, boolean ready);

        void onLog(String line);
    }

    private static final Listener NOOP = new Listener() {
        public void onNetState(String text, boolean ready) {
        }

        public void onLog(String line) {
        }
    };

    /** 所有网络操作放在同一个后台串行队列里，避免切换模式时 stop/start 打架 */
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "net-agent");
        t.setDaemon(true);
        return t;
    });

    private static final String P_SNAP = "net_snapshot";
    private static final String P_PREV_WIFI = "net_prev_wifi";
    private static final String P_PREV_AP = "net_prev_ap";
    private static final String P_PREV_SSID = "net_prev_ssid";
    private static final String P_PREV_SEC = "net_prev_sec";
    private static final String P_PREV_PASS = "net_prev_pass";
    private static final String P_OURS_AP = "net_ours_ap";
    private static final String P_OURS_CLIENT = "net_ours_client";
    private static final String P_CLIENT_ADDED = "net_client_added";

    private final Context ctx;
    private final SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile Listener listener;
    private volatile boolean running;
    private volatile boolean asAp;
    private volatile int gen;
    private volatile boolean ready;
    private volatile String lastText = "";
    private volatile String clientRate = "";
    private volatile String apBaseState = null;
    private volatile String peerRate = "";
    /** 热点端实际承载热点的接口名与 IPv4（连着 WiFi 时热点可能在 ap0 / wlan2 等副接口上） */
    private volatile String apIface = "";
    private volatile String apIp = "";
    /** 热点端同时作为 WiFi 端搜索对端热点（收端默认：直接开热点，WiFi 已打开时同步搜索 Baijuhuanji 并握手） */
    private volatile boolean followSta;
    private volatile String followNote = "";
    private final List<String> logBuf = new ArrayList<>();

    public NetAgent(Context c, Listener l) {
        this.ctx = c.getApplicationContext();
        this.prefs = this.ctx.getSharedPreferences("migrate_state", Context.MODE_PRIVATE);
        this.listener = (l == null ? NOOP : l);
    }

    public void setListener(Listener l) {
        this.listener = (l == null ? NOOP : l);
    }

    public boolean isReady() {
        return ready;
    }

    public void resync() {
        List<String> logs;
        synchronized (logBuf) {
            logs = new ArrayList<>(logBuf);
        }
        for (String s : logs) listener.onLog(s);
        if (!lastText.isEmpty()) listener.onNetState(lastText, ready);
    }

    /** 本机作为 WiFi 端连上热点时，当前握手速率（Mbps 字符串，未连接为空） */
    public String clientRate() {
        return clientRate;
    }

    /** 当前是否处于「本机开热点」模式 */
    public boolean isApMode() {
        return running && asAp;
    }

    /** 本机 WiFi（STA）当前连着的网络名；未连接 / WiFi 关闭返回空字符串 */
    public String staSsid() {
        if (!running) return "";
        String s = curStaSsid();
        return s == null ? "" : s;
    }

    /** 本机热点接口名（热点未开启时为空） */
    public String apInterfaceName() {
        return running && asAp && apIface != null ? apIface : "";
    }

    /** 本机热点接口的 IPv4；热点还没起来时返回空字符串 */
    public String apIpv4() {
        if (!running || !asAp) return "";
        String f = apIface;
        if (f != null && !f.isEmpty()) {
            String[] ip = ipv4OfIface(f);
            if (ip != null) {
                apIp = ip[1];
                return apIp;
            }
        }
        String n = queryApIfaceName();
        if (!n.isEmpty()) {
            apIface = n;
            String[] ip = ipv4OfIface(n);
            if (ip != null) {
                apIp = ip[1];
                return apIp;
            }
        }
        return apIp == null ? "" : apIp;
    }

    private static String queryApIfaceName() {
        Root.Res r = Root.exec("dumpsys wifi 2>/dev/null | grep -m1 'mApInterfaceName:'", 20);
        Matcher m = Pattern.compile("mApInterfaceName:\\s*(\\S+)").matcher(r.out);
        if (m.find()) {
            String n = m.group(1);
            if (!"null".equalsIgnoreCase(n) && !n.isEmpty()) return n;
        }
        return "";
    }

    private static String[] ipv4OfIface(String iface) {
        if (iface == null || iface.isEmpty()) return null;
        Root.Res r = Root.exec("ip -4 -o addr show " + iface + " 2>/dev/null", 20);
        Matcher m = Pattern.compile("inet\\s+(\\d+\\.\\d+\\.\\d+\\.\\d+)/").matcher(r.out);
        if (m.find()) return new String[]{iface, m.group(1)};
        return null;
    }

    /** 热点端：由对端通过控制通道上报的握手速率，用于界面与日志显示 */
    public void reportPeerRate(String rate) {
        if (!running || !asAp) return;
        String r = rate == null ? "" : rate.trim();
        if (r.equals(peerRate)) return;
        boolean had = peerRate != null && !peerRate.isEmpty();
        peerRate = r;
        if (apBaseState == null) return;
        if (r.isEmpty()) {
            if (had) log("设备已断开");
        } else {
            if (!had) log("设备已连接 · 握手速率 " + r + " Mbps");
            else log("握手速率 " + r + " Mbps");
        }
        recomputeApState();
    }

    /** 热点状态文本 = 热点信息 + 同时连接的 WiFi 热点（如有） + 对端握手速率（如有） */
    private void recomputeApState() {
        String base = apBaseState;
        if (base == null) return;
        StringBuilder sb = new StringBuilder(base);
        String fn = followNote;
        if (fn != null && !fn.isEmpty()) sb.append("\n").append(fn);
        String pr = peerRate;
        if (pr != null && !pr.isEmpty()) sb.append("\n已连接 · 握手速率 ").append(pr).append(" Mbps");
        setState(sb.toString(), true);
    }

    private void ui(Runnable r) {
        main.post(() -> {
            try {
                r.run();
            } catch (Exception ignored) {
            }
        });
    }

    private void setState(final String text, final boolean isReady) {
        lastText = text;
        ready = isReady;
        ui(() -> listener.onNetState(text, isReady));
    }

    private void log(String s) {
        synchronized (logBuf) {
            logBuf.add(s);
            while (logBuf.size() > 80) logBuf.remove(0);
        }
        ui(() -> listener.onLog(s));
    }

    // ------------------------------------------------------------------ 对外控制
    public void start(final boolean openHotspot, final boolean alsoFollow) {
        running = true;
        asAp = openHotspot;
        followSta = openHotspot && alsoFollow;
        clientRate = "";
        peerRate = "";
        apBaseState = null;
        apIface = "";
        apIp = "";
        followNote = "";
        final int g = ++gen;
        WORKER.execute(() -> {
            if (g != gen || !running) return;
            doCleanup();
            if (g != gen || !running) return;
            if (openHotspot) setupAp(g);
            else setupClient(g);
        });
    }

    public void setMode(final boolean openHotspot, final boolean alsoFollow) {
        if (!running) return;
        asAp = openHotspot;
        followSta = openHotspot && alsoFollow;
        clientRate = "";
        peerRate = "";
        apBaseState = null;
        apIface = "";
        apIp = "";
        followNote = "";
        final int g = ++gen;
        ready = false;
        log(openHotspot ? "切换为：本机开热点" : "切换为：本机连接热点");
        setState(openHotspot ? "正在开热点…" : "正在连接热点…", false);
        WORKER.execute(() -> {
            if (g != gen || !running) return;
            doCleanup();
            if (g != gen || !running) return;
            if (openHotspot) setupAp(g);
            else setupClient(g);
        });
    }

    public void stop() {
        running = false;
        gen++;
        ready = false;
        followSta = false;
        followNote = "";
        clientRate = "";
        peerRate = "";
        apBaseState = null;
        WORKER.execute(this::doCleanup);
    }

    /** 进程被杀 / 异常退出后，下次打开 App 时把残留的热点与临时 WiFi 配置清掉 */
    public static void recoverStale(Context c) {
        final Context app = c.getApplicationContext();
        WORKER.execute(() -> {
            SharedPreferences p = app.getSharedPreferences("migrate_state", Context.MODE_PRIVATE);
            if (!p.getBoolean(P_SNAP, false) && !p.getBoolean(P_OURS_AP, false) && !p.getBoolean(P_OURS_CLIENT, false)) return;
            NetAgent a = new NetAgent(app, null);
            a.doCleanup();
        });
    }

    // ------------------------------------------------------------------ 基础探测
    private static boolean isWifiEnabled() {
        Root.Res r = Root.exec("cmd wifi status 2>/dev/null | head -5", 30);
        return r.out.toLowerCase(Locale.US).contains("wifi is enabled");
    }

    /** 当前是否有热点处于开启状态（任意来源） */
    private static boolean isApActive() {
        Root.Res r = Root.exec("dumpsys wifi 2>/dev/null | grep -m1 'mCurrentSoftApInfoMap'", 30);
        String o = r.out.trim();
        int i = o.indexOf('{');
        int j = o.lastIndexOf('}');
        if (i < 0 || j <= i) return false;
        return j - i > 2;
    }

    private static String q(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static String xmlUnescape(String s) {
        return s.replace("&quot;", "\"").replace("&apos;", "'").replace("&lt;", "<")
                .replace("&gt;", ">").replace("&amp;", "&");
    }

    /** 读取用户系统里保存的热点配置（只读，不改动），用于离开时恢复原热点状态 */
    private static String[] readUserHotspot() {
        Root.Res r = Root.exec("for f in /data/misc/apexdata/com.android.wifi/WifiConfigStoreSoftAp.xml "
                + "/data/misc/apexdata/com.android.wifi/VivoSoftApConfigCache.xml /data/misc/wifi/softap.conf; do "
                + "echo \"###$f\"; cat \"$f\" 2>/dev/null; echo; done", 30);
        String curSsid = null, curPass = "", curSec = "wpa2";
        String[] blocks = r.out.split("###");
        for (String b : blocks) {
            if (b.trim().isEmpty()) continue;
            String ssid = null, pass = "", sec = null;
            Matcher m = Pattern.compile("<string name=\"WifiSsid\">(.*?)</string>").matcher(b);
            if (m.find()) ssid = xmlUnescape(m.group(1)).trim();
            if (ssid != null && ssid.startsWith("\"") && ssid.endsWith("\"") && ssid.length() >= 2) {
                ssid = ssid.substring(1, ssid.length() - 1);
            }
            Matcher mp = Pattern.compile("<string name=\"Passphrase\">(.*?)</string>").matcher(b);
            if (mp.find()) pass = xmlUnescape(mp.group(1));
            Matcher ms = Pattern.compile("<int name=\"SecurityType\" value=\"(\\d+)\"").matcher(b);
            if (ms.find()) {
                int st = 0;
                try {
                    st = Integer.parseInt(ms.group(1));
                } catch (Exception ignored) {
                }
                sec = st == 0 ? "open" : (st == 2 ? "wpa3" : "wpa2");
            }
            if (ssid == null) {
                for (String line : b.split("\n")) {
                    line = line.trim();
                    if (line.startsWith("ssid=")) ssid = line.substring(5).trim();
                    if (line.startsWith("key=") || line.startsWith("passphrase=")) pass = line.substring(line.indexOf('=') + 1).trim();
                }
            }
            if (ssid != null && !ssid.isEmpty()) {
                curSsid = ssid;
                curPass = pass == null ? "" : pass;
                curSec = sec == null ? "wpa2" : sec;
                break;
            }
        }
        if (curSsid == null) return null;
        return new String[]{curSsid, curSec, curPass};
    }

    private void takeSnapshot() {
        if (prefs.getBoolean(P_SNAP, false)) return;
        boolean wifi = isWifiEnabled();
        boolean ap = isApActive();
        String[] hs = ap ? readUserHotspot() : null;
        SharedPreferences.Editor e = prefs.edit();
        e.putBoolean(P_SNAP, true);
        e.putBoolean(P_PREV_WIFI, wifi);
        e.putBoolean(P_PREV_AP, ap);
        e.putString(P_PREV_SSID, hs != null ? hs[0] : "");
        e.putString(P_PREV_SEC, hs != null ? hs[1] : "wpa2");
        e.putString(P_PREV_PASS, hs != null ? hs[2] : "");
        e.apply();
    }

    // ------------------------------------------------------------------ 清理 / 恢复
    private void doCleanup() {
        boolean oursAp = prefs.getBoolean(P_OURS_AP, false);
        boolean oursClient = prefs.getBoolean(P_OURS_CLIENT, false);
        boolean snap = prefs.getBoolean(P_SNAP, false);
        if (!oursAp && !oursClient && !snap) return;
        boolean prevWifi = prefs.getBoolean(P_PREV_WIFI, true);
        boolean prevAp = prefs.getBoolean(P_PREV_AP, false);
        String pSsid = prefs.getString(P_PREV_SSID, "");
        String pSec = prefs.getString(P_PREV_SEC, "wpa2");
        String pPass = prefs.getString(P_PREV_PASS, "");
        try {
            if (oursAp) {
                Root.exec("cmd wifi stop-softap", 30);
                sleep(1200);
                if (prevAp && pSsid != null && !pSsid.isEmpty()) {
                    // 恢复用户原来的热点（用户配置本身未被修改，这里只是把开关状态开回去）
                    String c = "cmd wifi start-softap " + q(pSsid) + " " + pSec
                            + ("open".equals(pSec) ? "" : " " + q(pPass)) + " -b any";
                    Root.Res rr = Root.exec(c, 40);
                    log(rr.rc == 0 ? "已恢复原热点 " + pSsid : "原热点未恢复，可手动开启");
                    sleep(1500);
                }
                // 只有本来 WiFi 开着、系统开热点时把它关掉了，这里才重新打开；本 App 绝不主动关 WiFi
                if (prevWifi && !isWifiEnabled()) {
                    Root.exec("cmd wifi set-wifi-enabled enabled", 30);
                    sleep(1200);
                }
                // 部分机型停止热点后系统会延迟关掉 WiFi，再确认一次并恢复
                if (prevWifi && !isWifiEnabled()) {
                    Root.exec("cmd wifi set-wifi-enabled enabled", 30);
                    sleep(1200);
                }
                if (prevWifi && !isWifiEnabled()) {
                    Root.exec("cmd wifi set-wifi-enabled enabled", 30);
                    sleep(800);
                }
            }
            if (oursClient) {
                if (prefs.getBoolean(P_CLIENT_ADDED, false)) {
                    forgetOurNetwork();
                }
                if (!prevWifi) {
                    Root.exec("cmd wifi set-wifi-enabled disabled", 30);
                    sleep(700);
                }
            }
            // 作为 WiFi 端时，有些机型打开 WiFi 会把本机原来的热点顶掉：退出时把用户热点开回去
            if (!oursAp && prevAp && pSsid != null && !pSsid.isEmpty() && !isApActive()) {
                String c = "cmd wifi start-softap " + q(pSsid) + " " + pSec
                        + ("open".equals(pSec) ? "" : " " + q(pPass)) + " -b any";
                Root.Res rr = Root.exec(c, 40);
                log(rr.rc == 0 ? "已恢复原热点 " + pSsid : "原热点未恢复，可手动开启");
                sleep(1200);
            }
        } catch (Exception ignored) {
        }
        SharedPreferences.Editor e = prefs.edit();
        e.remove(P_OURS_AP);
        e.remove(P_OURS_CLIENT);
        e.remove(P_CLIENT_ADDED);
        e.remove(P_SNAP);
        e.remove(P_PREV_WIFI);
        e.remove(P_PREV_AP);
        e.remove(P_PREV_SSID);
        e.remove(P_PREV_SEC);
        e.remove(P_PREV_PASS);
        e.apply();
    }

    private void forgetOurNetwork() {
        Root.Res r = Root.exec("cmd wifi list-networks", 30);
        List<String> ids = new ArrayList<>();
        for (String line : r.out.split("\n")) {
            if (!line.contains(SSID)) continue;
            String[] f = line.trim().split("\\s+");
            if (f.length >= 2 && f[0].matches("\\d+") && !ids.contains(f[0])) ids.add(f[0]);
        }
        for (String id : ids) {
            Root.exec("cmd wifi forget-network " + id, 30);
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    // ------------------------------------------------------------------ 热点端
    private boolean isCurrent(int g) {
        return running && g == gen;
    }

    private String softApInfo() {
        Root.Res r = Root.exec("dumpsys wifi 2>/dev/null | grep -m1 'mCurrentSoftApInfoMap'", 30);
        String o = r.out.trim();
        int i = o.indexOf('{');
        int j = o.lastIndexOf('}');
        if (i < 0 || j <= i) return null;
        String inner = o.substring(i + 1, j).trim();
        if (inner.isEmpty()) return null;
        return inner;
    }

    private String[] localPrivateIpv4() {
        Root.Res r = Root.exec("ip -4 -o addr 2>/dev/null", 30);
        for (String line : r.out.split("\n")) {
            // 形如: 20: wlan2    inet 10.206.110.105/24 brd ... scope global wlan2
            Matcher m = Pattern.compile("^\\d+:\\s+(\\S+)\\s+inet\\s+(\\d+\\.\\d+\\.\\d+\\.\\d+)/(\\d+)").matcher(line.trim());
            if (!m.find()) continue;
            String iface = m.group(1);
            String ip = m.group(2);
            if (iface.equals("lo") || iface.startsWith("ccmni") || iface.startsWith("rmnet") || iface.startsWith("tun")) continue;
            String[] p = ip.split("\\.");
            try {
                int a = Integer.parseInt(p[0]), b = Integer.parseInt(p[1]);
                if (a == 10 || (a == 192 && b == 168) || (a == 172 && b >= 16 && b <= 31)) {
                    return new String[]{iface, ip};
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private void setupAp(int g) {
        setState("正在开热点…", false);
        takeSnapshot();
        final boolean wifiWasOn = isWifiEnabled();
        final String prevStaSsid = curStaSsid();
        // 只在确实有热点开着的时候才关热点；绝不主动关 WiFi
        if (isApActive()) {
            Root.exec("cmd wifi stop-softap", 30);
            sleep(900);
            log("关闭已有热点");
        }
        // 选热点频段：优先速度，始终先试 5GHz（160/80/40/20），失败或把原 WiFi 顶掉时再退回 2.4GHz
        List<String[]> tries = new ArrayList<>();
        addTries(tries, "5", "160", "80", "40", "20");
        addTries(tries, "2", "40", "20");
        for (int ti = 0; ti < tries.size(); ti++) {
            if (!isCurrent(g)) return;
            String[] tr = tries.get(ti);
            String cmd = "cmd wifi start-softap " + SSID + " wpa2 " + PASS + " -b " + tr[0]
                    + ("0".equals(tr[1]) ? "" : " -w " + tr[1]);
            Root.Res r = Root.exec(cmd, 45);
            String out = (r.out + "\n" + r.err).trim();
            String low = out.toLowerCase(Locale.US);
            boolean failedOut = low.contains("failed") || low.contains("error:") || low.contains("unknown command")
                    || low.contains("not supported") || low.contains("exception");
            boolean started = false;
            String info = null;
            if (!failedOut) {
                for (int i = 0; i < 12; i++) {
                    sleep(400);
                    info = softApInfo();
                    if (info != null) {
                        sleep(500);
                        started = true;
                        break;
                    }
                }
            }
            if (started) {
                boolean staLost = prevStaSsid != null && !prevStaSsid.equals(curStaSsid());
                boolean wifiKilled = wifiWasOn && (!isWifiEnabled() || staLost);
                if (wifiKilled) {
                    int next = nextOtherBand(tries, ti);
                    if (next >= 0) {
                        // 这个配置会把原 WiFi / 热点顶掉：撤销，换另一个频段，保证用户不断网
                        Root.exec("cmd wifi stop-softap", 20);
                        sleep(700);
                        // 不主动开关 WiFi：等系统自行恢复原来的 WiFi 连接
                        if (prevStaSsid != null && isWifiEnabled()) waitStaSsid(prevStaSsid, 8000);
                        ti = next - 1;
                        continue;
                    }
                }
                prefs.edit().putBoolean(P_OURS_AP, true).apply();
                // 热点接口可能不在 Java 枚举的网卡里（尤其连着 WiFi、热点开在副接口时）
                String apIf = "";
                if (info != null) {
                    int eq = info.indexOf('=');
                    if (eq > 0) apIf = info.substring(0, eq).trim();
                }
                if (apIf.isEmpty()) apIf = queryApIfaceName();
                apIface = apIf;
                String[] ipInfo = apIf.isEmpty() ? null : ipv4OfIface(apIf);
                if (ipInfo == null) ipInfo = localPrivateIpv4();
                String ip = ipInfo != null ? ipInfo[1] : "";
                apIp = ip;
                String detail = describeAp(infoOr(info));
                boolean wifiKept = wifiWasOn && isWifiEnabled() && curStaSsid() != null;
                int apFreq = freqOfInfo(info);
                int staFreq = wifiKept ? curStaFreqMhz() : 0;
                boolean sameBand = apFreq > 0 && staFreq > 0 && ((apFreq >= 4900) == (staFreq >= 4900));
                String limitTip = sameBand ? "当前 WiFi 与热点同频，速度受限" : "";
                log("热点已开启：" + SSID + " · " + detail + (wifiKept ? " · WiFi 保持在线" : "")
                        + (limitTip.isEmpty() ? "" : " · " + limitTip));
                String baseState = "热点 " + SSID + " · 密码 " + PASS + "\n" + detail
                        + (ip.isEmpty() ? "" : " · " + ip)
                        + (limitTip.isEmpty() ? "" : "\n" + limitTip);
                apBaseState = baseState;
                setState(baseState, true);
                if (followSta) startFollow(g);
                return;
            }
            Root.exec("cmd wifi stop-softap", 20);
            sleep(500);
        }
        log("✗ 开热点失败");
        setState("开热点失败，可点右侧改由对方开热点", false);
    }

    private static void addTries(List<String[]> list, String band, String... widths) {
        for (String w : widths) list.add(new String[]{band, w});
    }

    private static int nextOtherBand(List<String[]> tries, int idx) {
        String cur = tries.get(idx)[0];
        for (int i = idx + 1; i < tries.size(); i++) {
            if (!tries.get(i)[0].equals(cur)) return i;
        }
        return -1;
    }

    /** 当前 WiFi 连着的热点名（没连则为 null） */
    private static String curStaSsid() {
        Root.Res r = Root.exec("cmd wifi status 2>/dev/null | grep -m1 'Wifi is connected to'", 20);
        Matcher m = Pattern.compile("Wifi is connected to \"(.*)\"").matcher(r.out.trim());
        return m.find() ? m.group(1) : null;
    }

    /** 从 SoftApInfo 中解析热点频率（MHz） */
    private static int freqOfInfo(String info) {
        if (info == null) return 0;
        Matcher m = Pattern.compile("frequency=\\s*(\\d+)").matcher(info);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (Exception ignored) {
            }
        }
        return 0;
    }

    /** 当前 WiFi 连接频率（MHz），未连接返回 0 */
    private static int curStaFreqMhz() {
        Root.Res r = Root.exec("cmd wifi status 2>/dev/null | grep -m1 'Frequency:'", 20);
        Matcher m = Pattern.compile("Frequency:\\s*(\\d+)MHz").matcher(r.out);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (Exception ignored) {
            }
        }
        return 0;
    }

    private void waitStaSsid(String ssid, long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            if (ssid.equals(curStaSsid())) return;
            sleep(500);
        }
    }

    private static String infoOr(String s) {
        return s == null ? "" : s;
    }

    private static String describeAp(String info) {
        String band = "";
        Matcher mf = Pattern.compile("frequency=\\s*(\\d+)").matcher(info);
        if (mf.find()) {
            try {
                int f = Integer.parseInt(mf.group(1));
                if (f >= 5925) band = "6GHz";
                else if (f >= 4900) band = "5GHz";
                else band = "2.4GHz";
            } catch (Exception ignored) {
            }
        }
        String std = "";
        Matcher ms = Pattern.compile("wifiStandard=\\s*(\\d+)").matcher(info);
        if (ms.find()) {
            try {
                int s = Integer.parseInt(ms.group(1));
                if (s == 6) std = "Wi-Fi 6 (11ax)";
                else if (s >= 8) std = "Wi-Fi 7 (11be)";
                else if (s == 5) std = "Wi-Fi 5 (11ac)";
                else if (s == 4) std = "Wi-Fi 4 (11n)";
            } catch (Exception ignored) {
            }
        }
        StringBuilder sb = new StringBuilder();
        if (!band.isEmpty()) sb.append(band);
        if (!std.isEmpty()) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(std);
        }
        return sb.length() == 0 ? "热点运行中" : sb.toString();
    }

    // ------------------------------------------------------------------ WiFi 端
    private static String linkSpeedMbps() {
        Root.Res r = Root.exec("cmd wifi status 2>/dev/null", 30);
        Matcher m = Pattern.compile("Link speed:\\s*(\\d+)\\s*Mbps").matcher(r.out);
        if (m.find()) return m.group(1);
        Matcher m2 = Pattern.compile("Tx Link speed:\\s*(\\d+)\\s*Mbps").matcher(r.out);
        if (m2.find()) return m2.group(1);
        return "";
    }

    private static String connectedText(String ip, String rate) {
        StringBuilder sb = new StringBuilder("已连接 " + SSID);
        if (rate != null && !rate.isEmpty()) sb.append(" · ").append(rate).append(" Mbps");
        sb.append("\n正在寻找新设备…");
        return sb.toString();
    }

    private boolean connectedToOurAp() {
        Root.Res r = Root.exec("cmd wifi status 2>/dev/null | head -30", 30);
        String o = r.out;
        return o.contains("Wifi is connected to \"" + SSID + "\"") && localPrivateIpv4() != null;
    }

    private boolean networkExisted() {
        Root.Res r = Root.exec("cmd wifi list-networks 2>/dev/null", 30);
        return r.out.contains(SSID);
    }

    private void setupClient(int g) {
        setState("正在连接热点…", false);
        takeSnapshot();
        if (!isWifiEnabled()) {
            Root.exec("cmd wifi set-wifi-enabled enabled", 30);
            boolean en = false;
            for (int i = 0; i < 20; i++) {
                sleep(500);
                if (!isCurrent(g)) return;
                if (isWifiEnabled()) {
                    en = true;
                    break;
                }
            }
            if (!en) {
                setState("请打开 WiFi 连接 " + SSID + "（密码 " + PASS + "）", false);
                log("请手动连接 " + SSID);
                waitManualOrConnected(g);
                return;
            }
        }
        log("开始搜索热点 " + SSID);
        prefs.edit().putBoolean(P_OURS_CLIENT, true).apply();
        boolean existed = networkExisted();
        long lastTry = 0;
        boolean sawHotspot = false;
        boolean manualHinted = false;
        String lastRate = "";
        while (isCurrent(g)) {
            if (connectedToOurAp()) {
                if (!existed) prefs.edit().putBoolean(P_CLIENT_ADDED, true).apply();
                prefs.edit().putBoolean(P_OURS_CLIENT, true).apply();
                String[] ipi = localPrivateIpv4();
                String ip = ipi != null ? ipi[1] : "";
                String rate = linkSpeedMbps();
                clientRate = rate;
                if (lastRate.isEmpty()) {
                    sawHotspot = true;
                    log("已连接热点 " + SSID + (rate.isEmpty() ? "" : " · 握手速率 " + rate + " Mbps"));
                    if (!rate.isEmpty()) lastRate = rate;
                } else if (!rate.isEmpty() && !rate.equals(lastRate)) {
                    lastRate = rate;
                    log("握手速率 " + rate + " Mbps");
                }
                setState(connectedText(ip, rate), true);
                // 连接保持期间持续监控握手速率，掉线后回到搜索状态
                while (isCurrent(g) && connectedToOurAp()) {
                    sleep(2500);
                    if (!isCurrent(g) || !connectedToOurAp()) break;
                    String r2 = linkSpeedMbps();
                    clientRate = r2;
                    if (!r2.isEmpty() && !r2.equals(lastRate)) {
                        lastRate = r2;
                        log("握手速率 " + r2 + " Mbps");
                        String[] ipi2 = localPrivateIpv4();
                        setState(connectedText(ipi2 != null ? ipi2[1] : ip, r2), true);
                    }
                }
                if (!isCurrent(g)) return;
                log("热点断开，重连中…");
                setState("热点断开，重新连接…", false);
                sawHotspot = false;
                lastRate = "";
                clientRate = "";
                continue;
            }
            long now = System.currentTimeMillis();
            if (now - lastTry > 4000) {
                lastTry = now;
                Root.exec("cmd wifi start-scan", 20);
                sleep(1600);
                if (!isCurrent(g)) return;
                Root.Res sr = Root.exec("cmd wifi list-scan-results 2>/dev/null", 20);
                boolean seen = sr.out.contains(SSID);
                if (seen) {
                    if (!sawHotspot) {
                        sawHotspot = true;
                        log("发现热点，连接中…");
                    }
                    setState("正在连接热点…", false);
                    Root.Res cr = Root.exec("cmd wifi connect-network " + SSID + " wpa2 " + PASS, 30);
                    String co = (cr.out + " " + cr.err).toLowerCase(Locale.US);
                    if (cr.rc != 0 || co.contains("fail") || co.contains("error")) {
                        if (!manualHinted) {
                            manualHinted = true;
                            log("请手动连接 " + SSID);
                        }
                        setState("请手动连接 " + SSID + "（密码 " + PASS + "）", false);
                    }
                } else {
                    setState("正在搜索热点 " + SSID + "…", false);
                }
            }
            // 分几次小睡，切换/停止时能尽快响应
            for (int i = 0; i < 6 && isCurrent(g); i++) {
                if (connectedToOurAp()) break;
                sleep(500);
            }
        }
    }

    // ------------------------------------------------------------------ 热点端同时做 WiFi 端
    /**
     * 收端直接开热点，同时在 WiFi 已打开的情况下同步搜索对端的热点（同名 Baijuhuanji）。
     * 不主动打开也不关闭 WiFi：WiFi 关着就只用热点。
     */
    private void startFollow(final int g) {
        Thread t = new Thread(() -> {
            try {
                followLoop(g);
            } catch (Exception ignored) {
            }
        }, "sta-follow");
        t.setDaemon(true);
        t.start();
    }

    private void followLoop(final int g) {
        if (!isCurrent(g) || !followSta) return;
        if (!isWifiEnabled()) {
            log("WiFi 未开启，仅使用热点");
            return;
        }
        boolean existed = networkExisted();
        long lastTry = 0;
        boolean sawHotspot = false;
        while (isCurrent(g) && followSta) {
            if (connectedToOurAp()) {
                if (!existed) prefs.edit().putBoolean(P_CLIENT_ADDED, true).apply();
                String rate = linkSpeedMbps();
                clientRate = rate;
                String note = "已同时连接热点 " + SSID + (rate.isEmpty() ? "" : " · 握手速率 " + rate + " Mbps");
                if (!note.equals(followNote)) {
                    followNote = note;
                    // 已改由 STA 加入对端热点，之前的对端握手速率信息已失效
                    peerRate = "";
                    log(note);
                    recomputeApState();
                }
                sleep(2500);
                continue;
            }
            if (!followNote.isEmpty()) {
                followNote = "";
                clientRate = "";
                recomputeApState();
            }
            long now = System.currentTimeMillis();
            if (now - lastTry > 4000) {
                lastTry = now;
                Root.exec("cmd wifi start-scan", 20);
                sleep(1600);
                if (!isCurrent(g) || !followSta) return;
                Root.Res sr = Root.exec("cmd wifi list-scan-results 2>/dev/null", 20);
                if (sr.out.contains(SSID)) {
                    if (!sawHotspot) {
                        sawHotspot = true;
                        log("发现热点 " + SSID + "，尝试连接…");
                    }
                    Root.exec("cmd wifi connect-network " + SSID + " wpa2 " + PASS, 30);
                }
            }
            sleep(1500);
        }
        followNote = "";
    }

    private void waitManualOrConnected(int g) {
        prefs.edit().putBoolean(P_OURS_CLIENT, true).apply();
        while (isCurrent(g)) {
            if (connectedToOurAp()) {
                String rate = linkSpeedMbps();
                clientRate = rate;
                log("已连接热点 " + SSID + (rate.isEmpty() ? "" : " · 握手速率 " + rate + " Mbps"));
                String[] ipi = localPrivateIpv4();
                setState(connectedText(ipi != null ? ipi[1] : "", rate), true);
                while (isCurrent(g) && connectedToOurAp()) {
                    sleep(2500);
                    String r2 = linkSpeedMbps();
                    clientRate = r2;
                    if (!r2.isEmpty() && !r2.equals(rate)) {
                        rate = r2;
                        log("握手速率 " + r2 + " Mbps");
                        setState(connectedText(ipi != null ? ipi[1] : "", r2), true);
                    }
                }
                if (!isCurrent(g)) return;
                clientRate = "";
                setState("热点断开，重新连接…", false);
            }
            sleep(1000);
        }
    }
}

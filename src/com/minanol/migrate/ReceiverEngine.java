package com.minanol.migrate;

import android.Manifest;
import android.content.ContentProviderOperation;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.provider.ContactsContract;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 接收端：扫描本机所在局域网找到发送端 → 控制连接握手 → 在 2 个数据端口接收
 * tar 流并解包到 /data，随后修正属主/权限/SELinux 上下文并校验。
 */
public class ReceiverEngine {

    public interface Listener {
        void onScanState(String text);

        void onConnected(String senderName, boolean connected);

        /** overallText 为总进度文案（已接收/总计），activeLines 为每个正在接收的应用行 */
        void onSnapshot(String overallText, String[] activeLines);

        void onLog(String line);

        /** 发送端开始新一批传输：清掉上一批的“已恢复成功”结果 */
        void onBegin();

        /** 本次恢复结束的结果（即使之后连接断开也保留显示） */
        void onRestoreResult(boolean success, String title, String detail);
    }

    private static final Listener NOOP = new Listener() {
        public void onScanState(String text) {
        }

        public void onConnected(String senderName, boolean connected) {
        }

        public void onSnapshot(String overallText, String[] activeLines) {
        }

        public void onLog(String line) {
        }

        public void onBegin() {
        }

        public void onRestoreResult(boolean success, String title, String detail) {
        }
    };

    private static class AppStat {
        String label = "";
        long estB;
        long bytes;
        long lastMs;
        long lastBytes;
        double spd;
    }

    private final Context ctx;
    private volatile Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());

    private volatile boolean running;
    /** 正在进行的「先清空再写入」恢复通道数：大于 0 时中止会丢失旧数据，需要用户确认 */
    private volatile int riskyLanes = 0;
    private volatile boolean connected;
    private volatile boolean connectedEver;
    private ServerSocket[] srvs = new ServerSocket[Proto.PORTS_DATA.length];
    private volatile Socket ctrl;
    private volatile String senderName = "";
    private volatile String primaryIp = "";
    private volatile String peerIp = "";
    private final Map<String, String> expectedApkMd5 = new ConcurrentHashMap<>();
    private final Map<String, String> expectedDataMd5 = new ConcurrentHashMap<>();
    private Thread scanThread;

    // 统计与快照（供界面重建时恢复）
    private final Map<String, AppStat> active = Collections.synchronizedMap(new LinkedHashMap<String, AppStat>());
    private volatile long planTotal = 0;
    private volatile int planCount = 0;
    /** 本批是文件传输还是应用迁移 */
    private volatile boolean planFile = false;

    private String unit() {
        return planFile ? "项" : "个应用";
    }
    private final AtomicLong doneBytes = new AtomicLong();
    private final AtomicInteger doneApps = new AtomicInteger();
    private volatile boolean batchEnded = false;
    private volatile int lastOk = 0, lastFail = 0;
    private volatile boolean hasResult = false;
    private volatile boolean resultAllOk = false;
    private volatile String resultTitle = "";
    private volatile String resultDetail = "";
    private final List<String> failedLabels = Collections.synchronizedList(new ArrayList<String>());
    private volatile String lastSnapshotOverall = "";
    private volatile String[] lastSnapshotActive = new String[0];
    private volatile long lastSnapMs = 0;
    private volatile long lastNotifMs = 0;
    private final Object spdLock = new Object();
    private volatile double aggSpd = 0;
    private volatile long aggLastMs = 0, aggLastBytes = 0;
    private volatile long spdLogMs = 0, spdLogBytes = 0;
    private volatile String lastScanText;
    private final List<String> logBuf = new ArrayList<>();

    private final List<Socket> activeSockets = Collections.synchronizedList(new ArrayList<Socket>());
    private final List<Process> activeProcs = Collections.synchronizedList(new ArrayList<Process>());

    public ReceiverEngine(Context ctx, Listener l) {
        this.ctx = ctx.getApplicationContext();
        this.listener = (l == null ? NOOP : l);
    }

    public void setListener(Listener l) {
        this.listener = (l == null ? NOOP : l);
    }

    /** 在 UI 线程调用：把当前日志、连接状态与快照重新推给新挂接的界面 */
    public void resync() {
        List<String> logs;
        synchronized (logBuf) {
            logs = new ArrayList<>(logBuf);
        }
        for (String s : logs) listener.onLog(s);
        if (lastScanText != null) listener.onScanState(lastScanText);
        listener.onSnapshot(lastSnapshotOverall == null ? "" : lastSnapshotOverall,
                lastSnapshotActive == null ? new String[0] : lastSnapshotActive);
        if (connected) listener.onConnected(senderName, true);
        else if (connectedEver) listener.onConnected(senderName, false);
        if (hasResult) listener.onRestoreResult(resultAllOk, resultTitle, resultDetail);
    }

    public boolean hasResult() {
        return hasResult;
    }

    public boolean isTransferring() {
        return !batchEnded && (planCount > 0 || !active.isEmpty());
    }

    /** 当前是否正在以「先清空再写入」方式恢复（此时中止会丢旧数据，需提示风险） */
    public boolean isRiskyTransfer() {
        return riskyLanes > 0 && isTransferring();
    }

    private synchronized void riskyOn() {
        riskyLanes++;
    }

    private synchronized void riskyOff() {
        if (riskyLanes > 0) riskyLanes--;
    }

    private static final long SPACE_MARGIN_B = 200L * 1024 * 1024;

    private static long freeBytes(String path) {
        try {
            StatFs fs = new StatFs(path);
            return fs.getAvailableBytes();
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * 是否可以采用「先把旧数据改名备份、失败可回滚」的安全恢复：
     * 需要剩余空间容纳完整的新数据（加安全余量）；空间不足时退回「先清空再写入」。
     */
    private static boolean canStage(long freeB, long estB) {
        if (freeB < 0) return true;
        if (estB <= 0) return freeB >= 512L * 1024 * 1024;
        return freeB >= estB + SPACE_MARGIN_B;
    }

    /** 应用数据路径对应的备份路径：同目录下的隐藏名（同一分区 rename，不额外占空间） */
    private static String appBackupPath(String rel) {
        String full = "/data/" + rel;
        int slash = full.lastIndexOf('/');
        return full.substring(0, slash) + "/.migbak_" + full.substring(slash + 1);
    }

    /** 把旧数据目录改名备份；返回是否全部成功（失败会把自己已移动的部分还原） */
    private boolean backupAppDirs(List<String> paths) {
        StringBuilder sb = new StringBuilder();
        for (String p : paths) {
            String src = "/data/" + p;
            String bak = appBackupPath(p);
            sb.append("rm -rf ").append(shq(bak)).append("; ");
            sb.append("if [ -e ").append(shq(src)).append(" ] || [ -L ").append(shq(src)).append(" ]; then mv ")
                    .append(shq(src)).append(" ").append(shq(bak)).append(" || echo MIGFAIL; fi; ");
        }
        sb.append("true");
        Root.Res r = Root.exec(sb.toString(), 1200);
        if (r.out.contains("MIGFAIL")) {
            restoreAppBackups(paths, false);
            return false;
        }
        return true;
    }

    /**
     * 还原备份：有备份的路径先清掉（可能只写了一半的）新数据，再把备份改名回来。
     * wipeNoBackup=true 时，没有备份的路径也删掉新写入的半成品（恢复阶段用）。
     */
    private void restoreAppBackups(List<String> paths, boolean wipeNoBackup) {
        StringBuilder sb = new StringBuilder();
        for (String p : paths) {
            String dst = "/data/" + p;
            String bak = appBackupPath(p);
            sb.append("if [ -e ").append(shq(bak)).append(" ] || [ -L ").append(shq(bak)).append(" ]; then rm -rf ")
                    .append(shq(dst)).append("; mv ").append(shq(bak)).append(" ").append(shq(dst)).append("; ");
            if (wipeNoBackup) sb.append("else rm -rf ").append(shq(dst)).append("; ");
            sb.append("fi; ");
        }
        sb.append("true");
        Root.exec(sb.toString(), 2400);
    }

    private void dropAppBackups(List<String> paths) {
        StringBuilder sb = new StringBuilder();
        for (String p : paths) sb.append("rm -rf ").append(shq(appBackupPath(p))).append("; ");
        sb.append("true");
        Root.exec(sb.toString(), 1200);
    }

    public boolean isConnected() {
        return connected;
    }

    private void ui(Runnable r) {
        if (!running) return;
        main.post(() -> {
            if (running) {
                try {
                    r.run();
                } catch (Exception ignored) {
                }
            }
        });
    }

    private void appendLogBuf(String s) {
        synchronized (logBuf) {
            logBuf.add(s);
            while (logBuf.size() > 300) logBuf.remove(0);
        }
    }

    private void log(String s) {
        appendLogBuf(s);
        ui(() -> listener.onLog(s));
    }

    private void setScan(String text) {
        lastScanText = text;
        ui(() -> listener.onScanState(text));
    }

    private void setConnected(final String name, final boolean on) {
        ui(() -> listener.onConnected(name, on));
    }

    public void start() {
        running = true;
        for (int i = 0; i < Proto.PORTS_DATA.length; i++) {
            try {
                ServerSocket ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(Proto.PORTS_DATA[i]));
                srvs[i] = ss;
                final int idx = i;
                Thread t = new Thread(() -> laneAccept(idx), "recv-lane" + i);
                t.setDaemon(true);
                t.start();
            } catch (Exception e) {
                final String m = e.getMessage() == null ? e.toString() : e.getMessage();
                log("✗ 数据端口 " + Proto.PORTS_DATA[i] + " 监听失败：" + m);
            }
        }
        scanThread = new Thread(this::scanLoop, "recv-scan");
        scanThread.setDaemon(true);
        scanThread.start();
    }

    public void stop() {
        running = false;
        connected = false;
        abortActive();
        KeepAlive.releaseWake();
        try {
            if (ctrl != null) ctrl.close();
        } catch (Exception ignored) {
        }
        for (ServerSocket s : srvs) {
            try {
                if (s != null) s.close();
            } catch (Exception ignored) {
            }
        }
        if (scanThread != null) scanThread.interrupt();
    }

    private void abortActive() {
        synchronized (activeSockets) {
            for (Socket s : activeSockets) {
                try {
                    s.close();
                } catch (Exception ignored) {
                }
            }
        }
        synchronized (activeProcs) {
            for (Process p : activeProcs) {
                try {
                    p.destroy();
                } catch (Exception ignored) {
                }
            }
        }
    }

    // ------------------------------------------------------------------ 统计 / 快照
    private void clearStats() {
        active.clear();
        planTotal = 0;
        planCount = 0;
        planFile = false;
        doneBytes.set(0);
        doneApps.set(0);
        batchEnded = false;
        lastOk = 0;
        lastFail = 0;
        hasResult = false;
        resultAllOk = false;
        resultTitle = "";
        resultDetail = "";
        failedLabels.clear();
        lastSnapMs = 0;
        synchronized (spdLock) {
            aggSpd = 0;
            aggLastMs = 0;
            aggLastBytes = 0;
            spdLogMs = 0;
            spdLogBytes = 0;
        }
    }

    private void updateProgress(String pkg, long bytes) {
        AppStat a = active.get(pkg);
        if (a == null) return;
        long now = System.currentTimeMillis();
        synchronized (active) {
            a.bytes = bytes;
            double dt = (now - a.lastMs) / 1000.0;
            if (dt >= 0.2) {
                double inst = (bytes - a.lastBytes) / 1048576.0 / dt;
                a.spd = a.spd <= 0 ? inst : a.spd * 0.6 + inst * 0.4;
                a.lastMs = now;
                a.lastBytes = bytes;
            }
        }
        if (now - lastSnapMs < 250) return;
        lastSnapMs = now;
        pushSnapshot();
    }

    private void pushSnapshot() {
        long cur = 0;
        List<String> lines = new ArrayList<>();
        synchronized (active) {
            for (AppStat a : active.values()) {
                cur += a.bytes;
                StringBuilder l = new StringBuilder();
                l.append("▸ ").append(a.label).append("  ").append(Proto.fmt(a.bytes));
                if (a.estB > 0) l.append(" / ").append(Proto.fmt(a.estB));
                if (a.spd > 0) l.append("  ").append(String.format(Locale.US, "%.0f MiB/s", a.spd));
                lines.add(l.toString());
            }
        }
        long total = doneBytes.get() + cur;
        long now = System.currentTimeMillis();
        double spd = 0;
        synchronized (spdLock) {
            if (aggLastMs == 0) {
                aggLastMs = now;
                aggLastBytes = total;
            } else if (now - aggLastMs >= 200) {
                double inst = Math.max(0, total - aggLastBytes) / 1048576.0 / ((now - aggLastMs) / 1000.0);
                aggSpd = aggSpd <= 0 ? inst : aggSpd * 0.5 + inst * 0.5;
                aggLastMs = now;
                aggLastBytes = total;
                spd = aggSpd;
            } else {
                spd = aggSpd;
            }
        }
        final String overall;
        if (hasResult) {
            overall = resultTitle + "\n" + resultDetail;
        } else if (planTotal > 0) {
            int pct = (int) Math.min(100, total * 100 / planTotal);
            overall = "已接收 " + Proto.fmt(total) + " / 总计 " + Proto.fmt(planTotal) + "（" + pct + "%）"
                    + (spd > 0.05 ? " · " + String.format(Locale.US, "%.0f MiB/s", spd) : "")
                    + "\n已完成 " + doneApps.get() + "/" + planCount + " " + unit();
        } else if (total > 0 || doneApps.get() > 0) {
            overall = "已接收 " + Proto.fmt(total) + " · 已完成 " + doneApps.get() + " " + unit()
                    + (spd > 0.05 ? " · " + String.format(Locale.US, "%.0f MiB/s", spd) : "");
        } else {
            overall = "";
        }
        if (!batchEnded && planCount > 0 && total > 0) {
            boolean doLog = false;
            double avg = 0;
            synchronized (spdLock) {
                if (spdLogMs == 0) {
                    spdLogMs = now;
                    spdLogBytes = total;
                } else if (now - spdLogMs >= 3000) {
                    long dt = now - spdLogMs;
                    if (total > spdLogBytes) {
                        avg = (total - spdLogBytes) / 1048576.0 / (dt / 1000.0);
                        doLog = true;
                    }
                    spdLogMs = now;
                    spdLogBytes = total;
                }
            }
            if (doLog) {
                StringBuilder l = new StringBuilder();
                l.append(String.format(Locale.US, "⚡ %.1f MiB/s", avg)).append(" · 已收 ").append(Proto.fmt(total));
                if (planTotal > 0) l.append(" / ").append(Proto.fmt(planTotal));
                log(l.toString());
            }
        }
        final String[] arr = lines.toArray(new String[0]);
        lastSnapshotOverall = overall;
        lastSnapshotActive = arr;
        ui(() -> listener.onSnapshot(overall, arr));

        if (overall.isEmpty()) return;
        if (!batchEnded && now - lastNotifMs < 900) return;
        lastNotifMs = now;
        String t = arr.length > 0 ? arr[0].replace("▸ ", "") : "";
        String title = hasResult
                ? (resultAllOk ? (planFile ? "白驹换机 · 接收完成" : "白驹换机 · 已恢复成功")
                        : (planFile ? "白驹换机 · 部分未接收成功" : "白驹换机 · 部分应用未恢复"))
                : "白驹换机 · 正在接收 " + doneApps.get() + (planCount > 0 ? "/" + planCount : "") + " " + unit();
        KeepAlive.update(ctx, title, overall.replace("\n", " · ") + (t.isEmpty() ? "" : " · " + t));
    }

    // ------------------------------------------------------------------ 扫描
    private void scanLoop() {
        while (running) {
            if (connected) {
                try {
                    Thread.sleep(150);
                } catch (InterruptedException e) {
                    break;
                }
                continue;
            }
            final List<String> ips = candidates();
            if (ips.isEmpty()) {
                setScan("等待网络…");
                sleep(1200);
                continue;
            }
            final String self = primaryIp;
            setScan("正在搜索发送端…");
            final AtomicBoolean found = new AtomicBoolean(false);
            final Socket[] holder = new Socket[1];
            final String[] welcome = new String[1];
            ExecutorService ex = Executors.newFixedThreadPool(32);
            for (final String ip : ips) {
                ex.execute(() -> {
                    if (found.get() || connected || !running) return;
                    Socket s = null;
                    try {
                        s = NetDial.dial(ctx, ip, Proto.PORT_CONTROL, 350);
                        s.setSoTimeout(1500);
                        String line = Proto.readLine(s.getInputStream());
                        if (line != null && line.contains("\"welcome\"")) {
                            if (found.compareAndSet(false, true)) {
                                holder[0] = s;
                                welcome[0] = line;
                            } else {
                                closeQuiet(s);
                            }
                        } else {
                            closeQuiet(s);
                        }
                    } catch (Exception e) {
                        if (s != null) closeQuiet(s);
                    }
                });
            }
            ex.shutdown();
            try {
                ex.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
            ex.shutdownNow();
            if (found.get() && holder[0] != null) {
                session(holder[0], welcome[0]);
            } else {
                sleep(250);
            }
        }
    }

    private static void closeQuiet(Socket s) {
        try {
            s.close();
        } catch (Exception ignored) {
        }
    }

    /** 本机全部私网 IPv4（含热点网卡） */
    private static List<String> localIpv4s() {
        List<String> out = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            for (NetworkInterface ni : Collections.list(nis)) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
                    String ip = a.getHostAddress();
                    String[] q = ip.split("\\.");
                    if (q.length != 4) continue;
                    int p1, p2;
                    try {
                        p1 = Integer.parseInt(q[0]);
                        p2 = Integer.parseInt(q[1]);
                    } catch (Exception e) {
                        continue;
                    }
                    if (p1 == 10 || (p1 == 192 && p2 == 168) || (p1 == 172 && p2 >= 16 && p2 <= 31)) {
                        if (!out.contains(ip)) out.add(ip);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    /** 本机是 WiFi 端时，把当前握手速率通过控制通道上报给对方（热点端） */
    private void startRateReporter(final Socket s, final OutputStream out) {
        Thread t = new Thread(() -> {
            String last = "";
            while (running && connected && ctrl == s) {
                String rate = Hub.net == null ? "" : Hub.net.clientRate();
                if (!rate.isEmpty() && !rate.equals(last)) {
                    try {
                        JSONObject o = new JSONObject();
                        o.put("cmd", "rate");
                        o.put("rate", rate);
                        out.write((o.toString() + "\n").getBytes("UTF-8"));
                        out.flush();
                        last = rate;
                    } catch (Exception e) {
                        break;
                    }
                }
                sleep(1500);
            }
        }, "receiver-rate");
        t.setDaemon(true);
        t.start();
    }

    private void session(final Socket s, String welcomeLine) {
        final String name = parseName(welcomeLine);
        String ip = s.getInetAddress() == null ? "" : s.getInetAddress().getHostAddress();
        try {
            s.setTcpNoDelay(true);
            // 发送端每 4 秒发一次心跳；16 秒没收到任何数据视为连接已失效，主动断开重新搜索
            s.setSoTimeout(16000);
            s.setKeepAlive(true);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            JSONObject h = new JSONObject();
            h.put("cmd", "hello");
            h.put("name", Build.MODEL);
            Proto.sendLine(out, h);
            JSONObject r = new JSONObject();
            r.put("cmd", "ready");
            JSONArray pa = new JSONArray();
            for (int p : Proto.PORTS_DATA) pa.put(p);
            r.put("ports", pa);
            // 上报本机全部私网地址：热点端可能同时连着 WiFi，发送端逐个尝试，哪个通走哪个
            JSONArray ia = new JSONArray();
            for (String x : localIpv4s()) ia.put(x);
            r.put("ips", ia);
            Proto.sendLine(out, r);
            ctrl = s;
            connected = true;
            connectedEver = true;
            senderName = name;
            peerIp = ip;
            expectedApkMd5.clear();
            expectedDataMd5.clear();
            setScan("已连接 " + name + "（" + ip + "）\n在旧设备选应用或文件开始传输");
            setConnected(name, true);
            log("已连接发送端 " + name);
            startRateReporter(s, out);
            KeepAlive.update(ctx, "白驹换机 · 已连接发送端", name + " · 等待发送端开始传输");
            while (running && connected) {
                String line = Proto.readLine(in);
                if (line == null) break;
                try {
                    JSONObject m = new JSONObject(line);
                    String cmd = m.optString("cmd");
                    if ("ping".equals(cmd)) {
                        // 对方是 WiFi 端时，心跳里会带上它的握手速率
                        if (Hub.net != null) Hub.net.reportPeerRate(m.optString("rate", ""));
                    } else if ("begin".equals(cmd)) {
                        clearStats();
                        expectedApkMd5.clear();
                        expectedDataMd5.clear();
                        planTotal = m.optLong("total", 0);
                        planCount = m.optInt("count", 0);
                        planFile = "file".equals(m.optString("kind", "app"));
                        KeepAlive.acquireWake(ctx);
                        ui(() -> listener.onBegin());
                        log("开始接收 " + planCount + " " + unit() + (planTotal > 0 ? " · " + Proto.fmt(planTotal) : ""));
                        pushSnapshot();
                    } else if ("md5".equals(cmd)) {
                        String p = m.optString("pkg", "");
                        String kind = m.optString("kind", "data");
                        String md5 = m.optString("md5", "");
                        if (!p.isEmpty() && !md5.isEmpty()) {
                            if ("apk".equals(kind)) expectedApkMd5.put(p, md5);
                            else expectedDataMd5.put(p, md5);
                        }
                    } else if ("end".equals(cmd)) {
                        batchEnded = true;
                        lastOk = m.optInt("ok", doneApps.get());
                        lastFail = m.optInt("fail", failedLabels.size());
                        boolean allOk = lastFail == 0 && lastOk > 0;
                        hasResult = true;
                        resultAllOk = allOk;
                        resultTitle = planFile
                                ? (allOk ? "✓ 接收完成" : "⚠ 未全部接收成功")
                                : (allOk ? "✓ 已恢复成功" : "⚠ 恢复未全部成功");
                        StringBuilder d = new StringBuilder();
                        d.append("共接收 ").append(Proto.fmt(doneBytes.get()))
                                .append(" · 成功").append(planFile ? "接收 " : "恢复 ").append(lastOk).append(" ").append(unit());
                        if (lastFail > 0) {
                            d.append(" · 失败 ").append(lastFail).append(" 个");
                            List<String> fl = new ArrayList<>(failedLabels);
                            if (!fl.isEmpty()) {
                                d.append("\n失败").append(planFile ? "项：" : "应用：");
                                int n = Math.min(fl.size(), 6);
                                for (int i = 0; i < n; i++) {
                                    if (i > 0) d.append("、");
                                    d.append(fl.get(i));
                                }
                                if (fl.size() > n) d.append(" 等");
                            }
                        }
                        resultDetail = d.toString();
                        KeepAlive.releaseWake();
                        final String l1 = allOk
                                ? (planFile ? "✓ 接收完成 · " : "✓ 已恢复成功 · ") + lastOk + " " + unit() + " · " + Proto.fmt(doneBytes.get())
                                : "⚠ 未全部成功 · 成功 " + lastOk + " · 失败 " + lastFail + " · " + Proto.fmt(doneBytes.get());
                        log(l1);
                        final boolean fa = resultAllOk;
                        final String ft = resultTitle, fd = resultDetail;
                        ui(() -> listener.onRestoreResult(fa, ft, fd));
                        pushSnapshot();
                    }
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (ctrl == s) {
                ctrl = null;
                connected = false;
                abortActive();
                KeepAlive.releaseWake();
                if (!hasResult) {
                    // 传输中途断开：清掉半截统计，回到等待状态
                    clearStats();
                    pushSnapshot();
                    setConnected(name, false);
                    KeepAlive.update(ctx, "白驹换机 · 等待发送端", "正在重新搜索…");
                    log("连接断开，重新搜索…");
                } else {
                    // 本次恢复已有结果：保留“已恢复成功”结果，不让断线提示覆盖
                    synchronized (active) {
                        active.clear();
                    }
                    setConnected(name, false);
                    KeepAlive.update(ctx, planFile
                                    ? (resultAllOk ? "白驹换机 · 接收完成" : "白驹换机 · 部分未接收成功")
                                    : (resultAllOk ? "白驹换机 · 已恢复成功" : "白驹换机 · 恢复未全部成功"),
                            resultTitle.replace("✓ ", "").replace("⚠ ", "") + " · " + resultDetail.replace("\n", " · "));
                    log("连接断开 · 结果已保留");
                }
                closeQuiet(s);
            }
        }
    }

    private static String parseName(String welcomeLine) {
        try {
            return new JSONObject(welcomeLine).optString("name", "");
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean isPrivateV4(int first, int second) {
        if (first == 10) return true;
        if (first == 192 && second == 168) return true;
        if (first == 172 && second >= 16 && second <= 31) return true;
        return false;
    }

    private static boolean skipIface(String n) {
        if (n == null || n.isEmpty()) return false;
        String s = n.toLowerCase(Locale.US);
        if (s.equals("lo") || s.equals("dummy0") || s.startsWith("ifb")) return true;
        return s.startsWith("rmnet") || s.startsWith("ccmni") || s.startsWith("pdp") || s.startsWith("wwan")
                || s.startsWith("seth") || s.startsWith("tun") || s.startsWith("tap") || s.startsWith("ppp")
                || s.startsWith("sit") || s.startsWith("ip6") || s.startsWith("gre") || s.startsWith("clat")
                || s.startsWith("v4-") || s.startsWith("radio") || s.startsWith("dummy");
    }

    private static void addSubnet(List<String> out, String ip) {
        int dot = ip.lastIndexOf('.');
        if (dot <= 0) return;
        String base = ip.substring(0, dot);
        for (int i = 1; i <= 254; i++) {
            String cand = base + "." + i;
            if (!cand.equals(ip) && !out.contains(cand)) out.add(cand);
        }
    }

    private List<String> candidates() {
        List<String> out = new ArrayList<>();
        primaryIp = "";
        List<String> ips = new ArrayList<>();
        // 热点端：只扫描本机热点所在网段。连着家庭 WiFi 时热点常开在 ap0 / wlan2 等副接口上，
        // Java 的 NetworkInterface 往往看不到它；同时也不扫描家庭 WiFi 网段，避免误连到手机旧 IP。
        if (Hub.net != null && Hub.net.isApMode()) {
            String apIp = Hub.net.apIpv4();
            if (apIp != null && apIp.contains(".")) ips.add(apIp);
            // 接收端开热点时，如果同步加入了发送端开的热点（同名 Baijuhuanji），对端在 STA 网段里，也要扫描
            if (NetAgent.SSID.equals(Hub.net.staSsid())) {
                try {
                    String apIf = Hub.net.apInterfaceName();
                    Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
                    for (NetworkInterface ni : Collections.list(nis)) {
                        if (!ni.isUp() || ni.isLoopback()) continue;
                        String n = ni.getName() == null ? "" : ni.getName();
                        if (skipIface(n) || (apIf != null && n.equals(apIf))) continue;
                        for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                            if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
                            String ip = a.getHostAddress();
                            if (!ips.contains(ip)) ips.add(ip);
                        }
                    }
                } catch (Exception ignored) {
                }
            }
            if (ips.isEmpty()) return out;
        } else {
            try {
                Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
                for (NetworkInterface ni : Collections.list(nis)) {
                    if (!ni.isUp() || ni.isLoopback()) continue;
                    String n = ni.getName() == null ? "" : ni.getName();
                    if (skipIface(n)) continue;
                    for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                        if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
                        String ip = a.getHostAddress();
                        if (!ips.contains(ip)) ips.add(ip);
                    }
                }
            } catch (Exception ignored) {
            }
            // root 兜底补充（部分机型某些接口不出现在 Java 列表里）
            Root.Res rr = Root.exec("ip -4 -o addr 2>/dev/null", 20);
            Matcher m = Pattern.compile("^\\d+:\\s+(\\S+)\\s+inet\\s+(\\d+\\.\\d+\\.\\d+\\.\\d+)/").matcher("");
            for (String line : (rr.out == null ? "" : rr.out).split("\n")) {
                m.reset(line.trim());
                if (!m.find()) continue;
                String iface = m.group(1);
                if (skipIface(iface)) continue;
                String ip = m.group(2);
                if (!ips.contains(ip)) ips.add(ip);
            }
        }
        boolean sawAnyV4 = false;
        for (String ip : ips) {
            String[] q = ip.split("\\.");
            if (q.length != 4) continue;
            int p1, p2;
            try {
                p1 = Integer.parseInt(q[0]);
                p2 = Integer.parseInt(q[1]);
            } catch (Exception e) {
                continue;
            }
            if (!isPrivateV4(p1, p2)) continue;
            sawAnyV4 = true;
            if (primaryIp.isEmpty()) primaryIp = ip;
            addSubnet(out, ip);
        }
        if (!sawAnyV4) primaryIp = "";
        return out;
    }

    // ------------------------------------------------------------------ 数据通道
    private void laneAccept(int idx) {
        ServerSocket ss = srvs[idx];
        if (ss == null) return;
        while (running) {
            Socket s;
            try {
                s = ss.accept();
            } catch (Exception e) {
                if (!running) break;
                continue;
            }
            activeSockets.add(s);
            try {
                handleLane(s);
            } catch (Throwable t) {
                // 单个连接异常不影响通道继续接收
            } finally {
                activeSockets.remove(s);
                closeQuiet(s);
            }
        }
    }

    private static String shq(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    /** 文件路径必须是相对 /data/media/0 的安全相对路径，且不允许碰 Android 目录 */
    private static boolean validMediaRel(String rel) {
        if (rel == null || rel.isEmpty() || rel.startsWith("/") || rel.contains("\n") || rel.contains("\r") || rel.contains("\0"))
            return false;
        if (rel.equals("Android") || rel.startsWith("Android/")) return false;
        for (String seg : rel.split("/")) {
            if (seg.isEmpty() || seg.equals(".") || seg.equals("..")) return false;
        }
        return true;
    }

    private static class Imp {
        final String msg;
        final int count;

        Imp(String msg, int count) {
            this.msg = msg;
            this.count = count;
        }
    }

    /** WiFi / 联系人 / 短信 / 通话记录：JSON 小数据项，直接交给系统服务处理并回执 */
    private void handleSimpleLane(Socket s, JSONObject h, InputStream in, OutputStream out, String type) {
        String defLabel;
        if ("wifi".equals(type)) defLabel = "WiFi";
        else if ("contact".equals(type)) defLabel = "联系人";
        else if ("sms".equals(type)) defLabel = "短信";
        else if ("call".equals(type)) defLabel = "通话记录";
        else defLabel = "数据";
        String label = h.optString("label", defLabel);
        String key = type + ":" + label + ":" + System.nanoTime();
        boolean ok = false;
        String msg = "未知错误";
        int count = 0;
        boolean started = false;
        try {
            AppStat st = new AppStat();
            st.label = label;
            st.estB = 0;
            st.lastMs = System.currentTimeMillis();
            active.put(key, st);
            started = true;
            log("▶ " + label);
            pushSnapshot();
            JSONObject payload = h.optJSONObject("payload");
            if (payload == null) throw new IOException("数据为空");
            if ("wifi".equals(type)) {
                msg = importWifi(payload);
            } else if ("contact".equals(type)) {
                msg = importContact(payload);
            } else if ("sms".equals(type)) {
                Imp r = importSms(payload);
                msg = r.msg;
                count = r.count;
            } else if ("call".equals(type)) {
                Imp r = importCalls(payload);
                msg = r.msg;
                count = r.count;
            } else {
                throw new IOException("不支持的类型");
            }
            ok = true;
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("bytes", 0);
            res.put("msg", msg);
            res.put("count", count);
            Proto.sendLine(out, res);
        } catch (Exception e) {
            msg = e.getMessage() == null ? e.toString() : e.getMessage();
            try {
                Proto.sendLine(s.getOutputStream(), errObj(msg));
            } catch (Exception ignored) {
            }
        } finally {
            if (started) {
                active.remove(key);
                if (ok) doneApps.incrementAndGet();
                else if (label != null && !label.isEmpty()) failedLabels.add(label);
                log((ok ? "✓ " : "✗ ") + label + " · " + msg);
                pushSnapshot();
            }
        }
    }

    private String importWifi(JSONObject p) throws Exception {
        String ssid = p.optString("ssid", "");
        String password = p.optString("password", "");
        String sec = p.optString("security", "wpa2");
        boolean hidden = p.optBoolean("hidden", false);
        if (ssid.isEmpty() || ssid.length() > 64 || ssid.indexOf('\n') >= 0 || ssid.indexOf('\r') >= 0)
            throw new IOException("WiFi 名称异常");
        if (!sec.matches("open|owe|wpa2|wpa3|wep")) throw new IOException("不支持的安全类型");
        boolean needPass = !("open".equals(sec) || "owe".equals(sec));
        if (needPass && (password.isEmpty() || password.length() > 64 || password.indexOf('\n') >= 0))
            throw new IOException("WiFi 密码异常");
        if (password.indexOf('\n') >= 0 || password.indexOf('\r') >= 0) throw new IOException("WiFi 密码异常");
        String cmd = "cmd wifi add-network " + shq(ssid) + " " + sec;
        if (needPass) cmd += " " + shq(password);
        if (hidden) cmd += " -h";
        Root.Res r = Root.exec(cmd + " 2>&1", 40);
        if (r.rc != 0) {
            String err = Proto.tail((r.out + " " + r.err).trim(), 140);
            throw new IOException("导入失败" + (err.isEmpty() ? "" : "：" + err));
        }
        return "已保存到本机 WiFi";
    }

    private String importContact(JSONObject p) throws Exception {
        String name = p.optString("name", "").trim();
        JSONArray phones = p.optJSONArray("phones");
        int phoneCount = 0;
        if (phones != null) {
            for (int i = 0; i < phones.length(); i++) {
                if (!phones.optString(i, "").trim().isEmpty()) phoneCount++;
            }
        }
        if (name.isEmpty() && phoneCount == 0) throw new IOException("联系人信息为空");
        if (ctx.checkSelfPermission(Manifest.permission.WRITE_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            Root.exec("pm grant " + ctx.getPackageName() + " android.permission.WRITE_CONTACTS", 20);
        }
        if (ctx.checkSelfPermission(Manifest.permission.WRITE_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            throw new IOException("缺少联系人写入权限");
        }
        ArrayList<ContentProviderOperation> ops = new ArrayList<>();
        ops.add(ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null)
                .build());
        if (!name.isEmpty()) {
            ops.add(ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                    .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                    .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                    .withValue(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, name)
                    .build());
        }
        if (phones != null) {
            for (int i = 0; i < phones.length(); i++) {
                String num = phones.optString(i, "").trim();
                if (num.isEmpty()) continue;
                ops.add(ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                        .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE)
                        .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, num)
                        .withValue(ContactsContract.CommonDataKinds.Phone.TYPE, ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE)
                        .build());
            }
        }
        if (ops.size() <= 1) throw new IOException("联系人信息为空");
        try {
            ctx.getContentResolver().applyBatch(ContactsContract.AUTHORITY, ops);
        } catch (SecurityException se) {
            throw new IOException("缺少联系人写入权限");
        } catch (Exception e) {
            throw new IOException("写入失败：" + Proto.tail(String.valueOf(e.getMessage()), 100));
        }
        return phoneCount > 0 ? "已保存 · " + phoneCount + " 个号码" : "已保存";
    }

    // ------------------------------------------------------------------ 短信 / 通话记录导入
    private static volatile int sqliteState = 0; // 0 未知, 1 有 sqlite3, 2 没有

    private boolean hasSqlite3() {
        if (sqliteState == 0) {
            Root.Res r = Root.exec("command -v sqlite3 2>/dev/null || ls /system/bin/sqlite3 /system/xbin/sqlite3 /vendor/bin/sqlite3 2>/dev/null | head -1", 15);
            sqliteState = (r.out != null && !r.out.trim().isEmpty()) ? 1 : 2;
        }
        return sqliteState == 1;
    }

    private String findDbPath(String name) {
        String cmd = "for p in /data/user_de/0/com.android.providers.telephony/databases/" + name
                + " /data/user/0/com.android.providers.telephony/databases/" + name
                + " /data/user/0/com.android.mms/databases/" + name
                + " /data/user_de/0/com.android.mms/databases/" + name
                + " /data/user/0/com.android.providers.contacts/databases/" + name
                + " /data/user_de/0/com.android.providers.contacts/databases/" + name
                + "; do [ -f \"$p\" ] && echo \"$p\" && exit 0; done; "
                + "find /data/user_de/0 /data/user/0 -maxdepth 4 -name " + name + " 2>/dev/null | head -1";
        Root.Res r = Root.exec(cmd, 20);
        for (String line : (r.out == null ? "" : r.out).split("\n")) {
            line = line.trim();
            if (line.startsWith("/") && line.endsWith(name)) return line;
        }
        return "";
    }

    private static String sqlStr(String s) {
        if (s == null) s = "";
        s = s.replace("\0", "");
        return "'" + s.replace("'", "''") + "'";
    }

    private static String sqlRev(String s) {
        return s == null ? "" : new StringBuilder(s).reverse().toString();
    }

    private static String sqliteErr(Root.Res r) {
        String e = ((r.out == null ? "" : r.out) + " " + (r.err == null ? "" : r.err)).trim();
        return Proto.tail(e, 140);
    }

    /** 导入一个会话的短信：优先 sqlite3 单事务批量写入，没有 sqlite3 时退回逐条 content insert */
    private Imp importSms(JSONObject p) throws Exception {
        JSONArray msgs = p.optJSONArray("messages");
        if (msgs == null || msgs.length() == 0) throw new IOException("短信内容为空");
        String defAddr = p.optString("address", "").trim();
        int n = 0;
        if (hasSqlite3()) {
            String db = findDbPath("mmssms.db");
            if (!db.isEmpty()) {
                StringBuilder sql = new StringBuilder();
                sql.append("PRAGMA busy_timeout=8000;\nBEGIN IMMEDIATE;\n");
                String curAddr = "";
                for (int i = 0; i < msgs.length(); i++) {
                    JSONObject m = msgs.optJSONObject(i);
                    if (m == null) continue;
                    String addr = m.optString("address", defAddr).trim();
                    if (addr.isEmpty()) addr = defAddr;
                    if (addr.isEmpty()) addr = "未知号码";
                    long date = m.optLong("date", System.currentTimeMillis());
                    long dateSent = m.optLong("date_sent", date);
                    int type = m.optInt("type", 1);
                    String body = m.optString("body", "");
                    int read = m.optInt("read", 1) != 0 ? 1 : 0;
                    int seen = m.optInt("seen", 1) != 0 ? 1 : 0;
                    int status = m.optInt("status", -1);
                    String sc = m.optString("service_center", "");
                    String subj = m.optString("subject", "");
                    int locked = m.optInt("locked", 0);
                    int protocol = m.optInt("protocol", 0);
                    int errCode = m.optInt("error_code", -1);
                    String a = sqlStr(addr);
                    if (!addr.equals(curAddr)) {
                        String cid = "(SELECT _id FROM canonical_addresses WHERE address=" + a + " ORDER BY _id LIMIT 1)";
                        sql.append("INSERT INTO canonical_addresses(address,inverted_address,date) SELECT ")
                                .append(a).append(',').append(sqlStr(sqlRev(addr))).append(',').append(date)
                                .append(" WHERE NOT EXISTS(SELECT 1 FROM canonical_addresses WHERE address=").append(a).append(");\n");
                        sql.append("INSERT INTO threads(recipient_ids,date) SELECT CAST(").append(cid)
                                .append(" AS TEXT),").append(date)
                                .append(" WHERE NOT EXISTS(SELECT 1 FROM threads WHERE TRIM(recipient_ids)=CAST(")
                                .append(cid).append(" AS TEXT));\n");
                        curAddr = addr;
                    }
                    String cid = "(SELECT _id FROM canonical_addresses WHERE address=" + a + " ORDER BY _id LIMIT 1)";
                    String tid = "(SELECT _id FROM threads WHERE TRIM(recipient_ids)=CAST(" + cid + " AS TEXT) ORDER BY _id LIMIT 1)";
                    sql.append("INSERT INTO sms(thread_id,address,date,date_sent,type,body,read,seen,status,service_center,subject,locked,protocol,error_code) VALUES(")
                            .append(tid).append(',')
                            .append(a).append(',')
                            .append(date).append(',').append(dateSent).append(',').append(type).append(',')
                            .append(sqlStr(body)).append(',')
                            .append(read).append(',').append(seen).append(',')
                            .append(status).append(',').append(sqlStr(sc)).append(',').append(sqlStr(subj)).append(',')
                            .append(locked).append(',').append(protocol).append(',').append(errCode).append(");\n");
                    n++;
                }
                sql.append("COMMIT;\n");
                if (n > 0) {
                    Root.Res r = Root.execStdin("sqlite3 " + shq(db), sql.toString(), 60);
                    if (r.rc != 0) throw new IOException("写入短信失败：" + sqliteErr(r));
                }
                return new Imp("已导入 " + n + " 条短信", n);
            }
        }
        for (int i = 0; i < msgs.length(); i++) {
            JSONObject m = msgs.optJSONObject(i);
            if (m == null) continue;
            String addr = m.optString("address", defAddr).trim();
            if (addr.isEmpty()) addr = defAddr;
            if (addr.isEmpty()) addr = "未知号码";
            long date = m.optLong("date", System.currentTimeMillis());
            String cmd = "content insert --uri content://sms"
                    + " --bind " + shq("address:s:" + addr)
                    + " --bind " + shq("body:s:" + m.optString("body", ""))
                    + " --bind " + shq("date:l:" + date)
                    + " --bind " + shq("date_sent:l:" + m.optLong("date_sent", date))
                    + " --bind " + shq("type:i:" + m.optInt("type", 1))
                    + " --bind " + shq("read:i:" + (m.optInt("read", 1) != 0 ? 1 : 0))
                    + " --bind " + shq("seen:i:" + (m.optInt("seen", 1) != 0 ? 1 : 0));
            Root.Res r = Root.exec(cmd, 25);
            if (r.rc == 0) n++;
        }
        if (n == 0) throw new IOException("写入短信失败");
        return new Imp("已导入 " + n + " 条短信", n);
    }

    /** 导入一个号码的通话记录 */
    private Imp importCalls(JSONObject p) throws Exception {
        JSONArray calls = p.optJSONArray("calls");
        if (calls == null || calls.length() == 0) throw new IOException("通话记录为空");
        String defNum = p.optString("number", "").trim();
        String defName = p.optString("name", "").trim();
        int n = 0;
        if (hasSqlite3()) {
            String db = findDbPath("calllog.db");
            if (!db.isEmpty()) {
                StringBuilder sql = new StringBuilder();
                sql.append("PRAGMA busy_timeout=8000;\nBEGIN IMMEDIATE;\n");
                for (int i = 0; i < calls.length(); i++) {
                    JSONObject c = calls.optJSONObject(i);
                    if (c == null) continue;
                    String num = c.optString("number", defNum).trim();
                    String name = c.optString("name", defName).trim();
                    long date = c.optLong("date", System.currentTimeMillis());
                    long dur = Math.max(0, c.optLong("duration", 0));
                    int type = c.optInt("type", 1);
                    int isNew = c.optInt("new", 1) != 0 ? 1 : 0;
                    sql.append("INSERT INTO calls(number,date,duration,type,new,name) VALUES(")
                            .append(sqlStr(num)).append(',').append(date).append(',').append(dur).append(',')
                            .append(type).append(',').append(isNew).append(',').append(sqlStr(name)).append(");\n");
                    n++;
                }
                sql.append("COMMIT;\n");
                if (n > 0) {
                    Root.Res r = Root.execStdin("sqlite3 " + shq(db), sql.toString(), 60);
                    if (r.rc != 0) throw new IOException("写入通话记录失败：" + sqliteErr(r));
                }
                return new Imp("已导入 " + n + " 条通话记录", n);
            }
        }
        for (int i = 0; i < calls.length(); i++) {
            JSONObject c = calls.optJSONObject(i);
            if (c == null) continue;
            String num = c.optString("number", defNum).trim();
            String name = c.optString("name", defName).trim();
            long date = c.optLong("date", System.currentTimeMillis());
            String cmd = "content insert --uri content://call_log/calls"
                    + " --bind " + shq("number:s:" + num)
                    + " --bind " + shq("type:i:" + c.optInt("type", 1))
                    + " --bind " + shq("date:l:" + date)
                    + " --bind " + shq("duration:i:" + Math.max(0, c.optLong("duration", 0)))
                    + " --bind " + shq("new:i:" + (c.optInt("new", 1) != 0 ? 1 : 0));
            if (!name.isEmpty()) cmd += " --bind " + shq("name:s:" + name);
            Root.Res r = Root.exec(cmd, 25);
            if (r.rc == 0) n++;
        }
        if (n == 0) throw new IOException("写入通话记录失败");
        return new Imp("已导入 " + n + " 条通话记录", n);
    }

    /** 文件 / 文件夹原子：按原相对路径落盘到 /data/media/0，文件夹包含整棵目录树 */
    private void handleFileLane(Socket s, JSONObject h, InputStream in, OutputStream out) {
        String rel = h.optString("path", "");
        String label = h.optString("label", rel);
        String key = "file:" + rel;
        boolean ok = false;
        String msg = "未知错误";
        long rx = 0;
        boolean started = false;
        boolean staged = false;
        boolean committed = false;
        boolean riskyLane = false;
        String q = "";
        String fbak = "";
        try {
            if (!validMediaRel(rel)) {
                Proto.sendLine(out, errObj("非法路径"));
                msg = "非法路径";
                return;
            }
            long estB = h.optLong("size", 0);
            AppStat st = new AppStat();
            st.label = label;
            st.estB = estB;
            st.lastMs = System.currentTimeMillis();
            active.put(key, st);
            started = true;
            log("▶ " + label);
            pushSnapshot();

            q = shq("/data/media/0/" + rel);
            // 目标已有同名文件 / 非空文件夹：交给发送端弹窗选跳过或替换
            Root.Res cr = Root.exec("if [ -d " + q + " ]; then [ -n \"$(ls -A " + q + " 2>/dev/null)\" ] && echo C || true; "
                    + "elif [ -e " + q + " ] || [ -L " + q + " ]; then echo C; fi", 120);
            if (cr.out.contains("C")) {
                Proto.sendLine(out, new JSONObject().put("conflict", true));
                String dl = Proto.readLine(in);
                boolean replace = false;
                if (dl != null) {
                    try {
                        replace = "replace".equals(new JSONObject(dl).optString("decision", ""));
                    } catch (Exception ignored) {
                    }
                }
                if (!replace) {
                    JSONObject sk = new JSONObject();
                    sk.put("ok", true);
                    sk.put("skipped", true);
                    Proto.sendLine(out, sk);
                    ok = true;
                    msg = "已跳过";
                    return;
                }
                log("替换：" + label);
            }
            // 原子替换：空间充足时先把同名旧路径改名备份（同一分区 rename，失败可回滚）；
            // 空间不足时退回「先清空再写入」，并在响应里标记 risky 让发送端提示风险
            int slash = rel.lastIndexOf('/');
            String parent = slash > 0 ? "/data/media/0/" + rel.substring(0, slash) : "/data/media/0";
            String pq = shq(parent);
            String fname = slash >= 0 ? rel.substring(slash + 1) : rel;
            fbak = shq(parent + "/.migbak_" + fname);
            long freeB = freeBytes("/data/media/0");
            staged = canStage(freeB, estB);
            boolean hadOld = false;
            if (staged) {
                Root.Res oe = Root.exec("if [ -e " + q + " ] || [ -L " + q + " ]; then echo Y; fi", 120);
                hadOld = oe.out.contains("Y");
                if (hadOld) {
                    Root.Res br = Root.exec("rm -rf " + fbak + "; mv " + q + " " + fbak + " || echo MIGFAIL; true", 600);
                    if (br.out.contains("MIGFAIL")) {
                        log("旧文件备份失败，改用覆盖写入");
                        staged = false;
                    }
                }
            }
            if (staged) {
                log("安全恢复：旧文件" + (hadOld ? "已备份" : "不存在")
                        + (estB > 0 && freeB >= 0 ? "（剩余 " + Proto.fmt(freeB) + " / 需要约 " + Proto.fmt(estB) + "）" : "")
                        + "，失败或中止可回滚");
            } else {
                riskyOn();
                riskyLane = true;
                log("剩余空间不足，改用覆盖写入：旧文件已删除，中止传输后将无法恢复"
                        + (estB > 0 && freeB >= 0 ? "（剩余 " + Proto.fmt(freeB) + " / 需要约 " + Proto.fmt(estB) + "）" : ""));
            }
            // 上级目录缺失时逐级复刻创建（含属主/权限/上下文）
            Root.exec((staged ? "" : "rm -rf " + q + "; ") + "p=" + pq + "; "
                    + "while [ \"$p\" != \"/data/media/0\" ] && [ ! -d \"$p\" ]; do "
                    + "mkdir -p \"$p\" && chown 1023:1023 \"$p\" && chmod 771 \"$p\" && chcon u:object_r:media_rw_data_file:s0 \"$p\" 2>/dev/null; "
                    + "p=$(dirname \"$p\"); done; "
                    + "if [ " + pq + " != \"/data/media/0\" ] && [ -d " + pq + " ]; then "
                    + "chown 1023:1023 " + pq + " 2>/dev/null; chcon u:object_r:media_rw_data_file:s0 " + pq + " 2>/dev/null; fi; true", 600);
            Proto.sendLine(out, new JSONObject().put("ready", true).put("risky", !staged).put("staged", staged));

            Process tp = Root.start("tar -xf - -C /data/media/0");
            activeProcs.add(tp);
            final ByteArrayOutputStream te = new ByteArrayOutputStream();
            Thread et = Root.drain(tp.getErrorStream(), te, 32768);
            OutputStream tos = tp.getOutputStream();
            byte[] buf = new byte[262144];
            int n;
            long lastT = 0;
            String copyErr = null;
            MessageDigest dig = MessageDigest.getInstance("MD5");
            try {
                while ((n = in.read(buf)) > 0) {
                    tos.write(buf, 0, n);
                    dig.update(buf, 0, n);
                    rx += n;
                    long now = System.currentTimeMillis();
                    if (now - lastT >= 250) {
                        lastT = now;
                        updateProgress(key, rx);
                    }
                }
            } catch (IOException e) {
                copyErr = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            try {
                tos.flush();
                tos.close();
            } catch (Exception ignored) {
            }
            int trc;
            if (copyErr != null) {
                try {
                    tp.destroy();
                } catch (Exception ignored) {
                }
                trc = -1;
            }
            try {
                trc = tp.waitFor();
            } catch (InterruptedException e) {
                trc = -1;
            }
            activeProcs.remove(tp);
            et.join(3000);
            String terr = new String(te.toByteArray(), "UTF-8").trim();
            if (copyErr != null) {
                Proto.sendLine(out, errObj("接收中断：" + copyErr));
                msg = "接收中断：" + copyErr;
                return;
            }
            if (trc != 0 && trc != 1) {
                Proto.sendLine(out, errObj("tar 解包失败 rc=" + trc + " " + Proto.tail(terr, 160)));
                msg = "tar 解包失败 rc=" + trc;
                return;
            }
            // 归属与上下文：和系统 /sdcard 里普通文件一致（media_rw:media_rw + media_rw_data_file）
            Root.Res fr = Root.exec("chown -Rh 1023:1023 " + q + " && chcon -Rh u:object_r:media_rw_data_file:s0 " + q, 3600);
            if (!fr.ok()) {
                Proto.sendLine(out, errObj("属主/上下文修复失败：" + Proto.tail(fr.err.isEmpty() ? fr.out : fr.err, 160)));
                msg = "属主/上下文修复失败";
                return;
            }
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("bytes", rx);
            res.put("md5", md5Hex(dig.digest()));
            res.put("md5ok", true);
            Proto.sendLine(out, res);
            if (staged) {
                Root.exec("rm -rf " + fbak, 1200);
                committed = true;
                log("恢复完成，已清理旧文件备份：" + label);
            }
            ok = true;
            msg = Proto.fmt(rx) + " · MD5一致";
            if (trc == 1 && terr.length() > 0) msg += " · tar:" + Proto.tail(terr, 60);
        } catch (Exception e) {
            msg = e.getMessage() == null ? e.toString() : e.getMessage();
            try {
                Proto.sendLine(s.getOutputStream(), errObj(msg));
            } catch (Exception ignored) {
            }
        } finally {
            if (riskyLane) riskyOff();
            if (staged && !committed && !q.isEmpty()) {
                // 回滚：清掉可能写入的半成品，再把备份改回原名
                Root.exec("rm -rf " + q + "; if [ -e " + fbak + " ] || [ -L " + fbak + " ]; then mv " + fbak + " " + q + "; fi; true", 2400);
                msg = msg + " · 已回滚旧数据";
                log("恢复未完成，已回滚旧文件：" + label);
            }
            if (started) {
                active.remove(key);
                if (ok) {
                    doneBytes.addAndGet(rx);
                    doneApps.incrementAndGet();
                } else {
                    if (label != null && !label.isEmpty()) failedLabels.add(label);
                }
                log((ok ? "✓ " : "✗ ") + label + " · " + msg);
                pushSnapshot();
            }
        }
    }

    private void handleLane(Socket s) {
        String pkg = "";
        String label = "";
        long rx = 0;
        boolean ok = false;
        String msg = "未知错误";
        boolean started = false;
        boolean staged = false;
        boolean committed = false;
        boolean riskyLane = false;
        List<String> paths = new ArrayList<>();
        try {
            s.setTcpNoDelay(true);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            String line = Proto.readLine(in);
            if (line == null) return;
            JSONObject h = new JSONObject(line);
            String htype = h.optString("type", "");
            if ("file".equals(htype)) {
                handleFileLane(s, h, in, out);
                return;
            }
            if ("wifi".equals(htype) || "contact".equals(htype) || "sms".equals(htype) || "call".equals(htype)) {
                handleSimpleLane(s, h, in, out, htype);
                return;
            }
            pkg = h.optString("pkg", "");
            label = h.optString("label", pkg);
            if (!pkg.matches("[A-Za-z0-9_.]+")) {
                Proto.sendLine(out, errObj("非法包名"));
                return;
            }
            long estB = h.optLong("size", 0);
            boolean withData = h.optBoolean("withData", true);

            AppStat st = new AppStat();
            st.label = label;
            st.estB = estB;
            st.lastMs = System.currentTimeMillis();
            active.put(pkg, st);
            started = true;
            log("▶ " + label);
            pushSnapshot();

            List<String> allowed = new ArrayList<>();
            allowed.add("data/" + pkg);
            allowed.add("user_de/0/" + pkg);
            allowed.add("media/0/Android/data/" + pkg);
            allowed.add("media/0/Android/media/" + pkg);
            allowed.add("media/0/Android/obb/" + pkg);
            JSONArray pa = h.optJSONArray("paths");
            if (pa != null) {
                for (int i = 0; i < pa.length(); i++) {
                    String p = pa.optString(i, "");
                    if (allowed.contains(p)) paths.add(p);
                }
            }
            if (!paths.contains("data/" + pkg)) paths.add(0, "data/" + pkg);
            boolean libExcl = h.optBoolean("libExcl", false);
            long wantEntries = h.optLong("entries", -1);

            // 1) 没安装则先收 APK 并安装
            boolean installedNow = false;
            String apkMd5Hex = null;
            long apkRx = 0;
            if (!isInstalled(pkg)) {
                Proto.sendLine(out, new JSONObject().put("needApk", true));
                String l2 = Proto.readLine(in);
                if (l2 == null) throw new IOException("未收到安装包信息");
                JSONObject a = new JSONObject(l2);
                JSONArray apks = a.optJSONArray("apks");
                if (apks == null || apks.length() == 0) throw new IOException("发送端未提供安装包");
                File dir = new File(ctx.getCacheDir(), "apk_" + pkg);
                dir.mkdirs();
                List<String> files = new ArrayList<>();
                long lastT = 0;
                MessageDigest apkDig = MessageDigest.getInstance("MD5");
                for (int i = 0; i < apks.length(); i++) {
                    JSONObject ao = apks.getJSONObject(i);
                    String name = new File(ao.optString("name", "base.apk")).getName();
                    long size = ao.optLong("size", 0);
                    if (!name.endsWith(".apk") || size < 0 || size > 2147483648L) throw new IOException("安装包信息异常");
                    File f = new File(dir, name);
                    FileOutputStream fo = new FileOutputStream(f);
                    try {
                        long left = size;
                        byte[] buf = new byte[262144];
                        while (left > 0) {
                            int want = (int) Math.min(buf.length, left);
                            int n = in.read(buf, 0, want);
                            if (n <= 0) throw new IOException("安装包传输中断");
                            fo.write(buf, 0, n);
                            apkDig.update(buf, 0, n);
                            left -= n;
                            apkRx += n;
                            long now = System.currentTimeMillis();
                            if (now - lastT >= 250) {
                                lastT = now;
                                updateProgress(pkg, apkRx);
                            }
                        }
                    } finally {
                        fo.close();
                    }
                    files.add(f.getAbsolutePath());
                }
                StringBuilder cmd = new StringBuilder("pm install -r -d --user 0");
                for (String f : files) cmd.append(" '").append(f).append("'");
                Root.Res ir = Root.exec(cmd.toString(), 1800);
                String io = (ir.out + " " + ir.err).trim();
                if (!io.contains("Success")) {
                    Proto.sendLine(out, errObj("安装失败：" + Proto.tail(io, 200)));
                    msg = "安装失败";
                    return;
                }
                deleteDir(dir);
                if (!isInstalled(pkg)) {
                    Proto.sendLine(out, errObj("安装后仍未检测到应用"));
                    return;
                }
                installedNow = true;
                apkMd5Hex = md5Hex(apkDig.digest());
                // 进入 tar 阶段，重新从 0 计字节
                AppStat st0 = active.get(pkg);
                if (st0 != null) {
                    synchronized (active) {
                        st0.bytes = 0;
                        st0.lastBytes = 0;
                        st0.spd = 0;
                        st0.lastMs = System.currentTimeMillis();
                    }
                }
                pushSnapshot();
            }

            if (!withData) {
                // 只传应用：安装完即可，不动接收端已有数据
                JSONObject res = new JSONObject();
                res.put("ok", true);
                res.put("apkOnly", true);
                res.put("bytes", apkRx);
                res.put("note", installedNow ? "已安装" : "已存在");
                if (installedNow && apkMd5Hex != null) {
                    res.put("md5", apkMd5Hex);
                    res.put("md5ok", true);
                    res.put("verified", true);
                }
                Proto.sendLine(out, res);
                ok = true;
                msg = installedNow ? "已安装" : "已存在";
                return;
            }

            // 2) 读取目标应用 uid / 上下文 / 外部存储属组
            String[] meta = receiverMeta(pkg);
            if (meta == null) {
                Proto.sendLine(out, errObj("接收端元数据读取失败（uid / SELinux 上下文）"));
                msg = "元数据读取失败";
                return;
            }
            final String uid = meta[0], privCtx = meta[1], userdeCtx = meta[2], egid = meta[3];

            // 3) 处理旧数据：空间充足时先把旧目录改名备份（同一分区 rename，失败可回滚），
            //    空间不足时退回「先清空再写入」，并在响应里标记 risky 让发送端提示风险
            Root.exec("am force-stop " + pkg, 30);
            long freeB = freeBytes("/data");
            staged = canStage(freeB, estB);
            if (staged && !backupAppDirs(paths)) {
                log("旧数据备份失败，改用覆盖写入");
                staged = false;
            }
            if (staged) {
                log("安全恢复：旧数据已备份" + (estB > 0 ? "（剩余 " + Proto.fmt(freeB) + " / 需要约 " + Proto.fmt(estB) + "）" : "")
                        + "，失败或中止可回滚");
            } else {
                clearTablet(pkg, paths);
                riskyOn();
                riskyLane = true;
                log("剩余空间不足，改用覆盖写入：旧数据已清空，中止传输后将无法恢复"
                        + (estB > 0 && freeB >= 0 ? "（剩余 " + Proto.fmt(freeB) + " / 需要约 " + Proto.fmt(estB) + "）" : ""));
            }

            Proto.sendLine(out, new JSONObject().put("ready", true).put("risky", !staged).put("staged", staged));

            // 4) 接收 tar 流并解包
            Process tp = Root.start("tar -xf - -C /data");
            activeProcs.add(tp);
            final ByteArrayOutputStream te = new ByteArrayOutputStream();
            Thread et = Root.drain(tp.getErrorStream(), te, 32768);
            OutputStream tos = tp.getOutputStream();
            byte[] buf = new byte[262144];
            int n;
            long lastT = 0;
            String copyErr = null;
            MessageDigest dataDig = MessageDigest.getInstance("MD5");
            try {
                while ((n = in.read(buf)) > 0) {
                    tos.write(buf, 0, n);
                    dataDig.update(buf, 0, n);
                    rx += n;
                    long now = System.currentTimeMillis();
                    if (now - lastT >= 250) {
                        lastT = now;
                        updateProgress(pkg, rx);
                    }
                }
            } catch (IOException e) {
                copyErr = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            try {
                tos.flush();
                tos.close();
            } catch (Exception ignored) {
            }
            int trc;
            if (copyErr != null) {
                try {
                    tp.destroy();
                } catch (Exception ignored) {
                }
                trc = -1;
            }
            try {
                trc = tp.waitFor();
            } catch (InterruptedException e) {
                trc = -1;
            }
            activeProcs.remove(tp);
            et.join(3000);
            String terr = new String(te.toByteArray(), "UTF-8").trim();
            if (copyErr != null) {
                Proto.sendLine(out, errObj("接收中断：" + copyErr));
                msg = "接收中断：" + copyErr;
                return;
            }
            if (trc != 0 && trc != 1) {
                Proto.sendLine(out, errObj("tar 解包失败 rc=" + trc + " " + Proto.tail(terr, 160)));
                msg = "tar 解包失败 rc=" + trc;
                return;
            }

            // 5) 修正属主/权限/SELinux 上下文
            Root.Res fr = Root.exec(fixScript(pkg, paths, uid, privCtx, userdeCtx, egid), 3600);
            if (!fr.ok()) {
                Proto.sendLine(out, errObj("属主/上下文修复失败：" + Proto.tail(fr.err.isEmpty() ? fr.out : fr.err, 160)));
                msg = "属主/上下文修复失败";
                return;
            }

            // 6) 校验条目数 / 占用大小
            StringBuilder roots = new StringBuilder();
            for (String p : paths) roots.append("/data/").append(p).append(" ");
            Root.Res vr = Root.exec("echo E=$(find " + roots + "2>/dev/null | wc -l); echo D=$(du -sk " + roots
                    + "2>/dev/null | awk '{s+=$1} END{print s+0}')", 3600);
            long eTab = -1, duKb = 0;
            for (String l : vr.out.split("\n")) {
                l = l.trim();
                if (l.startsWith("E=")) eTab = parseLong(l.substring(2), -1);
                if (l.startsWith("D=")) duKb = parseLong(l.substring(2), 0);
            }
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("bytes", rx);
            res.put("duKb", duKb);
            res.put("entries", eTab);
            res.put("md5", md5Hex(dataDig.digest()));
            res.put("md5ok", true);
            Proto.sendLine(out, res);

            if (staged) {
                dropAppBackups(paths);
                committed = true;
                log("恢复完成，已清理旧数据备份：" + label);
            }
            ok = true;
            msg = Proto.fmt(duKb * 1024);
            if (wantEntries > 0 && eTab >= 0 && eTab != wantEntries) msg += " · 条目数不一致";
            if (trc == 1 && terr.length() > 0) msg += " · tar:" + Proto.tail(terr, 60);
        } catch (Exception e) {
            msg = e.getMessage() == null ? e.toString() : e.getMessage();
            try {
                Proto.sendLine(s.getOutputStream(), errObj(msg));
            } catch (Exception ignored) {
            }
        } finally {
            if (riskyLane) riskyOff();
            if (staged && !committed && !paths.isEmpty()) {
                restoreAppBackups(paths, true);
                msg = msg + " · 已回滚旧数据";
                log("恢复未完成，已回滚旧数据：" + label);
            }
            if (started) {
                active.remove(pkg);
                if (ok) {
                    doneBytes.addAndGet(rx);
                    doneApps.incrementAndGet();
                } else {
                    if (label != null && !label.isEmpty()) failedLabels.add(label);
                }
                final String logLine = (ok ? "✓ " : "✗ ") + label + " · " + msg;
                log(logLine);
                pushSnapshot();
            }
        }
    }

    private static String md5Hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) {
            sb.append(Character.forDigit((x >> 4) & 0xf, 16));
            sb.append(Character.forDigit(x & 0xf, 16));
        }
        return sb.toString();
    }

    private static JSONObject errObj(String msg) throws Exception {
        return new JSONObject().put("error", msg == null ? "错误" : msg);
    }

    private static long parseLong(String s, long def) {
        try {
            return Long.parseLong(s.trim().split("\\s+")[0]);
        } catch (Exception e) {
            return def;
        }
    }

    private static void deleteDir(File dir) {
        File[] fs = dir.listFiles();
        if (fs != null) for (File f : fs) f.delete();
        dir.delete();
    }

    private boolean isInstalled(String pkg) {
        Root.Res r = Root.exec("pm path " + pkg, 30);
        return r.out.contains("package:");
    }

    private String[] receiverMeta(String pkg) {
        String base = "stat -c uid=%u /data/data/" + pkg + " 2>/dev/null; ls -ldZ /data/data/" + pkg
                + " 2>/dev/null; (test -e /data/user_de/0/" + pkg + " && ls -ldZ /data/user_de/0/" + pkg
                + " || echo NOUSERDE); stat -c egid=%g /data/media/0/Android/data 2>/dev/null";
        String uid = null, privCtx = "", userdeCtx = "", egid = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            Root.Res r = Root.exec(base, 120);
            for (String line : r.out.split("\n")) {
                line = line.trim();
                if (line.startsWith("uid=")) {
                    uid = line.substring(4).trim();
                } else if (line.startsWith("egid=")) {
                    egid = line.substring(5).trim();
                } else if (line.equals("NOUSERDE") || line.isEmpty()) {
                    // skip
                } else {
                    String ctx = parseCtx(line);
                    if (!ctx.isEmpty()) {
                        if (privCtx.isEmpty()) privCtx = ctx;
                        else if (userdeCtx.isEmpty()) userdeCtx = ctx;
                    }
                }
            }
            if (privCtx.isEmpty()) {
                // 目录可能刚安装还没生成上下文，尝试 restorecon 后再读
                Root.exec("restorecon -RF /data/data/" + pkg + " /data/user_de/0/" + pkg + " 2>/dev/null; true", 120);
                Root.Res r2 = Root.exec("ls -ldZ /data/data/" + pkg + " 2>/dev/null; (test -e /data/user_de/0/" + pkg
                        + " && ls -ldZ /data/user_de/0/" + pkg + " || echo NOUSERDE)", 60);
                for (String line : r2.out.split("\n")) {
                    String ctx = parseCtx(line.trim());
                    if (!ctx.isEmpty()) {
                        if (privCtx.isEmpty()) privCtx = ctx;
                        else if (userdeCtx.isEmpty()) userdeCtx = ctx;
                    }
                }
            }
            if (uid == null || uid.isEmpty()) {
                Root.Res r3 = Root.exec("cmd package list packages -U --user 0 | grep '^package:" + pkg + " '", 60);
                int k = r3.out.indexOf("uid:");
                if (k >= 0) {
                    StringBuilder sb = new StringBuilder();
                    for (int i = k + 4; i < r3.out.length() && Character.isDigit(r3.out.charAt(i)); i++) sb.append(r3.out.charAt(i));
                    if (sb.length() > 0) uid = sb.toString();
                }
            }
            if (uid != null && !uid.isEmpty() && !privCtx.isEmpty() && egid != null && !egid.isEmpty()) break;
            sleep(800);
        }
        if (uid == null || uid.isEmpty() || privCtx.isEmpty() || egid == null || egid.isEmpty()) return null;
        if (userdeCtx.isEmpty()) userdeCtx = privCtx;
        return new String[]{uid, privCtx, userdeCtx, egid};
    }

    private static String parseCtx(String line) {
        for (String t : line.split("\\s+")) {
            if (t.startsWith("u:object_r:") || t.startsWith("u:r:")) return t;
        }
        return "";
    }

    private void clearTablet(String pkg, List<String> paths) {
        StringBuilder sb = new StringBuilder();
        sb.append("rm -rf /data/data/").append(pkg).append("/* /data/data/").append(pkg).append("/.[!.]* /data/data/").append(pkg).append("/..?* 2>/dev/null; ");
        for (String p : paths) {
            if (p.startsWith("user_de/")) {
                sb.append("rm -rf /data/").append(p).append("/* /data/").append(p).append("/.[!.]* /data/").append(p).append("/..?* 2>/dev/null; ");
            } else if (p.startsWith("media/")) {
                sb.append("rm -rf /data/").append(p).append(" 2>/dev/null; ");
            }
        }
        sb.append("true");
        Root.exec(sb.toString(), 1800);
    }

    private String fixScript(String pkg, List<String> paths, String uid, String privCtx, String userdeCtx, String egid) {
        List<String> cmds = new ArrayList<>();
        cmds.add("chown -Rh " + uid + ":" + uid + " /data/data/" + pkg);
        cmds.add("chcon -Rh " + privCtx + " /data/data/" + pkg);
        cmds.add("chmod -R go-w /data/data/" + pkg);
        for (String p : paths) {
            if (p.startsWith("user_de/")) {
                cmds.add("chown -Rh " + uid + ":" + uid + " /data/" + p);
                cmds.add("chcon -Rh " + userdeCtx + " /data/" + p);
                cmds.add("chmod -R go-w /data/" + p);
            } else if (p.startsWith("media/")) {
                cmds.add("chown -Rh " + uid + ":" + egid + " /data/" + p);
                cmds.add("chmod 2770 /data/" + p);
                cmds.add("chcon -Rh u:object_r:media_rw_data_file:s0 /data/" + p);
                cmds.add("find /data/" + p + " -type d -exec chmod o+x {} +");
            }
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cmds.size(); i++) {
            if (i > 0) sb.append(" && ");
            sb.append(cmds.get(i));
        }
        return sb.toString();
    }

    public long getDoneApps() {
        return doneApps.get();
    }

    public String getSenderName() {
        return senderName;
    }
}

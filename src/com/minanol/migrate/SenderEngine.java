package com.minanol.migrate;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 发送端：监听控制端口，接收端就绪后，用 2 条数据通道并行把每个应用的
 * /data/data、/data/user_de/0、Android/{data,media,obb} 打成 tar 流送往接收端。
 */
public class SenderEngine {

    public static final int ST_PENDING = 0, ST_ACTIVE = 1, ST_OK = 2, ST_FAIL = 3;

    public interface Listener {
        void onControlState(String text, boolean connected);

        void onAppState(String pkg, String label, int state, String msg);

        void onProgress(String overallLine, String[] activeLines, int pct);

        void onLog(String line);

        void onAllDone(String summary, int ok, int fail);
    }

    /** 目标已有同名内容时询问用户：true = 替换，false = 跳过（在后台线程调用，可阻塞等待界面选择） */
    public interface ConflictResolver {
        boolean resolve(String label, String path, boolean isDir);
    }

    private static class Result {
        boolean ok;
        boolean verified;
        /** 接收端该通道以「先清空再写入」方式恢复（中止会丢旧数据，需要风险提示） */
        boolean risky;
        String msg = "";
        long bytes = 0;
        int count = 0;
    }

    private static class Active {
        String label;
        long estB;
        long lastMs;
        long lastBytes;
        double spd;
    }

    private static final Listener NOOP = new Listener() {
        public void onControlState(String text, boolean connected) {
        }

        public void onAppState(String pkg, String label, int state, String msg) {
        }

        public void onProgress(String overallLine, String[] activeLines, int pct) {
        }

        public void onLog(String line) {
        }

        public void onAllDone(String summary, int ok, int fail) {
        }
    };

    private final Context ctx;
    private volatile Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final SharedPreferences prefs;

    private volatile boolean running;
    private volatile boolean transferring;
    private volatile boolean connected;
    private volatile boolean abortFlag;
    /** 正在进行的「先清空再写入」恢复通道数：大于 0 时中止会丢失接收端旧数据，需要用户确认 */
    private volatile int riskyLanes = 0;
    private volatile String peerIp;
    /** 接收端上报的全部可用地址（首个是控制连接源地址），数据连接逐个尝试 */
    private volatile List<String> peerIps = new ArrayList<>();
    private volatile int[] peerPorts;
    private volatile String peerName = "";
    private volatile ConflictResolver conflictResolver;
    private ServerSocket srv;
    private volatile Socket ctrl;
    private volatile long lastUiMs = 0;

    private ExecutorService pool;
    private final List<Socket> activeSockets = Collections.synchronizedList(new ArrayList<Socket>());
    private final List<Process> activeProcs = Collections.synchronizedList(new ArrayList<Process>());

    private final Map<String, Long> activeBytes = new ConcurrentHashMap<>();
    private final Map<String, Active> activeMap = new ConcurrentHashMap<>();
    private final AtomicLong doneBytes = new AtomicLong();
    private final AtomicLong totalBytes = new AtomicLong();
    private final AtomicInteger doneCount = new AtomicInteger();
    private final AtomicInteger failCount = new AtomicInteger();
    private volatile int totalCount;

    private final Object ctrlOutLock = new Object();
    private final List<String> logBuf = new ArrayList<>();
    private volatile String lastCtrlText;
    private volatile boolean lastCtrlConnected;
    private volatile String lastOverall;
    private volatile String[] lastActive = new String[0];
    private volatile int lastPct;
    private volatile boolean finished;
    private volatile boolean batchFile;
    private volatile String lastSummary;
    private volatile int lastOk, lastFail;
    private volatile long lastNotifMs = 0;
    private final Object spdLock = new Object();
    private volatile double aggSpd = 0;
    private volatile long aggLastMs = 0, aggLastBytes = 0;
    private volatile long spdLogMs = 0, spdLogBytes = 0;

    public SenderEngine(Context ctx, Listener l) {
        this.ctx = ctx.getApplicationContext();
        this.listener = l;
        this.prefs = this.ctx.getSharedPreferences("migrate_state", Context.MODE_PRIVATE);
    }

    public void setListener(Listener l) {
        this.listener = (l == null ? NOOP : l);
    }

    public void setConflictResolver(ConflictResolver r) {
        this.conflictResolver = r;
    }

    /** 在 UI 线程调用：把当前日志、连接状态与进度重新推给新挂接的界面 */
    public void resync() {
        List<String> logs;
        synchronized (logBuf) {
            logs = new ArrayList<>(logBuf);
        }
        for (String s : logs) listener.onLog(s);
        if (lastCtrlText != null) listener.onControlState(lastCtrlText, lastCtrlConnected);
        if (lastOverall != null) listener.onProgress(lastOverall, lastActive, lastPct);
        if (finished && lastSummary != null) listener.onAllDone(lastSummary, lastOk, lastFail);
    }

    public boolean isTransferring() {
        return transferring;
    }

    /** 当前是否有通道正在接收端以「先清空再写入」方式恢复（中止会丢旧数据，需提示风险） */
    public boolean isRiskyTransfer() {
        return riskyLanes > 0 && transferring;
    }

    /** 每个数据通道当前项是否已在接收端标记为「覆盖写入」 */
    private final boolean[] laneRisky = new boolean[Proto.PORTS_DATA.length];

    private synchronized void markLaneRisky(int lane) {
        if (lane < 0 || lane >= laneRisky.length) return;
        if (!laneRisky[lane]) {
            laneRisky[lane] = true;
            riskyLanes++;
        }
    }

    private synchronized void clearLaneRisky(int lane) {
        if (lane < 0 || lane >= laneRisky.length) return;
        if (laneRisky[lane]) {
            laneRisky[lane] = false;
            if (riskyLanes > 0) riskyLanes--;
        }
    }

    public boolean isFinished() {
        return finished;
    }

    public boolean isConnected() {
        return connected;
    }

    /** 本次运行周期内：已完成传输并恢复（双方握手 + MD5 核对一致）的应用（只在内存里，App 进程重启即失效） */
    private static final java.util.Set<String> SESSION_VERIFIED =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    /** 本次运行周期内是否至少有一个应用已完成传输并恢复（决定是否显示「仅未完成」） */
    public static boolean hasSessionVerified() {
        return !SESSION_VERIFIED.isEmpty();
    }

    /** 之前传过（含历史记录），只用于默认不勾选 */
    public boolean isDone(String pkg) {
        return prefs.getBoolean("done_" + pkg, false) || SESSION_VERIFIED.contains(pkg);
    }

    /** 「已传过」：只有本次运行周期内双方握手且 MD5 核对一致才为 true */
    public boolean isVerified(String pkg) {
        return SESSION_VERIFIED.contains(pkg);
    }

    public void clearDone(String pkg) {
        SESSION_VERIFIED.remove(pkg);
        prefs.edit().remove("done_" + pkg).apply();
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

    /** 记录并通知控制连接状态（同时更新通知栏） */
    private void setCtrl(final String text, final boolean conn) {
        lastCtrlText = text;
        lastCtrlConnected = conn;
        ui(() -> listener.onControlState(text, conn));
        if (!transferring) {
            if (conn) KeepAlive.update(ctx, "白驹换机 · 已连接", peerName + " · 可以开始传输");
            else KeepAlive.update(ctx, "白驹换机 · 等待新设备", "在新设备上打开「接收端」");
        } else if (!conn) {
            KeepAlive.update(ctx, "白驹换机 · 连接已断开", "正在重连…");
        }
    }

    // ------------------------------------------------------------------ 监听
    public void start() {
        running = true;
        try {
            srv = new ServerSocket();
            srv.setReuseAddress(true);
            srv.bind(new InetSocketAddress(Port_control()));
        } catch (Exception e) {
            final String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            ui(() -> {
                listener.onControlState("端口监听失败：" + msg, false);
                listener.onLog("✗ 端口监听失败：" + msg);
            });
            return;
        }
        Thread t = new Thread(this::acceptLoop, "sender-accept");
        t.setDaemon(true);
        t.start();
    }

    private static int Port_control() {
        return Proto.PORT_CONTROL;
    }

    private final Object ctrlLock = new Object();

    private void acceptLoop() {
        while (running) {
            Socket s;
            try {
                s = srv.accept();
            } catch (Exception e) {
                break;
            }
            // 每个连接独立会话：接收端扫描阶段的探测连接会连上又立刻断开，不能影响真正的会话
            Thread t = new Thread(() -> session(s), "sender-ctrl");
            t.setDaemon(true);
            t.start();
        }
    }

    /** 空闲时每 4 秒发一次心跳，掉线能较快被发现；本机是 WiFi 端时顺带把握手速率告诉对方 */
    private void startPinger(final Socket s, final OutputStream out) {
        Thread t = new Thread(() -> {
            try {
                while (running && !s.isClosed()) {
                    Thread.sleep(4000);
                    sendPing(s, out);
                }
            } catch (Exception ignored) {
            }
            closeQuiet(s);
        }, "sender-ping");
        t.setDaemon(true);
        t.start();
    }

    private void sendPing(final Socket s, final OutputStream out) {
        try {
            JSONObject p = new JSONObject();
            p.put("cmd", "ping");
            if (s == ctrl && connected && Hub.net != null) {
                String rate = Hub.net.clientRate();
                if (!rate.isEmpty()) p.put("rate", rate);
            }
            synchronized (ctrlOutLock) {
                out.write((p.toString() + "\n").getBytes("UTF-8"));
                out.flush();
            }
        } catch (Exception ignored) {
        }
    }

    private void closeQuiet(Socket s) {
        try {
            s.close();
        } catch (Exception ignored) {
        }
    }

    /** 打开到接收端的数据连接：对端可能有多个地址，逐个尝试；并绑定到能到达对端的网络（避免被路由到移动数据） */
    private Socket openData(int port) throws Exception {
        List<String> ips = new ArrayList<>();
        if (peerIps != null) ips.addAll(peerIps);
        if (ips.isEmpty() && peerIp != null && !peerIp.isEmpty()) ips.add(peerIp);
        Exception last = null;
        for (String ip : ips) {
            try {
                return NetDial.dial(ctx, ip, port, 4500);
            } catch (Exception e) {
                last = e;
            }
        }
        throw last != null ? last : new Exception("接收端地址为空");
    }

    private void sendCtrl(String json) {
        Socket c = ctrl;
        if (c == null) return;
        try {
            synchronized (ctrlOutLock) {
                OutputStream o = c.getOutputStream();
                o.write((json + "\n").getBytes("UTF-8"));
                o.flush();
            }
        } catch (Exception ignored) {
        }
    }

    private void session(final Socket s) {
        final String peer = s.getInetAddress() == null ? "" : s.getInetAddress().getHostAddress();
        boolean becameActive = false;
        try {
            s.setTcpNoDelay(true);
            s.setKeepAlive(true);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            JSONObject w = new JSONObject();
            w.put("cmd", "welcome");
            w.put("name", Build.MODEL);
            Proto.sendLine(out, w);
            startPinger(s, out);
            String line;
            while (running && (line = Proto.readLine(in)) != null) {
                JSONObject m;
                try {
                    m = new JSONObject(line);
                } catch (Exception e) {
                    continue;
                }
                String cmd = m.optString("cmd");
                if ("hello".equals(cmd)) {
                    peerName = m.optString("name", "");
                    log("新设备已连上：" + peerName);
                    if (!connected || ctrl == s) setCtrl("已连接 " + peerName, false);
                } else if ("ready".equals(cmd)) {
                    JSONArray pa = m.optJSONArray("ports");
                    if (pa == null || pa.length() == 0) continue;
                    int[] ports = new int[pa.length()];
                    for (int i = 0; i < ports.length; i++) ports[i] = pa.optInt(i);
                    // 对端地址：控制连接源地址 + 对端上报的本地地址（热点端连着 WiFi 时可能有多个网卡）
                    List<String> ips = new ArrayList<>();
                    if (peer != null && !peer.isEmpty()) ips.add(peer);
                    JSONArray ipa = m.optJSONArray("ips");
                    if (ipa != null) {
                        for (int i = 0; i < ipa.length(); i++) {
                            String x = ipa.optString(i, "");
                            if (!x.isEmpty() && !ips.contains(x)) ips.add(x);
                        }
                    }
                    if (ips.isEmpty() && peerIp != null && !peerIp.isEmpty()) ips.add(peerIp);
                    synchronized (ctrlLock) {
                        // 新会话接管旧连接：旧连接可能已半开失效，直接关掉，避免一直以为还连着
                        Socket old = ctrl;
                        if (old != null && old != s) {
                            closeQuiet(old);
                        }
                        ctrl = s;
                        peerPorts = ports;
                        peerIp = peer;
                        peerIps = ips;
                        connected = true;
                        becameActive = true;
                    }
                    setCtrl("已连接 " + peerName + " · 可以开始传输", true);
                    if (Hub.net != null && !Hub.net.clientRate().isEmpty()) sendPing(s, out);
                } else if ("rate".equals(cmd)) {
                    if (s == ctrl && Hub.net != null) Hub.net.reportPeerRate(m.optString("rate", ""));
                }
            }
        } catch (Exception ignored) {
        } finally {
            boolean wasActive;
            synchronized (ctrlLock) {
                wasActive = becameActive && ctrl == s;
                if (wasActive) {
                    ctrl = null;
                    connected = false;
                }
            }
            if (wasActive) {
                final boolean was = transferring;
                if (was) {
                    abortAll();
                    KeepAlive.releaseWake();
                }
                setCtrl("等待新设备连接…", false);
                if (was) log("✗ 连接断开，传输中断");
            }
            closeQuiet(s);
        }
    }

    public void stop() {
        running = false;
        transferring = false;
        abortAll();
        KeepAlive.releaseWake();
        try {
            if (srv != null) srv.close();
        } catch (Exception ignored) {
        }
        try {
            if (ctrl != null) ctrl.close();
        } catch (Exception ignored) {
        }
        if (pool != null) pool.shutdownNow();
    }

    private void abortAll() {
        abortFlag = true;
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

    // ------------------------------------------------------------------ 发送
    public void send(List<AppInfo> apps) {
        if (!connected || peerPorts == null || transferring) return;
        transferring = true;
        abortFlag = false;
        synchronized (this) {
            riskyLanes = 0;
            for (int i = 0; i < laneRisky.length; i++) laneRisky[i] = false;
        }
        finished = false;
        lastSummary = null;
        activeBytes.clear();
        activeMap.clear();
        doneBytes.set(0);
        doneCount.set(0);
        failCount.set(0);
        boolean anyItem = false;
        for (AppInfo a : apps) {
            if (a.isFile || (a.type != null && !"app".equals(a.type))) {
                anyItem = true;
                break;
            }
        }
        batchFile = anyItem;
        long total = 0;
        for (AppInfo a : apps) {
            if (a.isFile) {
                if (a.sizeKb > 0) total += a.sizeKb * 1024L;
            } else if (a.withData) {
                if (a.sizeKb > 0) total += a.sizeKb * 1024L;
            } else if (a.apkBytes > 0) {
                total += a.apkBytes;
            }
        }
        totalBytes.set(total);
        totalCount = apps.size();
        lastUiMs = 0;
        lastNotifMs = 0;
        synchronized (spdLock) {
            aggSpd = 0;
            aggLastMs = 0;
            aggLastBytes = 0;
            spdLogMs = 0;
            spdLogBytes = 0;
        }
        KeepAlive.acquireWake(ctx);
        // 主线程不能做网络写，begin 放到后台线程发完再继续，保证先于数据通道到达
        String bj = null;
        try {
            JSONObject b = new JSONObject();
            b.put("cmd", "begin");
            b.put("total", total);
            b.put("count", apps.size());
            b.put("kind", batchFile ? "file" : "app");
            bj = b.toString();
        } catch (Exception ignored) {
        }
        if (bj != null) {
            final String fb = bj;
            Thread bt = new Thread(() -> sendCtrl(fb), "sender-begin");
            bt.setDaemon(true);
            bt.start();
            try {
                bt.join(1500);
            } catch (InterruptedException ignored) {
            }
        }

        final BlockingQueue<AppInfo> q = new LinkedBlockingQueue<>(apps);
        final int lanes = Math.min(2, Math.min(peerPorts.length, apps.size()));
        log("开始传输 " + apps.size() + (batchFile ? " 项" : " 个应用"));
        pool = Executors.newFixedThreadPool(lanes);
        final CountDownLatch latch = new CountDownLatch(lanes);
        for (int i = 0; i < lanes; i++) {
            final int lane = i;
            pool.execute(() -> {
                try {
                    laneLoop(lane, q);
                } catch (Throwable t) {
                    log("通道异常：" + t);
                } finally {
                    latch.countDown();
                }
            });
        }
        Thread fin = new Thread(() -> {
            try {
                latch.await();
            } catch (Exception ignored) {
            }
            transferring = false;
            int ok = doneCount.get();
            int fail = failCount.get();
            final long bytesDone = doneBytes.get();
            final String bytesTxt = bytesDone > 0 ? " · " + Proto.fmt(bytesDone) : "";
            final String summary = (fail == 0 && ok > 0 && !abortFlag)
                    ? "✓ 发送完成 · " + ok + (batchFile ? " 项" : " 个应用") + bytesTxt
                    : "传输结束 · 成功 " + ok + " · 失败 " + fail + bytesTxt + (abortFlag ? " · 连接中断" : "");
            final String[] lines = new String[]{""};
            final int pct = !abortFlag && totalBytes.get() > 0 ? 100 : 0;
            finished = true;
            lastSummary = summary;
            lastOk = ok;
            lastFail = fail;
            try {
                JSONObject e = new JSONObject();
                e.put("cmd", "end");
                e.put("ok", ok);
                e.put("fail", fail);
                e.put("bytes", bytesDone);
                sendCtrl(e.toString());
            } catch (Exception ignored) {
            }
            KeepAlive.releaseWake();
            KeepAlive.update(ctx, abortFlag ? "白驹换机 · 传输已中断" : "白驹换机 · 发送完成", summary);
            final String fsummary = summary;
            ui(() -> {
                appendLogBuf(fsummary);
                listener.onLog(fsummary);
                listener.onProgress(fsummary, new String[0], pct);
                listener.onAllDone(fsummary, ok, fail);
            });
            if (pool != null) pool.shutdown();
        }, "sender-fin");
        fin.setDaemon(true);
        fin.start();
    }

    private void laneLoop(int lane, BlockingQueue<AppInfo> q) {
        while (running && connected && !abortFlag) {
            AppInfo app = q.poll();
            if (app == null) break;
            boolean ok = false;
            boolean verified = false;
            String msg = "";
            long bytes = 0;
            long t0 = System.currentTimeMillis();
            for (int attempt = 1; attempt <= 2 && !ok; attempt++) {
                if (abortFlag || !connected) {
                    msg = "连接已断开";
                    break;
                }
                final int att = attempt;
                try {
                    ui(() -> listener.onAppState(app.pkg, app.label, ST_ACTIVE, att == 1 ? "准备中" : "重试中"));
                    Result r = sendOne(lane, app);
                    ok = r.ok;
                    verified = r.verified;
                    msg = r.msg;
                    bytes = r.bytes;
                } catch (Exception e) {
                    msg = e.getMessage() == null ? e.toString() : e.getMessage();
                }
                if (!ok && attempt == 1 && !abortFlag && connected) {
                    log("↻ " + app.label + " 重试中…");
                }
            }
            clearLaneRisky(lane);
            activeBytes.remove(app.pkg);
            activeMap.remove(app.pkg);
            long secs = Math.max(1, (System.currentTimeMillis() - t0) / 1000);
            if (ok) {
                doneCount.incrementAndGet();
                doneBytes.addAndGet(bytes);
                final boolean ver = verified && connected && ctrl != null;
                if (ver && !app.isFile && "app".equals(app.type)) {
                    // 应用：握手在、MD5 一致，才记「已传过」（仅本次运行周期有效）；同时持久记录以避免下次默认勾选
                    SESSION_VERIFIED.add(app.pkg);
                    prefs.edit().putBoolean("done_" + app.pkg, true).apply();
                }
                String m2 = msg;
                if (bytes > 0) {
                    m2 += " · " + secs + "s";
                    if (bytes >= 1048576L) m2 += " · 平均 " + String.format(Locale.US, "%.1f", bytes / 1048576.0 / secs) + " MiB/s";
                }
                if (ver && "app".equals(app.type) && !m2.contains("MD5")) m2 += " · MD5一致";
                final String m = m2;
                final String line = "✓ [" + doneCount.get() + "/" + totalCount + "] " + app.label + " · " + m;
                ui(() -> listener.onAppState(app.pkg, app.label, ST_OK, m));
                log(line);
            } else {
                failCount.incrementAndGet();
                final String m = msg;
                final String line = "✗ [" + (doneCount.get() + failCount.get()) + "/" + totalCount + "] " + app.label + "：" + m;
                ui(() -> listener.onAppState(app.pkg, app.label, ST_FAIL, m));
                log(line);
            }
            pushOverall(app.pkg);
        }
    }

    private void pushOverall(String finishedPkg) {
        long overall = doneBytes.get();
        for (Long v : activeBytes.values()) overall += v;
        long total = totalBytes.get();
        int pct = total > 0 ? (int) Math.min(99, overall * 100 / total) : 0;
        if (abortFlag) pct = 0;
        long now = System.currentTimeMillis();
        double spd = 0;
        synchronized (spdLock) {
            if (aggLastMs == 0) {
                aggLastMs = now;
                aggLastBytes = overall;
            } else if (now - aggLastMs >= 200) {
                double inst = Math.max(0, overall - aggLastBytes) / 1048576.0 / ((now - aggLastMs) / 1000.0);
                aggSpd = aggSpd <= 0 ? inst : aggSpd * 0.5 + inst * 0.5;
                aggLastMs = now;
                aggLastBytes = overall;
                spd = aggSpd;
            } else {
                spd = aggSpd;
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("总进度 ").append(Proto.fmt(overall));
        if (total > 0) sb.append(" / ").append(Proto.fmt(total)).append("（").append(pct).append("%）");
        if (spd > 0.05) sb.append(" · ").append(String.format(Locale.US, "%.0f MiB/s", spd));
        sb.append("\n已完成 ").append(doneCount.get()).append("/").append(totalCount);
        if (failCount.get() > 0) sb.append(" · 失败 ").append(failCount.get());
        List<String> lines = new ArrayList<>();
        for (Map.Entry<String, Long> e : new LinkedHashMap<>(activeBytes).entrySet()) {
            Active a = activeMap.get(e.getKey());
            if (a == null) continue;
            StringBuilder l = new StringBuilder();
            l.append("▸ ").append(a.label).append("  ").append(Proto.fmt(e.getValue()));
            if (a.estB > 0) l.append(" / ").append(Proto.fmt(a.estB));
            if (a.spd > 0) l.append("  ").append(String.format(Locale.US, "%.0f MiB/s", a.spd));
            lines.add(l.toString());
        }
        final String head = sb.toString();
        final String[] arr = lines.toArray(new String[0]);
        final int fp = pct;
        lastOverall = head;
        lastActive = arr;
        lastPct = fp;
        ui(() -> listener.onProgress(head, arr, fp));
        if (transferring) {
            boolean doLog = false;
            double avg = 0;
            synchronized (spdLock) {
                if (spdLogMs == 0) {
                    spdLogMs = now;
                    spdLogBytes = overall;
                } else if (now - spdLogMs >= 3000) {
                    long dt = now - spdLogMs;
                    if (overall > spdLogBytes) {
                        avg = (overall - spdLogBytes) / 1048576.0 / (dt / 1000.0);
                        doLog = true;
                    }
                    spdLogMs = now;
                    spdLogBytes = overall;
                }
            }
            if (doLog) {
                StringBuilder l = new StringBuilder();
                l.append(String.format(Locale.US, "⚡ %.1f MiB/s", avg)).append(" · ").append(Proto.fmt(overall));
                if (total > 0) l.append(" / ").append(Proto.fmt(total));
                log(l.toString());
            }
        }
        if (now - lastNotifMs >= 900) {
            lastNotifMs = now;
            String t = arr.length > 0 ? arr[0].replace("▸ ", "") : "";
            KeepAlive.update(ctx, "白驹换机 · 正在发送 " + doneCount.get() + "/" + totalCount + (batchFile ? " 项" : " 个应用"),
                    head.replace("\n", " · ") + (t.isEmpty() ? "" : " · " + t));
        }
    }

    private void reportProgress(String pkg, String label, long bytes, long estB) {
        activeBytes.put(pkg, bytes);
        Active a = activeMap.get(pkg);
        long now = System.currentTimeMillis();
        if (a == null) {
            a = new Active();
            a.label = label;
            a.estB = estB;
            a.lastMs = now;
            a.lastBytes = bytes;
            activeMap.put(pkg, a);
        } else {
            double dt = (now - a.lastMs) / 1000.0;
            if (dt >= 0.2) {
                double inst = (bytes - a.lastBytes) / 1048576.0 / dt;
                a.spd = a.spd <= 0 ? inst : a.spd * 0.65 + inst * 0.35;
                a.lastMs = now;
                a.lastBytes = bytes;
            }
        }
        if (now - lastUiMs < 250) return;
        lastUiMs = now;
        pushOverall(pkg);
    }

    // ------------------------------------------------------------------ 单应用
    private Result sendOne(int lane, AppInfo app) throws Exception {
        if ("wifi".equals(app.type)) return sendSimple(lane, app, "wifi");
        if ("contact".equals(app.type)) return sendSimple(lane, app, "contact");
        if ("sms".equals(app.type)) return sendSimple(lane, app, "sms");
        if ("call".equals(app.type)) return sendSimple(lane, app, "call");
        if (app.isFile) return sendOneFile(lane, app);
        final String pkg = app.pkg;
        final boolean withData = app.withData;
        Root.exec("am force-stop " + pkg, 30);
        List<String> paths = withData ? discoverPaths(pkg) : new ArrayList<>();
        if (withData && paths.isEmpty()) return fail("发送端没有该应用的数据目录");
        boolean libExcl = false;
        if (withData && paths.contains("data/" + pkg)) {
            Root.Res r = Root.exec("test -L /data/data/" + pkg + "/lib && echo YES || echo NO", 30);
            libExcl = r.out.contains("YES");
        }
        long entries = withData ? countEntries(paths, libExcl) : 0;
        int port = peerPorts[lane % peerPorts.length];
        Socket s = openData(port);
        activeSockets.add(s);
        try {
            s.setTcpNoDelay(true);
            s.setSoTimeout(60000);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();

            JSONObject h = new JSONObject();
            h.put("cmd", "hello");
            h.put("pkg", pkg);
            h.put("label", app.label);
            h.put("paths", new JSONArray(paths));
            h.put("libExcl", libExcl);
            h.put("entries", entries);
            h.put("withData", withData);
            long estSize = withData ? (app.sizeKb > 0 ? app.sizeKb * 1024L : 0) : (app.apkBytes > 0 ? app.apkBytes : 0);
            h.put("size", estSize);
            Proto.sendLine(out, h);

            String line = Proto.readLine(in);
            if (line == null) return fail("接收端无响应");
            JSONObject rep = new JSONObject(line);
            if (rep.has("error")) return fail(rep.optString("error"));

            String apkMd5Hex = "";
            if (rep.optBoolean("needApk")) {
                ui(() -> listener.onAppState(pkg, app.label, ST_ACTIVE, "发送安装包"));
                Root.Res pr = Root.exec("pm path " + pkg, 30);
                List<String> apkPaths = new ArrayList<>();
                for (String l : pr.out.split("\n")) {
                    l = l.trim();
                    if (l.startsWith("package:")) apkPaths.add(l.substring(8).trim());
                }
                if (apkPaths.isEmpty()) return fail("发送端找不到 APK");
                JSONArray arr = new JSONArray();
                List<Long> sizes = new ArrayList<>();
                long apkTotal = 0;
                for (String ap : apkPaths) {
                    if (!ap.matches("[A-Za-z0-9_./+=~-]+")) return fail("APK 路径异常");
                    Root.Res sr = Root.exec("stat -c %s '" + ap + "'", 30);
                    long sz = parseLong(sr.out, 0);
                    JSONObject o = new JSONObject();
                    o.put("name", new File(ap).getName());
                    o.put("size", sz);
                    arr.put(o);
                    sizes.add(sz);
                    apkTotal += sz;
                }
                JSONObject ah = new JSONObject();
                ah.put("apks", arr);
                Proto.sendLine(out, ah);
                MessageDigest apkDig = MessageDigest.getInstance("MD5");
                long apkSent = 0;
                long lastT = 0;
                long st = System.currentTimeMillis();
                for (int i = 0; i < apkPaths.size(); i++) {
                    Process cp = Root.start("cat '" + apkPaths.get(i) + "'");
                    activeProcs.add(cp);
                    ByteArrayOutputStream ce = new ByteArrayOutputStream();
                    Thread et = Root.drain(cp.getErrorStream(), ce, 8192);
                    InputStream is = cp.getInputStream();
                    byte[] buf = new byte[262144];
                    int n;
                    while ((n = is.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        apkDig.update(buf, 0, n);
                        apkSent += n;
                        long now = System.currentTimeMillis();
                        if (now - lastT >= 250) {
                            lastT = now;
                            double spd = apkSent / 1048576.0 / Math.max((now - st) / 1000.0, 0.05);
                            reportApk(pkg, app.label, apkSent, apkTotal, spd);
                        }
                    }
                    out.flush();
                    et.join(2000);
                    int rc = cp.waitFor();
                    activeProcs.remove(cp);
                    if (rc != 0) return fail("读取 APK 失败 rc=" + rc + " " + Proto.tail(new String(ce.toByteArray(), "UTF-8"), 60));
                }
                apkMd5Hex = hex(apkDig.digest());
                sendMd5(pkg, "apk", apkMd5Hex, apkSent);
                line = Proto.readLine(in);
                if (line == null) return fail("接收端安装无响应");
                rep = new JSONObject(line);
                if (rep.has("error")) return fail(rep.optString("error"));
            }
            if (!withData) {
                if (!rep.optBoolean("ok")) return fail("接收端未确认");
                Result rr = new Result();
                rr.ok = true;
                rr.bytes = rep.optLong("bytes", 0);
                rr.msg = rep.optString("note", "安装包");
                boolean md5ok = rep.optBoolean("md5ok", false) && !apkMd5Hex.isEmpty()
                        && apkMd5Hex.equalsIgnoreCase(rep.optString("md5", ""));
                rr.verified = rep.optBoolean("verified", false) && md5ok;
                return rr;
            }
            if (!rep.optBoolean("ready")) return fail("接收端未就绪");
            boolean risky = rep.optBoolean("risky", false);
            if (risky) markLaneRisky(lane);

            // ---- 推 tar 流
            s.setSoTimeout(0);
            String cmd = buildTar(pkg, paths, libExcl);
            Process tp = Root.start(cmd);
            activeProcs.add(tp);
            ByteArrayOutputStream te = new ByteArrayOutputStream();
            Thread et = Root.drain(tp.getErrorStream(), te, 16384);
            long st = System.currentTimeMillis();
            long lastT = 0;
            long sent = 0;
            MessageDigest dataDig = MessageDigest.getInstance("MD5");
            byte[] buf = new byte[262144];
            int n;
            final long estB = app.sizeKb > 0 ? app.sizeKb * 1024L : 0;
            InputStream ts = tp.getInputStream();
            try {
                while ((n = ts.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    dataDig.update(buf, 0, n);
                    sent += n;
                    long now = System.currentTimeMillis();
                    if (now - lastT >= 250) {
                        lastT = now;
                        double spd = sent / 1048576.0 / Math.max((now - st) / 1000.0, 0.05);
                        reportTar(pkg, app.label, sent, estB, spd);
                    }
                }
                out.flush();
            } catch (IOException ioe) {
                try {
                    tp.destroy();
                } catch (Exception ignored) {
                }
                throw new IOException("发送中断：" + ioe.getMessage());
            }
            String dataMd5 = hex(dataDig.digest());
            sendMd5(pkg, "data", dataMd5, sent);
            et.join(3000);
            int trc = tp.waitFor();
            activeProcs.remove(tp);
            String terr = new String(te.toByteArray(), "UTF-8").trim();
            if (trc != 0 && trc != 1) return fail("发送端 tar rc=" + trc + " " + Proto.tail(terr, 100));
            try {
                s.shutdownOutput();
            } catch (Exception ignored) {
            }
            s.setSoTimeout(1800000);
            line = Proto.readLine(in);
            if (line == null) return fail("接收端未返回结果");
            JSONObject res = new JSONObject(line);
            if (!res.optBoolean("ok")) return fail("接收端：" + errText(res));
            boolean md5ok = res.optBoolean("md5ok", false)
                    && dataMd5.equalsIgnoreCase(res.optString("md5", ""));
            if (!md5ok) return fail("MD5 校验不一致");
            if (!connected || ctrl == null) return fail("握手已断开");
            long rxB = res.optLong("bytes", 0);
            long duKb = res.optLong("duKb", 0);
            long tabE = res.optLong("entries", -1);
            long nbytes = Math.max(rxB, duKb * 1024);
            String m = Proto.fmt(nbytes) + " · MD5一致";
            if (trc == 1 && terr.length() > 0) m += " · tar:" + Proto.tail(terr, 60);
            if (tabE >= 0 && entries > 0 && tabE != entries) m += " · 条目数不一致";
            Result r = new Result();
            r.ok = true;
            r.verified = true;
            r.risky = risky;
            r.msg = m;
            r.bytes = nbytes;
            return r;
        } finally {
            activeSockets.remove(s);
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void reportApk(String pkg, String label, long bytes, long total, double spd) {
        Active a = activeMap.get(pkg);
        if (a == null) {
            a = new Active();
            a.label = label;
            a.estB = total;
            a.lastMs = System.currentTimeMillis();
            activeMap.put(pkg, a);
        }
        a.spd = spd;
        activeBytes.put(pkg, bytes);
        if (System.currentTimeMillis() - lastUiMs >= 250) {
            lastUiMs = System.currentTimeMillis();
            pushOverall(pkg);
        }
    }

    private void reportTar(String pkg, String label, long bytes, long estB, double avgSpd) {
        activeBytes.put(pkg, bytes);
        Active a = activeMap.get(pkg);
        long now = System.currentTimeMillis();
        if (a == null) {
            a = new Active();
            a.label = label;
            a.estB = estB;
            a.lastMs = now;
            a.lastBytes = bytes;
            a.spd = avgSpd;
            activeMap.put(pkg, a);
        } else {
            if (estB > 0) a.estB = estB;
            double dt = (now - a.lastMs) / 1000.0;
            if (dt >= 0.2) {
                double inst = (bytes - a.lastBytes) / 1048576.0 / dt;
                a.spd = a.spd <= 0 ? inst : a.spd * 0.6 + inst * 0.4;
                a.lastMs = now;
                a.lastBytes = bytes;
            }
        }
        if (now - lastUiMs < 250) return;
        lastUiMs = now;
        pushOverall(pkg);
    }

    private static String shq(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static boolean validRel(String rel) {
        if (rel == null || rel.isEmpty() || rel.startsWith("/") || rel.contains("\n") || rel.contains("\r") || rel.contains("\0"))
            return false;
        if (rel.equals("Android") || rel.startsWith("Android/")) return false;
        for (String seg : rel.split("/")) {
            if (seg.isEmpty() || seg.equals(".") || seg.equals("..")) return false;
        }
        return true;
    }

    /** WiFi / 联系人 / 短信 / 通话记录等小数据项：通过数据通道发 JSON，接收端处理后回执 */
    private Result sendSimple(int lane, AppInfo app, String type) throws Exception {
        JSONObject payload = app.extra == null ? new JSONObject() : app.extra;
        String arrKey = "sms".equals(type) ? "messages" : ("call".equals(type) ? "calls" : null);
        JSONArray arr = arrKey == null ? null : payload.optJSONArray(arrKey);
        final int CHUNK = 80;
        if (arr == null || arr.length() <= CHUNK) {
            return sendSimpleOnce(lane, type, app.label, payload);
        }
        // 单个会话消息很多时分批发送，避免单行 JSON 过长
        int totalCount = 0;
        String lastMsg = "";
        for (int off = 0; off < arr.length(); off += CHUNK) {
            JSONObject chunk = new JSONObject();
            java.util.Iterator<String> it = payload.keys();
            while (it.hasNext()) {
                String k = it.next();
                if (!k.equals(arrKey)) chunk.put(k, payload.opt(k));
            }
            JSONArray sub = new JSONArray();
            int end = Math.min(arr.length(), off + CHUNK);
            for (int i = off; i < end; i++) sub.put(arr.opt(i));
            chunk.put(arrKey, sub);
            Result r = sendSimpleOnce(lane, type, app.label, chunk);
            if (!r.ok) return r;
            totalCount += r.count;
            lastMsg = r.msg;
        }
        Result r = new Result();
        r.ok = true;
        r.verified = true;
        if (totalCount > 0) {
            r.msg = "sms".equals(type) ? "已导入 " + totalCount + " 条短信" : "已导入 " + totalCount + " 条通话记录";
            r.count = totalCount;
        } else {
            r.msg = lastMsg;
        }
        return r;
    }

    private Result sendSimpleOnce(int lane, String type, String label, JSONObject payload) throws Exception {
        int port = peerPorts[lane % peerPorts.length];
        Socket s = openData(port);
        activeSockets.add(s);
        try {
            s.setTcpNoDelay(true);
            s.setSoTimeout(120000);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            JSONObject h = new JSONObject();
            h.put("cmd", "hello");
            h.put("type", type);
            h.put("label", label);
            h.put("payload", payload);
            Proto.sendLine(out, h);
            String line = Proto.readLine(in);
            if (line == null) return fail("接收端无响应");
            JSONObject rep = new JSONObject(line);
            if (rep.has("error")) return fail(rep.optString("error"));
            if (!rep.optBoolean("ok")) return fail(errText(rep));
            if (!connected || ctrl == null) return fail("握手已断开");
            Result r = new Result();
            r.ok = true;
            r.verified = true;
            r.bytes = rep.optLong("bytes", 0);
            r.count = rep.optInt("count", 0);
            r.msg = rep.optString("msg", "已完成");
            return r;
        } finally {
            activeSockets.remove(s);
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }

    /** 文件 / 文件夹原子：整棵目录树 / 单个文件直接 tar 过去，接收端按原相对路径落盘 */
    private Result sendOneFile(int lane, AppInfo app) throws Exception {
        final String rel = app.relPath;
        if (!validRel(rel)) return fail("路径异常");
        int port = peerPorts[lane % peerPorts.length];
        Socket s = openData(port);
        activeSockets.add(s);
        try {
            s.setTcpNoDelay(true);
            s.setSoTimeout(60000);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();

            long est = app.sizeKb > 0 ? app.sizeKb * 1024L : 0;
            JSONObject h = new JSONObject();
            h.put("cmd", "hello");
            h.put("type", "file");
            h.put("path", rel);
            h.put("label", app.label);
            h.put("isDir", app.isDir);
            h.put("size", est);
            Proto.sendLine(out, h);

            String line = Proto.readLine(in);
            if (line == null) return fail("接收端无响应");
            JSONObject rep = new JSONObject(line);
            if (rep.has("error")) return fail(rep.optString("error"));
            if (rep.optBoolean("conflict")) {
                ConflictResolver cr = conflictResolver;
                boolean replace = cr != null && cr.resolve(app.label, rel, app.isDir);
                JSONObject d = new JSONObject();
                d.put("decision", replace ? "replace" : "skip");
                Proto.sendLine(out, d);
                s.setSoTimeout(0);
                line = Proto.readLine(in);
                if (line == null) return fail("接收端无响应");
                rep = new JSONObject(line);
                if (rep.has("error")) return fail(rep.optString("error"));
                if (rep.optBoolean("skipped")) {
                    Result sr = new Result();
                    sr.ok = true;
                    sr.verified = false;
                    sr.msg = "已跳过";
                    sr.bytes = 0;
                    return sr;
                }
            }
            if (!rep.optBoolean("ready")) return fail("接收端未就绪");
            boolean riskyFile = rep.optBoolean("risky", false);
            if (riskyFile) markLaneRisky(lane);

            s.setSoTimeout(0);
            String cmd = "tar -cf - -C /data/media/0 " + shq("./" + rel);
            Process tp = Root.start(cmd);
            activeProcs.add(tp);
            ByteArrayOutputStream te = new ByteArrayOutputStream();
            Thread et = Root.drain(tp.getErrorStream(), te, 16384);
            long st = System.currentTimeMillis();
            long lastT = 0;
            long sent = 0;
            MessageDigest dig = MessageDigest.getInstance("MD5");
            byte[] buf = new byte[262144];
            int n;
            InputStream ts = tp.getInputStream();
            try {
                while ((n = ts.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    dig.update(buf, 0, n);
                    sent += n;
                    long now = System.currentTimeMillis();
                    if (now - lastT >= 250) {
                        lastT = now;
                        double spd = sent / 1048576.0 / Math.max((now - st) / 1000.0, 0.05);
                        reportTar(app.pkg, app.label, sent, est, spd);
                    }
                }
                out.flush();
            } catch (IOException ioe) {
                try {
                    tp.destroy();
                } catch (Exception ignored) {
                }
                throw new IOException("发送中断：" + ioe.getMessage());
            }
            String md5 = hex(dig.digest());
            et.join(3000);
            int trc = tp.waitFor();
            activeProcs.remove(tp);
            String terr = new String(te.toByteArray(), "UTF-8").trim();
            if (trc != 0 && trc != 1) return fail("发送端 tar rc=" + trc + " " + Proto.tail(terr, 100));
            try {
                s.shutdownOutput();
            } catch (Exception ignored) {
            }
            s.setSoTimeout(1800000);
            line = Proto.readLine(in);
            if (line == null) return fail("接收端未返回结果");
            JSONObject res = new JSONObject(line);
            if (!res.optBoolean("ok")) return fail("接收端：" + errText(res));
            boolean md5ok = res.optBoolean("md5ok", false) && md5.equalsIgnoreCase(res.optString("md5", ""));
            if (!md5ok) return fail("MD5 校验不一致");
            if (!connected || ctrl == null) return fail("握手已断开");
            Result r = new Result();
            r.ok = true;
            r.verified = true;
            r.risky = riskyFile;
            r.bytes = res.optLong("bytes", 0);
            r.msg = Proto.fmt(r.bytes) + " · MD5一致";
            if (trc == 1 && terr.length() > 0) r.msg += " · tar:" + Proto.tail(terr, 60);
            return r;
        } finally {
            activeSockets.remove(s);
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void sendMd5(String pkg, String kind, String md5, long bytes) {
        try {
            JSONObject o = new JSONObject();
            o.put("cmd", "md5");
            o.put("pkg", pkg);
            o.put("kind", kind);
            o.put("md5", md5);
            o.put("bytes", bytes);
            sendCtrl(o.toString());
        } catch (Exception ignored) {
        }
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) {
            sb.append(Character.forDigit((x >> 4) & 0xf, 16));
            sb.append(Character.forDigit(x & 0xf, 16));
        }
        return sb.toString();
    }

    private static Result fail(String msg) {
        Result r = new Result();
        r.ok = false;
        r.msg = msg;
        return r;
    }

    private static long parseLong(String s, long def) {
        try {
            return Long.parseLong(s.trim().split("\\s+")[0]);
        } catch (Exception e) {
            return def;
        }
    }

    private static String errText(JSONObject res) {
        if (res.has("error") && !res.optString("error").isEmpty()) return res.optString("error");
        return res.optString("msg", "失败");
    }

    private String buildTar(String pkg, List<String> paths, boolean libExcl) {
        // 只排除各数据根目录下一层的 cache / code_cache，避免把 cso/.../cache 这类用户数据也排掉导致悬空符号链接
        StringBuilder sb = new StringBuilder("tar -cf -");
        for (String p : paths) {
            sb.append(" --exclude=").append(p).append("/cache --exclude=").append(p).append("/code_cache");
        }
        if (libExcl) sb.append(" --exclude=data/").append(pkg).append("/lib");
        sb.append(" -C /data");
        for (String p : paths) sb.append(" ").append(p);
        return sb.toString();
    }

    private List<String> discoverPaths(String pkg) {
        String cmd = "for rel in data/" + pkg + " user_de/0/" + pkg + " media/0/Android/data/" + pkg
                + " media/0/Android/media/" + pkg + " media/0/Android/obb/" + pkg
                + "; do [ -e /data/$rel ] && echo \"P $rel\"; done; echo END";
        for (int attempt = 0; attempt < 4; attempt++) {
            Root.Res r = Root.exec(cmd, 60);
            List<String> out = new ArrayList<>();
            for (String l : r.out.split("\n")) {
                l = l.trim();
                if (l.startsWith("P ")) out.add(l.substring(2).trim());
            }
            if (!out.isEmpty() || (r.out.contains("END") && r.ok())) return out;
            try {
                Thread.sleep(1500);
            } catch (InterruptedException ignored) {
            }
        }
        return new ArrayList<>();
    }

    private long countEntries(List<String> paths, boolean libExcl) {
        StringBuilder roots = new StringBuilder();
        for (String p : paths) roots.append("/data/").append(p).append(" ");
        String cmd = "find " + roots + "\\( -name cache -o -name code_cache \\) -prune -o -print | wc -l";
        Root.Res r = Root.exec(cmd, 900);
        long n = parseLong(r.out, -1);
        if (n > 0 && libExcl) n -= 1;
        return n;
    }
}

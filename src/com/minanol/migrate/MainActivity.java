package com.minanol.migrate;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.LayoutInflater;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public class MainActivity extends Activity {

    private static final int SCREEN_HOME = 0, SCREEN_SENDER = 1, SCREEN_RECEIVER = 2, SCREEN_FILES = 3;
    private static final int LIST = 0, RUNNING = 1, FINISHED = 2;

    private static final int SORT_ALPHA = 0, SORT_SIZE = 1, SORT_TYPE = 2, SORT_TIME = 3;
    private static final Collator COLL = Collator.getInstance(Locale.CHINA);

    private final Handler ui = new Handler(Looper.getMainLooper());
    private int screen = SCREEN_HOME;
    private int sortMode = SORT_SIZE;
    private boolean presetFilter = true; // 默认排除预置应用
    private SharedPreferences prefs;

    // ---------------- sender state
    private SenderEngine senderEngine;
    private boolean senderConnected = false;
    private int senderState = LIST;
    private final List<AppInfo> apps = new ArrayList<>();
    private final Map<String, Row> rows = new LinkedHashMap<>();
    private TextView sStatus, sSel, sOverall, sActive, sLog;
    private TextView sTopDot, sSortAlpha, sSortSize, sPresetBtn;
    private TextView sNetState, sNetBtn;
    private ProgressBar sBar;
    private ScrollView sLogScroll, sListScroll;
    private LinearLayout sListBox, sListHeader, sProgressPanel;
    private Button sStart;
    private final List<String> sLogLines = new ArrayList<>();

    // ---------------- receiver state
    private ReceiverEngine receiverEngine;
    private TextView rStatus, rOverall, rActive, rLog, rResult;
    private TextView rTopDot;
    private TextView rNetState, rNetBtn;
    private ScrollView rLogScroll;
    private final List<String> rLogLines = new ArrayList<>();

    private static class Row {
        AppInfo info;
        TextView name, sub, tag;
        CheckBox check, checkData;
        ImageView icon;
    }

    // ---------------- files state
    private String curDir = "";
    private int fileSortMode = SORT_ALPHA;
    private final List<FileItem> fileItems = new ArrayList<>();
    private final Map<String, FileItem> fileSel = new LinkedHashMap<>();
    private final Map<String, View> fileRows = new LinkedHashMap<>();
    private final Map<String, Long> dirSizeCache = new HashMap<>();
    private TextView fPath, fClear, fSortAlpha, fSortSize, fSortType, fSortTime;
    private LinearLayout fPathBar, fFileHeader;

    private static class FileItem {
        String relPath, name;
        boolean isDir;
        long size = -1; // 字节；文件夹统计中为 -1
        long mtime = 0; // 修改时间（秒）
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("migrate_state", MODE_PRIVATE);
        // 和视频 App 一样：只要这个界面在前台就强制保持屏幕常亮
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        requestNotificationPermission();
        showHome();
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 101);
                }
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    @Override
    protected void onDestroy() {
        // 界面被销毁（如从最近任务划掉）时不中断后台传输/热点，只解除界面回调，重新打开后再挂回来
        for (ConflictReq r : conflictQueue) r.latch.countDown();
        conflictQueue.clear();
        if (conflictCur != null) {
            conflictCur.ans[0] = false;
            conflictCur.latch.countDown();
            conflictCur = null;
        }
        if (conflictDialog != null) {
            try {
                conflictDialog.dismiss();
            } catch (Exception ignored) {
            }
            conflictDialog = null;
        }
        if (senderEngine != null) senderEngine.setListener(null);
        if (receiverEngine != null) receiverEngine.setListener(null);
        if (Hub.net != null) Hub.net.setListener(null);
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (screen == SCREEN_FILES) {
            showSender();
        } else if (screen != SCREEN_HOME) {
            goHome();
        } else {
            super.onBackPressed();
        }
    }

    private void goHome() {
        if (senderEngine != null) {
            senderEngine.stop();
            senderEngine = null;
        }
        if (receiverEngine != null) {
            receiverEngine.stop();
            receiverEngine = null;
        }
        if (Hub.net != null) {
            Hub.net.stop();
            Hub.net = null;
        }
        Hub.sender = null;
        Hub.receiver = null;
        Hub.senderFileMode = false;
        KeepAlive.stop(this);
        showHome();
    }

    // ================================================================== 网络方式（谁开热点）
    private boolean modeAp(int which) {
        if (which == SCREEN_RECEIVER) return prefs.getBoolean("hotspot_receiver", true); // 默认接收端开热点
        return prefs.getBoolean("hotspot_sender", false); // 默认发送端连 WiFi
    }

    private boolean onSenderUi(int which) {
        if (which == SCREEN_SENDER) return screen == SCREEN_SENDER || screen == SCREEN_FILES;
        return screen == which;
    }

    private void updateNetButtons() {
        boolean sAp = modeAp(SCREEN_SENDER), rAp = modeAp(SCREEN_RECEIVER);
        if (sNetBtn != null && (screen == SCREEN_SENDER || screen == SCREEN_FILES)) {
            sNetBtn.setText(sAp ? "改由对方开热点" : "改由本机开热点");
        }
        if (rNetBtn != null && screen == SCREEN_RECEIVER) {
            rNetBtn.setText(rAp ? "改由对方开热点" : "改由本机开热点");
        }
    }

    private void onNetToggle(final int which) {
        if (which == SCREEN_SENDER && senderEngine != null && senderEngine.isTransferring()) {
            Toast.makeText(this, "传输中不能切换", Toast.LENGTH_SHORT).show();
            return;
        }
        if (which == SCREEN_RECEIVER && receiverEngine != null && receiverEngine.isTransferring()) {
            Toast.makeText(this, "传输中不能切换", Toast.LENGTH_SHORT).show();
            return;
        }
        boolean cur = modeAp(which);
        prefs.edit().putBoolean(which == SCREEN_RECEIVER ? "hotspot_receiver" : "hotspot_sender", !cur).apply();
        updateNetButtons();
        if (Hub.net != null) {
            Hub.net.setMode(modeAp(which));
        }
    }

    private void bindNetBar(int which) {
        TextView state = findViewById(R.id.netState);
        TextView btn = findViewById(R.id.btnNetMode);
        if (which == SCREEN_SENDER) {
            sNetState = state;
            sNetBtn = btn;
        } else {
            rNetState = state;
            rNetBtn = btn;
        }
        btn.setOnClickListener(v -> onNetToggle(which));
        updateNetButtons();
    }

    private NetAgent.Listener makeNetListener(final int which) {
        return new NetAgent.Listener() {
            @Override
            public void onNetState(String text, boolean ready) {
                if (!onSenderUi(which)) return;
                TextView tv = (which == SCREEN_SENDER) ? sNetState : rNetState;
                if (tv != null) tv.setText(text);
                updateNetButtons();
            }

            @Override
            public void onLog(String line) {
                if (!onSenderUi(which)) return;
                if (which == SCREEN_SENDER) {
                    if (sLog != null) appendLog(sLogLines, sLog, sLogScroll, "[网络] " + line);
                } else {
                    if (rLog != null) appendLog(rLogLines, rLog, rLogScroll, "[网络] " + line);
                }
            }
        };
    }

    // ================================================================== HOME
    private void showHome() {
        // 后台还有传输在跑：直接回到对应的传输界面
        if (Hub.sender != null) {
            if (Hub.senderFileMode) showFiles();
            else showSender();
            return;
        }
        if (Hub.receiver != null) {
            showReceiver();
            return;
        }
        if (Hub.net == null) NetAgent.recoverStale(this);
        screen = SCREEN_HOME;
        sNetState = null;
        sNetBtn = null;
        rNetState = null;
        rNetBtn = null;
        sPresetBtn = null;
        sLog = null;
        rLog = null;
        rResult = null;
        sListBox = null;
        sListHeader = null;
        sSortAlpha = null;
        sSortSize = null;
        fPath = null;
        fClear = null;
        fPathBar = null;
        fFileHeader = null;
        setContentView(R.layout.activity_home);
        final TextView rootDot = findViewById(R.id.rootDot);
        final TextView rootStatus = findViewById(R.id.rootStatus);
        checkRoot(rootDot, rootStatus);
        rootStatus.setOnClickListener(v -> checkRoot(rootDot, rootStatus));
        findViewById(R.id.cardSender).setOnClickListener(v -> {
            if (!rootOk) {
                Toast.makeText(this, "请先授予 Root 权限", Toast.LENGTH_SHORT).show();
                checkRoot(rootDot, rootStatus);
                return;
            }
            showSender();
        });
        findViewById(R.id.cardReceiver).setOnClickListener(v -> {
            if (!rootOk) {
                Toast.makeText(this, "请先授予 Root 权限", Toast.LENGTH_SHORT).show();
                checkRoot(rootDot, rootStatus);
                return;
            }
            showReceiver();
        });
    }

    // ================================================================== 同名冲突弹窗（跳过 / 替换）
    private static class ConflictReq {
        String label, path;
        boolean isDir;
        final boolean[] ans = new boolean[]{false};
        final CountDownLatch latch = new CountDownLatch(1);
    }

    private final List<ConflictReq> conflictQueue = new ArrayList<>();
    private ConflictReq conflictCur;
    private AlertDialog conflictDialog;

    private SenderEngine.ConflictResolver makeConflictResolver() {
        return (label, path, isDir) -> {
            final ConflictReq r = new ConflictReq();
            r.label = label;
            r.path = path;
            r.isDir = isDir;
            ui.post(() -> {
                if (isFinishing() || isDestroyed()) {
                    r.latch.countDown();
                    return;
                }
                conflictQueue.add(r);
                showNextConflict();
            });
            try {
                if (!r.latch.await(300, TimeUnit.SECONDS)) return false;
            } catch (InterruptedException e) {
                return false;
            }
            return r.ans[0];
        };
    }

    private void showNextConflict() {
        if (conflictCur != null || conflictQueue.isEmpty()) return;
        final ConflictReq r = conflictQueue.remove(0);
        conflictCur = r;
        conflictDialog = new AlertDialog.Builder(this)
                .setTitle(r.isDir ? "已有同名文件夹" : "已有同名文件")
                .setMessage("新设备上已有「" + r.label + "」，跳过还是替换？")
                .setPositiveButton("替换", (d, w) -> finishConflict(r, true))
                .setNegativeButton("跳过", (d, w) -> finishConflict(r, false))
                .setCancelable(false)
                .show();
    }

    private void finishConflict(ConflictReq r, boolean replace) {
        if (r != conflictCur) return;
        r.ans[0] = replace;
        r.latch.countDown();
        conflictCur = null;
        conflictDialog = null;
        ui.post(this::showNextConflict);
    }

    private volatile boolean rootOk = false;

    private void checkRoot(final TextView dot, final TextView status) {
        status.setText("检查 Root 权限…");
        dot.getBackground().mutate().setTint(0xFF808080);
        new Thread(() -> {
            Root.Res r = Root.exec("id", 60);
            final boolean ok = r.out.contains("uid=0");
            rootOk = ok;
            ui.post(() -> {
                if (screen != SCREEN_HOME) return;
                if (ok) {
                    dot.getBackground().mutate().setTint(0xFF34D399);
                    status.setText("已获得 Root 权限");
                } else {
                    dot.getBackground().mutate().setTint(0xFFF87171);
                    status.setText("未获得 Root 权限 · 点此重试");
                }
            });
        }, "root-check").start();
    }

    // ================================================================== SENDER
    private void showSender() {
        screen = SCREEN_SENDER;
        Hub.senderFileMode = false;
        senderConnected = false;
        apps.clear();
        rows.clear();
        sLogLines.clear();
        setContentView(R.layout.activity_sender);
        bindSenderViews();
        bindNetBar(SCREEN_SENDER);

        final SenderEngine[] ref = new SenderEngine[1];
        final SenderEngine.Listener l = new SenderEngine.Listener() {
            @Override
            public void onControlState(String text, boolean connected) {
                if (senderEngine != ref[0] || ref[0] == null) return;
                senderConnected = connected;
                sStatus.setText(text);
                sTopDot.getBackground().mutate().setTint(connected ? 0xFF34D399 : 0xFFFBBF24);
                updateSel();
            }

            @Override
            public void onAppState(String pkg, String label, int state, String msg) {
            }

            @Override
            public void onProgress(String overallLine, String[] activeLines, int pct) {
                if (senderEngine != ref[0] || ref[0] == null) return;
                sOverall.setText(overallLine);
                sBar.setProgress(Math.max(0, Math.min(100, pct)));
                if (activeLines == null || activeLines.length == 0) {
                    sActive.setText("");
                } else {
                    StringBuilder sb = new StringBuilder();
                    for (String a : activeLines) {
                        if (sb.length() > 0) sb.append("\n");
                        sb.append(a);
                    }
                    sActive.setText(sb.toString());
                }
            }

            @Override
            public void onLog(String line) {
                if (senderEngine != ref[0] || ref[0] == null) return;
                appendLog(sLogLines, sLog, sLogScroll, line);
            }

            @Override
            public void onAllDone(String summary, int ok, int fail) {
                if (senderEngine != ref[0] || ref[0] == null) return;
                senderState = FINISHED;
                sStart.setText("返回列表");
                sStart.setEnabled(true);
            }
        };

        final boolean fresh = Hub.sender == null;
        final SenderEngine eng;
        if (fresh) {
            eng = new SenderEngine(this, l);
            Hub.sender = eng;
        } else {
            eng = Hub.sender;
        }
        ref[0] = eng;
        senderEngine = eng;
        eng.setConflictResolver(makeConflictResolver());
        senderConnected = eng.isConnected();

        // 网络管理：默认发送端连接接收端的热点（打开 WiFi 搜索 Kuaichuan）
        if (Hub.net == null) {
            Hub.net = new NetAgent(this, makeNetListener(SCREEN_SENDER));
            Hub.net.start(modeAp(SCREEN_SENDER));
        } else {
            Hub.net.setListener(makeNetListener(SCREEN_SENDER));
        }

        if (fresh) {
            senderState = LIST;
            eng.start();
            sStatus.setText("等待新设备连接…");
            sTopDot.getBackground().mutate().setTint(0xFFFBBF24);
            KeepAlive.start(this, "白驹换机 · 发送端", "正在准备网络…");
            updateSel();
            loadApps(eng);
        } else {
            // 界面重建：挂回仍在运行的后台会话
            Hub.net.resync();
            senderState = eng.isTransferring() ? RUNNING : (eng.isFinished() ? FINISHED : LIST);
            sTopDot.getBackground().mutate().setTint(senderConnected ? 0xFF34D399 : 0xFFFBBF24);
            if (senderState == RUNNING) {
                sListScroll.setVisibility(View.GONE);
                sListHeader.setVisibility(View.GONE);
                sProgressPanel.setVisibility(View.VISIBLE);
                sStart.setText("传输中…");
                sStart.setEnabled(false);
                sOverall.setText("恢复中…");
            } else if (senderState == FINISHED) {
                sListScroll.setVisibility(View.GONE);
                sListHeader.setVisibility(View.GONE);
                sProgressPanel.setVisibility(View.VISIBLE);
                sStart.setText("返回列表");
                sStart.setEnabled(true);
            } else {
                sStatus.setText(senderConnected ? "已连接 · 可以开始传输" : "等待新设备连接…");
                sStart.setText("开始传输");
                loadApps(eng);
            }
            eng.setListener(l);
            eng.resync();
        }
    }

    private void bindSenderViews() {
        sStatus = findViewById(R.id.statusText);
        sTopDot = findViewById(R.id.statusDot);
        sSel = findViewById(R.id.selText);
        sOverall = findViewById(R.id.overallText);
        sActive = findViewById(R.id.activeText);
        sLog = findViewById(R.id.logText);
        sBar = findViewById(R.id.overallBar);
        sLogScroll = findViewById(R.id.logScroll);
        sListScroll = findViewById(R.id.listScroll);
        sListBox = findViewById(R.id.listBox);
        sListHeader = findViewById(R.id.listHeader);
        sProgressPanel = findViewById(R.id.progressPanel);
        sStart = findViewById(R.id.btnStart);
        sSortAlpha = findViewById(R.id.btnSortAlpha);
        sSortSize = findViewById(R.id.btnSortSize);
        sPresetBtn = findViewById(R.id.btnPreset);
        fSortAlpha = null;
        fSortSize = null;
        TextView tabApps = findViewById(R.id.btnApps);
        TextView tabFiles = findViewById(R.id.btnFiles);
        styleChip(tabApps, true, 0xFF34D399);
        styleChip(tabFiles, false, 0xFF34D399);
        tabApps.setOnClickListener(v -> {
        });
        tabFiles.setOnClickListener(v -> {
            if (senderState == RUNNING) {
                Toast.makeText(this, "传输中不能切换", Toast.LENGTH_SHORT).show();
                return;
            }
            showFiles();
        });
        sSortAlpha.setOnClickListener(v -> setSortMode(SORT_ALPHA));
        sSortSize.setOnClickListener(v -> setSortMode(SORT_SIZE));
        sPresetBtn.setOnClickListener(v -> {
            presetFilter = !presetFilter;
            if (presetFilter) {
                for (AppInfo a : apps) {
                    if (a.preset) {
                        a.checked = false;
                        a.withData = false;
                    }
                }
            }
            rebuildList();
            updatePresetButton();
            updateSel();
        });
        findViewById(R.id.btnBack).setOnClickListener(v -> goHome());
        findViewById(R.id.btnAll).setOnClickListener(v -> {
            for (AppInfo a : apps) {
                if (presetFilter && a.preset) continue;
                a.checked = true;
            }
            refreshChecks();
        });
        findViewById(R.id.btnNone).setOnClickListener(v -> {
            for (AppInfo a : apps) {
                a.checked = false;
                a.withData = false;
            }
            refreshChecks();
        });
        findViewById(R.id.btnUnfinished).setOnClickListener(v -> {
            for (AppInfo a : apps) {
                if (presetFilter && a.preset) continue;
                a.checked = !a.migrated && !a.preset && !offByDefault(a.pkg);
                if (!a.checked) a.withData = false;
            }
            refreshChecks();
        });
        updateUnfinishedBtn();
        sStart.setOnClickListener(v -> {
            if (senderState == LIST) {
                startTransfer();
            } else if (senderState == FINISHED) {
                backToList();
            }
        });
        updateSortButtons();
        updatePresetButton();
    }

    /** 本次开启后至少有一个应用完成传输并恢复，才显示「仅未完成」 */
    private void updateUnfinishedBtn() {
        if (sListHeader == null) return;
        View b = findViewById(R.id.btnUnfinished);
        if (b != null) b.setVisibility(SenderEngine.hasSessionVerified() ? View.VISIBLE : View.GONE);
    }

    private void updateSortButtons() {
        if (sSortAlpha == null) return;
        styleChip(sSortAlpha, sortMode == SORT_ALPHA, 0xFF34D399);
        styleChip(sSortSize, sortMode == SORT_SIZE, 0xFF34D399);
    }

    private void updatePresetButton() {
        if (sPresetBtn == null) return;
        sPresetBtn.setText(presetFilter ? "预置应用：隐藏" : "预置应用：显示");
        styleChip(sPresetBtn, presetFilter, 0xFF34D399);
    }

    private void styleChip(TextView tv, boolean on, int onColor) {
        if (on) {
            tv.setBackgroundResource(R.drawable.bg_chip);
            tv.setTextColor(onColor);
        } else {
            tv.setBackground(null);
            tv.setTextColor(0xFF8B95A8);
        }
    }

    private void setSortMode(int m) {
        if (sortMode == m) return;
        sortMode = m;
        sortApps(apps);
        rebuildList();
        updateSortButtons();
    }

    private void refreshChecks() {
        for (Row r : rows.values()) {
            boolean on = r.info.checked;
            r.check.setChecked(on);
            r.checkData.setEnabled(on);
            r.checkData.setAlpha(on ? 1f : 0.35f);
            r.checkData.setChecked(on && r.info.withData);
        }
        updateSel();
    }

    private void updateSel() {
        if (sSel == null || screen != SCREEN_SENDER) return;
        if (senderState != LIST) return;
        int n = 0, visible = 0, nd = 0;
        long kb = 0;
        for (AppInfo a : apps) {
            if (presetFilter && a.preset) continue;
            visible++;
            if (a.checked) {
                n++;
                if (a.withData) {
                    nd++;
                    if (a.sizeKb > 0) kb += a.sizeKb;
                }
            }
        }
        String head;
        if (visible == 0) {
            head = "没有可传的应用";
        } else if (n == 0) {
            head = "选要传的应用";
        } else {
            head = "已选 " + n + " 个" + (nd > 0 ? " · 数据 " + Proto.fmt(kb * 1024) : " · 仅应用");
        }
        if (!senderConnected) head += "\n等待新设备连接…";
        sSel.setText(head);
        sStart.setEnabled(senderConnected && n > 0 && senderState == LIST);
    }

    // ---------------- 应用列表加载
    private void loadApps(final SenderEngine eng) {
        new Thread(() -> {
            // 一次拿全：第三方包、系统包（预置应用）、以及每个包的安装路径（判断是否在系统分区）
            Root.Res r = Root.exec("pm list packages -3; echo '@@S'; pm list packages -s; echo '@@F'; pm list packages -f", 90);
            Set<String> third = new HashSet<>();
            Set<String> sys = new HashSet<>();
            Map<String, String> pathMap = new HashMap<>();
            int section = 0;
            for (String raw : r.out.split("\n")) {
                String line = raw.trim();
                if (line.equals("@@S")) {
                    section = 1;
                    continue;
                }
                if (line.equals("@@F")) {
                    section = 2;
                    continue;
                }
                if (!line.startsWith("package:")) continue;
                if (section == 0) {
                    third.add(line.substring(8).trim());
                } else if (section == 1) {
                    sys.add(line.substring(8).trim());
                } else {
                    String body = line.substring(8);
                    int eq = body.lastIndexOf('=');
                    if (eq > 0) {
                        pathMap.put(body.substring(eq + 1).trim(), body.substring(0, eq).trim());
                    }
                }
            }
            final List<AppInfo> list = new ArrayList<>();
            PackageManager pm = getPackageManager();
            Drawable defIcon = pm.getDefaultActivityIcon();
            for (String pkg : third) {
                if (pkg.isEmpty() || !pkg.matches("[A-Za-z0-9_.]+")) continue;
                if (isToolOrRootPkg(pkg)) continue;
                AppInfo a = new AppInfo();
                a.pkg = pkg;
                a.label = pkg;
                a.icon = defIcon;
                try {
                    ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                    CharSequence lb = ai.loadLabel(pm);
                    if (lb != null && lb.length() > 0) a.label = lb.toString();
                    Drawable ic = ai.loadIcon(pm);
                    if (ic != null) a.icon = ic;
                } catch (Exception ignored) {
                }
                a.preset = isPresetPkg(pkg, sys.contains(pkg), pathMap.get(pkg));
                a.done = eng.isVerified(pkg);
                a.migrated = eng.isDone(pkg);
                a.checked = !a.migrated && !a.preset && !offByDefault(pkg);
                a.withData = false; // 默认只勾应用，数据需手动勾选
                list.add(a);
            }
            ui.post(() -> {
                if (screen != SCREEN_SENDER || senderEngine != eng) return;
                apps.clear();
                apps.addAll(list);
                sortApps(apps);
                rebuildList();
                updateSel();
            });
            if (list.isEmpty()) return;
            // 分批统计安装包大小和数据大小（root：stat + du）
            List<List<AppInfo>> chunks = new ArrayList<>();
            for (int i = 0; i < list.size(); i += 6) {
                chunks.add(list.subList(i, Math.min(list.size(), i + 6)));
            }
            for (List<AppInfo> chunk : chunks) {
                if (screen != SCREEN_SENDER || senderEngine != eng) return;
                StringBuilder cmd = new StringBuilder();
                for (AppInfo a : chunk) {
                    String p = a.pkg;
                    String ap = pathMap.get(p);
                    if (ap != null && ap.matches("[A-Za-z0-9_./+=~-]+")) {
                        cmd.append("a=0; for f in \"$(dirname '").append(ap)
                                .append("')\"/*.apk; do [ -f \"$f\" ] && a=$((a+$(stat -c %s \"$f\" 2>/dev/null || echo 0))); done; echo \"A ")
                                .append(p).append(" $a\"; ");
                    }
                    cmd.append("s=$(du -sk /data/data/").append(p).append(" /data/user_de/0/").append(p)
                            .append(" /data/media/0/Android/data/").append(p).append(" /data/media/0/Android/media/").append(p)
                            .append(" /data/media/0/Android/obb/").append(p)
                            .append(" 2>/dev/null | awk '{s+=$1} END{print s+0}'); echo \"S ").append(p).append(" $s\"; ");
                }
                Root.Res dr = Root.exec(cmd.toString(), 900);
                for (String line : dr.out.split("\n")) {
                    String[] f = line.trim().split("\\s+");
                    if (f.length == 3 && ("S".equals(f[0]) || "A".equals(f[0]))) {
                        long val = 0;
                        try {
                            val = Long.parseLong(f[2]);
                        } catch (Exception ignored) {
                        }
                        for (AppInfo a : chunk) {
                            if (a.pkg.equals(f[1])) {
                                if ("S".equals(f[0])) {
                                    a.sizeKb = val;
                                    a.hasData = val > 0;
                                } else {
                                    a.apkBytes = val;
                                }
                            }
                        }
                    }
                }
                for (AppInfo a : chunk) {
                    if (a.apkBytes < 0) a.apkBytes = -2; // 找不到安装包路径：大小未知
                    if (a.sizeKb < 0) a.sizeKb = 0;
                }
                final List<AppInfo> doneChunk = chunk;
                ui.post(() -> {
                    if (screen != SCREEN_SENDER || senderEngine != eng) return;
                    for (AppInfo a : doneChunk) {
                        Row row = rows.get(a.pkg);
                        if (row != null) updateRowSub(row);
                    }
                    updateSel();
                });
            }
            ui.post(() -> {
                if (screen != SCREEN_SENDER || senderEngine != eng) return;
                sortApps(apps);
                rebuildList();
                updateSel();
            });
        }, "load-apps").start();
    }

    /** 系统分区（预置应用所在分区）：/system /system_ext /product /vendor /odm /oem /apex 等 */
    private static boolean isSystemPartitionPath(String path) {
        if (path == null || path.isEmpty()) return false;
        String p = path.startsWith("/") ? path : "/" + path;
        return p.startsWith("/system/") || p.startsWith("/system_ext/") || p.startsWith("/product/")
                || p.startsWith("/vendor/") || p.startsWith("/odm/") || p.startsWith("/oem/")
                || p.startsWith("/prism/") || p.startsWith("/optics/") || p.startsWith("/my_")
                || p.startsWith("/preload/") || p.startsWith("/apex/") || p.startsWith("/cust/");
    }

    /** 小米/vivo/OPPO/荣耀等厂商预装或推广应用常见的包名前缀（跨品牌排除） */
    private static final String[] OEM_PRESET_PREFIXES = {
            "com.miui.", "com.xiaomi.", "com.mi.", "com.redmi.",
            "com.vivo.", "com.iqoo.", "com.bbk.", "com.vivo.easyshare",
            "com.oppo.", "com.coloros.", "com.oplus.", "com.heytap.", "com.oneplus.", "com.realme.",
            "com.huawei.", "com.hihonor.", "com.samsung.", "com.sec.",
            "com.lenovo.", "com.zui.", "com.motorola.", "com.meizu.", "com.nubia.", "com.smartisan.",
            "com.duokan.", "com.mipay.", "com.mfashiongallery.",
            "com.iflytek.inputmethod.", "com.baidu.input",
            "com.android.", "com.hyper.", "com.qualcomm.", "com.mediatek."
    };

    private static boolean isOemPresetPkg(String pkg) {
        for (String p : OEM_PRESET_PREFIXES) {
            if (pkg.startsWith(p)) return true;
        }
        return false;
    }

    /** 是否算预置应用：在系统分区里（系统包列表 / APK 位于系统分区）或厂商预装自家应用 */
    private static boolean isPresetPkg(String pkg, boolean inSystemList, String path) {
        return inSystemList || isSystemPartitionPath(path) || isOemPresetPkg(pkg);
    }

    private static boolean isToolOrRootPkg(String pkg) {
        return pkg.equals("com.minanol.migrate") || pkg.equals("com.sukisu.nova")
                || pkg.equals("me.weishu.kernelsu") || pkg.equals("com.topjohnwu.magisk");
    }

    /** 默认不勾选：王者荣耀、本工具/Root 管理器 */
    private static boolean offByDefault(String pkg) {
        return pkg.equals("com.tencent.tmgp.sgame") || isToolOrRootPkg(pkg);
    }

    /** 两种排序：按名称拼音首字母 / 按占用大小（从大到小） */
    private void sortApps(List<AppInfo> list) {
        final int mode = sortMode;
        Collections.sort(list, new Comparator<AppInfo>() {
            @Override
            public int compare(AppInfo a, AppInfo b) {
                if (mode == SORT_ALPHA) {
                    int c = COLL.compare(a.label, b.label);
                    return c != 0 ? c : a.pkg.compareTo(b.pkg);
                }
                long sa = appTotalBytes(a);
                long sb = appTotalBytes(b);
                if (sa != sb) return sb > sa ? 1 : -1;
                int c = COLL.compare(a.label, b.label);
                return c != 0 ? c : a.pkg.compareTo(b.pkg);
            }
        });
    }

    private static long appTotalBytes(AppInfo a) {
        return (a.sizeKb > 0 ? a.sizeKb * 1024L : 0) + (a.apkBytes > 0 ? a.apkBytes : 0);
    }

    private void rebuildList() {
        if (sListBox == null) return;
        sListBox.removeAllViews();
        rows.clear();
        LayoutInflater inf = LayoutInflater.from(this);
        for (AppInfo a : apps) {
            if (presetFilter && a.preset) continue;
            View v = inf.inflate(R.layout.item_app, sListBox, false);
            Row r = new Row();
            r.info = a;
            r.icon = v.findViewById(R.id.icon);
            r.name = v.findViewById(R.id.name);
            r.sub = v.findViewById(R.id.sub);
            r.tag = v.findViewById(R.id.tag);
            r.check = v.findViewById(R.id.checkApp);
            r.checkData = v.findViewById(R.id.checkData);
            r.icon.setImageDrawable(a.icon);
            r.name.setText(a.label);
            r.tag.setVisibility(a.done ? View.VISIBLE : View.GONE);
            refreshRow(r);
            updateRowSub(r);
            final AppInfo fa = a;
            v.setOnClickListener(view -> {
                fa.checked = !fa.checked;
                if (!fa.checked) fa.withData = false;
                refreshRow(r);
                updateSel();
            });
            r.checkData.setOnClickListener(view -> {
                if (!fa.checked) return;
                fa.withData = !fa.withData;
                refreshRow(r);
                updateSel();
            });
            rows.put(a.pkg, r);
            sListBox.addView(v);
        }
    }

    private void refreshRow(Row r) {
        boolean on = r.info.checked;
        r.check.setChecked(on);
        r.checkData.setEnabled(on);
        r.checkData.setAlpha(on ? 1f : 0.35f);
        r.checkData.setChecked(on && r.info.withData);
    }

    private void updateRowSub(Row r) {
        AppInfo a = r.info;
        if (a.apkBytes == -1 || a.sizeKb < 0) {
            r.sub.setText("计算大小中…");
            return;
        }
        String apkTxt = a.apkBytes >= 0 ? Proto.fmt(a.apkBytes) : "未知";
        String dataTxt = a.sizeKb > 0 ? Proto.fmt(a.sizeKb * 1024) : "无";
        String extra = a.preset ? " · 预置" : (offByDefault(a.pkg) ? " · 默认不选" : "");
        r.sub.setText("应用 " + apkTxt + " · 数据 " + dataTxt + extra);
    }

    private void startTransfer() {
        List<AppInfo> sel = new ArrayList<>();
        for (AppInfo a : apps) {
            if (a.checked && !(presetFilter && a.preset)) sel.add(a);
        }
        if (sel.isEmpty()) {
            Toast.makeText(this, "先选要传的应用", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!senderConnected) {
            Toast.makeText(this, "还没连上新设备", Toast.LENGTH_SHORT).show();
            return;
        }
        senderState = RUNNING;
        sListScroll.setVisibility(View.GONE);
        sListHeader.setVisibility(View.GONE);
        sProgressPanel.setVisibility(View.VISIBLE);
        sOverall.setText("准备传输 " + sel.size() + " 个应用…");
        sActive.setText("");
        sBar.setProgress(0);
        sStart.setText("传输中…");
        sStart.setEnabled(false);
        senderEngine.send(sel);
    }

    private void backToList() {
        senderState = LIST;
        sProgressPanel.setVisibility(View.GONE);
        sListScroll.setVisibility(View.VISIBLE);
        sListHeader.setVisibility(View.VISIBLE);
        sStart.setText("开始传输");
        updateUnfinishedBtn();
        for (AppInfo a : apps) {
            a.done = senderEngine != null && senderEngine.isVerified(a.pkg);
            a.migrated = senderEngine != null && senderEngine.isDone(a.pkg);
            a.checked = !a.migrated && !a.preset && !offByDefault(a.pkg);
            a.withData = false;
        }
        sortApps(apps);
        rebuildList();
        updateSel();
    }

    private void appendLog(List<String> buf, TextView tv, ScrollView sv, String line) {
        buf.add(line);
        while (buf.size() > 200) buf.remove(0);
        StringBuilder sb = new StringBuilder();
        for (String s : buf) {
            if (sb.length() > 0) sb.append("\n");
            sb.append(s);
        }
        tv.setText(sb.toString());
        sv.post(() -> sv.fullScroll(View.FOCUS_DOWN));
    }

    // ================================================================== FILES
    private static String shq(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static long parseLongSafe(String s) {
        try {
            return Long.parseLong(s.replaceAll("[^0-9]", ""));
        } catch (Exception e) {
            return 0;
        }
    }

    private void showFiles() {
        screen = SCREEN_FILES;
        Hub.senderFileMode = true;
        senderConnected = false;
        sLogLines.clear();
        fileSel.clear();
        curDir = "";
        fileItems.clear();
        setContentView(R.layout.activity_files);
        bindFileViews();
        bindNetBar(SCREEN_SENDER);

        final SenderEngine[] ref = new SenderEngine[1];
        final SenderEngine.Listener l = new SenderEngine.Listener() {
            @Override
            public void onControlState(String text, boolean connected) {
                if (senderEngine != ref[0] || ref[0] == null) return;
                senderConnected = connected;
                sStatus.setText(text);
                sTopDot.getBackground().mutate().setTint(connected ? 0xFF34D399 : 0xFFFBBF24);
                updateFileSel();
            }

            @Override
            public void onAppState(String pkg, String label, int state, String msg) {
            }

            @Override
            public void onProgress(String overallLine, String[] activeLines, int pct) {
                if (senderEngine != ref[0] || ref[0] == null) return;
                sOverall.setText(overallLine);
                sBar.setProgress(Math.max(0, Math.min(100, pct)));
                if (activeLines == null || activeLines.length == 0) {
                    sActive.setText("");
                } else {
                    StringBuilder sb = new StringBuilder();
                    for (String a : activeLines) {
                        if (sb.length() > 0) sb.append("\n");
                        sb.append(a);
                    }
                    sActive.setText(sb.toString());
                }
            }

            @Override
            public void onLog(String line) {
                if (senderEngine != ref[0] || ref[0] == null) return;
                appendLog(sLogLines, sLog, sLogScroll, line);
            }

            @Override
            public void onAllDone(String summary, int ok, int fail) {
                if (senderEngine != ref[0] || ref[0] == null) return;
                senderState = FINISHED;
                sStart.setText("返回列表");
                sStart.setEnabled(true);
            }
        };

        final boolean fresh = Hub.sender == null;
        final SenderEngine eng;
        if (fresh) {
            eng = new SenderEngine(this, l);
            Hub.sender = eng;
        } else {
            eng = Hub.sender;
        }
        ref[0] = eng;
        senderEngine = eng;
        eng.setConflictResolver(makeConflictResolver());
        senderConnected = eng.isConnected();

        if (Hub.net == null) {
            Hub.net = new NetAgent(this, makeNetListener(SCREEN_SENDER));
            Hub.net.start(modeAp(SCREEN_SENDER));
        } else {
            Hub.net.setListener(makeNetListener(SCREEN_SENDER));
        }

        if (fresh) {
            senderState = LIST;
            eng.start();
            sStatus.setText("等待新设备连接…");
            sTopDot.getBackground().mutate().setTint(0xFFFBBF24);
            KeepAlive.start(this, "白驹换机 · 文件传输", "正在准备网络…");
            updateFileSel();
            browseDir("");
        } else {
            Hub.net.resync();
            senderState = eng.isTransferring() ? RUNNING : LIST;
            sTopDot.getBackground().mutate().setTint(senderConnected ? 0xFF34D399 : 0xFFFBBF24);
            if (senderState == RUNNING) {
                showFileProgress(true);
                sStart.setText("传输中…");
                sStart.setEnabled(false);
                sOverall.setText("恢复中…");
            } else {
                sStatus.setText(senderConnected ? "已连接 · 可以开始传输" : "等待新设备连接…");
                sStart.setText("开始传输");
                browseDir(curDir);
            }
            eng.setListener(l);
            eng.resync();
        }
    }

    private void bindFileViews() {
        sStatus = findViewById(R.id.statusText);
        sTopDot = findViewById(R.id.statusDot);
        sSel = findViewById(R.id.selText);
        sOverall = findViewById(R.id.overallText);
        sActive = findViewById(R.id.activeText);
        sLog = findViewById(R.id.logText);
        sBar = findViewById(R.id.overallBar);
        sLogScroll = findViewById(R.id.logScroll);
        sListScroll = findViewById(R.id.listScroll);
        sListBox = findViewById(R.id.listBox);
        sProgressPanel = findViewById(R.id.progressPanel);
        sStart = findViewById(R.id.btnStart);
        sListHeader = null;
        sSortAlpha = null;
        sSortSize = null;
        sPresetBtn = null;
        fPath = findViewById(R.id.pathText);
        fPathBar = findViewById(R.id.pathBar);
        fFileHeader = findViewById(R.id.fileHeader);
        fClear = findViewById(R.id.btnClear);
        fSortAlpha = findViewById(R.id.btnSortAlpha);
        fSortSize = findViewById(R.id.btnSortSize);
        fSortType = findViewById(R.id.btnSortType);
        fSortTime = findViewById(R.id.btnSortTime);
        TextView tabApps = findViewById(R.id.btnApps);
        TextView tabFiles = findViewById(R.id.btnFiles);
        styleChip(tabApps, false, 0xFF34D399);
        styleChip(tabFiles, true, 0xFF34D399);
        tabApps.setOnClickListener(v -> {
            if (senderState == RUNNING) {
                Toast.makeText(this, "传输中不能切换", Toast.LENGTH_SHORT).show();
                return;
            }
            showSender();
        });
        tabFiles.setOnClickListener(v -> {
        });
        fSortAlpha.setOnClickListener(v -> setFileSortMode(SORT_ALPHA));
        fSortSize.setOnClickListener(v -> setFileSortMode(SORT_SIZE));
        fSortType.setOnClickListener(v -> setFileSortMode(SORT_TYPE));
        fSortTime.setOnClickListener(v -> setFileSortMode(SORT_TIME));
        updateFileSortButtons();
        findViewById(R.id.btnBack).setOnClickListener(v -> showSender());
        findViewById(R.id.btnUp).setOnClickListener(v -> {
            if (curDir.isEmpty()) return;
            int i = curDir.lastIndexOf('/');
            browseDir(i > 0 ? curDir.substring(0, i) : "");
        });
        fClear.setOnClickListener(v -> {
            fileSel.clear();
            refreshFileChecks();
            updateFileSel();
        });
        sStart.setOnClickListener(v -> {
            if (senderState == LIST) startFileTransfer();
            else if (senderState == FINISHED) backToFiles();
        });
    }

    private void showFileProgress(boolean progress) {
        int browseVis = progress ? View.GONE : View.VISIBLE;
        if (fPathBar != null) fPathBar.setVisibility(browseVis);
        if (fFileHeader != null) fFileHeader.setVisibility(browseVis);
        if (sListScroll != null) sListScroll.setVisibility(browseVis);
        if (sProgressPanel != null) sProgressPanel.setVisibility(progress ? View.VISIBLE : View.GONE);
        if (sSel != null) sSel.setVisibility(browseVis);
    }

    private void browseDir(final String rel) {
        curDir = rel;
        if (fPath != null) fPath.setText(rel.isEmpty() ? "/ 内部存储" : "/ 内部存储/" + rel);
        if (sListBox != null) sListBox.removeAllViews();
        fileItems.clear();
        fileRows.clear();
        new Thread(() -> {
            String dir = rel.isEmpty() ? "/data/media/0" : "/data/media/0/" + rel;
            String cmd = "cd " + shq(dir) + " 2>/dev/null || exit 0; for f in * .[!.]* ..?*; do "
                    + "[ -e \"$f\" ] || [ -L \"$f\" ] || continue; "
                    + "mt=$(stat -c %Y \"$f\" 2>/dev/null || echo 0); "
                    + "if [ -L \"$f\" ]; then echo \"F|$f|0|$mt\"; "
                    + "elif [ -d \"$f\" ]; then echo \"D|$f|0|$mt\"; "
                    + "else echo \"F|$f|$(stat -c %s \"$f\" 2>/dev/null || echo 0)|$mt\"; fi; done";
            Root.Res r = Root.exec(cmd, 120);
            final List<FileItem> items = new ArrayList<>();
            for (String line : r.out.split("\n")) {
                line = line.trim();
                if (line.isEmpty()) continue;
                String[] p = line.split("\\|", 4);
                if (p.length < 2) continue;
                String nm = p[1];
                if (nm.isEmpty() || nm.equals(".") || nm.equals("..")) continue;
                if (rel.isEmpty() && nm.equals("Android")) continue;
                FileItem it = new FileItem();
                it.name = nm;
                it.relPath = rel.isEmpty() ? nm : rel + "/" + nm;
                it.isDir = "D".equals(p[0]);
                it.size = it.isDir ? -1 : (p.length > 2 ? parseLongSafe(p[2]) : 0);
                it.mtime = p.length > 3 ? parseLongSafe(p[3]) : 0;
                if (it.mtime < 0) it.mtime = 0;
                if (it.isDir) {
                    Long cs = dirSizeCache.get(it.relPath);
                    if (cs != null) it.size = cs;
                }
                items.add(it);
            }
            sortFileItems(items);
            ui.post(() -> {
                if (screen != SCREEN_FILES || !rel.equals(curDir)) return;
                fileItems.clear();
                fileItems.addAll(items);
                rebuildFileList();
                updateFileSel();
                computeDirSizes(rel, items);
            });
        }, "browse-dir").start();
    }

    /** 文件 / 文件夹平等作为原子：按名称、总大小（降序）、类型、修改时间（新→旧）排 */
    private void sortFileItems(final List<FileItem> list) {
        final int mode = fileSortMode;
        Collections.sort(list, new Comparator<FileItem>() {
            @Override
            public int compare(FileItem a, FileItem b) {
                if (mode == SORT_SIZE) {
                    long sa = a.size, sb = b.size;
                    if (sa < 0 && sb >= 0) return 1;
                    if (sb < 0 && sa >= 0) return -1;
                    if (sa >= 0 && sb >= 0 && sa != sb) return sb > sa ? 1 : -1;
                } else if (mode == SORT_TYPE) {
                    String ta = fileTypeKey(a), tb = fileTypeKey(b);
                    int c = ta.compareTo(tb);
                    if (c != 0) return c;
                    if (a.isDir != b.isDir) return a.isDir ? -1 : 1;
                } else if (mode == SORT_TIME) {
                    if (a.mtime != b.mtime) return a.mtime > b.mtime ? -1 : 1;
                }
                int c = COLL.compare(a.name, b.name);
                return c != 0 ? c : a.name.compareTo(b.name);
            }
        });
    }

    /** 类型分组键：文件夹统一为 "00 文件夹"，文件按扩展名（无扩展名/隐藏文件单独归组） */
    private static String fileTypeKey(FileItem it) {
        if (it.isDir) return "00";
        String n = it.name;
        int dot = n.lastIndexOf('.');
        if (dot <= 0 || dot == n.length() - 1) return "01"; // 无扩展名
        String ext = n.substring(dot + 1).toLowerCase(Locale.ROOT);
        return "02" + ext;
    }

    private void updateFileSortButtons() {
        if (fSortAlpha == null || fSortSize == null) return;
        styleChip(fSortAlpha, fileSortMode == SORT_ALPHA, 0xFF34D399);
        styleChip(fSortSize, fileSortMode == SORT_SIZE, 0xFF34D399);
        if (fSortType != null) styleChip(fSortType, fileSortMode == SORT_TYPE, 0xFF34D399);
        if (fSortTime != null) styleChip(fSortTime, fileSortMode == SORT_TIME, 0xFF34D399);
    }

    private void setFileSortMode(int m) {
        if (fileSortMode == m) return;
        fileSortMode = m;
        sortFileItems(fileItems);
        rebuildFileList();
        updateFileSortButtons();
    }

    /** 异步统计当前页各文件夹总大小（含内部所有文件），算完一个更新一个 */
    private void computeDirSizes(final String rel, final List<FileItem> items) {
        final List<FileItem> todo = new ArrayList<>();
        for (FileItem it : items) {
            if (it.isDir && it.size < 0) todo.add(it);
        }
        if (todo.isEmpty()) return;
        final int[] next = {0};
        final int[] remaining = {todo.size()};
        int workers = Math.min(4, todo.size());
        for (int w = 0; w < workers; w++) {
            new Thread(() -> {
                while (true) {
                    final FileItem it;
                    synchronized (next) {
                        if (next[0] >= todo.size()) return;
                        it = todo.get(next[0]++);
                    }
                    Root.Res r = Root.exec("du -sk " + shq("/data/media/0/" + it.relPath)
                            + " 2>/dev/null | awk '{print $1}'", 900);
                    long kb = parseLongSafe(r.out);
                    if (kb < 0) kb = 0;
                    it.size = kb * 1024;
                    dirSizeCache.put(it.relPath, it.size);
                    final boolean done;
                    synchronized (remaining) {
                        remaining[0]--;
                        done = remaining[0] == 0;
                    }
                    ui.post(() -> {
                        if (screen != SCREEN_FILES || !rel.equals(curDir)) return;
                        View v = fileRows.get(it.relPath);
                        if (v != null) {
                            TextView sub = v.findViewById(R.id.fileSub);
                            sub.setText(fileSubText(it));
                        }
                        if (fileSel.containsKey(it.relPath)) updateFileSel();
                        if (done && fileSortMode == SORT_SIZE) {
                            sortFileItems(fileItems);
                            rebuildFileList();
                        }
                    });
                }
            }, "dir-size").start();
        }
    }

    private void rebuildFileList() {
        if (sListBox == null) return;
        sListBox.removeAllViews();
        fileRows.clear();
        LayoutInflater inf = LayoutInflater.from(this);
        for (final FileItem it : fileItems) {
            View v = inf.inflate(R.layout.item_file, sListBox, false);
            TextView name = v.findViewById(R.id.fileName);
            TextView sub = v.findViewById(R.id.fileSub);
            TextView open = v.findViewById(R.id.fileOpen);
            CheckBox cb = v.findViewById(R.id.checkFile);
            name.setText(it.name);
            sub.setText(fileSubText(it));
            open.setVisibility(it.isDir ? View.VISIBLE : View.INVISIBLE);
            cb.setChecked(fileSel.containsKey(it.relPath));
            cb.setOnClickListener(view -> toggleFile(it));
            if (it.isDir) {
                v.setOnClickListener(view -> browseDir(it.relPath));
                open.setOnClickListener(view -> browseDir(it.relPath));
            } else {
                v.setOnClickListener(view -> toggleFile(it));
            }
            fileRows.put(it.relPath, v);
            sListBox.addView(v);
        }
    }

    private static String fileSubText(FileItem it) {
        String base;
        if (it.isDir) {
            base = it.size < 0 ? "文件夹 · 统计中…" : "文件夹 · " + Proto.fmt(it.size);
        } else {
            base = Proto.fmt(it.size);
        }
        if (it.mtime > 0) {
            base += " · " + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                    .format(new java.util.Date(it.mtime * 1000L));
        }
        return base;
    }

    private void refreshFileChecks() {
        for (Map.Entry<String, View> e : fileRows.entrySet()) {
            CheckBox cb = e.getValue().findViewById(R.id.checkFile);
            cb.setChecked(fileSel.containsKey(e.getKey()));
        }
    }

    private void toggleFile(final FileItem it) {
        if (fileSel.containsKey(it.relPath)) {
            fileSel.remove(it.relPath);
        } else {
            fileSel.put(it.relPath, it);
            if (it.isDir && it.size < 0) fetchDirSize(it);
        }
        refreshFileChecks();
        updateFileSel();
    }

    private void fetchDirSize(final FileItem it) {
        new Thread(() -> {
            Root.Res r = Root.exec("du -sk " + shq("/data/media/0/" + it.relPath) + " 2>/dev/null | awk '{print $1}'", 900);
            long kb = parseLongSafe(r.out);
            if (kb <= 0) return;
            it.size = kb * 1024;
            dirSizeCache.put(it.relPath, it.size);
            ui.post(() -> {
                if (screen != SCREEN_FILES) return;
                View v = fileRows.get(it.relPath);
                if (v != null) {
                    TextView sub = v.findViewById(R.id.fileSub);
                    sub.setText(fileSubText(it));
                }
                updateFileSel();
                if (fileSortMode == SORT_SIZE) {
                    sortFileItems(fileItems);
                    rebuildFileList();
                }
            });
        }, "dir-size").start();
    }

    private void updateFileSel() {
        if (sSel == null || screen != SCREEN_FILES) return;
        if (senderState != LIST) return;
        int n = fileSel.size();
        long bytes = 0;
        boolean unknown = false;
        for (FileItem it : fileSel.values()) {
            if (it.size >= 0) bytes += it.size;
            else unknown = true;
        }
        String head;
        if (n == 0) head = "选要传的文件夹或文件";
        else head = "已选 " + n + " 项" + (!unknown && bytes > 0 ? " · 约 " + Proto.fmt(bytes) : "");
        if (!senderConnected) head += "\n等待新设备连接…";
        sSel.setText(head);
        sStart.setEnabled(senderConnected && n > 0 && senderState == LIST);
    }

    private void startFileTransfer() {
        if (fileSel.isEmpty()) {
            Toast.makeText(this, "先选要传的文件夹或文件", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!senderConnected) {
            Toast.makeText(this, "还没连上新设备", Toast.LENGTH_SHORT).show();
            return;
        }
        List<FileItem> atoms = new ArrayList<>();
        for (FileItem it : fileSel.values()) {
            boolean covered = false;
            for (FileItem other : fileSel.values()) {
                if (other != it && other.isDir && it.relPath.startsWith(other.relPath + "/")) {
                    covered = true;
                    break;
                }
            }
            if (!covered) atoms.add(it);
        }
        List<AppInfo> list = new ArrayList<>();
        for (FileItem it : atoms) {
            AppInfo a = new AppInfo();
            a.isFile = true;
            a.isDir = it.isDir;
            a.relPath = it.relPath;
            a.pkg = "file:" + it.relPath;
            a.label = it.name;
            a.sizeKb = it.size > 0 ? (it.size + 1023) / 1024 : 0;
            a.withData = true;
            list.add(a);
        }
        senderState = RUNNING;
        showFileProgress(true);
        sOverall.setText("准备传输 " + list.size() + " 项…");
        sActive.setText("");
        sBar.setProgress(0);
        sStart.setText("传输中…");
        sStart.setEnabled(false);
        senderEngine.send(list);
    }

    private void backToFiles() {
        senderState = LIST;
        showFileProgress(false);
        sStart.setText("开始传输");
        updateFileSel();
    }

    // ================================================================== RECEIVER
    private void showReceiver() {
        screen = SCREEN_RECEIVER;
        rLogLines.clear();
        setContentView(R.layout.activity_receiver);
        rStatus = findViewById(R.id.statusText);
        rTopDot = findViewById(R.id.statusDot);
        rOverall = findViewById(R.id.overallText);
        rActive = findViewById(R.id.activeText);
        rResult = findViewById(R.id.resultText);
        rLog = findViewById(R.id.logText);
        rLogScroll = findViewById(R.id.logScroll);
        bindNetBar(SCREEN_RECEIVER);
        findViewById(R.id.btnBack).setOnClickListener(v -> goHome());
        rTopDot.getBackground().mutate().setTint(0xFFFBBF24);

        final ReceiverEngine[] ref = new ReceiverEngine[1];
        final ReceiverEngine.Listener l = new ReceiverEngine.Listener() {
            @Override
            public void onScanState(String text) {
                if (receiverEngine != ref[0] || ref[0] == null) return;
                rStatus.setText(text);
            }

            @Override
            public void onConnected(String senderName, boolean connected) {
                if (receiverEngine != ref[0] || ref[0] == null) return;
                rTopDot.getBackground().mutate().setTint(connected ? 0xFF34D399 : 0xFFFBBF24);
                if (!connected) {
                    if (ref[0].hasResult()) return; // 保留“已恢复成功”结果，不被断线文案覆盖
                    rActive.setText("");
                    rOverall.setText("等待重新连接…");
                } else if (rOverall.getText().length() == 0
                        || rOverall.getText().toString().startsWith("等待") || rOverall.getText().toString().startsWith("连接")) {
                    rOverall.setText("等待发送端…");
                }
            }

            @Override
            public void onSnapshot(String overallText, String[] activeLines) {
                if (receiverEngine != ref[0] || ref[0] == null) return;
                rOverall.setText(overallText == null || overallText.isEmpty() ? "等待发送端…" : overallText);
                if (activeLines == null || activeLines.length == 0) {
                    rActive.setText("");
                } else {
                    StringBuilder sb = new StringBuilder();
                    for (String a : activeLines) {
                        if (sb.length() > 0) sb.append("\n");
                        sb.append(a);
                    }
                    rActive.setText(sb.toString());
                }
            }

            @Override
            public void onLog(String line) {
                if (receiverEngine != ref[0] || ref[0] == null) return;
                appendLog(rLogLines, rLog, rLogScroll, line);
            }

            @Override
            public void onBegin() {
                if (receiverEngine != ref[0] || ref[0] == null) return;
                if (rResult != null) rResult.setVisibility(View.GONE);
            }

            @Override
            public void onRestoreResult(boolean success, String title, String detail) {
                if (receiverEngine != ref[0] || ref[0] == null) return;
                if (rResult == null) return;
                rResult.setVisibility(View.VISIBLE);
                rResult.setTextColor(success ? 0xFF34D399 : 0xFFFBBF24);
                rResult.setText(title + "\n" + detail);
            }
        };

        final boolean fresh = Hub.receiver == null;
        final ReceiverEngine eng;
        if (fresh) {
            eng = new ReceiverEngine(this, l);
            Hub.receiver = eng;
        } else {
            eng = Hub.receiver;
        }
        ref[0] = eng;
        receiverEngine = eng;

        // 网络管理：默认接收端开热点
        if (Hub.net == null) {
            Hub.net = new NetAgent(this, makeNetListener(SCREEN_RECEIVER));
            Hub.net.start(modeAp(SCREEN_RECEIVER));
        } else {
            Hub.net.setListener(makeNetListener(SCREEN_RECEIVER));
        }

        if (fresh) {
            eng.start();
            rResult.setVisibility(View.GONE);
            KeepAlive.start(this, "白驹换机 · 接收端", "正在准备网络…");
        } else {
            Hub.net.resync();
            eng.setListener(l);
            eng.resync();
        }
        updateNetButtons();
    }
}

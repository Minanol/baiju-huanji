package com.minanol.migrate;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.provider.CallLog;
import android.provider.ContactsContract;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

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
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public class MainActivity extends Activity {

    private static final int SCREEN_HOME = 0, SCREEN_SENDER = 1, SCREEN_RECEIVER = 2, SCREEN_FILES = 3, SCREEN_PICKER = 4;
    private static final int TAB_APPS = 0, TAB_FILES = 1, TAB_WIFI = 2, TAB_CONTACTS = 3, TAB_AUDIO = 4, TAB_IMAGES = 5, TAB_VIDEOS = 6, TAB_SMS = 7, TAB_CALLS = 8;
    private static final String[] TAB_LABELS = {"传应用", "文件", "WiFi", "联系人", "录音", "图片", "视频", "短信", "通话记录"};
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
    private Button sStart, sFinish;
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
        CheckBox check, checkData, checkFiles;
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

    // ---------------- 统一传输队列与分类选择
    private final Map<String, AppInfo> appSel = new LinkedHashMap<>();
    private final Map<String, AppInfo> wifiSel = new LinkedHashMap<>();
    private final Map<String, AppInfo> contactSel = new LinkedHashMap<>();
    private final Map<String, AppInfo> audioSel = new LinkedHashMap<>();
    private final Map<String, AppInfo> imageSel = new LinkedHashMap<>();
    private final Map<String, AppInfo> videoSel = new LinkedHashMap<>();
    private final Map<String, AppInfo> smsSel = new LinkedHashMap<>();
    private final Map<String, AppInfo> callSel = new LinkedHashMap<>();
    /** 勾选了「文件」的应用（不受应用本身是否勾选影响） */
    private final Set<String> appFileWant = new HashSet<>();
    private int smsMsgTotal = 0, callTotal = 0;
    private int currentTab = TAB_APPS;
    private TextView[] tabViews, tabBadges;

    // ---------------- picker state (WiFi / 联系人 / 录音 / 图片 / 视频)
    private int pickerTab = TAB_AUDIO;
    private int pickSort = 0;
    private int pickLoadSeq = 0;
    private final List<PickItem> allPickItems = new ArrayList<>();
    private final List<PickItem> pickRows = new ArrayList<>();
    private PickAdapter pickAdapter;
    private TextView pickerTitle, pickHint, btnPickAll, btnPickNone, btnPickSort1, btnPickSort2;
    private View pickTools, tabScroll;
    private ListView pickList;

    private static class PickItem {
        String key, title, baseSub = "", sub = "", folder = "";
        long size = 0, mtime = 0;
        boolean header = false;
        AppInfo payload;
    }

    private static class ContactAcc {
        String id = "", name = "";
        final List<String> phones = new ArrayList<>();
    }

    private static class SmsAcc {
        String address = "", latestBody = "";
        long latest = 0;
        int count = 0;
        final JSONArray msgs = new JSONArray();
    }

    private static class CallAcc {
        String number = "", name = "";
        long latest = 0;
        int count = 0;
        final JSONArray calls = new JSONArray();
    }

    private class PickAdapter extends BaseAdapter {
        public int getCount() { return pickRows.size(); }
        public Object getItem(int i) { return pickRows.get(i); }
        public long getItemId(int i) { return i; }
        public int getViewTypeCount() { return 2; }
        public int getItemViewType(int i) { return pickRows.get(i).header ? 1 : 0; }
        public boolean areAllItemsEnabled() { return false; }
        public boolean isEnabled(int i) { return !pickRows.get(i).header; }

        public View getView(int pos, View convertView, ViewGroup parent) {
            PickItem it = pickRows.get(pos);
            LayoutInflater inf = LayoutInflater.from(MainActivity.this);
            if (it.header) {
                View hv = (convertView != null && convertView.findViewById(R.id.groupTitle) != null)
                        ? convertView : inf.inflate(R.layout.item_group, parent, false);
                ((TextView) hv.findViewById(R.id.groupTitle)).setText(it.title);
                return hv;
            }
            View v = (convertView != null && convertView.findViewById(R.id.pickName) != null)
                    ? convertView : inf.inflate(R.layout.item_pick, parent, false);
            TextView nm = v.findViewById(R.id.pickName);
            TextView sb = v.findViewById(R.id.pickSub);
            CheckBox cb = v.findViewById(R.id.checkPick);
            nm.setText(it.title);
            String sub = it.baseSub != null && !it.baseSub.isEmpty() ? it.baseSub : it.sub;
            sb.setText(sub);
            Map<String, AppInfo> sel = pickerSelMap(pickerTab);
            cb.setChecked(sel != null && sel.containsKey(it.key));
            return v;
        }
    }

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
        updateScreenOn();
    }

    /** 仅传输进行中保持屏幕常亮；未开始或传输完成后允许正常息屏 */
    private void updateScreenOn() {
        boolean transferring = (senderEngine != null && senderEngine.isTransferring())
                || (receiverEngine != null && receiverEngine.isTransferring())
                || (screen != SCREEN_RECEIVER && senderState == RUNNING);
        if (transferring) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    /** 绑定发送完成后的「完成」按钮：回主页并回退热点 / WiFi 设置 */
    private void bindFinishButton() {
        sFinish = findViewById(R.id.btnFinish);
        if (sFinish != null) {
            sFinish.setOnClickListener(v -> goHome());
            sFinish.setVisibility(View.GONE);
        }
    }

    /** 传输完成：显示「完成」「继续选择」两个选项（此时允许息屏） */
    private void showFinishOptions() {
        if (sStart != null) {
            sStart.setText("继续选择");
            sStart.setEnabled(true);
        }
        if (sFinish != null) {
            sFinish.setEnabled(true);
            sFinish.setVisibility(View.VISIBLE);
        }
        updateScreenOn();
    }

    private void hideFinishOptions() {
        if (sFinish != null) sFinish.setVisibility(View.GONE);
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
        if (screen == SCREEN_FILES || screen == SCREEN_PICKER) {
            showSender();
        } else if (screen != SCREEN_HOME) {
            tryGoHome();
        } else {
            super.onBackPressed();
        }
    }

    private AlertDialog abortDialog;

    /** 返回首页：传输中先确认；若接收端已采用「先清空再写入」，提示中止会丢失旧数据 */
    private void tryGoHome() {
        boolean transferring = (senderEngine != null && senderEngine.isTransferring())
                || (receiverEngine != null && receiverEngine.isTransferring());
        if (!transferring) {
            goHome();
            return;
        }
        if (abortDialog != null && abortDialog.isShowing()) return;
        boolean risky = (senderEngine != null && senderEngine.isRiskyTransfer())
                || (receiverEngine != null && receiverEngine.isRiskyTransfer());
        boolean selfRecv = receiverEngine != null && receiverEngine.isRiskyTransfer();
        String side = selfRecv ? "本机" : "接收端";
        String msg = risky
                ? side + "剩余空间不足，已采用覆盖写入：旧数据已被清空并开始写入新数据。\n\n现在中止，旧数据将无法恢复。"
                : "传输尚未完成，确定中止？\n\n当前未采用清空写入，中止后" + side + "原有数据会保留或回滚。";
        abortDialog = new AlertDialog.Builder(this)
                .setTitle(risky ? "中止将丢失旧数据" : "中止传输")
                .setMessage(msg)
                .setPositiveButton(risky ? "仍然中止" : "中止", (d, w) -> {
                    abortDialog = null;
                    goHome();
                })
                .setNegativeButton("继续传输", (d, w) -> abortDialog = null)
                .setOnCancelListener(d -> abortDialog = null)
                .show();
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
        Hub.senderTab = 0;
        senderState = LIST;
        hideFinishOptions();
        appSel.clear();
        fileSel.clear();
        wifiSel.clear();
        contactSel.clear();
        audioSel.clear();
        imageSel.clear();
        videoSel.clear();
        smsSel.clear();
        callSel.clear();
        appFileWant.clear();
        KeepAlive.stop(this);
        showHome();
        updateScreenOn();
    }

    // ================================================================== 网络方式（谁开热点）
    private boolean modeAp(int which) {
        if (which == SCREEN_RECEIVER) return prefs.getBoolean("hotspot_receiver", true); // 默认接收端开热点
        return prefs.getBoolean("hotspot_sender", false); // 默认发送端连 WiFi
    }

    private boolean onSenderUi(int which) {
        if (which == SCREEN_SENDER) return screen == SCREEN_SENDER || screen == SCREEN_FILES || screen == SCREEN_PICKER;
        return screen == which;
    }

    private void updateNetButtons() {
        boolean sAp = modeAp(SCREEN_SENDER), rAp = modeAp(SCREEN_RECEIVER);
        if (sNetBtn != null && (screen == SCREEN_SENDER || screen == SCREEN_FILES || screen == SCREEN_PICKER)) {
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
            Hub.net.setMode(modeAp(which), which == SCREEN_RECEIVER);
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
            if (Hub.senderTab >= TAB_WIFI) showPicker(Hub.senderTab);
            else if (Hub.senderTab == TAB_FILES) showFiles();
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
        pickList = null;
        pickAdapter = null;
        pickTools = null;
        tabScroll = null;
        pickerTitle = null;
        pickHint = null;
        tabViews = null;
        tabBadges = null;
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
            if (ok) {
                Root.exec("pm grant " + getPackageName() + " android.permission.READ_CONTACTS; "
                        + "pm grant " + getPackageName() + " android.permission.WRITE_CONTACTS; "
                        + "pm grant " + getPackageName() + " android.permission.READ_SMS; "
                        + "pm grant " + getPackageName() + " android.permission.READ_CALL_LOG", 30);
            }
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
        Hub.senderTab = TAB_APPS;
        senderConnected = false;
        boolean newSession = Hub.sender == null;
        if (newSession) {
            apps.clear();
            appSel.clear();
            appFileWant.clear();
        }
        rows.clear();
        sLogLines.clear();
        setContentView(R.layout.activity_sender);
        bindSenderViews();
        bindNetBar(SCREEN_SENDER);
        buildTabs(TAB_APPS);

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
                showFinishOptions();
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

        // 网络管理：默认发送端连接接收端的热点（打开 WiFi 搜索 Baijuhuanji）
        if (Hub.net == null) {
            Hub.net = new NetAgent(this, makeNetListener(SCREEN_SENDER));
            Hub.net.start(modeAp(SCREEN_SENDER), false);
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
                showFinishOptions();
            } else {
                hideFinishOptions();
                sStatus.setText(senderConnected ? "已连接 · 可以开始传输" : "等待新设备连接…");
                sStart.setText("开始传输");
                if (apps.isEmpty()) loadApps(eng);
                else {
                    rebuildList();
                    updateSel();
                }
            }
            eng.setListener(l);
            eng.resync();
        }
        updateScreenOn();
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
        bindFinishButton();
        sSortAlpha = findViewById(R.id.btnSortAlpha);
        sSortSize = findViewById(R.id.btnSortSize);
        sPresetBtn = findViewById(R.id.btnPreset);
        fSortAlpha = null;
        fSortSize = null;
        sSortAlpha.setOnClickListener(v -> setSortMode(SORT_ALPHA));
        sSortSize.setOnClickListener(v -> setSortMode(SORT_SIZE));
        sPresetBtn.setOnClickListener(v -> {
            presetFilter = !presetFilter;
            if (presetFilter) {
                for (AppInfo a : apps) {
                    if (a.preset) {
                        a.checked = false;
                        a.withData = false;
                        a.withFiles = false;
                    }
                }
            }
            rebuildList();
            updatePresetButton();
            updateSel();
        });
        findViewById(R.id.btnBack).setOnClickListener(v -> tryGoHome());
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
                a.withFiles = false;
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
                startUnifiedTransfer();
            } else if (senderState == FINISHED) {
                returnToCurrentList();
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
            r.checkData.setAlpha(1f);
            r.checkData.setChecked(on && r.info.withData);
            refreshRowFiles(r);
        }
        syncAppSel();
        updateSel();
    }

    private void syncAppSel() {
        appSel.clear();
        for (AppInfo a : apps) {
            if (a.checked) appSel.put(a.pkg, a);
            if (a.hasFiles && a.withFiles) appFileWant.add(a.pkg);
            else appFileWant.remove(a.pkg);
        }
    }

    /** 应用「文件」已选中的目录数（不受应用是否勾选影响） */
    private int appFilesSelected() {
        int n = 0;
        for (AppInfo a : apps) {
            if (a.hasFiles && a.withFiles) n += a.userDirs.size();
        }
        return n;
    }

    private void updateSel() {
        refreshFooter();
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
                a.checked = false; // 默认全部不选，由用户手动勾选或点「全选」
                a.withData = false; // 数据需在勾选应用后手动勾选
                a.withFiles = appFileWant.contains(pkg);
                AppInfo oldSel = appSel.get(pkg);
                if (oldSel != null) {
                    a.checked = true;
                    a.withData = oldSel.withData;
                }
                list.add(a);
            }
            ui.post(() -> {
                if (screen != SCREEN_SENDER || senderEngine != eng) return;
                apps.clear();
                apps.addAll(list);
                sortApps(apps);
                syncAppSel();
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
                    // 应用「文件」候选目录：存在则统计占用与分类文件数（F|包名|目录|KB|总数|文档|表格|图片|视频）
                    for (String rel : candidateUserDirs(a)) {
                        String d = "/data/media/0/" + rel;
                        cmd.append("if [ -d '").append(d).append("' ]; then k=$(du -sk '").append(d)
                                .append("' 2>/dev/null | cut -f1); c=$(find '").append(d)
                                .append("' -type f 2>/dev/null | awk '{n++; f=$0; sub(/^.*\\//,\"\",f); c=split(f,x,\".\"); e=(c>1)?tolower(x[c]):\"\"; ")
                                .append("if(e~/^(doc|docx|dot|dotx|wps|rtf|txt|md|pdf|odt|ott|pages|epub|mobi|ppt|pptx|pps|ppsx|dps|key)$/)d++; ")
                                .append("else if(e~/^(xls|xlsx|xlsm|xlt|xltx|csv|tsv|et|ods|numbers)$/)s++; ")
                                .append("else if(e~/^(jpg|jpeg|png|gif|bmp|webp|heic|heif|tif|tiff|svg|dng|raw)$/)p++; ")
                                .append("else if(e~/^(mp4|mov|mkv|avi|wmv|flv|3gp|3g2|m4v|webm|ts|rmvb|rm|mpg|mpeg)$/)v++} ")
                                .append("END{printf \"%d|%d|%d|%d|%d\", n+0, d+0, s+0, p+0, v+0}'); echo \"F|")
                                .append(p).append("|").append(rel).append("|${k:-0}|$c\"; fi; ");
                    }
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
                for (String line : dr.out.split("\n")) {
                    // F|包名|目录|KB|总数|文档|表格|图片|视频：应用「文件」候选目录的统计
                    String[] f = line.trim().split("\\|");
                    if (f.length != 9 || !"F".equals(f[0])) continue;
                    for (AppInfo a : chunk) {
                        if (!a.pkg.equals(f[1])) continue;
                        try {
                            long kb = Long.parseLong(f[3]);
                            int n = Integer.parseInt(f[4]);
                            if (n > 0) {
                                a.userDirs.add(f[2]);
                                a.fileCount += n;
                                a.docCount += Integer.parseInt(f[5]);
                                a.sheetCount += Integer.parseInt(f[6]);
                                a.imgCount += Integer.parseInt(f[7]);
                                a.vidCount += Integer.parseInt(f[8]);
                                a.filesKb = (a.filesKb < 0 ? 0 : a.filesKb) + kb;
                            }
                        } catch (Exception ignored) {
                        }
                    }
                }
                for (AppInfo a : chunk) {
                    if (a.apkBytes < 0) a.apkBytes = -2; // 找不到安装包路径：大小未知
                    if (a.sizeKb < 0) a.sizeKb = 0;
                    if (a.filesKb < 0) a.filesKb = 0;
                    a.hasFiles = !a.userDirs.isEmpty();
                    if (!a.hasFiles) a.withFiles = false;
                }
                final List<AppInfo> doneChunk = chunk;
                ui.post(() -> {
                    if (screen != SCREEN_SENDER || senderEngine != eng) return;
                    for (AppInfo a : doneChunk) {
                        Row row = rows.get(a.pkg);
                        if (row != null) {
                            refreshRow(row);
                            updateRowSub(row);
                        }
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
            r.checkFiles = v.findViewById(R.id.checkFiles);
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
                syncAppSel();
                updateSel();
            });
            r.checkData.setOnClickListener(view -> {
                if (!fa.checked) return;
                fa.withData = !fa.withData;
                refreshRow(r);
                syncAppSel();
                updateSel();
            });
            r.checkFiles.setOnClickListener(view -> {
                if (!fa.hasFiles) return;
                fa.withFiles = !fa.withFiles;
                refreshRow(r);
                syncAppSel();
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
        r.checkData.setAlpha(1f);
        r.checkData.setChecked(on && r.info.withData);
        refreshRowFiles(r);
    }

    /** 「文件」勾选框：始终显示；未找到用户保存的文件时置灰不可选。可独立于「应用」勾选 */
    private void refreshRowFiles(Row r) {
        if (r.checkFiles == null) return;
        r.checkFiles.setVisibility(View.VISIBLE);
        r.checkFiles.setEnabled(r.info.hasFiles);
        r.checkFiles.setAlpha(1f);
        r.checkFiles.setChecked(r.info.hasFiles && r.info.withFiles);
    }

    /** 应用「文件」选项的候选目录（相对 /data/media/0）：常见办公 / 聊天 / 网盘 / 文档应用的用户保存目录 */
    private static final String[][] KNOWN_USER_DIRS = {
            // 聊天与办公协作
            {"com.tencent.mm", "Download/WeiXin", "Pictures/WeiXin", "Documents/WeiXin", "Movies/WeiXin",
                    "Download/WeChat", "Download/MicroMsg"},
            {"com.tencent.wework", "Download/WeiXinWork", "Download/WXWork", "Download/LocalWeixinWork",
                    "DCIM/LocalWeixinWork", "Pictures/WeiXinWork", "Pictures/LocalWeixinWork", "Documents/WeiXinWork",
                    "Download/WeCom"},
            {"com.tencent.mobileqq", "Download/QQ", "Pictures/QQ", "Documents/Tencent Files", "Tencent/QQ_Images",
                    "Movies/QQVideoDownload", "Tencent/QQfile_recv", "Download/QQfile_recv"},
            {"com.tencent.tim", "Download/TIM", "Tencent/TIMfile_recv", "Pictures/TIM", "Documents/TIM"},
            {"com.alibaba.android.rimet", "Download/DingTalk", "DingTalk", "Pictures/DingTalk", "Documents/DingTalk"},
            {"com.ss.android.lark", "Download/Feishu", "Download/Lark", "Pictures/Feishu", "Pictures/Lark",
                    "Documents/Feishu", "Documents/Lark"},
            {"com.huawei.welink", "Download/WeLink", "Documents/WeLink", "Pictures/WeLink"},
            {"cn.powerchina.pact", "Download/电建通", "Documents/电建通", "Pictures/电建通",
                    "Download/LocalWeixinWork", "DCIM/LocalWeixinWork"},
            {"com.hdec.power_china_app", "Download/中国电建", "Documents/中国电建", "Pictures/中国电建"},
            // 文档 / 办公套件
            {"cn.wps.moffice_eng", "Download/WPSOffice", "Download/WPS", "Download/WPS Office", "Documents/WPS",
                    "Documents/WPS Office", "Documents/WPS Cloud Files", "kingsoftoffice", "WPS Office"},
            {"cn.wps.moffice_eng.xiaomi.lite", "Download/WPSOffice", "Download/WPS", "Download/WPS Office", "Documents/WPS",
                    "Documents/WPS Office", "Documents/WPS Cloud Files", "kingsoftoffice", "WPS Office"},
            {"cn.wps.moffice_i18n", "Download/WPSOffice", "Download/WPS", "Download/WPS Office", "Documents/WPS",
                    "Documents/WPS Office", "Documents/WPS Cloud Files", "kingsoftoffice", "WPS Office"},
            {"com.microsoft.office.word", "Documents/Office", "Download/Office"},
            {"com.microsoft.office.excel", "Documents/Office", "Download/Office"},
            {"com.microsoft.office.powerpoint", "Documents/Office", "Download/Office"},
            {"com.microsoft.office.officehubrow", "Documents/Office", "Download/Office"},
            {"com.tencent.docs", "Download/腾讯文档", "Documents/腾讯文档"},
            {"com.intsig.camscanner", "CamScanner", "Download/CamScanner", "Documents/CamScanner"},
            {"com.tencent.wemeet.app", "Download/腾讯会议", "Documents/腾讯会议"},
            // 网盘 / 下载 / 邮件
            {"com.baidu.netdisk", "BaiduNetdisk", "Download/BaiduNetdisk"},
            {"com.alicloud.databox", "Download/阿里云盘", "Download/AliyunDrive"},
            {"com.quark.browser", "Download/QuarkDownloads", "QuarkDownloads"},
            {"com.UCMobile", "Download/UCDownloads", "UCDownloads"},
            {"com.tencent.mtt", "Download/QQBrowser", "QQBrowser"},
            {"com.chinamobile.mcloud", "Download/中国移动云盘", "Download/移动云盘"},
            {"com.tencent.weiyun", "Download/Weiyun", "Weiyun"},
            {"com.tencent.androidqqmail", "Download/QQMail", "Download/QQ邮箱"},
            {"com.netease.mail", "Download/网易邮箱大师", "Download/NetEaseMail"},
            {"com.microsoft.office.outlook", "Download/Outlook"},
    };

    private static List<String> candidateUserDirs(AppInfo a) {
        List<String> out = new ArrayList<>();
        for (String[] e : KNOWN_USER_DIRS) {
            if (e[0].equals(a.pkg)) {
                for (int i = 1; i < e.length; i++) out.add(e[i]);
            }
        }
        // 以应用名命名的目录（如 Download/QQ、Download/WPS Office）
        String lb = a.label == null ? "" : a.label.trim();
        if (plainDirName(lb)) {
            out.add("Download/" + lb);
            out.add("Documents/" + lb);
            out.add("Pictures/" + lb);
        }
        return out;
    }

    private static boolean plainDirName(String s) {
        if (s.isEmpty() || s.length() > 40) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 32 || "'\"`$;&|<>()*?[]{}:~!".indexOf(c) >= 0) return false;
        }
        return true;
    }

    private void updateRowSub(Row r) {
        AppInfo a = r.info;
        if (a.apkBytes == -1 || a.sizeKb < 0) {
            r.sub.setText("计算大小中…");
            return;
        }
        String apkTxt = a.apkBytes >= 0 ? Proto.fmt(a.apkBytes) : "未知";
        String dataTxt = a.sizeKb > 0 ? Proto.fmt(a.sizeKb * 1024) : "无";
        String extra = a.preset ? " · 预置" : "";
        // 有「文件」时单独占行，避免单行被截断；按类型给出数量
        String fileTxt = "";
        if (a.hasFiles) {
            int other = a.fileCount - a.docCount - a.sheetCount - a.imgCount - a.vidCount;
            StringBuilder fb = new StringBuilder("\n用户保存的文件 ");
            fb.append(a.filesKb > 0 ? Proto.fmt(a.filesKb * 1024) : "0 B").append("\n")
                    .append("文档 ").append(a.docCount)
                    .append(" · 表格 ").append(a.sheetCount)
                    .append(" · 图片 ").append(a.imgCount)
                    .append(" · 视频 ").append(a.vidCount);
            if (other > 0) fb.append(" · 其他 ").append(other);
            fileTxt = fb.toString();
        }
        r.sub.setText("应用 " + apkTxt + " · 数据 " + dataTxt + fileTxt + extra);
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
        hideFinishOptions();
        updateScreenOn();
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
            a.checked = false;
            a.withData = false;
        }
        sortApps(apps);
        syncAppSel();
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
        Hub.senderTab = TAB_FILES;
        senderConnected = false;
        sLogLines.clear();
        curDir = "";
        fileItems.clear();
        setContentView(R.layout.activity_files);
        bindFileViews();
        bindNetBar(SCREEN_SENDER);
        buildTabs(TAB_FILES);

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
                showFinishOptions();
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
            Hub.net.start(modeAp(SCREEN_SENDER), false);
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
            senderState = eng.isTransferring() ? RUNNING : (eng.isFinished() ? FINISHED : LIST);
            sTopDot.getBackground().mutate().setTint(senderConnected ? 0xFF34D399 : 0xFFFBBF24);
            if (senderState == RUNNING) {
                showFileProgress(true);
                hideFinishOptions();
                sStart.setText("传输中…");
                sStart.setEnabled(false);
                sOverall.setText("恢复中…");
            } else if (senderState == FINISHED) {
                showFileProgress(true);
                showFinishOptions();
            } else {
                hideFinishOptions();
                sStatus.setText(senderConnected ? "已连接 · 可以开始传输" : "等待新设备连接…");
                sStart.setText("开始传输");
                browseDir(curDir);
            }
            eng.setListener(l);
            eng.resync();
        }
        updateScreenOn();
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
        bindFinishButton();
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
            if (senderState == LIST) startUnifiedTransfer();
            else if (senderState == FINISHED) returnToCurrentList();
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

    private static String fmtTime(long sec) {
        if (sec <= 0) return "";
        return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                .format(new java.util.Date(sec * 1000L));
    }

    private static String fileSubText(FileItem it) {
        String base;
        if (it.isDir) {
            base = it.size < 0 ? "文件夹 · 统计中…" : "文件夹 · " + Proto.fmt(it.size);
        } else {
            base = Proto.fmt(it.size);
        }
        if (it.mtime > 0) base += " · " + fmtTime(it.mtime);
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
        refreshFooter();
    }

    // ================================================================== 统一选择 / 分类标签
    private void buildTabs(int active) {
        currentTab = active;
        LinearLayout bar = findViewById(R.id.tabBar);
        if (bar == null) {
            tabViews = null;
            tabBadges = null;
            return;
        }
        bar.removeAllViews();
        tabViews = new TextView[TAB_LABELS.length];
        tabBadges = new TextView[TAB_LABELS.length];
        float d = getResources().getDisplayMetrics().density;
        for (int i = 0; i < TAB_LABELS.length; i++) {
            final int idx = i;
            FrameLayout fl = new FrameLayout(this);
            LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            flp.rightMargin = (int) (2 * d);
            fl.setLayoutParams(flp);
            fl.setClipChildren(false);
            TextView tv = new TextView(this);
            tv.setText(TAB_LABELS[i]);
            tv.setTextSize(12);
            tv.setPadding((int) (4 * d), (int) (8 * d), (int) (9 * d), (int) (6 * d));
            styleChip(tv, i == active, 0xFF34D399);
            fl.addView(tv);
            TextView badge = new TextView(this);
            badge.setTextSize(8);
            badge.setTextColor(0xFFFFFFFF);
            badge.setBackgroundResource(R.drawable.bg_badge);
            badge.setGravity(Gravity.CENTER);
            badge.setMinWidth((int) (12 * d));
            badge.setPadding((int) (3 * d), 0, (int) (3 * d), 0);
            FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.gravity = Gravity.TOP | Gravity.END;
            blp.topMargin = (int) (1 * d);
            blp.rightMargin = (int) (1 * d);
            fl.addView(badge, blp);
            fl.setOnClickListener(v -> onTabClicked(idx));
            bar.addView(fl);
            tabViews[i] = tv;
            tabBadges[i] = badge;
        }
        updateTabBadges();
    }

    private void onTabClicked(int idx) {
        if (senderState == RUNNING) {
            Toast.makeText(this, "传输中不能切换", Toast.LENGTH_SHORT).show();
            return;
        }
        if (idx == currentTab) return;
        if (idx == TAB_APPS) showSender();
        else if (idx == TAB_FILES) showFiles();
        else showPicker(idx);
    }

    private Map<String, AppInfo> pickerSelMap(int tab) {
        switch (tab) {
            case TAB_WIFI: return wifiSel;
            case TAB_CONTACTS: return contactSel;
            case TAB_AUDIO: return audioSel;
            case TAB_IMAGES: return imageSel;
            case TAB_VIDEOS: return videoSel;
            case TAB_SMS: return smsSel;
            case TAB_CALLS: return callSel;
            default: return null;
        }
    }

    private int selectedCount(int tab) {
        if (tab == TAB_APPS) return appSel.size();
        if (tab == TAB_FILES) return fileSel.size() + appFilesSelected();
        Map<String, AppInfo> m = pickerSelMap(tab);
        return m == null ? 0 : m.size();
    }

    private int totalSelected() {
        return appSel.size() + fileSel.size() + appFilesSelected() + wifiSel.size() + contactSel.size()
                + audioSel.size() + imageSel.size() + videoSel.size()
                + smsSel.size() + callSel.size();
    }

    private void updateTabBadges() {
        if (tabBadges == null) return;
        for (int i = 0; i < tabBadges.length; i++) {
            TextView b = tabBadges[i];
            if (b == null) continue;
            int n = selectedCount(i);
            if (n > 0) {
                b.setVisibility(View.VISIBLE);
                b.setText(n > 99 ? "99+" : String.valueOf(n));
            } else {
                b.setVisibility(View.GONE);
            }
        }
    }

    /** 底部汇总与开始按钮：所有分类共用同一个传输队列 */
    private void refreshFooter() {
        if (sSel == null || senderState != LIST) return;
        int total = totalSelected();
        StringBuilder sb = new StringBuilder();
        if (total == 0) {
            sb.append("选要传的内容，可多类一起传");
        } else {
            sb.append("已选 ").append(total).append(" 项");
            List<String> parts = new ArrayList<>();
            if (!appSel.isEmpty()) parts.add("应用 " + appSel.size());
            int fileCnt = fileSel.size() + appFilesSelected();
            if (fileCnt > 0) parts.add("文件 " + fileCnt);
            if (!wifiSel.isEmpty()) parts.add("WiFi " + wifiSel.size());
            if (!contactSel.isEmpty()) parts.add("联系人 " + contactSel.size());
            if (!audioSel.isEmpty()) parts.add("录音 " + audioSel.size());
            if (!imageSel.isEmpty()) parts.add("图片 " + imageSel.size());
            if (!videoSel.isEmpty()) parts.add("视频 " + videoSel.size());
            if (!smsSel.isEmpty()) parts.add("短信 " + smsSel.size());
            if (!callSel.isEmpty()) parts.add("通话记录 " + callSel.size());
            if (!parts.isEmpty()) {
                sb.append(" · ");
                for (int i = 0; i < parts.size(); i++) {
                    if (i > 0) sb.append("、");
                    sb.append(parts.get(i));
                }
            }
        }
        if (!senderConnected) sb.append("\n等待新设备连接…");
        sSel.setText(sb.toString());
        if (sStart != null) sStart.setEnabled(senderConnected && total > 0 && senderState == LIST);
        updateTabBadges();
    }

    private void addSelFiles(List<AppInfo> list, Map<String, AppInfo> map, Set<String> atomRels, List<String> dirAtoms) {
        for (AppInfo a : map.values()) {
            if (a.isFile) {
                String rel = a.relPath;
                if (atomRels.contains(rel)) continue;
                boolean covered = false;
                for (String d : dirAtoms) {
                    if (rel.startsWith(d + "/")) {
                        covered = true;
                        break;
                    }
                }
                if (covered) continue;
            }
            list.add(a);
        }
    }

    /** 汇总所有分类已选内容为一个传输序列：应用 → 文件 → WiFi → 联系人 → 录音 → 图片 → 视频 */
    private List<AppInfo> buildSelectedQueue() {
        List<AppInfo> list = new ArrayList<>();
        for (AppInfo a : appSel.values()) {
            if (a.checked) list.add(a);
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
        Set<String> atomRels = new HashSet<>();
        List<String> dirAtoms = new ArrayList<>();
        for (FileItem it : atoms) {
            atomRels.add(it.relPath);
            if (it.isDir) dirAtoms.add(it.relPath);
            AppInfo a = new AppInfo();
            a.type = "file";
            a.isFile = true;
            a.isDir = it.isDir;
            a.relPath = it.relPath;
            a.pkg = "file:" + it.relPath;
            a.label = it.name;
            a.sizeKb = it.size > 0 ? (it.size + 1023) / 1024 : 0;
            a.withData = true;
            list.add(a);
        }
        // 应用「文件」：勾选了「文件」的应用，其保存目录作为文件夹原子加入队列（不要求应用本身被勾选）
        for (AppInfo a : apps) {
            if (!a.withFiles || !a.hasFiles || a.userDirs == null) continue;
            for (String rel : a.userDirs) {
                boolean covered = false;
                for (String d : dirAtoms) {
                    if (rel.equals(d) || rel.startsWith(d + "/")) {
                        covered = true;
                        break;
                    }
                }
                if (covered || atomRels.contains(rel)) continue;
                dirAtoms.add(rel);
                AppInfo f = new AppInfo();
                f.type = "file";
                f.isFile = true;
                f.isDir = true;
                f.relPath = rel;
                f.pkg = "file:" + rel;
                f.label = a.label + " · " + rel;
                list.add(f);
            }
        }
        addSelFiles(list, wifiSel, atomRels, dirAtoms);
        addSelFiles(list, contactSel, atomRels, dirAtoms);
        addSelFiles(list, audioSel, atomRels, dirAtoms);
        addSelFiles(list, imageSel, atomRels, dirAtoms);
        addSelFiles(list, videoSel, atomRels, dirAtoms);
        addSelFiles(list, smsSel, atomRels, dirAtoms);
        addSelFiles(list, callSel, atomRels, dirAtoms);
        return list;
    }

    private void startUnifiedTransfer() {
        List<AppInfo> list = buildSelectedQueue();
        if (list.isEmpty()) {
            Toast.makeText(this, "先选要传的内容", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!senderConnected) {
            Toast.makeText(this, "还没连上新设备", Toast.LENGTH_SHORT).show();
            return;
        }
        senderState = RUNNING;
        hideFinishOptions();
        updateScreenOn();
        if (screen == SCREEN_SENDER) {
            if (sListScroll != null) sListScroll.setVisibility(View.GONE);
            if (sListHeader != null) sListHeader.setVisibility(View.GONE);
            if (sProgressPanel != null) sProgressPanel.setVisibility(View.VISIBLE);
        } else if (screen == SCREEN_FILES) {
            showFileProgress(true);
        } else if (screen == SCREEN_PICKER) {
            showPickerProgress(true);
        }
        if (sOverall != null) sOverall.setText("准备传输 " + list.size() + " 项…");
        if (sActive != null) sActive.setText("");
        if (sBar != null) sBar.setProgress(0);
        if (sStart != null) {
            sStart.setText("传输中…");
            sStart.setEnabled(false);
        }
        if (senderEngine != null) senderEngine.send(list);
    }

    private void returnToCurrentList() {
        hideFinishOptions();
        if (screen == SCREEN_SENDER) {
            backToList();
        } else if (screen == SCREEN_FILES) {
            backToFiles();
        } else if (screen == SCREEN_PICKER) {
            senderState = LIST;
            showPickerProgress(false);
            if (sStart != null) sStart.setText("开始传输");
            refreshFooter();
        }
        updateScreenOn();
    }

    private void backToFiles() {
        senderState = LIST;
        showFileProgress(false);
        sStart.setText("开始传输");
        updateFileSel();
    }

    // ================================================================== PICKER（WiFi / 联系人 / 录音 / 图片 / 视频）
    private void showPicker(final int tab) {
        screen = SCREEN_PICKER;
        pickerTab = tab;
        Hub.senderFileMode = true;
        Hub.senderTab = tab;
        senderConnected = false;
        sLogLines.clear();
        pickSort = 0;
        pickLoadSeq++;
        allPickItems.clear();
        pickRows.clear();
        setContentView(R.layout.activity_picker);
        bindPickerViews();
        bindNetBar(SCREEN_SENDER);
        buildTabs(tab);
        if (pickerTitle != null) pickerTitle.setText(TAB_LABELS[tab]);
        configurePickerSort(tab);

        final SenderEngine[] ref = new SenderEngine[1];
        final SenderEngine.Listener l = new SenderEngine.Listener() {
            @Override
            public void onControlState(String text, boolean connected) {
                if (senderEngine != ref[0] || ref[0] == null) return;
                senderConnected = connected;
                if (sStatus != null) sStatus.setText(text);
                if (sTopDot != null) sTopDot.getBackground().mutate().setTint(connected ? 0xFF34D399 : 0xFFFBBF24);
                refreshFooter();
            }

            @Override
            public void onAppState(String pkg, String label, int state, String msg) {
            }

            @Override
            public void onProgress(String overallLine, String[] activeLines, int pct) {
                if (senderEngine != ref[0] || ref[0] == null) return;
                if (sOverall != null) sOverall.setText(overallLine);
                if (sBar != null) sBar.setProgress(Math.max(0, Math.min(100, pct)));
                if (sActive != null) {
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
                showFinishOptions();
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
            Hub.net.start(modeAp(SCREEN_SENDER), false);
        } else {
            Hub.net.setListener(makeNetListener(SCREEN_SENDER));
        }

        if (fresh) {
            senderState = LIST;
            eng.start();
            if (sStatus != null) sStatus.setText("等待新设备连接…");
            if (sTopDot != null) sTopDot.getBackground().mutate().setTint(0xFFFBBF24);
            KeepAlive.start(this, "白驹换机 · " + TAB_LABELS[tab], "正在准备网络…");
        } else {
            Hub.net.resync();
            senderState = eng.isTransferring() ? RUNNING : (eng.isFinished() ? FINISHED : LIST);
            if (sTopDot != null) sTopDot.getBackground().mutate().setTint(senderConnected ? 0xFF34D399 : 0xFFFBBF24);
            if (senderState == RUNNING) {
                showPickerProgress(true);
                hideFinishOptions();
                sStart.setText("传输中…");
                sStart.setEnabled(false);
                sOverall.setText("恢复中…");
            } else if (senderState == FINISHED) {
                showPickerProgress(true);
                showFinishOptions();
            } else {
                hideFinishOptions();
                if (sStatus != null) sStatus.setText(senderConnected ? "已连接 · 可以开始传输" : "等待新设备连接…");
                if (sStart != null) {
                    sStart.setText("开始传输");
                    sStart.setEnabled(false);
                }
            }
            eng.setListener(l);
            eng.resync();
        }
        loadPickerTab(tab);
        refreshFooter();
        updateScreenOn();
    }

    private void bindPickerViews() {
        sStatus = findViewById(R.id.statusText);
        sTopDot = findViewById(R.id.statusDot);
        sSel = findViewById(R.id.selText);
        sOverall = findViewById(R.id.overallText);
        sActive = findViewById(R.id.activeText);
        sLog = findViewById(R.id.logText);
        sBar = findViewById(R.id.overallBar);
        sLogScroll = findViewById(R.id.logScroll);
        sProgressPanel = findViewById(R.id.progressPanel);
        sStart = findViewById(R.id.btnStart);
        bindFinishButton();
        sListScroll = null;
        sListBox = null;
        sListHeader = null;
        sSortAlpha = null;
        sSortSize = null;
        sPresetBtn = null;
        fPath = null;
        fClear = null;
        fPathBar = null;
        fFileHeader = null;
        fSortAlpha = null;
        fSortSize = null;
        fSortType = null;
        fSortTime = null;
        pickerTitle = findViewById(R.id.pickerTitle);
        pickHint = findViewById(R.id.pickHint);
        pickTools = findViewById(R.id.pickTools);
        tabScroll = findViewById(R.id.tabScroll);
        btnPickAll = findViewById(R.id.btnPickAll);
        btnPickNone = findViewById(R.id.btnPickNone);
        btnPickSort1 = findViewById(R.id.btnPickSort1);
        btnPickSort2 = findViewById(R.id.btnPickSort2);
        pickList = findViewById(R.id.pickList);
        pickAdapter = new PickAdapter();
        pickList.setAdapter(pickAdapter);
        pickList.setOnItemClickListener((parent, view, pos, id) -> {
            if (pos >= 0 && pos < pickRows.size()) togglePick(pickRows.get(pos));
        });
        btnPickAll.setOnClickListener(v -> {
            Map<String, AppInfo> m = pickerSelMap(pickerTab);
            if (m == null) return;
            for (PickItem it : allPickItems) {
                if (!it.header && it.payload != null) m.put(it.key, it.payload);
            }
            if (pickAdapter != null) pickAdapter.notifyDataSetChanged();
            refreshFooter();
        });
        btnPickNone.setOnClickListener(v -> {
            Map<String, AppInfo> m = pickerSelMap(pickerTab);
            if (m != null) m.clear();
            if (pickAdapter != null) pickAdapter.notifyDataSetChanged();
            refreshFooter();
        });
        btnPickSort1.setOnClickListener(v -> {
            pickSort = 0;
            updatePickSortButtons();
            rebuildPickRows();
        });
        btnPickSort2.setOnClickListener(v -> {
            pickSort = 1;
            updatePickSortButtons();
            rebuildPickRows();
        });
        btnPickAll.setVisibility(View.VISIBLE);
        btnPickNone.setVisibility(View.VISIBLE);
        View back = findViewById(R.id.btnBack);
        if (back != null) back.setOnClickListener(v -> showSender());
        if (sStart != null) {
            sStart.setOnClickListener(v -> {
                if (senderState == LIST) startUnifiedTransfer();
                else if (senderState == FINISHED) returnToCurrentList();
            });
        }
        updatePickSortButtons();
    }

    private void configurePickerSort(int tab) {
        boolean hasSort = tab == TAB_AUDIO || tab == TAB_IMAGES || tab == TAB_VIDEOS;
        btnPickSort1.setVisibility(hasSort ? View.VISIBLE : View.GONE);
        btnPickSort2.setVisibility(hasSort ? View.VISIBLE : View.GONE);
        if (tab == TAB_AUDIO) {
            btnPickSort1.setText("按名称");
            btnPickSort2.setText("按时间");
        } else if (tab == TAB_IMAGES) {
            btnPickSort1.setText("按时间");
            btnPickSort2.setText("按文件夹");
        } else if (tab == TAB_VIDEOS) {
            btnPickSort1.setText("按时间");
            btnPickSort2.setText("按大小");
        }
        updatePickSortButtons();
    }

    private void updatePickSortButtons() {
        if (btnPickSort1 == null || btnPickSort2 == null) return;
        styleChip(btnPickSort1, pickSort == 0, 0xFF34D399);
        styleChip(btnPickSort2, pickSort == 1, 0xFF34D399);
    }

    private void showPickerProgress(boolean progress) {
        int vis = progress ? View.GONE : View.VISIBLE;
        if (tabScroll != null) tabScroll.setVisibility(vis);
        if (pickTools != null) pickTools.setVisibility(vis);
        if (pickHint != null) pickHint.setVisibility(vis);
        if (pickList != null) pickList.setVisibility(vis);
        if (sProgressPanel != null) sProgressPanel.setVisibility(progress ? View.VISIBLE : View.GONE);
    }

    private void loadPickerTab(int tab) {
        int seq = ++pickLoadSeq;
        smsMsgTotal = 0;
        callTotal = 0;
        allPickItems.clear();
        pickRows.clear();
        if (pickAdapter != null) pickAdapter.notifyDataSetChanged();
        if (pickHint != null) pickHint.setText("正在扫描…");
        if (tab == TAB_WIFI) loadWifiList(tab, seq);
        else if (tab == TAB_CONTACTS) loadContactList(tab, seq);
        else if (tab == TAB_SMS) loadSmsList(tab, seq);
        else if (tab == TAB_CALLS) loadCallList(tab, seq);
        else loadMediaList(tab, seq);
    }

    private static String unescapeXml(String s) {
        if (s == null) return "";
        return s.replace("&quot;", "\"").replace("&apos;", "'").replace("&lt;", "<")
                .replace("&gt;", ">").replace("&amp;", "&");
    }

    private static String stripQuotes(String s) {
        if (s == null) return "";
        s = s.trim();
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) s = s.substring(1, s.length() - 1);
        return s;
    }

    private static String xmlString(String block, String name) {
        Matcher m = Pattern.compile("<string name=\"" + Pattern.quote(name) + "\">(.*?)</string>", Pattern.DOTALL).matcher(block);
        return m.find() ? m.group(1) : null;
    }

    private void loadWifiList(final int tab, final int seq) {
        new Thread(() -> {
            Root.Res r = Root.exec("cat /data/misc/apexdata/com.android.wifi/WifiConfigStore.xml 2>/dev/null || cat /data/misc/wifi/WifiConfigStore.xml 2>/dev/null", 120);
            final List<PickItem> items = new ArrayList<>();
            String err = null;
            if (r.out == null || r.out.trim().isEmpty()) {
                err = "未读取到已保存的 WiFi";
            } else {
                Map<String, PickItem> map = new LinkedHashMap<>();
                try {
                    Matcher nm = Pattern.compile("<Network>(.*?)</Network>", Pattern.DOTALL).matcher(r.out);
                    Matcher sm = Pattern.compile("<int name=\"SecurityType\" value=\"(\\d+)\"").matcher("");
                    while (nm.find()) {
                        String blk = nm.group(1);
                        String ssidRaw = xmlString(blk, "SSID");
                        if (ssidRaw == null) continue;
                        String ssid = stripQuotes(unescapeXml(ssidRaw));
                        if (ssid.isEmpty()) continue;
                        String pskRaw = xmlString(blk, "PreSharedKey");
                        String psk = stripQuotes(unescapeXml(pskRaw == null ? "" : pskRaw));
                        Set<Integer> types = new HashSet<>();
                        sm.reset(blk);
                        while (sm.find()) {
                            try {
                                types.add(Integer.parseInt(sm.group(1)));
                            } catch (Exception ignored) {
                            }
                        }
                        String sec;
                        if (types.contains(2)) sec = "wpa2";
                        else if (types.contains(4)) sec = "wpa3";
                        else if (types.contains(5)) sec = "owe";
                        else if (types.contains(1)) sec = "wep";
                        else if (types.contains(0) || types.isEmpty()) sec = "open";
                        else continue; // EAP 等需要证书/账号的网络不支持
                        boolean hidden = blk.contains("name=\"HiddenSSID\" value=\"true\"");
                        JSONObject extra = new JSONObject();
                        extra.put("ssid", ssid);
                        extra.put("password", psk);
                        extra.put("security", sec);
                        extra.put("hidden", hidden);
                        AppInfo a = new AppInfo();
                        a.type = "wifi";
                        a.pkg = "wifi:" + ssid;
                        a.label = ssid;
                        a.extra = extra;
                        PickItem it = new PickItem();
                        it.key = ssid;
                        it.title = ssid;
                        it.payload = a;
                        String secTxt = "wpa2".equals(sec) ? "WPA2" : "wpa3".equals(sec) ? "WPA3"
                                : "wep".equals(sec) ? "WEP" : "owe".equals(sec) ? "OWE" : "开放";
                        it.baseSub = secTxt + ("open".equals(sec) || "owe".equals(sec) ? "" : " · 密码 " + psk)
                                + (hidden ? " · 隐藏网络" : "");
                        map.put(ssid, it);
                    }
                } catch (Exception e) {
                    err = "解析 WiFi 配置失败";
                }
                if (err == null) {
                    items.addAll(map.values());
                    Collections.sort(items, (a, b) -> {
                        int cmp = COLL.compare(a.title, b.title);
                        return cmp != 0 ? cmp : a.title.compareTo(b.title);
                    });
                }
            }
            final String ferr = err;
            ui.post(() -> {
                if (screen != SCREEN_PICKER || pickerTab != tab || seq != pickLoadSeq) return;
                allPickItems.clear();
                allPickItems.addAll(items);
                rebuildPickRows();
                if (ferr != null && pickHint != null) pickHint.setText(ferr);
            });
        }, "load-wifi").start();
    }

    private void loadContactList(final int tab, final int seq) {
        new Thread(() -> {
            final List<PickItem> items = new ArrayList<>();
            String err = null;
            Root.exec("pm grant " + getPackageName() + " android.permission.READ_CONTACTS", 20);
            if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
                err = "缺少联系人读取权限";
            } else {
                Map<String, ContactAcc> map = new LinkedHashMap<>();
                Cursor c = null;
                try {
                    c = getContentResolver().query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                            new String[]{ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                                    ContactsContract.CommonDataKinds.Phone.NUMBER}, null, null, null);
                    if (c != null) {
                        while (c.moveToNext()) {
                            String id = c.getString(0);
                            if (id == null) continue;
                            String nm = c.getString(1);
                            String num = c.getString(2);
                            ContactAcc acc = map.get(id);
                            if (acc == null) {
                                acc = new ContactAcc();
                                acc.id = id;
                                acc.name = nm == null ? "" : nm.trim();
                                map.put(id, acc);
                            }
                            if (num != null) {
                                num = num.trim();
                                if (!num.isEmpty() && !acc.phones.contains(num)) acc.phones.add(num);
                            }
                        }
                    }
                } catch (Exception e) {
                    err = "读取联系人失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
                } finally {
                    if (c != null) {
                        try {
                            c.close();
                        } catch (Exception ignored) {
                        }
                    }
                }
                if (err == null) {
                    for (ContactAcc acc : map.values()) {
                        String name = acc.name.isEmpty() ? (acc.phones.isEmpty() ? "" : acc.phones.get(0)) : acc.name;
                        if (name.isEmpty()) continue;
                        JSONObject extra = new JSONObject();
                        JSONArray ph = new JSONArray();
                        for (String p : acc.phones) ph.put(p);
                        try {
                            extra.put("name", name);
                            extra.put("phones", ph);
                        } catch (Exception ignored) {
                        }
                        AppInfo a = new AppInfo();
                        a.type = "contact";
                        a.pkg = "contact:" + acc.id;
                        a.label = name;
                        a.extra = extra;
                        PickItem it = new PickItem();
                        it.key = "contact:" + acc.id;
                        it.title = name;
                        it.payload = a;
                        if (acc.phones.isEmpty()) {
                            it.baseSub = "无号码";
                        } else {
                            StringBuilder sb = new StringBuilder();
                            int n = Math.min(2, acc.phones.size());
                            for (int i = 0; i < n; i++) {
                                if (i > 0) sb.append(" / ");
                                sb.append(acc.phones.get(i));
                            }
                            if (acc.phones.size() > n) sb.append(" 等 ").append(acc.phones.size()).append(" 个号码");
                            it.baseSub = sb.toString();
                        }
                        items.add(it);
                    }
                    Collections.sort(items, (a, b) -> {
                        int cmp = COLL.compare(a.title, b.title);
                        return cmp != 0 ? cmp : a.title.compareTo(b.title);
                    });
                }
            }
            final String ferr = err;
            ui.post(() -> {
                if (screen != SCREEN_PICKER || pickerTab != tab || seq != pickLoadSeq) return;
                allPickItems.clear();
                allPickItems.addAll(items);
                rebuildPickRows();
                if (ferr != null && pickHint != null) pickHint.setText(ferr);
            });
        }, "load-contacts").start();
    }

    private static String normPhoneKey(String num) {
        if (num == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < num.length(); i++) {
            char ch = num.charAt(i);
            if (ch >= '0' && ch <= '9') sb.append(ch);
        }
        String d = sb.toString();
        if (d.length() > 11) d = d.substring(d.length() - 11);
        return d;
    }

    private Map<String, String> loadPhoneNameMap() {
        Map<String, String> m = new HashMap<>();
        Cursor c = null;
        try {
            Root.exec("pm grant " + getPackageName() + " android.permission.READ_CONTACTS", 20);
            if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return m;
            c = getContentResolver().query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    new String[]{ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                            ContactsContract.CommonDataKinds.Phone.NUMBER}, null, null, null);
            if (c != null) {
                while (c.moveToNext()) {
                    String nm = c.getString(0);
                    String num = c.getString(1);
                    if (nm == null || nm.trim().isEmpty() || num == null) continue;
                    String k = normPhoneKey(num);
                    if (!k.isEmpty() && !m.containsKey(k)) m.put(k, nm.trim());
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Exception ignored) {
                }
            }
        }
        return m;
    }

    private static String snippet(String s, int max) {
        if (s == null) return "";
        s = s.replace('\n', ' ').replace('\r', ' ').trim();
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private void loadSmsList(final int tab, final int seq) {
        new Thread(() -> {
            final List<PickItem> items = new ArrayList<>();
            String err = null;
            int totalMsgs = 0;
            Root.exec("pm grant " + getPackageName() + " android.permission.READ_SMS", 20);
            if (checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) {
                err = "缺少短信读取权限";
            } else {
                Map<String, String> names = loadPhoneNameMap();
                Map<String, SmsAcc> groups = new LinkedHashMap<>();
                Cursor c = null;
                try {
                    c = getContentResolver().query(Uri.parse("content://sms"),
                            new String[]{"_id", "address", "body", "date", "date_sent", "type", "read", "seen",
                                    "status", "service_center", "subject", "locked", "protocol", "error_code"},
                            null, null, "date ASC");
                    if (c != null) {
                        while (c.moveToNext()) {
                            String addr = c.isNull(1) ? "" : c.getString(1);
                            addr = addr == null ? "" : addr.trim();
                            String key = normPhoneKey(addr);
                            if (key.isEmpty()) key = addr.isEmpty() ? "unknown" : addr;
                            long date = c.isNull(3) ? 0 : c.getLong(3);
                            String body = c.isNull(2) ? "" : c.getString(2);
                            SmsAcc acc = groups.get(key);
                            if (acc == null) {
                                acc = new SmsAcc();
                                acc.address = addr;
                                groups.put(key, acc);
                            }
                            JSONObject m = new JSONObject();
                            try {
                                m.put("address", addr);
                                m.put("body", body);
                                m.put("date", date);
                                m.put("date_sent", c.isNull(4) ? date : c.getLong(4));
                                m.put("type", c.isNull(5) ? 1 : c.getInt(5));
                                m.put("read", c.isNull(6) ? 1 : c.getInt(6));
                                m.put("seen", c.isNull(7) ? 1 : c.getInt(7));
                                m.put("status", c.isNull(8) ? -1 : c.getInt(8));
                                m.put("service_center", c.isNull(9) ? "" : c.getString(9));
                                m.put("subject", c.isNull(10) ? "" : c.getString(10));
                                m.put("locked", c.isNull(11) ? 0 : c.getInt(11));
                                m.put("protocol", c.isNull(12) ? 0 : c.getInt(12));
                                m.put("error_code", c.isNull(13) ? -1 : c.getInt(13));
                            } catch (Exception ignored) {
                            }
                            acc.msgs.put(m);
                            acc.count++;
                            if (date >= acc.latest) {
                                acc.latest = date;
                                acc.latestBody = body;
                                if (!addr.isEmpty()) acc.address = addr;
                            }
                            totalMsgs++;
                        }
                    }
                } catch (Exception e) {
                    err = "读取短信失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
                } finally {
                    if (c != null) {
                        try {
                            c.close();
                        } catch (Exception ignored) {
                        }
                    }
                }
                if (err == null) {
                    for (Map.Entry<String, SmsAcc> en : groups.entrySet()) {
                        SmsAcc acc = en.getValue();
                        String addr = acc.address;
                        String disp = addr.isEmpty() ? "未知号码" : addr;
                        String nm = names.get(normPhoneKey(addr));
                        String title = (nm != null && !nm.isEmpty()) ? nm + "（" + disp + "）" : disp;
                        JSONObject extra = new JSONObject();
                        try {
                            extra.put("address", addr);
                            extra.put("messages", acc.msgs);
                        } catch (Exception ignored) {
                        }
                        AppInfo a = new AppInfo();
                        a.type = "sms";
                        a.pkg = "sms:" + en.getKey();
                        a.label = title;
                        a.extra = extra;
                        PickItem it = new PickItem();
                        it.key = en.getKey();
                        it.title = title;
                        it.payload = a;
                        it.mtime = acc.latest;
                        it.baseSub = acc.count + " 条 · " + (acc.latest > 0 ? fmtTime(acc.latest / 1000) + " · " : "")
                                + snippet(acc.latestBody, 26);
                        items.add(it);
                    }
                    Collections.sort(items, (a, b) -> {
                        if (a.mtime != b.mtime) return a.mtime > b.mtime ? -1 : 1;
                        return a.title.compareTo(b.title);
                    });
                }
            }
            final String ferr = err;
            final int ftotal = totalMsgs;
            ui.post(() -> {
                if (screen != SCREEN_PICKER || pickerTab != tab || seq != pickLoadSeq) return;
                smsMsgTotal = ftotal;
                allPickItems.clear();
                allPickItems.addAll(items);
                rebuildPickRows();
                if (ferr != null && pickHint != null) pickHint.setText(ferr);
            });
        }, "load-sms").start();
    }

    private void loadCallList(final int tab, final int seq) {
        new Thread(() -> {
            final List<PickItem> items = new ArrayList<>();
            String err = null;
            int totalCalls = 0;
            Root.exec("pm grant " + getPackageName() + " android.permission.READ_CALL_LOG", 20);
            if (checkSelfPermission(Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
                err = "缺少通话记录读取权限";
            } else {
                Map<String, String> names = loadPhoneNameMap();
                Map<String, CallAcc> groups = new LinkedHashMap<>();
                Cursor c = null;
                try {
                    c = getContentResolver().query(CallLog.Calls.CONTENT_URI,
                            new String[]{CallLog.Calls.NUMBER, CallLog.Calls.TYPE, CallLog.Calls.DATE,
                                    CallLog.Calls.DURATION, CallLog.Calls.NEW, CallLog.Calls.CACHED_NAME},
                            null, null, CallLog.Calls.DATE + " ASC");
                    if (c != null) {
                        while (c.moveToNext()) {
                            String num = c.isNull(0) ? "" : c.getString(0);
                            num = num == null ? "" : num.trim();
                            String key = normPhoneKey(num);
                            if (key.isEmpty()) key = num.isEmpty() ? "unknown" : num;
                            int type = c.isNull(1) ? 1 : c.getInt(1);
                            long date = c.isNull(2) ? 0 : c.getLong(2);
                            long dur = c.isNull(3) ? 0 : c.getLong(3);
                            int isNew = c.isNull(4) ? 1 : c.getInt(4);
                            String nm = c.isNull(5) ? "" : c.getString(5);
                            nm = nm == null ? "" : nm.trim();
                            CallAcc acc = groups.get(key);
                            if (acc == null) {
                                acc = new CallAcc();
                                acc.number = num;
                                acc.name = nm;
                                groups.put(key, acc);
                            }
                            JSONObject o = new JSONObject();
                            try {
                                o.put("number", num);
                                o.put("type", type);
                                o.put("date", date);
                                o.put("duration", dur);
                                o.put("new", isNew);
                                o.put("name", nm);
                            } catch (Exception ignored) {
                            }
                            acc.calls.put(o);
                            acc.count++;
                            if (date >= acc.latest) {
                                acc.latest = date;
                                if (!num.isEmpty()) acc.number = num;
                                if (!nm.isEmpty()) acc.name = nm;
                            }
                            totalCalls++;
                        }
                    }
                } catch (Exception e) {
                    err = "读取通话记录失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
                } finally {
                    if (c != null) {
                        try {
                            c.close();
                        } catch (Exception ignored) {
                        }
                    }
                }
                if (err == null) {
                    for (Map.Entry<String, CallAcc> en : groups.entrySet()) {
                        CallAcc acc = en.getValue();
                        String num = acc.number;
                        String disp = num.isEmpty() ? "未知号码" : num;
                        String nm = acc.name;
                        if (nm.isEmpty()) {
                            String r = names.get(normPhoneKey(num));
                            if (r != null) nm = r;
                        }
                        String title = nm.isEmpty() ? disp : nm + "（" + disp + "）";
                        JSONObject extra = new JSONObject();
                        try {
                            extra.put("number", num);
                            extra.put("name", nm);
                            extra.put("calls", acc.calls);
                        } catch (Exception ignored) {
                        }
                        AppInfo a = new AppInfo();
                        a.type = "call";
                        a.pkg = "call:" + en.getKey();
                        a.label = title;
                        a.extra = extra;
                        PickItem it = new PickItem();
                        it.key = en.getKey();
                        it.title = title;
                        it.payload = a;
                        it.mtime = acc.latest;
                        it.baseSub = acc.count + " 次通话 · 最近 " + (acc.latest > 0 ? fmtTime(acc.latest / 1000) : "未知时间");
                        items.add(it);
                    }
                    Collections.sort(items, (a, b) -> {
                        if (a.mtime != b.mtime) return a.mtime > b.mtime ? -1 : 1;
                        return a.title.compareTo(b.title);
                    });
                }
            }
            final String ferr = err;
            final int ftotal = totalCalls;
            ui.post(() -> {
                if (screen != SCREEN_PICKER || pickerTab != tab || seq != pickLoadSeq) return;
                callTotal = ftotal;
                allPickItems.clear();
                allPickItems.addAll(items);
                rebuildPickRows();
                if (ferr != null && pickHint != null) pickHint.setText(ferr);
            });
        }, "load-calls").start();
    }

    private void loadMediaList(final int tab, final int seq) {
        final String[] exts;
        if (tab == TAB_AUDIO) {
            exts = new String[]{"mp3", "m4a", "aac", "wav", "amr", "ogg", "flac", "opus", "wma"};
        } else if (tab == TAB_IMAGES) {
            exts = new String[]{"jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif"};
        } else {
            exts = new String[]{"mp4", "mkv", "avi", "mov", "3gp", "webm", "flv", "ts", "m4v", "wmv", "mts"};
        }
        new Thread(() -> {
            StringBuilder cmd = new StringBuilder("find /data/media/0 \\( -path /data/media/0/Android -o -name '.*' \\) -prune -o -type f \\( ");
            for (int i = 0; i < exts.length; i++) {
                if (i > 0) cmd.append(" -o ");
                cmd.append("-iname '*.").append(exts[i]).append("'");
            }
            cmd.append(" \\) -printf '%s|%T@|%p\\n' 2>/dev/null");
            Root.Res r = Root.exec(cmd.toString(), 180);
            final List<PickItem> items = new ArrayList<>();
            final String prefix = "/data/media/0/";
            for (String line : r.out.split("\n")) {
                line = line.trim();
                if (line.isEmpty()) continue;
                String[] p = line.split("\\|", 3);
                if (p.length < 3) continue;
                String path = p[2].trim();
                if (!path.startsWith(prefix)) continue;
                String rel = path.substring(prefix.length());
                if (rel.isEmpty() || rel.startsWith("Android/") || rel.contains("/.")) continue;
                long size = parseLongSafe(p[0]);
                long mt = 0;
                try {
                    mt = (long) Double.parseDouble(p[1]);
                } catch (Exception ignored) {
                }
                int slash = rel.lastIndexOf('/');
                String folder = slash > 0 ? rel.substring(0, slash) : "";
                String name = slash >= 0 ? rel.substring(slash + 1) : rel;
                AppInfo a = new AppInfo();
                a.type = "file";
                a.isFile = true;
                a.isDir = false;
                a.relPath = rel;
                a.pkg = "file:" + rel;
                a.label = name;
                a.sizeKb = size > 0 ? (size + 1023) / 1024 : 0;
                a.withData = true;
                PickItem it = new PickItem();
                it.key = rel;
                it.title = name;
                it.folder = folder;
                it.size = size;
                it.mtime = mt;
                it.payload = a;
                items.add(it);
            }
            ui.post(() -> {
                if (screen != SCREEN_PICKER || pickerTab != tab || seq != pickLoadSeq) return;
                allPickItems.clear();
                allPickItems.addAll(items);
                rebuildPickRows();
            });
        }, "load-media").start();
    }

    private String mediaSub(PickItem it) {
        String s = "";
        if (it.folder != null && !it.folder.isEmpty()) s += it.folder + " · ";
        s += Proto.fmt(it.size);
        if (it.mtime > 0) s += " · " + fmtTime(it.mtime);
        return s;
    }

    private void rebuildPickRows() {
        pickRows.clear();
        if (pickerTab == TAB_WIFI || pickerTab == TAB_CONTACTS || pickerTab == TAB_SMS || pickerTab == TAB_CALLS) {
            pickRows.addAll(allPickItems);
        } else if (pickerTab == TAB_AUDIO) {
            List<PickItem> tmp = new ArrayList<>(allPickItems);
            final int mode = pickSort;
            Collections.sort(tmp, (a, b) -> {
                if (mode == 1 && a.mtime != b.mtime) return a.mtime > b.mtime ? -1 : 1;
                if (mode == 0) {
                    int c = COLL.compare(a.title, b.title);
                    if (c != 0) return c;
                }
                return a.title.compareTo(b.title);
            });
            for (PickItem it : tmp) {
                it.baseSub = "";
                it.sub = mediaSub(it);
                pickRows.add(it);
            }
        } else if (pickerTab == TAB_IMAGES) {
            List<PickItem> tmp = new ArrayList<>(allPickItems);
            if (pickSort == 1) {
                Set<String> fs = new HashSet<>();
                List<String> folders = new ArrayList<>();
                for (PickItem it : tmp) {
                    String f = it.folder == null ? "" : it.folder;
                    if (fs.add(f)) folders.add(f);
                }
                Collections.sort(folders, (a, b) -> {
                    int c = COLL.compare(a, b);
                    return c != 0 ? c : a.compareTo(b);
                });
                for (String f : folders) {
                    List<PickItem> group = new ArrayList<>();
                    for (PickItem it : tmp) {
                        if ((it.folder == null ? "" : it.folder).equals(f)) group.add(it);
                    }
                    Collections.sort(group, (a, b) -> {
                        if (a.mtime != b.mtime) return a.mtime > b.mtime ? -1 : 1;
                        int c = COLL.compare(a.title, b.title);
                        return c != 0 ? c : a.title.compareTo(b.title);
                    });
                    PickItem h = new PickItem();
                    h.header = true;
                    h.title = (f.isEmpty() ? "根目录" : f) + " · " + group.size() + " 张";
                    pickRows.add(h);
                    for (PickItem it : group) {
                        it.baseSub = "";
                        it.sub = Proto.fmt(it.size) + (it.mtime > 0 ? " · " + fmtTime(it.mtime) : "");
                        pickRows.add(it);
                    }
                }
            } else {
                Collections.sort(tmp, (a, b) -> {
                    if (a.mtime != b.mtime) return a.mtime > b.mtime ? -1 : 1;
                    int c = COLL.compare(a.title, b.title);
                    return c != 0 ? c : a.title.compareTo(b.title);
                });
                for (PickItem it : tmp) {
                    it.baseSub = "";
                    it.sub = mediaSub(it);
                    pickRows.add(it);
                }
            }
        } else if (pickerTab == TAB_VIDEOS) {
            List<PickItem> tmp = new ArrayList<>(allPickItems);
            final int mode = pickSort;
            Collections.sort(tmp, (a, b) -> {
                if (mode == 1 && a.size != b.size) return a.size > b.size ? -1 : 1;
                if (mode == 0 && a.mtime != b.mtime) return a.mtime > b.mtime ? -1 : 1;
                int c = COLL.compare(a.title, b.title);
                return c != 0 ? c : a.title.compareTo(b.title);
            });
            for (PickItem it : tmp) {
                it.baseSub = "";
                it.sub = mediaSub(it);
                pickRows.add(it);
            }
        }
        if (pickHint != null && screen == SCREEN_PICKER) {
            int n = allPickItems.size();
            if (pickerTab == TAB_WIFI) pickHint.setText("共 " + n + " 个已保存的 WiFi");
            else if (pickerTab == TAB_CONTACTS) pickHint.setText("共 " + n + " 位联系人 · 按拼音首字母排序");
            else if (pickerTab == TAB_AUDIO) pickHint.setText("共 " + n + " 个音频 · " + (pickSort == 0 ? "按名称排序" : "按时间排序"));
            else if (pickerTab == TAB_IMAGES) pickHint.setText("共 " + n + " 张图片 · " + (pickSort == 0 ? "按时间排序" : "按文件夹分组"));
            else if (pickerTab == TAB_VIDEOS) pickHint.setText("共 " + n + " 个视频 · " + (pickSort == 0 ? "按时间排序" : "按大小排序"));
            else if (pickerTab == TAB_SMS) pickHint.setText("共 " + n + " 个会话 · " + smsMsgTotal + " 条短信 · 按最近时间排序");
            else if (pickerTab == TAB_CALLS) pickHint.setText("共 " + n + " 个号码 · " + callTotal + " 条通话记录 · 按最近时间排序");
        }
        if (pickAdapter != null) pickAdapter.notifyDataSetChanged();
    }

    private void togglePick(PickItem it) {
        if (it == null || it.header || it.payload == null) return;
        Map<String, AppInfo> m = pickerSelMap(pickerTab);
        if (m == null) return;
        if (m.containsKey(it.key)) m.remove(it.key);
        else m.put(it.key, it.payload);
        if (pickAdapter != null) pickAdapter.notifyDataSetChanged();
        refreshFooter();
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
        findViewById(R.id.btnBack).setOnClickListener(v -> tryGoHome());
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
                updateScreenOn();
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
                updateScreenOn();
                if (rResult != null) rResult.setVisibility(View.GONE);
            }

            @Override
            public void onRestoreResult(boolean success, String title, String detail) {
                if (receiverEngine != ref[0] || ref[0] == null) return;
                updateScreenOn();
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
            Hub.net.start(modeAp(SCREEN_RECEIVER), true);
        } else {
            Hub.net.setListener(makeNetListener(SCREEN_RECEIVER));
        }

        if (fresh) {
            new Thread(() -> Root.exec("pm grant " + getPackageName() + " android.permission.WRITE_CONTACTS", 20), "grant-contacts").start();
            eng.start();
            rResult.setVisibility(View.GONE);
            KeepAlive.start(this, "白驹换机 · 接收端", "正在准备网络…");
        } else {
            Hub.net.resync();
            eng.setListener(l);
            eng.resync();
        }
        updateNetButtons();
        updateScreenOn();
    }
}

package com.thermalhunter.ui;

import com.thermalhunter.core.L;
import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.Switch;
import android.widget.TextView;

import com.thermalhunter.R;
import com.thermalhunter.core.Analyzer;
import com.thermalhunter.core.Analyzer.Entity;
import com.thermalhunter.core.ModuleStatus;
import com.thermalhunter.core.Monitor;
import com.thermalhunter.core.ReleaseUpdate;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity implements Monitor.Listener {

    private static final int[] TABS = {R.string.tab_heat, R.string.tab_ksu, R.string.tab_lsp, R.string.tab_wake};
    private static final int[] MODE_NAMES = {R.string.mode_auto, R.string.mode_root, R.string.mode_shizuku};
    private static final int[] MODE_DESCS = {R.string.mode_auto_desc, R.string.mode_root_desc, R.string.mode_shizuku_desc};

    /** 底部导航：监控 / 耗电 / 工具 / 设置。 */
    static final String EXTRA_PAGE = "page";
    static final int PAGE_MONITOR = 0, PAGE_DRAIN = 1, PAGE_TOOLS = 2, PAGE_SETTINGS = 3;
    private static final int[] PAGE_NAMES = {R.string.page_monitor, R.string.page_drain, R.string.page_tools, R.string.page_settings};
    private static final int[] PAGE_ICONS = {R.drawable.ic_monitor, R.drawable.ic_battery, R.drawable.ic_tools, R.drawable.ic_tune};

    private Monitor mon;
    private SharedPreferences prefs;
    private Ui u;
    private AppPicker appPicker;
    private RootHideUi rootHideUi;
    private boolean checkingUpdate;
    private TextView updateStatus;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private Analyzer.Result result;
    /** 监控页列表的分段：热源 / KSU / LSP / 唤醒。 */
    private int tab;
    private int page = -1;
    private boolean pendingFloat;
    private String connMode = "";

    private TextView headDevice, modeChip, banner, emptyText, loadSummary, snack;
    private TextView heroLabel, heroTemp, heroTempSub, heroPowerLabel, heroPower, heroPowerSub, heroPeak;
    private View heroHeatDot;
    private TempSparkline heroSparkline;
    private LinearLayout hero, clusterRow;
    private ImageView floatBtn;
    private TextView profStatus;
    private final int[] tabCounts = new int[TABS.length];
    private final int[] lastTabCounts = new int[]{-1, -1, -1, -1};
    // 只在状态变化时重设背景/文字，避免每次刷新触发全树 requestLayout
    private int lastCleanState = -1;
    private int lastSelectedTab = -1;
    private int lastHeroHeatColor;
    private String lastChipMode;
    private String lastDeviceText;
    private String lastBannerMsg;
    private int lastBannerColor;
    private int listScrollState = AbsListView.OnScrollListener.SCROLL_STATE_IDLE;
    private Analyzer.Result pendingResult;
    private boolean monitorDirty;
    private final Runnable flushPending = () -> {
        if (listScrollState == AbsListView.OnScrollListener.SCROLL_STATE_IDLE
                && page == PAGE_MONITOR && pendingResult != null) {
            Analyzer.Result r = pendingResult;
            pendingResult = null;
            render(r);
        }
    };
    private final TextView[] tabViews = new TextView[TABS.length];
    private final View[] tabIndicators = new View[TABS.length];
    private ListView list;
    // 监控页的异常 / 清理卡片
    private LinearLayout cleanCard;
    private View cleanDot;
    private TextView cleanTitle, cleanSub, cleanAction;
    // 底部导航与各页
    private final View[] pages = new View[PAGE_NAMES.length];
    private final View[][] navItems = new View[PAGE_NAMES.length][]; // {item, pill, icon, label, dot}
    private DrainPage drainPage;
    private LinearLayout settingsBody;
    private TextView settingsConnDesc, settingsModeVal;
    private TextView toolHideDesc, toolVpnDesc, toolCompatDesc, toolShotDesc, toolLimitsDesc, toolFloatDesc, toolRefreshDesc;
    private TextView toolHideVal, toolVpnVal, toolCompatVal, toolShotVal, toolLimitsVal, toolRefreshVal;
    private Switch toolFloatSwitch;
    private boolean syncingFloatSwitch;
    private final EntityAdapter adapter = new EntityAdapter();
    private final Runnable hideSnack = () -> snack.animate().alpha(0f).translationY(20f).setDuration(200)
            .withEndAction(() -> snack.setVisibility(View.GONE)).start();

    // ------------------------------------------------------------------ 生命周期

    /** 按设置里选的语言显示界面。 */
    @Override
    protected void attachBaseContext(android.content.Context base) {
        super.attachBaseContext(L.wrap(base));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("settings", MODE_PRIVATE);
        u = new Ui(this);
        appPicker = new AppPicker(this, u);
        getWindow().setStatusBarColor(u.bg);
        getWindow().setNavigationBarColor(u.card); // 与底部导航栏同色
        mon = Monitor.get(this);
        rootHideUi = new RootHideUi(this, u, mon, appPicker, this::refreshToolDescs);
        setContentView(buildLayout());
        int p = savedInstanceState != null ? savedInstanceState.getInt(EXTRA_PAGE, PAGE_MONITOR)
                : getIntent().getIntExtra(EXTRA_PAGE, PAGE_MONITOR);
        selectPage(p);
        syncVpnHideConfig(); // 把名单写到 system 可读的配置，VPN 隐身统一由 system_server 层按名单完成
        syncScreenshotConfig(); // 截图限制解除名单同理
        DrainWatcher.schedule(this); // 后台耗电监测（按设置开关）
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent.hasExtra(EXTRA_PAGE)) selectPage(intent.getIntExtra(EXTRA_PAGE, PAGE_MONITOR));
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt(EXTRA_PAGE, page);
    }

    /** 只在界面可见时订阅采样；悬浮窗开启时由悬浮窗单独订阅。 */
    @Override
    protected void onResume() {
        super.onResume();
        FloatService.stateListener = this::updateFloatBtn;
        updateFloatBtn();
        mon.addListener(this);
        if (pendingFloat) {
            pendingFloat = false;
            if (Settings.canDrawOverlays(this)) startFloat();
            else snack(L.s(R.string.float_perm_denied), false);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        ui.removeCallbacks(flushPending);
        mon.removeListener(this);
        FloatService.stateListener = null;
    }

    @Override
    protected void onDestroy() {
        appPicker.close();
        if (rootHideUi != null) rootHideUi.close();
        super.onDestroy();
    }

    @Override
    public void onUpdate(Analyzer.Result r) {
        result = r;
        connMode = r.snap.optString("mode");
        updateSettingsConn();
        navDot(PAGE_MONITOR, r.badCount > 0);
        navDot(PAGE_DRAIN, drainPage.hasBad());
        if (page != PAGE_MONITOR) {
            monitorDirty = true;
            return;
        }
        // 列表正在手指拖动或惯性滑动时暂存快照，停稳后再刷，杜绝滚动中途卡顿与跳动
        if (listScrollState != AbsListView.OnScrollListener.SCROLL_STATE_IDLE) {
            pendingResult = r;
            return;
        }
        pendingResult = null;
        monitorDirty = false;
        render(r);
    }

    @Override
    public void onStatus(String msg, boolean error) {
        banner(msg, error ? u.bad : u.warn);
        if (error) {
            connMode = "";
            chip("");
            updateSettingsConn();
        }
    }

    /** 不在监控页时放慢采样（5 秒），只用于保持连接状态与导航提示点。 */
    @Override
    public boolean wantsFast() {
        return page == PAGE_MONITOR;
    }

    /** 仅在监控页查看 KSU/LSP 模块标签时请求 simpleperf 自动归因，平时零开销。 */
    @Override
    public boolean wantsProfiling() {
        return Monitor.wantsProfilingFor(page == PAGE_MONITOR, tab);
    }

    Monitor mon() {
        return mon;
    }

    /** 当前连接方式："root" / "shell" / ""（未连接）。 */
    String connMode() {
        return connMode;
    }

    // ------------------------------------------------------------------ 布局

    private View buildLayout() {
        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(u.bg);
        frame.setFitsSystemWindows(true);
        LinearLayout rootView = u.col();
        frame.addView(rootView, new FrameLayout.LayoutParams(-1, -1));

        FrameLayout pageHost = new FrameLayout(this);
        rootView.addView(pageHost, new LinearLayout.LayoutParams(-1, 0, 1));
        pages[PAGE_MONITOR] = buildMonitorPage();
        drainPage = new DrainPage(this, u);
        pages[PAGE_DRAIN] = drainPage.view;
        pages[PAGE_TOOLS] = buildToolsPage();
        pages[PAGE_SETTINGS] = buildSettingsPage();
        for (View v : pages) {
            v.setVisibility(View.GONE);
            pageHost.addView(v, new FrameLayout.LayoutParams(-1, -1));
        }
        rootView.addView(buildNav());

        // 轻提示（替代系统 Toast），位于底部导航上方
        snack = u.text("", 13, Color.WHITE, false);
        snack.setPadding(u.dp(16), u.dp(12), u.dp(16), u.dp(12));
        snack.setLineSpacing(u.dp(2), 1f);
        snack.setElevation(u.dp(6));
        snack.setVisibility(View.GONE);
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        sp.setMargins(u.dp(16), 0, u.dp(16), u.dp(80));
        frame.addView(snack, sp);
        return frame;
    }

    // ------------------------------------------------------------------ 底部导航

    private View buildNav() {
        LinearLayout nav = new LinearLayout(this);
        nav.setBackgroundColor(u.card);
        nav.setPadding(u.dp(8), u.dp(6), u.dp(8), u.dp(6));
        nav.setElevation(u.dp(8));
        for (int i = 0; i < PAGE_NAMES.length; i++) {
            final int idx = i;
            LinearLayout item = u.col();
            item.setGravity(Gravity.CENTER_HORIZONTAL);
            item.setPadding(0, u.dp(4), 0, u.dp(4));
            item.setBackground(u.ripple(Ui.round(Color.TRANSPARENT, u.dp(16))));
            FrameLayout pill = new FrameLayout(this);
            ImageView icon = new ImageView(this);
            icon.setImageResource(PAGE_ICONS[i]);
            pill.addView(icon, new FrameLayout.LayoutParams(u.dp(22), u.dp(22), Gravity.CENTER));
            View dot = new View(this);
            GradientDrawable dd = new GradientDrawable();
            dd.setShape(GradientDrawable.OVAL);
            dd.setColor(u.bad);
            dd.setStroke(u.dp(1.5f), u.card);
            dot.setBackground(dd);
            dot.setVisibility(View.GONE);
            FrameLayout.LayoutParams dp = new FrameLayout.LayoutParams(u.dp(9), u.dp(9), Gravity.TOP | Gravity.END);
            dp.setMargins(0, u.dp(3), u.dp(14), 0);
            pill.addView(dot, dp);
            item.addView(pill, new LinearLayout.LayoutParams(u.dp(60), u.dp(30)));
            TextView label = u.text(L.s(PAGE_NAMES[i]), 11, u.dim, true);
            item.addView(label, Ui.lp(-2, -2, 0, u.dp(3), 0, 0));
            item.setContentDescription(L.s(PAGE_NAMES[i]));
            item.setOnClickListener(v -> selectPage(idx));
            navItems[i] = new View[]{item, pill, icon, label, dot};
            nav.addView(item, Ui.weight(1));
        }
        return nav;
    }

    private void selectPage(int p) {
        if (p < 0 || p >= pages.length) p = PAGE_MONITOR;
        if (p == page) {
            // 再次点击当前页：回到顶部
            if (p == PAGE_MONITOR && list != null) list.smoothScrollToPosition(0);
            else if (pages[p] instanceof android.widget.ScrollView) ((android.widget.ScrollView) pages[p]).smoothScrollTo(0, 0);
            return;
        }
        int prev = page;
        page = p;
        for (int i = 0; i < pages.length; i++) {
            boolean sel = i == p;
            if (sel) {
                pages[i].setVisibility(View.VISIBLE);
                if (prev >= 0) {
                    pages[i].setAlpha(0f);
                    pages[i].setTranslationY(u.dp(8));
                    pages[i].animate().alpha(1f).translationY(0).setDuration(160).start();
                }
            } else {
                pages[i].setVisibility(View.GONE);
            }
            View[] n = navItems[i];
            n[1].setBackground(sel ? Ui.round(Ui.tint(u.accent), u.dp(15)) : null);
            ((ImageView) n[2]).setColorFilter(sel ? u.accent : u.dim);
            ((TextView) n[3]).setTextColor(sel ? u.accent : u.dim);
        }
        if (p == PAGE_MONITOR && (monitorDirty || pendingResult != null) && result != null) {
            monitorDirty = false;
            pendingResult = null;
            render(result);
        }
        if (p == PAGE_DRAIN) drainPage.onShown();
        if (p == PAGE_SETTINGS) fillSettings(); // 每次进入重建，开关状态与其他页保持一致
        if (p == PAGE_TOOLS) {
            appPicker.warm();
            refreshToolDescs();
        }
        mon.kick(); // 采样间隔或自动归因需求可能变化
    }

    private void navDot(int p, boolean on) {
        setVis(navItems[p][4], on ? View.VISIBLE : View.GONE);
    }

    @Override
    public void onBackPressed() {
        if (page != PAGE_MONITOR) selectPage(PAGE_MONITOR);
        else super.onBackPressed();
    }

    // ------------------------------------------------------------------ 监控页

    private View buildMonitorPage() {
        // 头部（随列表一起滚动）
        LinearLayout header = u.col();
        header.setPadding(u.dp(16), u.dp(10), u.dp(16), u.dp(4));

        // 顶栏：紧凑单副标题行 + 悬浮窗入口
        LinearLayout top = u.row();
        LinearLayout titleCol = u.col();
        LinearLayout titleRow = u.row();
        titleRow.addView(u.text(L.s(R.string.app_name), 22, u.fg, true));
        modeChip = u.chip("", u.dim);
        titleRow.addView(modeChip, Ui.lp(-2, -2, u.dp(8), 0, 0, 0));
        titleCol.addView(titleRow);
        headDevice = u.text(L.s(R.string.connecting), 11, u.dim, false);
        headDevice.setSingleLine(true);
        headDevice.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(headDevice, Ui.lp(-1, -2, 0, u.dp(2), 0, 0));
        top.addView(titleCol, Ui.weight(1));
        floatBtn = u.iconButton(R.drawable.ic_float, L.s(R.string.float_channel), v -> toggleFloat());
        top.addView(floatBtn, Ui.lp(u.dp(42), u.dp(42), u.dp(8), 0, 0, 0));
        header.addView(top);
        chip("");

        // 统一遥测摘要卡：扁平中性底色（仅温度数字与状态点着色），合并温度/功耗 + 实时负载/CPU 各簇
        hero = u.col();
        hero.setBackground(u.card(u.dp(18)));

        // 上半区：温度 + 实时微曲线 | 放电功耗 + 详情箭头（可点击进 61 温区明细）
        LinearLayout heroTop = new LinearLayout(this);
        heroTop.setGravity(Gravity.TOP);
        heroTop.setPadding(u.dp(14), u.dp(12), u.dp(14), u.dp(11));
        heroTop.setBackground(rippleMask(18));
        heroTop.setOnClickListener(v -> showThermalSheet());

        LinearLayout hl = u.col();
        LinearLayout hLabelRow = u.row();
        heroHeatDot = new View(this);
        GradientDrawable hdd = new GradientDrawable();
        hdd.setShape(GradientDrawable.OVAL);
        hdd.setColor(u.dim);
        heroHeatDot.setBackground(hdd);
        hLabelRow.addView(heroHeatDot, Ui.lp(u.dp(6), u.dp(6), 0, 0, u.dp(6), 0));
        heroLabel = u.text(L.s(R.string.temp_soc), 12, u.dim, false);
        hLabelRow.addView(heroLabel);
        heroPeak = u.text("", 11, u.dim, false);
        heroPeak.setFontFeatureSettings("tnum");
        heroPeak.setVisibility(View.GONE);
        hLabelRow.addView(heroPeak, Ui.lp(-2, -2, u.dp(6), 0, 0, 0));
        hl.addView(hLabelRow);

        LinearLayout tempValRow = u.row();
        heroTemp = u.text("--", 32, u.fg, true);
        heroTemp.setFontFeatureSettings("tnum");
        tempValRow.addView(heroTemp);
        heroSparkline = new TempSparkline(this);
        heroSparkline.setVisibility(View.GONE);
        tempValRow.addView(heroSparkline, Ui.lp(u.dp(56), u.dp(22), u.dp(10), 0, 0, 0));
        hl.addView(tempValRow, Ui.lp(-1, -2, 0, u.dp(1), 0, 0));

        heroTempSub = u.text("", 12, u.dim, false);
        heroTempSub.setFontFeatureSettings("tnum");
        heroTempSub.setSingleLine(true);
        heroTempSub.setEllipsize(TextUtils.TruncateAt.END);
        hl.addView(heroTempSub, Ui.lp(-1, -2, 0, u.dp(2), 0, 0));
        heroTop.addView(hl, Ui.weight(1));

        View vDiv = new View(this);
        vDiv.setBackgroundColor(u.stroke);
        LinearLayout.LayoutParams vDivLp = Ui.lp(u.dp(1), u.dp(54), u.dp(10), u.dp(6), u.dp(12), 0);
        heroTop.addView(vDiv, vDivLp);

        LinearLayout hr = u.col();
        hr.setGravity(Gravity.END);
        LinearLayout pLabelRow = u.row();
        pLabelRow.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        heroPowerLabel = u.text(L.s(R.string.power_discharge), 12, u.dim, false);
        pLabelRow.addView(heroPowerLabel);
        TextView chev = u.text("›", 14, u.dim, false);
        chev.setIncludeFontPadding(false);
        pLabelRow.addView(chev, Ui.lp(-2, -2, u.dp(4), 0, 0, u.dp(1)));
        hr.addView(pLabelRow);
        heroPower = u.text("--", 24, u.fg, true);
        heroPower.setFontFeatureSettings("tnum");
        hr.addView(heroPower, Ui.lp(-2, -2, 0, u.dp(5), 0, 0));
        heroPowerSub = u.text("", 12, u.dim, false);
        heroPowerSub.setFontFeatureSettings("tnum");
        heroPowerSub.setSingleLine(true);
        hr.addView(heroPowerSub, Ui.lp(-2, -2, 0, u.dp(6), 0, 0));
        heroTop.addView(hr);
        hero.addView(heroTop);

        // 内部分隔线
        View hDiv = new View(this);
        hDiv.setBackgroundColor(u.stroke);
        hero.addView(hDiv, Ui.lp(-1, u.dp(1), u.dp(14), 0, u.dp(14), 0));

        // 下半区：实时负载 + CPU 各簇紧凑条
        LinearLayout load = u.col();
        load.setPadding(u.dp(14), u.dp(9), u.dp(14), u.dp(11));
        LinearLayout lt = u.row();
        lt.addView(u.text(L.s(R.string.realtime_load), 13, u.fg, true), Ui.weight(1));
        loadSummary = u.text("", 12, u.dim, false);
        loadSummary.setFontFeatureSettings("tnum");
        lt.addView(loadSummary);
        load.addView(lt);
        clusterRow = new LinearLayout(this);
        load.addView(clusterRow, Ui.lp(-1, -2, 0, u.dp(7), 0, 0));
        hero.addView(load);
        header.addView(hero, Ui.lp(-1, -2, 0, u.dp(10), 0, 0));

        // 紧凑状态 / 一键清理操作条（仅存在异常时呈现红色主 CTA，避免多色块争抢焦点）
        cleanCard = u.row();
        cleanCard.setPadding(u.dp(12), u.dp(9), u.dp(10), u.dp(9));
        cleanCard.setMinimumHeight(u.dp(48));
        cleanDot = new View(this);
        GradientDrawable cdd = new GradientDrawable();
        cdd.setShape(GradientDrawable.OVAL);
        cdd.setColor(u.good);
        cleanDot.setBackground(cdd);
        cleanCard.addView(cleanDot, Ui.lp(u.dp(8), u.dp(8), u.dp(2), 0, u.dp(10), 0));
        LinearLayout cc = u.col();
        cleanTitle = u.text(L.s(R.string.detecting), 14, u.fg, true);
        cleanTitle.setSingleLine(true);
        cleanTitle.setEllipsize(TextUtils.TruncateAt.END);
        cleanSub = u.text("", 12, u.dim, false);
        cleanSub.setSingleLine(true);
        cleanSub.setEllipsize(TextUtils.TruncateAt.END);
        cc.addView(cleanTitle);
        cc.addView(cleanSub, Ui.lp(-1, -2, 0, u.dp(1), 0, 0));
        cleanCard.addView(cc, Ui.weight(1));
        cleanAction = u.text(L.s(R.string.clean_action), 12, Color.WHITE, true);
        cleanAction.setPadding(u.dp(13), u.dp(7), u.dp(13), u.dp(7));
        cleanCard.addView(cleanAction, Ui.lp(-2, -2, u.dp(8), 0, 0, 0));
        cleanCard.setOnClickListener(v -> confirmClean());
        header.addView(cleanCard, Ui.lp(-1, -2, 0, u.dp(8), 0, 0));
        paintCleanCard(0);

        // 提示条
        banner = u.note("", u.warn);
        banner.setTextSize(12);
        banner.setVisibility(View.GONE);
        header.addView(banner, Ui.lp(-1, -2, 0, u.dp(8), 0, 0));

        // 轻量下划线式分段标签（取消高饱和实心蓝底，让视线直达排行列表）
        LinearLayout tabWrap = u.col();
        LinearLayout tabs = new LinearLayout(this);
        for (int i = 0; i < TABS.length; i++) {
            final int idx = i;
            LinearLayout cell = u.col();
            cell.setGravity(Gravity.CENTER_HORIZONTAL);
            cell.setMinimumHeight(u.dp(44));
            cell.setBackground(rippleMask(8));
            TextView t = u.text(L.s(TABS[i]), 13, u.dim, true);
            t.setGravity(Gravity.CENTER);
            t.setSingleLine(true);
            t.setPadding(u.dp(2), u.dp(11), u.dp(2), u.dp(8));
            View ind = new View(this);
            ind.setBackground(Ui.round(u.accent, u.dp(2)));
            cell.addView(t);
            cell.addView(ind, Ui.lp(u.dp(28), u.dp(2.5f), 0, 0, 0, 0));
            cell.setOnClickListener(v -> {
                if (tab == idx) return;
                boolean prevProf = wantsProfiling();
                tab = idx;
                updateTabs();
                if (result != null) render(result);
                if (wantsProfiling() != prevProf) mon.kick();
            });
            tabViews[i] = t;
            tabIndicators[i] = ind;
            tabs.addView(cell, Ui.weight(1));
        }
        tabWrap.addView(tabs);
        View tabLine = new View(this);
        tabLine.setBackgroundColor(u.stroke);
        tabWrap.addView(tabLine, new LinearLayout.LayoutParams(-1, u.dp(1)));
        header.addView(tabWrap, Ui.lp(-1, -2, 0, u.dp(8), 0, u.dp(4)));
        updateTabs();

        // 自动归因状态（仅 LSP 模块页、root 模式）
        profStatus = u.note("", u.dim);
        profStatus.setTextSize(12);
        profStatus.setVisibility(View.GONE);
        header.addView(profStatus, Ui.lp(-1, -2, 0, u.dp(6), 0, u.dp(4)));

        list = new ListView(this);
        list.setDivider(null);
        list.setSelector(new ColorDrawable(Color.TRANSPARENT)); // 卡片自带水波纹
        list.setPadding(0, 0, 0, u.dp(12));
        list.setClipToPadding(false);
        list.setVerticalScrollBarEnabled(false);
        list.addHeaderView(header, null, false);
        LinearLayout footer = new LinearLayout(this);
        emptyText = u.text(L.s(R.string.collecting), 13, u.dim, false);
        emptyText.setGravity(Gravity.CENTER);
        emptyText.setPadding(u.dp(24), u.dp(36), u.dp(24), u.dp(36));
        footer.addView(emptyText, new LinearLayout.LayoutParams(-1, -2));
        list.addFooterView(footer, null, false);
        list.setAdapter(adapter);
        list.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(AbsListView view, int scrollState) {
                listScrollState = scrollState;
                ui.removeCallbacks(flushPending);
                if (scrollState == SCROLL_STATE_IDLE && pendingResult != null) {
                    ui.postDelayed(flushPending, 120);
                }
            }

            @Override
            public void onScroll(AbsListView view, int firstVisibleItem, int visibleItemCount, int totalItemCount) {
            }
        });
        list.setOnItemClickListener((p, v, pos, id) -> {
            Object o = p.getItemAtPosition(pos);
            if (o instanceof Entity) showDetail((Entity) o);
        });
        return list;
    }

    /** 透明底可点击区域的圆角水波纹遮罩（不遮盖父卡片描边）。 */
    private android.graphics.drawable.Drawable rippleMask(int radiusDp) {
        return new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(Ui.alpha(u.fg, 0x1F)),
                null, Ui.round(Color.WHITE, u.dp(radiusDp)));
    }

    /** 异常状态条配色：有异常为红色强调主 CTA；无异常为克制中性单行提示。 */
    private void paintCleanCard(int bad) {
        int state = bad > 0 ? 1 : 0;
        if (state == lastCleanState) return;
        lastCleanState = state;
        int c = bad > 0 ? u.bad : u.good;
        GradientDrawable bgd = Ui.round(bad > 0 ? u.badCard : u.card, u.dp(14));
        bgd.setStroke(u.dp(1), bad > 0 ? Ui.alpha(u.bad, 0x55) : u.stroke);
        cleanCard.setBackground(u.ripple(bgd));
        ((GradientDrawable) cleanDot.getBackground()).setColor(c);
        cleanTitle.setTextColor(bad > 0 ? u.bad : u.fg);
        cleanAction.setVisibility(bad > 0 ? View.VISIBLE : View.GONE);
        if (bad > 0) {
            cleanAction.setTextColor(Color.WHITE);
            cleanAction.setBackground(Ui.round(u.bad, u.dp(12)));
        }
    }

    // ------------------------------------------------------------------ 工具页

    private View buildToolsPage() {
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.setFillViewport(true);
        sv.setVerticalScrollBarEnabled(false);
        LinearLayout col = u.col();
        col.setPadding(u.dp(16), u.dp(10), u.dp(16), u.dp(20));
        col.addView(u.text(L.s(R.string.page_tools), 22, u.fg, true));
        TextView sub = u.text(L.s(R.string.tools_sub), 11, u.dim, false);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(sub, Ui.lp(-1, -2, 0, u.dp(2), 0, 0));

        // 应用兼容（分组单卡 + 内缩分隔线 + 右侧语义状态值）
        col.addView(u.sectionTitle(L.s(R.string.sec_app_compat)), Ui.lp(-1, -2, 0, u.dp(14), 0, u.dp(6)));
        toolHideDesc = toolSubText(L.s(R.string.hide_summary_loading));
        toolHideVal = toolValText();
        toolVpnDesc = toolSubText("");
        toolVpnVal = toolValText();
        toolCompatDesc = toolSubText(L.s(R.string.compat_checking));
        toolCompatVal = toolValText();
        toolShotDesc = toolSubText("");
        toolShotVal = toolValText();
        col.addView(toolGroupCard(
                toolRow(R.drawable.ic_shield, L.s(R.string.hide_title), toolHideDesc, toolHideVal, () -> rootHideUi.open()),
                toolRow(R.drawable.ic_vpn, L.s(R.string.vpn_hide), toolVpnDesc, toolVpnVal, this::openVpnHidePicker),
                toolRow(R.drawable.ic_compat, L.s(R.string.compat_title), toolCompatDesc, toolCompatVal, this::openCompatSheet),
                toolRow(R.drawable.ic_shot, L.s(R.string.shot_title), toolShotDesc, toolShotVal, this::openShotPicker)
        ));

        // 耗电
        col.addView(u.sectionTitle(L.s(R.string.page_drain)), Ui.lp(-1, -2, 0, u.dp(14), 0, u.dp(6)));
        toolLimitsDesc = toolSubText(L.s(R.string.limits_tool_desc));
        toolLimitsVal = toolValText();
        col.addView(toolGroupCard(
                toolRow(R.drawable.ic_battery, L.s(R.string.limits_title), toolLimitsDesc, toolLimitsVal, this::openAppLimitsOverview)
        ));

        // 显示（刷新率带右侧数值 + 悬浮窗直切开关）
        col.addView(u.sectionTitle(L.s(R.string.sec_display)), Ui.lp(-1, -2, 0, u.dp(14), 0, u.dp(6)));
        toolRefreshDesc = toolSubText("");
        toolRefreshVal = toolValText();
        toolFloatDesc = toolSubText(L.s(R.string.tool_float_sub));
        toolFloatSwitch = new Switch(this);
        toolFloatSwitch.setOnCheckedChangeListener((b, on) -> {
            if (syncingFloatSwitch) return;
            if (on != FloatService.isRunning()) {
                toggleFloat();
                if (on && !Settings.canDrawOverlays(this)) {
                    syncFloatSwitch(false);
                }
            }
        });
        col.addView(toolGroupCard(
                toolRow(R.drawable.ic_refresh, L.s(R.string.refresh_title), toolRefreshDesc, toolRefreshVal, this::openRefreshSheet),
                toolSwitchRow(R.drawable.ic_float, L.s(R.string.float_channel), toolFloatDesc, toolFloatSwitch)
        ));

        updateVpnTool();
        updateShotTool();
        updateRefreshTool();
        updateLimitsTool(0);

        sv.addView(col, new ViewGroup.LayoutParams(-1, -2));
        return sv;
    }

    private void refreshToolDescs() {
        updateVpnTool();
        updateShotTool();
        updateRefreshTool();
        updateFloatBtn();
        if (rootHideUi != null && toolHideDesc != null) {
            rootHideUi.querySummary(s -> {
                if (!isFinishing() && !isDestroyed() && toolHideDesc != null) {
                    updateHideTool(s, rootHideUi.lastSummaryCounts());
                }
            });
        }
        CompatFix.query((ok, msg, st) -> {
            if (isFinishing() || isDestroyed()) return;
            updateCompatTool(ok, st);
        });
        mon.call("APP_LIMITS_LIST", r -> {
            if (isFinishing() || isDestroyed() || toolLimitsDesc == null) return;
            if (!r.optBoolean("ok")) {
                updateLimitsTool(0);
                return;
            }
            JSONArray items = r.optJSONArray("items");
            updateLimitsTool(items == null ? 0 : items.length());
        });
    }

    private TextView toolSubText(String s) {
        TextView tv = u.text(s, 12, u.dim, false);
        tv.setLineSpacing(u.dp(1), 1f);
        tv.setMaxLines(2);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setVisibility(s == null || s.isEmpty() ? View.GONE : View.VISIBLE);
        return tv;
    }

    private TextView toolValText() {
        TextView tv = u.text("", 13, u.dim, false);
        tv.setSingleLine(true);
        tv.setFontFeatureSettings("tnum");
        tv.setVisibility(View.GONE);
        return tv;
    }

    private static void setToolSub(TextView tv, String s, int color) {
        if (tv == null) return;
        String safe = s == null ? "" : s;
        setTextIfChanged(tv, safe);
        tv.setTextColor(color);
        setVis(tv, safe.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private static void setToolVal(TextView tv, String s, int color, boolean bold) {
        if (tv == null) return;
        String safe = s == null ? "" : s;
        setTextIfChanged(tv, safe);
        tv.setTextColor(color);
        tv.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        setVis(tv, safe.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void updateHideTool(String summary, int[] counts) {
        setToolSub(toolHideDesc, summary, u.dim);
        if (counts == null) {
            setToolVal(toolHideVal, "", u.dim, false);
        } else if (counts[0] > 0) {
            setToolVal(toolHideVal, L.s(R.string.tool_status_risk), u.bad, true);
        } else if (counts[1] > 0) {
            setToolVal(toolHideVal, L.s(R.string.tool_status_warn), u.warn, true);
        } else if (counts[2] > 0) {
            setToolVal(toolHideVal, L.s(R.string.tool_status_ok), u.good, true);
        } else {
            setToolVal(toolHideVal, "", u.dim, false);
        }
    }

    private void updateVpnTool() {
        int n = vpnHidePkgs().size();
        setToolSub(toolVpnDesc, "", u.dim);
        if (n > 0) setToolVal(toolVpnVal, L.s(R.string.tool_apps_n, n), u.accent, true);
        else setToolVal(toolVpnVal, L.s(R.string.tool_none), u.dim, false);
    }

    private void updateShotTool() {
        int n = shotPkgs().size();
        setToolSub(toolShotDesc, "", u.dim);
        if (n > 0) setToolVal(toolShotVal, L.s(R.string.tool_apps_n, n), u.accent, true);
        else setToolVal(toolShotVal, L.s(R.string.tool_none), u.dim, false);
    }

    private void updateCompatTool(boolean ok, CompatFix.Status st) {
        if (!ok) {
            setToolSub(toolCompatDesc, L.s(R.string.need_root_tap), u.dim);
            setToolVal(toolCompatVal, "", u.dim, false);
            return;
        }
        if (st != null && st.active) {
            setToolSub(toolCompatDesc, L.s(R.string.compat_desc_on), u.dim);
            setToolVal(toolCompatVal, L.s(R.string.compat_on), u.warn, true);
        } else if (st != null && st.residueExists) {
            setToolSub(toolCompatDesc, L.s(R.string.compat_desc_residue), u.warn);
            setToolVal(toolCompatVal, L.s(R.string.tool_status_residue), u.warn, true);
        } else {
            setToolSub(toolCompatDesc, "", u.dim);
            setToolVal(toolCompatVal, L.s(R.string.compat_off), u.dim, false);
        }
    }

    private void updateLimitsTool(int n) {
        setToolSub(toolLimitsDesc, L.s(R.string.limits_tool_desc), u.dim);
        if (n > 0) setToolVal(toolLimitsVal, L.s(R.string.tool_apps_n, n), u.accent, true);
        else setToolVal(toolLimitsVal, L.s(R.string.tool_none_limited), u.dim, false);
    }

    private void updateRefreshTool() {
        int fps = prefs.getInt("lock_fps", 0);
        if (fps > 0) {
            setToolSub(toolRefreshDesc, L.s(R.string.tool_refresh_active_sub), u.dim);
            setToolVal(toolRefreshVal, fps + " Hz", u.accent, true);
        } else {
            setToolSub(toolRefreshDesc, L.s(R.string.refresh_auto_sum), u.dim);
            setToolVal(toolRefreshVal, L.s(R.string.mode_auto), u.dim, false);
        }
    }

    private void syncFloatSwitch(boolean on) {
        if (toolFloatSwitch == null) return;
        syncingFloatSwitch = true;
        toolFloatSwitch.setChecked(on);
        syncingFloatSwitch = false;
    }

    /** 工具页分组卡片：同一分类的工具收进单张扁平卡，行间以 1dp 内缩分隔线区隔。 */
    private LinearLayout toolGroupCard(View... rows) {
        LinearLayout card = u.col();
        card.setBackground(u.card(u.dp(16)));
        card.setClipToOutline(true);
        for (int i = 0; i < rows.length; i++) {
            if (i > 0) {
                View div = new View(this);
                div.setBackgroundColor(u.stroke);
                card.addView(div, Ui.lp(-1, u.dp(1), u.dp(46), 0, u.dp(12), 0));
            }
            card.addView(rows[i], new LinearLayout.LayoutParams(-1, -2));
        }
        return card;
    }

    /** 工具页标准入口行：左侧单色图标 + 标题/可选说明 + 右侧实时状态值 + 右箭头。 */
    private View toolRow(int icon, String title, TextView desc, TextView val, Runnable onClick) {
        LinearLayout r = u.row();
        r.setMinimumHeight(u.dp(52));
        r.setPadding(u.dp(14), u.dp(12), u.dp(12), u.dp(12));
        r.setBackground(rippleMask(0));
        ImageView iv = new ImageView(this);
        iv.setImageResource(icon);
        iv.setColorFilter(u.dim);
        r.addView(iv, Ui.lp(u.dp(20), u.dp(20), 0, 0, u.dp(12), 0));
        LinearLayout c = u.col();
        TextView tv = u.text(title, 15, u.fg, true);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        c.addView(tv);
        c.addView(desc, Ui.lp(-1, -2, 0, u.dp(2), 0, 0));
        r.addView(c, Ui.weight(1));
        r.addView(val, Ui.lp(-2, -2, u.dp(8), 0, 0, 0));
        r.addView(u.text("›", 18, u.dim, false), Ui.lp(-2, -2, u.dp(6), 0, 0, 0));
        r.setOnClickListener(v -> onClick.run());
        return r;
    }

    /** 工具页直切开关行：左侧单色图标 + 标题/说明 + 原生 Switch，点击整行同步切换。 */
    private View toolSwitchRow(int icon, String title, TextView desc, Switch sw) {
        LinearLayout r = u.row();
        r.setMinimumHeight(u.dp(52));
        r.setPadding(u.dp(14), u.dp(11), u.dp(12), u.dp(11));
        r.setBackground(rippleMask(0));
        ImageView iv = new ImageView(this);
        iv.setImageResource(icon);
        iv.setColorFilter(u.dim);
        r.addView(iv, Ui.lp(u.dp(20), u.dp(20), 0, 0, u.dp(12), 0));
        LinearLayout c = u.col();
        TextView tv = u.text(title, 15, u.fg, true);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        c.addView(tv);
        c.addView(desc, Ui.lp(-1, -2, 0, u.dp(2), 0, 0));
        r.addView(c, Ui.weight(1));
        r.addView(sw, Ui.lp(-2, -2, u.dp(8), 0, 0, 0));
        r.setOnClickListener(v -> sw.toggle());
        return r;
    }

    private static boolean setTextIfChanged(TextView tv, CharSequence text) {
        CharSequence cur = tv.getText();
        if (TextUtils.equals(cur, text)) return false;
        tv.setText(text);
        return true;
    }

    private static void setVis(View v, int vis) {
        if (v.getVisibility() != vis) v.setVisibility(vis);
    }

    private void updateTabs() {
        for (int i = 0; i < tabViews.length; i++) {
            boolean sel = i == tab;
            boolean selChanged = (i == tab) != (i == lastSelectedTab);
            if (lastTabCounts[i] != tabCounts[i]) {
                lastTabCounts[i] = tabCounts[i];
                setTextIfChanged(tabViews[i], tabCounts[i] > 0 ? L.s(TABS[i]) + " " + tabCounts[i] : L.s(TABS[i]));
            }
            if (lastSelectedTab < 0 || selChanged) {
                tabViews[i].setTextColor(sel ? u.accent : u.dim);
                tabViews[i].setTypeface(sel ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
                setVis(tabIndicators[i], sel ? View.VISIBLE : View.INVISIBLE);
            }
        }
        lastSelectedTab = tab;
    }

    private void banner(String msg, int color) {
        String safe = msg == null ? "" : msg;
        if (safe.equals(lastBannerMsg) && color == lastBannerColor) return;
        lastBannerMsg = safe;
        lastBannerColor = color;
        setTextIfChanged(banner, safe);
        banner.setTextColor(color);
        banner.setBackground(Ui.round(Ui.tint(color), u.dp(14)));
        setVis(banner, safe.isEmpty() ? View.GONE : View.VISIBLE);
    }

    /** 顶栏模式标签：root / shell / 未连接。 */
    private void chip(String mode) {
        String safe = mode == null ? "" : mode;
        if (safe.equals(lastChipMode)) return;
        lastChipMode = safe;
        int col = "root".equals(safe) ? u.good : "shell".equals(safe) ? u.accent : u.dim;
        setTextIfChanged(modeChip, "root".equals(safe) ? "ROOT" : "shell".equals(safe) ? "SHIZUKU" : L.s(R.string.not_connected));
        modeChip.setTextColor(col);
        modeChip.setBackground(Ui.round(Ui.tint(col), u.dp(10)));
    }

    void snack(String msg, boolean ok) {
        snack.setText(msg);
        snack.setBackground(Ui.round(ok ? (u.night ? 0xFF2A2F36 : 0xFF1F2328) : u.bad, u.dp(14)));
        ui.removeCallbacks(hideSnack);
        snack.animate().cancel();
        snack.setVisibility(View.VISIBLE);
        snack.setAlpha(0f);
        snack.setTranslationY(20f);
        snack.animate().alpha(1f).translationY(0f).setDuration(200).start();
        ui.postDelayed(hideSnack, 2800);
    }

    // ------------------------------------------------------------------ 渲染

    private void render(Analyzer.Result r) {
        result = r;
        JSONObject s = r.snap;
        String mode = s.optString("mode");
        connMode = mode;
        boolean shell = "shell".equals(mode);
        chip(mode);
        updateSettingsConn();
        JSONObject dev = s.optJSONObject("device");
        if (dev != null) {
            String kRaw = dev.optString("kernel");
            int dash = kRaw.indexOf('-');
            String kShort = dash > 0 ? kRaw.substring(0, dash) : kRaw;
            List<String> meta = new ArrayList<>();
            meta.add(dev.optString("model"));
            meta.add(dev.optString("soc"));
            meta.add("Android " + dev.optString("android"));
            if (!kShort.isEmpty()) meta.add(kShort);
            if (!shell && !s.optString("rootImpl").isEmpty()) meta.add(s.optString("rootImpl"));
            String devText = TextUtils.join(" · ", meta);
            if (!devText.equals(lastDeviceText)) {
                lastDeviceText = devText;
                headDevice.setText(devText);
            }
        }

        // 温度卡片（扁平中性卡片，仅温度主值与状态点按热力着色）
        Object[] mt = Ui.mainTemp(r);
        double mainTemp = (double) mt[0];
        boolean hasSoc = r.maxTemp > -999, hasSkin = r.skinTemp > -999;
        setTextIfChanged(heroLabel, (String) mt[1]);
        setTextIfChanged(heroTemp, mainTemp > -999 ? Analyzer.fmt(mainTemp) + "°C" : "--");
        List<String> tsub = new ArrayList<>();
        if (hasSoc && hasSkin) tsub.add(L.s(R.string.temp_skin_short, Analyzer.fmt(r.skinTemp)));
        if ((hasSoc || hasSkin) && r.batteryTemp > -999) tsub.add(L.s(R.string.temp_bat_short, Analyzer.fmt(r.batteryTemp)));
        setTextIfChanged(heroTempSub, TextUtils.join(" · ", tsub));
        double hot = Math.max(r.maxTemp, r.skinTemp);
        if (hot <= -999) hot = r.batteryTemp;
        int hc = u.heatColor(hot);
        int tempColor = mainTemp > -999 ? hc : u.fg;
        if (tempColor != lastHeroHeatColor) {
            lastHeroHeatColor = tempColor;
            heroTemp.setTextColor(tempColor);
            ((GradientDrawable) heroHeatDot.getBackground()).setColor(hc);
        }
        if (r.peakTemp > -999 && mainTemp > -999 && r.peakTemp >= mainTemp + 1.0) {
            setTextIfChanged(heroPeak, "↑" + Analyzer.fmt(r.peakTemp) + "°");
            setVis(heroPeak, View.VISIBLE);
        } else {
            setVis(heroPeak, View.GONE);
        }
        if (r.history.size() >= 2) {
            heroSparkline.setData(r.history, hc);
            setVis(heroSparkline, View.VISIBLE);
        } else {
            setVis(heroSparkline, View.GONE);
        }
        JSONObject bat = s.optJSONObject("battery");
        if (bat != null) {
            long ma = Math.abs(bat.optLong("currentMa"));
            long lv = bat.optLong("level", -1);
            String lvs = lv >= 0 ? lv + "%" : "--";
            if (r.discharging) {
                setTextIfChanged(heroPowerLabel, L.s(R.string.power_discharge));
                setTextIfChanged(heroPower, String.format(Locale.US, "%.2f W", bat.optLong("powerMw") / 1000.0));
                setTextIfChanged(heroPowerSub, ma + " mA · " + L.s(R.string.battery_level, lvs));
            } else {
                String st = bat.optString("status");
                setTextIfChanged(heroPowerLabel, L.s("Full".equalsIgnoreCase(st) ? R.string.bat_full : st.isEmpty() ? R.string.bat_battery : R.string.bat_charging));
                setTextIfChanged(heroPower, ma > 0 ? ma + " mA" : "--");
                setTextIfChanged(heroPowerSub, L.s(R.string.battery_level, lvs));
            }
        }

        // 负载卡片
        List<String> ls = new ArrayList<>();
        JSONObject cpu = s.optJSONObject("cpu");
        if (cpu != null) {
            ls.add(r.cpuUsageAvg >= 0 ? "CPU " + Analyzer.fmt(r.cpuUsageAvg) + "%" : "CPU --");
        }
        JSONObject gpu = s.optJSONObject("gpu");
        if (gpu != null && (gpu.has("util") || gpu.has("mhz"))) {
            String g = "GPU";
            if (gpu.has("util")) g += " " + gpu.optLong("util") + "%";
            if (gpu.has("mhz")) g += " " + Ui.freq(gpu.optLong("mhz"));
            ls.add(g);
        }
        setTextIfChanged(loadSummary, TextUtils.join("  ·  ", ls));
        renderClusters(cpu == null ? null : cpu.optJSONArray("policies"));

        List<String> notes = new ArrayList<>();
        if (shell) {
            notes.add(L.s(R.string.note_shizuku));
        } else if (!ModuleStatus.isActive()) {
            notes.add(L.s(R.string.note_lsp_inactive));
        } else if (!r.hookOk) {
            notes.add(r.hookAgeSec < 0 ? L.s(R.string.note_hook_inactive) : L.s(R.string.note_hook_stale, r.hookAgeSec));
        }
        JSONObject lsp = s.optJSONObject("lsp");
        if (!shell && lsp != null && !lsp.optBoolean("available") && lsp.has("error")) {
            notes.add(L.s(R.string.note_lsposed, lsp.optString("error")));
        }
        if (!shell && r.prof != null && !r.prof.optBoolean("ok") && mon.autoProfEnabled()) {
            notes.add(L.s(R.string.note_prof_unavail, r.prof.optString("error")));
        }
        if (notes.isEmpty()) {
            lastBannerMsg = "";
            setVis(banner, View.GONE);
        } else {
            banner(TextUtils.join("\n", notes), shell ? u.accent : u.warn);
        }

        paintCleanCard(r.badCount);
        if (r.badCount > 0) {
            setTextIfChanged(cleanTitle, L.s(R.string.clean_found, r.badCount));
            setTextIfChanged(cleanSub, cleanPreview(r));
        } else {
            setTextIfChanged(cleanTitle, L.s(R.string.clean_none));
            setTextIfChanged(cleanSub, L.s(R.string.clean_none_sub));
        }
        navDot(PAGE_MONITOR, r.badCount > 0);
        navDot(PAGE_DRAIN, drainPage.hasBad());
        tabCounts[0] = flagged(r.heat);
        tabCounts[1] = flagged(r.ksu);
        tabCounts[2] = flagged(r.lsp);
        tabCounts[3] = flagged(r.wake);
        updateTabs();

        List<Entity> items;
        switch (tab) {
            case 1: items = r.ksu; break;
            case 2: items = r.lsp; break;
            case 3: items = r.wake; break;
            default:
                items = new ArrayList<>();
                for (Entity e : r.heat) {
                    if (items.size() >= 60) break;
                    if (e.cpuAvg >= 0.3 || e.level != Analyzer.OK) items.add(e);
                }
        }
        adapter.set(items);
        setVis(profStatus, tab == 2 && !shell ? View.VISIBLE : View.GONE);
        if (tab == 2 && !shell) setTextIfChanged(profStatus, profStatusText(r));
        setTextIfChanged(emptyText, emptyMessage(shell));
        setVis(emptyText, items.isEmpty() ? View.VISIBLE : View.GONE);
    }

    /** 异常卡片的副标题：列出前几个可清理的异常对象名称（与 badCount / cleanTargets 口径一致）。 */
    private String cleanPreview(Analyzer.Result r) {
        List<String> names = new ArrayList<>();
        for (List<Entity> l : java.util.Arrays.asList(r.heat, r.ksu, r.lsp)) {
            for (Entity e : l) {
                String lbl = u.labelCached(e);
                if (e.level == Analyzer.BAD && !e.isProtected && !e.isSelf
                        && names.size() < 3 && !names.contains(lbl)) {
                    names.add(lbl);
                }
            }
        }
        if (names.isEmpty()) return L.s(R.string.clean_tap);
        String joined = TextUtils.join(L.s(R.string.list_sep), names);
        return r.badCount > names.size() ? L.s(R.string.name_and_more, joined) : joined;
    }

    private static int flagged(List<Entity> l) {
        int n = 0;
        for (Entity e : l) if (e.level != Analyzer.OK) n++;
        return n;
    }

    private String emptyMessage(boolean shell) {
        switch (tab) {
            case 1: return L.s(shell ? R.string.empty_ksu_shell : R.string.empty_ksu);
            case 2: return L.s(shell ? R.string.empty_lsp_shell : R.string.empty_lsp);
            case 3: return L.s(shell ? R.string.empty_wake_shell : R.string.empty_wake);
            default: return L.s(R.string.empty_heat);
        }
    }

    /** CPU 各簇：紧凑双行布局（簇名 + 当前频率同行、细频率条、限频提示）。 */
    private void renderClusters(JSONArray pol) {
        int n = pol == null ? 0 : pol.length();
        if (clusterRow.getChildCount() != n) {
            clusterRow.removeAllViews();
            for (int i = 0; i < n; i++) {
                LinearLayout t = u.col();
                t.setPadding(u.dp(9), u.dp(6), u.dp(9), u.dp(7));
                t.setBackground(Ui.round(u.sunken, u.dp(10)));
                LinearLayout head = u.row();
                TextView name = u.text("", 10, u.dim, false);
                name.setSingleLine(true);
                TextView val = u.text("", 12, u.fg, true);
                val.setFontFeatureSettings("tnum");
                val.setSingleLine(true);
                head.addView(name, Ui.weight(1));
                head.addView(val, Ui.lp(-2, -2, u.dp(4), 0, 0, 0));
                Ui.Bar bar = new Ui.Bar(this, u.track);
                TextView lim = u.text("", 10, u.dim, false);
                lim.setFontFeatureSettings("tnum");
                lim.setSingleLine(true);
                t.addView(head);
                t.addView(bar, Ui.lp(-1, u.dp(3), 0, u.dp(5), 0, u.dp(4)));
                t.addView(lim);
                t.setTag(new Object[]{name, val, bar, lim});
                LinearLayout.LayoutParams lp = Ui.weight(1);
                if (i > 0) lp.leftMargin = u.dp(6);
                clusterRow.addView(t, lp);
            }
        }
        setVis(clusterRow, n == 0 ? View.GONE : View.VISIBLE);
        for (int i = 0; i < n; i++) {
            JSONObject o = pol.optJSONObject(i);
            if (o == null) continue;
            Object[] v = (Object[]) clusterRow.getChildAt(i).getTag();
            long cur = o.optLong("cur"), max = o.optLong("max"), limit = o.optLong("limit");
            boolean throttled = limit > 0 && max > 0 && limit < max;
            setTextIfChanged((TextView) v[0], Ui.cpuRange(o.optString("cpus")));
            setTextIfChanged((TextView) v[1], Ui.freq(cur));
            ((Ui.Bar) v[2]).set(max > 0 ? cur / (float) max : 0, throttled ? u.warn : u.accent);
            TextView lim = (TextView) v[3];
            setTextIfChanged(lim, throttled ? L.s(R.string.cpu_throttled, Ui.freq(limit)) : L.s(R.string.cpu_max, Ui.freq(max)));
            int limColor = throttled ? u.warn : u.dim;
            if (lim.getCurrentTextColor() != limColor) lim.setTextColor(limColor);
        }
    }

    /** 实测明细里按进程的分布，如 "system_server 3.1% · 微信 0.4%"。 */
    private String measuredWhere(Entity e, int max) {
        JSONObject procs = e.measured == null ? null : e.measured.optJSONObject("procs");
        if (procs == null || procs.length() == 0) return "";
        List<String> keys = new ArrayList<>();
        for (java.util.Iterator<String> it = procs.keys(); it.hasNext(); ) keys.add(it.next());
        java.util.Collections.sort(keys, (a, b) -> Double.compare(procs.optDouble(b), procs.optDouble(a)));
        List<String> out = new ArrayList<>();
        for (int i = 0; i < keys.size() && i < max; i++) {
            out.add(procName(keys.get(i)) + " " + Analyzer.fmt(procs.optDouble(keys.get(i))) + "%");
        }
        return TextUtils.join(" · ", out);
    }

    /** 进程名转成可读名称：应用主进程用应用名。 */
    private String procName(String proc) {
        String pkg = proc.contains(":") ? proc.substring(0, proc.indexOf(':')) : proc;
        Object[] info = u.appInfo(pkg);
        if (info[0] == null) return proc;
        return proc.contains(":") ? info[0] + proc.substring(proc.indexOf(':')) : (String) info[0];
    }

    /** LSP 模块的作用域里是否有正在运行的普通应用（不含 system_server）。 */
    private static boolean hasAppHost(Entity e) {
        return e.scopeRunning > (e.injectsSystem && e.systemCpu >= 0 ? 1 : 0);
    }

    /** 列表卡片的次要信息（主数值已在右侧大字显示）。 */
    private String metrics(Entity e) {
        if (tab == 3) {
            String s = L.s(R.string.m_wake_total, Ui.dur(e.wlHeldTotalMs), e.alarmsTotal);
            if (e.wlTag != null && !e.wlTag.isEmpty()) s += "\n" + L.s(R.string.m_lock, e.wlTag);
            return s;
        }
        List<String> p = new ArrayList<>();
        if (e.type == Analyzer.LSP) {
            p.add(e.sub);
            String where = measuredWhere(e, 2);
            if (!where.isEmpty()) p.add(where);
            if (!e.pids.isEmpty()) p.add(L.s(R.string.m_self_cpu, Analyzer.fmt(e.cpuAvg)));
            return TextUtils.join(" · ", p);
        }
        if (e.type == Analyzer.KSU && e.measuredCpu > 0.05) {
            p.add(L.s(R.string.m_injected, Analyzer.fmt(e.measuredCpu), measuredWhere(e, 2)));
        }
        if (e.powerMw > 0) p.add("≈" + e.powerMw + "mW");
        if (e.rssKb > 0) p.add(L.s(R.string.m_mem, e.rssKb / 1024));
        if (e.type == Analyzer.KSU) p.add(L.s(R.string.m_procs, e.pids.size()));
        else if (e.pids.size() > 1) p.add(L.s(R.string.m_n_procs, e.pids.size()));
        else if (e.pids.size() == 1) p.add("pid " + e.pids.get(0));
        if (e.type == Analyzer.APP && e.wlFrac > 0.05) p.add(L.s(R.string.m_wl, Math.round(e.wlFrac * 100)));
        if (e.type == Analyzer.APP && e.minAdj <= 1000) p.add(Ui.adjName(e.minAdj));
        return TextUtils.join(" · ", p);
    }

    // ------------------------------------------------------------------ 详情与操作

    private void showDetail(Entity e) {
        Sheet s = new Sheet(this, u).groupedSurface();
        String name = u.label(e);

        // 固定顶栏：头像 + 名称 + 类型/包名 + 状态胶囊
        LinearLayout head = u.row();
        FrameLayout av = u.avatar(44);
        u.bindAvatar(av, e, name);
        head.addView(av, Ui.lp(u.dp(44), u.dp(44), 0, 0, u.dp(12), 0));
        LinearLayout tc = u.col();
        TextView title = u.text(name, 17, u.fg, true);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        tc.addView(title);
        TextView sub = u.text(Ui.typeName(e) + " · " + (e.type == Analyzer.KSU ? e.sub : e.title), 12, u.dim, false);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        tc.addView(sub, Ui.lp(-1, -2, 0, u.dp(2), 0, 0));
        LinearLayout chips = u.row();
        if (e.level != Analyzer.OK) chips.addView(u.chip(L.s(e.level == Analyzer.BAD ? R.string.level_bad : R.string.level_warn), u.levelColor(e.level)));
        if (!e.enabled) chips.addView(u.chip(L.s(R.string.tag_disabled), u.dim), Ui.lp(-2, -2, chips.getChildCount() > 0 ? u.dp(6) : 0, 0, 0, 0));
        if (e.isProtected) chips.addView(u.chip(L.s(R.string.chip_protected), u.accent), Ui.lp(-2, -2, chips.getChildCount() > 0 ? u.dp(6) : 0, 0, 0, 0));
        if (chips.getChildCount() > 0) tc.addView(chips, Ui.lp(-2, -2, 0, u.dp(5), 0, 0));
        head.addView(tc, Ui.weight(1));
        s.customHeader(head);

        // 指标卡片网格
        s.add(statGrid(stats(e)), Ui.lp(-1, -2, 0, 0, 0, 0));

        if (!e.reasons.isEmpty() || !e.warnings.isEmpty()) {
            s.section(L.s(R.string.sec_diagnosis));
            s.add(s.diagCard(e.reasons, e.warnings), Ui.lp(-1, -2, 0, 0, 0, 0));
        }
        if (!e.tags.isEmpty()) {
            s.section(L.s(R.string.sec_tags));
            s.add(sheetTextCard(s, TextUtils.join(" · ", e.tags), u.fg), Ui.lp(-1, -2, 0, 0, 0, 0));
        }
        if (tab == 3 && e.wlTag != null && !e.wlTag.isEmpty()) {
            s.section(L.s(R.string.sec_wakelock));
            s.add(sheetTextCard(s, e.wlTag, u.fg), Ui.lp(-1, -2, 0, 0, 0, 0));
        }
        if (e.type == Analyzer.KSU && e.raw != null) {
            String desc = e.raw.optString("desc");
            List<String> scripts = new ArrayList<>();
            if (e.raw.optBoolean("service")) scripts.add("service.sh");
            if (e.raw.optBoolean("postfs")) scripts.add("post-fs-data.sh");
            if (e.raw.optBoolean("sysprop")) scripts.add("system.prop");
            if (!desc.isEmpty() || !scripts.isEmpty()) {
                s.section(L.s(R.string.sec_module_info));
                LinearLayout infoCard = s.card();
                infoCard.setPadding(u.dp(14), u.dp(11), u.dp(14), u.dp(11));
                if (!desc.isEmpty()) {
                    TextView d = u.text(desc, 13, u.fg, false);
                    d.setLineSpacing(u.dp(2), 1f);
                    infoCard.addView(d);
                }
                if (!scripts.isEmpty()) {
                    TextView sc = u.text(L.s(R.string.scripts_label, TextUtils.join(L.s(R.string.list_sep), scripts)), 12, u.dim, false);
                    infoCard.addView(sc, Ui.lp(-1, -2, 0, desc.isEmpty() ? 0 : u.dp(6), 0, 0));
                }
                s.add(infoCard, Ui.lp(-1, -2, 0, 0, 0, 0));
            }
        }
        if ((e.type == Analyzer.LSP || e.type == Analyzer.KSU) && e.measured != null) {
            JSONObject procs = e.measured.optJSONObject("procs");
            if (procs != null && procs.length() > 0) {
                s.section(L.s(R.string.sec_measured_dist));
                JSONArray arr = new JSONArray();
                for (java.util.Iterator<String> it = procs.keys(); it.hasNext(); ) {
                    String k = it.next();
                    try {
                        arr.put(new JSONObject().put("name", procName(k)).put("cpu", procs.optDouble(k)));
                    } catch (Exception ignored) {
                    }
                }
                s.add(listBox(s, arr, 6, "cpu"), Ui.lp(-1, -2, 0, 0, 0, 0));
            }
            JSONArray methods = e.measured.optJSONArray("methods");
            if (methods != null && methods.length() > 0) {
                s.section(L.s(R.string.sec_top_methods));
                s.add(listBox(s, methods, 5, "cpu"), Ui.lp(-1, -2, 0, 0, 0, 0));
            }
        }
        if (e.type == Analyzer.LSP) {
            TextView note = u.text(L.s(e.measuredCpu >= 0 ? R.string.note_measured : R.string.note_no_measured), 12, u.dim, false);
            note.setLineSpacing(u.dp(2), 1f);
            s.add(note, Ui.lp(-1, -2, u.dp(2), u.dp(10), u.dp(2), 0));
        }
        if (e.type == Analyzer.LSP && !e.scopes.isEmpty()) {
            s.section(L.s(R.string.sec_scope, e.scopes.size()));
            String sc = TextUtils.join(L.s(R.string.list_sep), e.scopes.subList(0, Math.min(40, e.scopes.size())));
            s.add(sheetTextCard(s, e.scopes.size() > 40 ? sc + " …" : sc, u.fg), Ui.lp(-1, -2, 0, 0, 0, 0));
        }
        if (!e.pids.isEmpty()) {
            s.section(L.s(R.string.sec_processes, e.pids.size()));
            LinearLayout box = s.card();
            for (int i = 0; i < e.pids.size() && i < 20; i++) {
                if (i > 0) box.addView(s.divider(14));
                LinearLayout r = u.row();
                r.setPadding(u.dp(14), u.dp(9), u.dp(14), u.dp(9));
                TextView pid = u.text(String.valueOf(e.pids.get(i)), 12, u.dim, false);
                pid.setTypeface(Typeface.MONOSPACE);
                r.addView(pid, Ui.lp(u.dp(56), -2, 0, 0, 0, 0));
                TextView pn = u.text(e.pidNames.get(i), 12, u.fg, false);
                pn.setSingleLine(true);
                pn.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                r.addView(pn, Ui.weight(1));
                box.addView(r, new LinearLayout.LayoutParams(-1, -2));
            }
            s.add(box, Ui.lp(-1, -2, 0, 0, 0, 0));
        }
        if (e.isProtected) s.add(u.note(L.s(R.string.note_protected), u.accent),
                Ui.lp(-1, -2, 0, u.dp(12), 0, 0));

        // 紧凑操作栏（顶栏 × 已负责关闭，不再堆叠冗余「关闭」按钮）
        if (!e.isProtected && !e.isSelf) {
            switch (e.type) {
                case Analyzer.APP:
                    s.actionRow(
                            Sheet.Btn.of(L.s(R.string.limits_title), Sheet.NORMAL, () -> showAppLimits(e.pkg, e.user, name)),
                            Sheet.Btn.of(L.s(R.string.act_force_stop), Sheet.PRIMARY, () -> run("FORCESTOP " + e.pkg + " " + e.user))
                    );
                    s.actionRow(
                            Sheet.Btn.of(L.s(R.string.act_disable_app), Sheet.DANGER, () -> confirm(
                                    L.s(R.string.confirm_disable_title, name),
                                    L.s(R.string.disable_app_msg), L.s(R.string.act_disable),
                                    () -> run("APP_DISABLE " + e.pkg + " " + e.user))),
                            Sheet.Btn.of(L.s(R.string.act_reenable_app), Sheet.NORMAL, () -> run("APP_ENABLE " + e.pkg + " " + e.user))
                    );
                    break;
                case Analyzer.NATIVE:
                    s.actionRow(Sheet.Btn.of(L.s(R.string.act_kill_proc), Sheet.DANGER, () -> runAll(killCmds(e))));
                    break;
                case Analyzer.KSU: {
                    Sheet.Btn killBtn = e.pids.isEmpty() ? null
                            : Sheet.Btn.of(L.s(R.string.act_kill_module_procs), Sheet.PRIMARY, () -> run("KSU_KILL " + e.ksuId));
                    Sheet.Btn toggleBtn = e.enabled
                            ? Sheet.Btn.of(L.s(R.string.act_disable_module), Sheet.DANGER, () -> confirm(
                                    L.s(R.string.confirm_disable_ksu, e.title),
                                    L.s(R.string.disable_ksu_msg), L.s(R.string.act_disable),
                                    () -> run("KSU_DISABLE " + e.ksuId)))
                            : Sheet.Btn.of(L.s(R.string.act_reenable_module), Sheet.PRIMARY, () -> run("KSU_ENABLE " + e.ksuId));
                    if (killBtn != null) s.actionRow(killBtn, toggleBtn);
                    else s.actionRow(toggleBtn);
                    break;
                }
                case Analyzer.LSP: {
                    Sheet.Btn toggleBtn = e.enabled
                            ? Sheet.Btn.of(L.s(R.string.act_lsp_disable), Sheet.DANGER, () -> confirm(
                                    L.s(R.string.confirm_disable_lsp, name),
                                    L.s(R.string.disable_lsp_msg), L.s(R.string.act_disable),
                                    () -> run("LSP_DISABLE " + e.lspPkg)))
                            : Sheet.Btn.of(L.s(R.string.act_lsp_enable), Sheet.PRIMARY, () -> run("LSP_ENABLE " + e.lspPkg));
                    Sheet.Btn stopBtn = e.pids.isEmpty() ? null
                            : Sheet.Btn.of(L.s(R.string.act_stop_module_app), Sheet.NORMAL, () -> run("FORCESTOP " + e.lspPkg + " 0"));
                    if (stopBtn != null) s.actionRow(toggleBtn, stopBtn);
                    else s.actionRow(toggleBtn);
                    break;
                }
            }
        } else if (e.type == Analyzer.APP) {
            s.actionRow(Sheet.Btn.of(L.s(R.string.act_reenable_app), Sheet.NORMAL, () -> run("APP_ENABLE " + e.pkg + " " + e.user)));
        }
        s.show();
    }

    private LinearLayout sheetTextCard(Sheet s, String text, int color) {
        LinearLayout c = s.card();
        c.setPadding(u.dp(14), u.dp(11), u.dp(14), u.dp(11));
        TextView t = u.text(text, 13, color, false);
        t.setLineSpacing(u.dp(2), 1f);
        c.addView(t);
        return c;
    }

    /** 详情页的数据块：{标题, 数值, 颜色}。 */
    private List<Object[]> stats(Entity e) {
        List<Object[]> l = new ArrayList<>();
        int lc = e.level == Analyzer.OK ? u.fg : u.levelColor(e.level);
        if (tab == 3) {
            l.add(new Object[]{L.s(R.string.st_wl_2min), e.wlFrac >= 0 ? Math.round(e.wlFrac * 100) + "%" : "--", lc});
            l.add(new Object[]{L.s(R.string.st_alarms), e.alarmsPerMin >= 0 ? L.s(R.string.per_min, Analyzer.fmt(e.alarmsPerMin)) : "--", u.fg});
            l.add(new Object[]{L.s(R.string.st_wl_cum), Ui.dur(e.wlHeldTotalMs), u.fg});
            l.add(new Object[]{L.s(R.string.st_alarms_cum), L.s(R.string.times, e.alarmsTotal), u.fg});
            return l;
        }
        if (e.type == Analyzer.LSP) {
            if (e.measuredCpu >= 0) l.add(new Object[]{L.s(R.string.st_module_measured), Analyzer.fmt(e.measuredCpu) + "%", lc});
            l.add(new Object[]{L.s(R.string.st_host_cpu), hasAppHost(e) ? Analyzer.fmt(e.scopeCpu) + "%" : "--", u.fg});
            l.add(new Object[]{"system_server", e.systemCpu >= 0 ? Analyzer.fmt(e.systemCpu) + "%" : "--", u.dim});
            l.add(new Object[]{L.s(R.string.st_module_app), e.pids.isEmpty() ? L.s(R.string.not_running) : Analyzer.fmt(e.cpuAvg) + "%", u.fg});
            return l;
        }
        if (e.type == Analyzer.KSU && e.measuredCpu >= 0) {
            l.add(new Object[]{L.s(R.string.st_injected_measured), Analyzer.fmt(e.measuredCpu) + "%", lc});
            if (e.pids.isEmpty()) {
                // 只有注入代码、没有自己进程的模块（如 Zygisk 模块），进程相关的数据块没有意义
                l.add(new Object[]{L.s(R.string.st_module_own_proc), L.s(R.string.not_running), u.fg});
                return l;
            }
        }
        boolean ownCpuFlagged = e.type != Analyzer.KSU || e.cpuAvg >= 5;
        l.add(new Object[]{L.s(e.type == Analyzer.KSU ? R.string.st_module_proc_cpu : R.string.st_cpu_15s), Analyzer.fmt(e.cpuAvg) + "%",
                ownCpuFlagged ? lc : u.fg});
        l.add(new Object[]{L.s(R.string.st_est_power), e.powerMw > 0 ? e.powerMw + " mW" : "--", u.fg});
        l.add(new Object[]{L.s(R.string.comp_memory), e.rssKb > 0 ? e.rssKb / 1024 + " MB" : "--", u.fg});
        l.add(new Object[]{L.s(R.string.st_proc_count), String.valueOf(e.pids.size()), u.fg});
        if (e.type == Analyzer.APP) {
            l.add(new Object[]{L.s(R.string.st_state), e.minAdj <= 1000 ? Ui.adjName(e.minAdj) : "--", u.fg});
            l.add(new Object[]{L.s(R.string.st_wakelock), e.wlFrac >= 0 ? Math.round(e.wlFrac * 100) + "%" : "--", u.fg});
        }
        return l;
    }

    /** 每行最多 3 个数据块。 */
    View statGrid(List<Object[]> stats) {
        LinearLayout grid = u.col();
        LinearLayout row = null;
        for (int i = 0; i < stats.size(); i++) {
            if (i % 3 == 0) {
                row = new LinearLayout(this);
                grid.addView(row, Ui.lp(-1, -2, 0, i > 0 ? u.dp(8) : 0, 0, 0));
            }
            Object[] st = stats.get(i);
            LinearLayout.LayoutParams lp = Ui.weight(1);
            if (i % 3 > 0) lp.leftMargin = u.dp(8);
            row.addView(u.tile((String) st[0], (String) st[1], (int) st[2]), lp);
        }
        // 补齐最后一行，保持宽度一致（显式 1dp 高度避免占位 View 撑高整行）
        while (row != null && row.getChildCount() < 3) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, u.dp(1), 1f);
            lp.leftMargin = u.dp(8);
            row.addView(new View(this), lp);
        }
        return grid;
    }

    private static List<String> killCmds(Entity e) {
        List<String> cmds = new ArrayList<>();
        for (int i = 0; i < e.pids.size(); i++) {
            String n = e.pidNames.get(i).split(" ")[0];
            cmds.add("KILL " + e.pids.get(i) + " " + n);
        }
        return cmds;
    }

    void confirm(String title, String msg, String okLabel, Runnable ok) {
        new Sheet(this, u).title(title, msg)
                .actionRow(
                        Sheet.Btn.of(L.s(R.string.cancel), Sheet.NORMAL, null),
                        Sheet.Btn.of(okLabel, Sheet.DANGER_FILLED, ok)
                )
                .show();
    }

    void showAppLimits(String pkg, int user, String name) {
        String command = "APP_LIMITS " + pkg + " " + user + " ";
        mon.call(command + "query", result -> {
            if (isFinishing() || isDestroyed()) return;
            if (!result.optBoolean("ok")) {
                new Sheet(this, u).groupedSurface().title(L.s(R.string.limits_title), name)
                        .add(u.note(result.optString("error"), u.bad), Ui.lp(-1, -2, 0, 0, 0, 0))
                        .show();
                return;
            }
            String mode = result.optString("background");
            boolean backgroundBlocked = mode.equals("ignore") || mode.equals("deny") || mode.equals("errored");
            String network = result.optString("network");
            boolean canControlNetwork = !"unknown".equals(network);
            boolean networkBlocked = "blocked".equals(network);
            boolean networkPartial = "partial".equals(network);
            Sheet sheet = new Sheet(this, u).groupedSurface().title(L.s(R.string.limits_title), name + " · " + pkg);

            LinearLayout statusCard = sheet.card();
            statusCard.addView(limitStatusRow(
                    L.s(backgroundBlocked ? R.string.limits_bg_blocked : R.string.limits_bg_allowed),
                    backgroundBlocked ? u.warn : u.good), new LinearLayout.LayoutParams(-1, -2));
            statusCard.addView(sheet.divider(14));
            int networkMessage = networkPartial ? R.string.limits_net_partial
                    : networkBlocked ? R.string.limits_net_blocked : canControlNetwork ? R.string.limits_net_allowed
                    : result.optBoolean("root") ? R.string.r_limits_firewall_unavailable : R.string.r_limits_need_root;
            int netColor = networkBlocked ? u.bad : networkPartial ? u.warn : canControlNetwork ? u.good : u.dim;
            statusCard.addView(limitStatusRow(L.s(networkMessage), netColor), new LinearLayout.LayoutParams(-1, -2));
            sheet.add(statusCard, Ui.lp(-1, -2, 0, 0, 0, 0));

            TextView foot = u.text(L.s(R.string.limits_note), 12, u.dim, false);
            foot.setLineSpacing(u.dp(2), 1f);
            sheet.add(foot, Ui.lp(-1, -2, u.dp(2), u.dp(10), u.dp(2), 0));

            Sheet.Btn bgBtn = Sheet.Btn.of(
                    L.s(backgroundBlocked ? R.string.limits_bg_restore : R.string.limits_bg_block),
                    Sheet.NORMAL,
                    () -> applyAppLimit(command, backgroundBlocked ? "background_default" : "background_block", pkg, user, name));
            Sheet.Btn netBlockBtn = (canControlNetwork && !networkBlocked)
                    ? Sheet.Btn.of(L.s(R.string.limits_net_block), Sheet.DANGER, () -> confirm(
                            L.s(R.string.limits_net_block), L.s(R.string.limits_net_confirm, name),
                            L.s(R.string.limits_net_block), () -> applyAppLimit(command, "network_block", pkg, user, name)))
                    : null;
            Sheet.Btn netRestoreBtn = (networkBlocked || networkPartial)
                    ? Sheet.Btn.of(L.s(R.string.limits_net_restore), Sheet.PRIMARY,
                            () -> applyAppLimit(command, "network_allow", pkg, user, name))
                    : null;
            if (netBlockBtn != null && netRestoreBtn != null) {
                sheet.actionRow(bgBtn, netRestoreBtn);
                sheet.actionRow(netBlockBtn);
            } else if (netBlockBtn != null) {
                sheet.actionRow(bgBtn, netBlockBtn);
            } else if (netRestoreBtn != null) {
                sheet.actionRow(bgBtn, netRestoreBtn);
            } else {
                sheet.actionRow(bgBtn);
            }
            sheet.show();
        });
    }

    private View limitStatusRow(String text, int dotColor) {
        LinearLayout row = u.row();
        row.setPadding(u.dp(14), u.dp(12), u.dp(14), u.dp(12));
        View dot = new View(this);
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(dotColor);
        dot.setBackground(d);
        row.addView(dot, Ui.lp(u.dp(8), u.dp(8), 0, 0, u.dp(10), 0));
        TextView tv = u.text(text, 13, u.fg, false);
        tv.setLineSpacing(u.dp(1.5f), 1f);
        row.addView(tv, Ui.weight(1));
        return row;
    }

    private void applyAppLimit(String command, String action, String pkg, int user, String name) {
        mon.call(command + action, result -> {
            if (isFinishing() || isDestroyed()) return;
            if (result.optBoolean("ok")) {
                if (page == PAGE_TOOLS) refreshToolDescs();
                showAppLimits(pkg, user, name);
            } else {
                new Sheet(this, u).groupedSurface().title(L.s(R.string.limits_title), name)
                        .add(u.note(result.optString("error"), u.bad), Ui.lp(-1, -2, 0, 0, 0, 0))
                        .actionRow(Sheet.Btn.of(L.s(R.string.ok), Sheet.PRIMARY, () -> showAppLimits(pkg, user, name))).show();
            }
        });
    }

    void run(String cmd) {
        List<String> l = new ArrayList<>();
        l.add(cmd);
        runAll(l);
    }

    private void runAll(List<String> cmds) {
        mon.runAll(cmds, (msgs, allOk) -> {
            String joined = TextUtils.join("\n", msgs);
            // 短消息用轻提示；多条或较长的错误（如需截图反馈的信息）用面板，不会自动消失
            if (msgs.size() <= 2 && (allOk || (joined.length() < 60 && !joined.contains("\n")))) {
                snack(joined, allOk);
                return;
            }
            int okN = 0;
            for (String m : msgs) if (m.startsWith("✓")) okN++;
            Sheet s = new Sheet(this, u).groupedSurface()
                    .title(L.s(R.string.result_title), L.s(R.string.result_sub, okN, msgs.size() - okN));
            LinearLayout box = s.card();
            for (int i = 0; i < msgs.size(); i++) {
                if (i > 0) box.addView(s.divider(14));
                String m = msgs.get(i);
                TextView t = u.text(m, 13, m.startsWith("✓") ? u.good : u.bad, false);
                t.setLineSpacing(u.dp(2), 1f);
                t.setPadding(u.dp(14), u.dp(10), u.dp(14), u.dp(10));
                box.addView(t, new LinearLayout.LayoutParams(-1, -2));
            }
            s.add(box, Ui.lp(-1, -2, 0, 0, 0, 0));
            s.actionRow(Sheet.Btn.of(L.s(R.string.ok), Sheet.PRIMARY, null)).show();
        });
    }

    // ------------------------------------------------------------------ 深度分析

    /** LSP 页顶部的自动归因状态说明。 */
    private String profStatusText(Analyzer.Result r) {
        if (!mon.autoProfEnabled()) return L.s(R.string.prof_off);
        JSONObject p = r.prof;
        if (p == null) return L.s(R.string.prof_preparing);
        if (!p.optBoolean("ok")) return L.s(R.string.prof_unavailable);
        long age = Math.max(0, (r.snap.optLong("t") - p.optLong("time")) / 1000);
        String when = age < 5 ? L.s(R.string.just_updated) : L.s(R.string.secs_ago_updated, age);
        if (p.has("idle")) return L.s(R.string.prof_idle, p.optString("idle"), when);
        JSONArray t = p.optJSONArray("targets");
        List<String> names = new ArrayList<>();
        if (t != null) for (int i = 0; i < t.length(); i++) names.add(t.optString(i));
        return L.s(R.string.prof_sampling, TextUtils.join(L.s(R.string.list_sep), names), when, p.optInt("period", 30));
    }

    /** {name, valueKey} 列表卡片，数值显示为百分比。 */
    private View listBox(Sheet s, JSONArray arr, int max, String valueKey) {
        LinearLayout box = s.card();
        for (int i = 0; i < arr.length() && i < max; i++) {
            if (i > 0) box.addView(s.divider(14));
            JSONObject o = arr.optJSONObject(i);
            LinearLayout r = u.row();
            r.setPadding(u.dp(14), u.dp(9), u.dp(14), u.dp(9));
            TextView n = u.text(o.optString("name"), 12, u.fg, false);
            n.setSingleLine(true);
            n.setEllipsize(TextUtils.TruncateAt.START);
            r.addView(n, Ui.weight(1));
            TextView v = u.text(Analyzer.fmt(o.optDouble(valueKey)) + "%", 12, u.dim, true);
            v.setFontFeatureSettings("tnum");
            r.addView(v, Ui.lp(-2, -2, u.dp(8), 0, 0, 0));
            box.addView(r, new LinearLayout.LayoutParams(-1, -2));
        }
        return box;
    }

    // ------------------------------------------------------------------ 一键清理

    private void confirmClean() {
        if (result == null) return;
        boolean includeFg = prefs.getBoolean("clean_foreground", false);
        boolean disableModules = prefs.getBoolean("clean_disable_modules", false);
        List<Entity> targets = Analyzer.cleanTargets(result, includeFg);
        boolean shell = "shell".equals(result.snap.optString("mode"));
        if (targets.isEmpty()) {
            snack(L.s(R.string.clean_nothing), true);
            return;
        }
        String sub = L.s(shell ? R.string.clean_sub_shell : R.string.clean_sub);
        Sheet s = new Sheet(this, u).groupedSurface().title(L.s(R.string.clean_title, targets.size()), sub);
        List<String> cmds = new ArrayList<>();
        LinearLayout box = s.card();
        for (int i = 0; i < targets.size(); i++) {
            Entity e = targets.get(i);
            if (i > 0) box.addView(s.divider(60));
            String act;
            int actColor;
            switch (e.type) {
                case Analyzer.APP:
                    act = L.s(R.string.act_force_stop);
                    actColor = u.accent;
                    cmds.add("FORCESTOP " + e.pkg + " " + e.user);
                    break;
                case Analyzer.NATIVE:
                    if (shell) {
                        act = L.s(R.string.act_skip);
                        actColor = u.dim;
                    } else {
                        act = L.s(R.string.act_kill_proc);
                        actColor = u.bad;
                        cmds.addAll(killCmds(e));
                    }
                    break;
                case Analyzer.KSU:
                    act = L.s(disableModules ? R.string.act_disable_module_short : R.string.act_kill_proc);
                    actColor = u.bad;
                    cmds.add(disableModules ? "KSU_DISABLE " + e.ksuId : "KSU_KILL " + e.ksuId);
                    break;
                default:
                    act = L.s(disableModules ? R.string.act_disable_module_short : R.string.act_stop_proc);
                    actColor = disableModules ? u.bad : u.accent;
                    cmds.add(disableModules ? "LSP_DISABLE " + e.lspPkg : "FORCESTOP " + e.lspPkg + " 0");
            }
            String name = u.label(e);
            LinearLayout r = u.row();
            r.setPadding(u.dp(14), u.dp(11), u.dp(14), u.dp(11));
            FrameLayout av = u.avatar(36);
            u.bindAvatar(av, e, name);
            r.addView(av, Ui.lp(u.dp(36), u.dp(36), 0, 0, u.dp(10), 0));
            LinearLayout c = u.col();
            TextView n = u.text(name, 14, u.fg, true);
            n.setSingleLine(true);
            n.setEllipsize(TextUtils.TruncateAt.END);
            c.addView(n);
            String why = e.reasons.isEmpty() ? Ui.typeName(e) : e.reasons.get(0);
            TextView w = u.text(why, 12, u.dim, false);
            w.setSingleLine(true);
            w.setEllipsize(TextUtils.TruncateAt.END);
            c.addView(w, Ui.lp(-1, -2, 0, u.dp(1), 0, 0));
            r.addView(c, Ui.weight(1));
            r.addView(u.chip(act, actColor), Ui.lp(-2, -2, u.dp(8), 0, 0, 0));
            box.addView(r, new LinearLayout.LayoutParams(-1, -2));
        }
        s.add(box, Ui.lp(-1, -2, 0, 0, 0, 0));
        if (!cmds.isEmpty()) {
            s.actionRow(
                    Sheet.Btn.of(L.s(R.string.cancel), Sheet.NORMAL, null),
                    Sheet.Btn.of(L.s(R.string.clean_now), Sheet.DANGER_FILLED, () -> runAll(cmds))
            );
        }
        s.show();
    }

    // ------------------------------------------------------------------ 设置

    private View buildSettingsPage() {
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.setFillViewport(true);
        sv.setVerticalScrollBarEnabled(false);
        LinearLayout col = u.col();
        col.setPadding(u.dp(16), u.dp(10), u.dp(16), u.dp(20));
        col.addView(u.text(L.s(R.string.page_settings), 22, u.fg, true));
        settingsBody = u.col();
        col.addView(settingsBody, new LinearLayout.LayoutParams(-1, -2));
        sv.addView(col, new ViewGroup.LayoutParams(-1, -2));
        return sv;
    }

    private void settingsSection(String title) {
        settingsBody.addView(u.sectionTitle(title), Ui.lp(-1, -2, 0, u.dp(14), 0, u.dp(6)));
    }

    private LinearLayout settingsGroupCard(View... rows) {
        LinearLayout card = u.col();
        card.setBackground(u.card(u.dp(16)));
        card.setClipToOutline(true);
        for (int i = 0; i < rows.length; i++) {
            if (i > 0) {
                View div = new View(this);
                div.setBackgroundColor(u.stroke);
                card.addView(div, Ui.lp(-1, u.dp(1), u.dp(14), 0, u.dp(14), 0));
            }
            card.addView(rows[i], new LinearLayout.LayoutParams(-1, -2));
        }
        return card;
    }

    private View settingsValueRow(String title, TextView sub, TextView val, Runnable onClick) {
        LinearLayout r = u.row();
        r.setMinimumHeight(u.dp(50));
        r.setPadding(u.dp(14), u.dp(12), u.dp(12), u.dp(12));
        r.setBackground(rippleMask(0));
        LinearLayout c = u.col();
        TextView tv = u.text(title, 15, u.fg, true);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        c.addView(tv);
        if (sub != null) {
            sub.setSingleLine(true);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            c.addView(sub, Ui.lp(-1, -2, 0, u.dp(2), 0, 0));
        }
        r.addView(c, Ui.weight(1));
        if (val != null) {
            val.setSingleLine(true);
            val.setFontFeatureSettings("tnum");
            r.addView(val, Ui.lp(-2, -2, u.dp(8), 0, 0, 0));
        }
        r.addView(u.text("›", 18, u.dim, false), Ui.lp(-2, -2, u.dp(6), 0, 0, 0));
        r.setOnClickListener(v -> onClick.run());
        return r;
    }

    private View settingsSwitchRow(String title, String desc, boolean checked, OnToggle l) {
        LinearLayout r = u.row();
        r.setMinimumHeight(u.dp(52));
        r.setPadding(u.dp(14), u.dp(12), u.dp(12), u.dp(12));
        r.setBackground(rippleMask(0));
        LinearLayout c = u.col();
        c.addView(u.text(title, 15, u.fg, true));
        TextView d = u.text(desc, 12, u.dim, false);
        d.setLineSpacing(u.dp(1), 1f);
        c.addView(d, Ui.lp(-1, -2, 0, u.dp(2), 0, 0));
        r.addView(c, Ui.weight(1));
        Switch sw = new Switch(this);
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener((b, on) -> l.onToggle(on));
        r.addView(sw, Ui.lp(-2, -2, u.dp(8), 0, 0, 0));
        r.setOnClickListener(v -> sw.toggle());
        return r;
    }

    private View settingsRulesRow() {
        LinearLayout wrap = u.col();
        LinearLayout head = u.row();
        head.setMinimumHeight(u.dp(50));
        head.setPadding(u.dp(14), u.dp(12), u.dp(12), u.dp(12));
        head.setBackground(rippleMask(0));
        head.addView(u.text(L.s(R.string.set_sec_rules), 15, u.fg, true), Ui.weight(1));
        TextView chev = u.text("⌄", 16, u.dim, false);
        chev.setGravity(Gravity.CENTER);
        head.addView(chev, Ui.lp(u.dp(16), u.dp(20), u.dp(6), 0, 0, 0));
        wrap.addView(head, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout detail = u.col();
        detail.setPadding(u.dp(14), 0, u.dp(14), u.dp(12));
        detail.setVisibility(View.GONE);
        detail.addView(u.note(L.s(R.string.rules_text), u.dim));
        wrap.addView(detail, new LinearLayout.LayoutParams(-1, -2));

        head.setOnClickListener(v -> {
            boolean show = detail.getVisibility() != View.VISIBLE;
            detail.setVisibility(show ? View.VISIBLE : View.GONE);
            chev.setRotation(show ? 180f : 0f);
        });
        return wrap;
    }

    private View settingsActionRow(String label, int color, Runnable onClick) {
        TextView b = u.text(label, 15, color, true);
        b.setGravity(Gravity.CENTER);
        b.setMinimumHeight(u.dp(50));
        b.setPadding(u.dp(14), u.dp(13), u.dp(14), u.dp(13));
        b.setBackground(rippleMask(0));
        b.setOnClickListener(v -> onClick.run());
        return b;
    }

    private String connText() {
        return L.s("root".equals(connMode) ? R.string.conn_root
                : "shell".equals(connMode) ? R.string.conn_shizuku : R.string.conn_none);
    }

    private int connColor() {
        return "root".equals(connMode) ? u.good : "shell".equals(connMode) ? u.accent : u.dim;
    }

    private void updateSettingsConn() {
        if (settingsConnDesc == null) return;
        setTextIfChanged(settingsConnDesc, connText());
        settingsConnDesc.setTextColor(connColor());
    }

    private String currentModeLabel() {
        String cur = prefs.getString("work_mode", "auto");
        int idx = java.util.Arrays.asList(Monitor.MODES).indexOf(cur);
        return L.s(MODE_NAMES[idx < 0 ? 0 : idx]);
    }

    private void updateSettingsMode() {
        if (settingsModeVal != null) setTextIfChanged(settingsModeVal, currentModeLabel());
    }

    private void openWorkModeSheet() {
        String cur = prefs.getString("work_mode", "auto");
        Sheet s = new Sheet(this, u).groupedSurface().title(L.s(R.string.set_work_mode), connText());
        LinearLayout group = s.card();
        for (int i = 0; i < Monitor.MODES.length; i++) {
            final int idx = i;
            final String mode = Monitor.MODES[i];
            boolean sel = mode.equals(cur);
            if (i > 0) group.addView(s.divider(46));
            LinearLayout r = u.row();
            r.setPadding(u.dp(14), u.dp(12), u.dp(14), u.dp(12));
            r.setBackground(s.rowRipple());
            View ind = new View(this);
            ind.setBackground(radio(sel));
            r.addView(ind, Ui.lp(u.dp(20), u.dp(20), 0, 0, u.dp(12), 0));
            LinearLayout c = u.col();
            c.addView(u.text(L.s(MODE_NAMES[i]), 15, sel ? u.accent : u.fg, true));
            TextView d = u.text(L.s(MODE_DESCS[i]), 12, u.dim, false);
            d.setLineSpacing(u.dp(1.5f), 1f);
            c.addView(d, Ui.lp(-1, -2, 0, u.dp(2), 0, 0));
            r.addView(c, Ui.weight(1));
            r.setOnClickListener(v -> {
                s.dismiss();
                if (mode.equals(prefs.getString("work_mode", "auto"))) return;
                prefs.edit().putString("work_mode", mode).apply();
                updateSettingsMode();
                mon.reconnect();
                snack(L.s(R.string.mode_switched, L.s(MODE_NAMES[idx])), true);
            });
            group.addView(r, new LinearLayout.LayoutParams(-1, -2));
        }
        s.add(group, Ui.lp(-1, -2, 0, 0, 0, 0));
        s.show();
    }

    /** 重建设置页内容（每次进入设置页时调用）。 */
    private void fillSettings() {
        LinearLayout s = settingsBody;
        s.removeAllViews();

        // 常规：语言 + 工作模式（含实时连接状态）
        settingsSection(L.s(R.string.set_sec_general));
        TextView langVal = u.text(languageName(L.tag(this)), 13, u.dim, false);
        settingsConnDesc = u.text(connText(), 12, connColor(), false);
        settingsModeVal = u.text(currentModeLabel(), 13, u.accent, true);
        s.addView(settingsGroupCard(
                settingsValueRow(L.s(R.string.set_language), null, langVal, this::openLanguageSheet),
                settingsValueRow(L.s(R.string.set_work_mode), settingsConnDesc, settingsModeVal, this::openWorkModeSheet)
        ));

        // 监测与分析
        settingsSection(L.s(R.string.set_sec_monitor));
        s.addView(settingsGroupCard(
                settingsSwitchRow(L.s(R.string.watch_title), L.s(R.string.set_watch_desc),
                        DrainWatcher.enabled(this), on -> DrainWatcher.setEnabled(this, on)),
                settingsSwitchRow(L.s(R.string.set_autoprof), L.s(R.string.set_autoprof_desc),
                        mon.autoProfEnabled(), on -> mon.setAutoProf(on))
        ));

        // 一键清理
        settingsSection(L.s(R.string.clean_action));
        s.addView(settingsGroupCard(
                settingsSwitchRow(L.s(R.string.set_clean_fg), L.s(R.string.set_clean_fg_desc),
                        prefs.getBoolean("clean_foreground", false),
                        on -> prefs.edit().putBoolean("clean_foreground", on).apply()),
                settingsSwitchRow(L.s(R.string.set_clean_disable), L.s(R.string.set_clean_disable_desc),
                        prefs.getBoolean("clean_disable_modules", false),
                        on -> prefs.edit().putBoolean("clean_disable_modules", on).apply())
        ));

        // 关于：判定规则（点击展开）+ 检查更新
        String ver = "";
        try {
            ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception ignored) {
        }
        String installed = ver;
        settingsSection(L.s(R.string.set_sec_about));
        updateStatus = u.text(checkingUpdate ? L.s(R.string.update_checking) : "v" + installed,
                13, checkingUpdate ? u.accent : u.dim, false);
        s.addView(settingsGroupCard(
                settingsRulesRow(),
                settingsValueRow(L.s(R.string.update_check_title), null, updateStatus,
                        () -> checkForUpdate(installed))
        ));

        // 系统操作：单张扁平卡内嵌热重启与重启手机
        settingsSection(L.s(R.string.set_sec_system));
        s.addView(settingsGroupCard(
                settingsActionRow(L.s(R.string.soft_reboot_phone), u.warn,
                        () -> confirm(L.s(R.string.soft_reboot_confirm),
                                L.s(R.string.soft_reboot_msg), L.s(R.string.soft_reboot), () -> run("SOFT_REBOOT"))),
                settingsActionRow(L.s(R.string.reboot_phone), u.bad,
                        () -> confirm(L.s(R.string.reboot_confirm),
                                L.s(R.string.reboot_msg), L.s(R.string.reboot), () -> run("REBOOT")))
        ));

        TextView about = u.text(L.s(R.string.about_text, ver), 12, u.dim, false);
        about.setGravity(Gravity.CENTER);
        about.setLineSpacing(u.dp(2), 1f);
        s.addView(about, Ui.lp(-1, -2, 0, u.dp(18), 0, 0));
    }

    private void checkForUpdate(String installed) {
        if (checkingUpdate) return;
        checkingUpdate = true;
        updateStatus.setText(L.s(R.string.update_checking));
        updateStatus.setTextColor(u.accent);
        new Thread(() -> {
            ReleaseUpdate found = null;
            try {
                found = ReleaseUpdate.check(installed);
            } catch (Exception e) {
                android.util.Log.w("ThermalHunter", "Release check failed", e);
            }
            ReleaseUpdate release = found;
            ui.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                checkingUpdate = false;
                updateStatus.setText("v" + installed);
                updateStatus.setTextColor(u.dim);
                if (page != PAGE_SETTINGS) return;
                if (release == null) {
                    snack(L.s(R.string.update_check_failed), false);
                } else if (!release.newer) {
                    snack(L.s(R.string.update_up_to_date), true);
                } else {
                    new Sheet(this, u).title(L.s(R.string.update_available, release.version),
                                    L.s(R.string.update_installed, installed))
                            .actionRow(
                                    Sheet.Btn.of(L.s(R.string.cancel), Sheet.NORMAL, null),
                                    Sheet.Btn.of(L.s(release.hasApk() ? R.string.update_download : R.string.update_view_release),
                                            Sheet.PRIMARY, () -> {
                                                try {
                                                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(release.download)));
                                                } catch (android.content.ActivityNotFoundException e) {
                                                    snack(L.s(R.string.update_no_browser), false);
                                                }
                                            })
                            ).show();
                }
            });
        }, "release-check").start();
    }

    // ------------------------------------------------------------------ 语言

    private static String languageName(String tag) {
        int i = java.util.Arrays.asList(L.TAGS).indexOf(tag);
        return i <= 0 ? L.s(R.string.lang_follow_system) : L.NAMES[i];
    }

    private void openLanguageSheet() {
        String cur = L.tag(this);
        Sheet s = new Sheet(this, u).groupedSurface().title(L.s(R.string.set_language), null);
        LinearLayout group = s.card();
        for (int i = 0; i < L.TAGS.length; i++) {
            final String tag = L.TAGS[i];
            boolean sel = tag.equals(cur);
            if (i > 0) group.addView(s.divider(46));
            LinearLayout r = u.row();
            r.setMinimumHeight(u.dp(48));
            r.setPadding(u.dp(14), u.dp(12), u.dp(14), u.dp(12));
            r.setBackground(s.rowRipple());
            View ind = new View(this);
            ind.setBackground(radio(sel));
            r.addView(ind, Ui.lp(u.dp(20), u.dp(20), 0, 0, u.dp(12), 0));
            r.addView(u.text(languageName(tag), 15, sel ? u.accent : u.fg, sel), Ui.weight(1));
            r.setOnClickListener(v -> {
                s.dismiss();
                applyLanguage(tag);
            });
            group.addView(r, new LinearLayout.LayoutParams(-1, -2));
        }
        s.add(group, Ui.lp(-1, -2, 0, 0, 0, 0));
        s.show();
    }

    /** 保存语言并重建界面；悬浮窗开着的话重启一下，让它也换成新语言。 */
    private void applyLanguage(String tag) {
        if (tag.equals(L.tag(this))) return;
        L.set(this, tag);
        if (FloatService.isRunning()) {
            android.content.Context app = getApplicationContext();
            FloatService.stop(app);
            ui.postDelayed(() -> FloatService.start(app), 300);
        }
        recreate();
    }

    /** 单选指示器：选中为实心圆点 + 外环。 */
    private android.graphics.drawable.Drawable radio(boolean sel) {
        GradientDrawable ring = new GradientDrawable();
        ring.setShape(GradientDrawable.OVAL);
        ring.setStroke(u.dp(2), sel ? u.accent : u.dim);
        if (!sel) return ring;
        GradientDrawable dot = new GradientDrawable();
        dot.setShape(GradientDrawable.OVAL);
        dot.setColor(u.accent);
        LayerDrawable ld = new LayerDrawable(new android.graphics.drawable.Drawable[]{ring, dot});
        int in = u.dp(5);
        ld.setLayerInset(1, in, in, in, in);
        return ld;
    }

    interface OnToggle {
        void onToggle(boolean on);
    }

    View switchRow(String title, String desc, boolean checked, OnToggle l) {
        LinearLayout r = u.row();
        r.setPadding(u.dp(14), u.dp(12), u.dp(10), u.dp(12));
        r.setBackground(u.ripple(u.card(u.dp(16))));
        LinearLayout c = u.col();
        c.addView(u.text(title, 15, u.fg, true));
        TextView d = u.text(desc, 12, u.dim, false);
        d.setLineSpacing(u.dp(1), 1f);
        c.addView(d, Ui.lp(-1, -2, 0, u.dp(2), 0, 0));
        r.addView(c, Ui.weight(1));
        Switch sw = new Switch(this);
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener((b, on) -> l.onToggle(on));
        r.addView(sw, Ui.lp(-2, -2, u.dp(8), 0, 0, 0));
        r.setOnClickListener(v -> sw.toggle());
        return r;
    }

    // ------------------------------------------------------------------ 刷新率

    private void openRefreshSheet() {
        snack(L.s(R.string.refresh_reading), true);
        mon.call("REFRESH_INFO", r -> {
            ui.removeCallbacks(hideSnack);
            snack.setVisibility(View.GONE);
            JSONArray rates = r.optJSONArray("rates");
            if (!r.optBoolean("ok") || rates == null || rates.length() == 0) {
                snack(r.has("error") ? L.s(R.string.label_colon, L.s(R.string.refresh_unreadable), r.optString("error")) : L.s(R.string.refresh_unreadable), false);
                return;
            }
            int max = rates.optInt(rates.length() - 1);
            int lockedFps = prefs.getInt("lock_fps", 0);
            StringBuilder rs = new StringBuilder();
            for (int i = 0; i < rates.length(); i++) rs.append(i > 0 ? "/" : "").append(rates.optInt(i));
            Sheet s = new Sheet(this, u).groupedSurface().title(L.s(R.string.refresh_title),
                    L.s(R.string.refresh_sheet_sub, rs.toString(), r.optInt("current", -1)));
            LinearLayout group = s.card();
            int rowCount = 0;
            for (int i = rates.length() - 1; i >= 0; i--) {
                int fps = rates.optInt(i);
                boolean sel = lockedFps == fps;
                if (rowCount++ > 0) group.addView(s.divider(46));
                LinearLayout row = u.row();
                row.setMinimumHeight(u.dp(48));
                row.setPadding(u.dp(14), u.dp(12), u.dp(14), u.dp(12));
                row.setBackground(s.rowRipple());
                View ind = new View(this);
                ind.setBackground(radio(sel));
                row.addView(ind, Ui.lp(u.dp(20), u.dp(20), 0, 0, u.dp(12), 0));
                row.addView(u.text(L.s(fps == max ? R.string.refresh_lock_max : R.string.refresh_lock, fps),
                        15, sel ? u.accent : u.fg, sel || fps == max), Ui.weight(1));
                row.setOnClickListener(v -> {
                    s.dismiss();
                    applyRefresh(fps);
                });
                group.addView(row, new LinearLayout.LayoutParams(-1, -2));
            }
            group.addView(s.divider(46));
            boolean autoSel = lockedFps <= 0;
            LinearLayout autoRow = u.row();
            autoRow.setMinimumHeight(u.dp(48));
            autoRow.setPadding(u.dp(14), u.dp(12), u.dp(14), u.dp(12));
            autoRow.setBackground(s.rowRipple());
            View autoInd = new View(this);
            autoInd.setBackground(radio(autoSel));
            autoRow.addView(autoInd, Ui.lp(u.dp(20), u.dp(20), 0, 0, u.dp(12), 0));
            autoRow.addView(u.text(L.s(R.string.refresh_release), 15, autoSel ? u.accent : u.fg, autoSel), Ui.weight(1));
            autoRow.setOnClickListener(v -> {
                s.dismiss();
                applyRefresh(0);
            });
            group.addView(autoRow, new LinearLayout.LayoutParams(-1, -2));
            s.add(group, Ui.lp(-1, -2, 0, 0, 0, 0));
            s.show();
        });
    }

    private void applyRefresh(int fps) {
        prefs.edit().putInt("lock_fps", fps).apply(); // 记住选择，App 运行时自动保持
        updateRefreshTool();
        mon.call("REFRESH_SET " + fps, r ->
                snack(r.optBoolean("ok") ? r.optString("msg") : (r.has("error") ? r.optString("error") : L.s(R.string.set_failed)),
                        r.optBoolean("ok")));
    }

    // ------------------------------------------------------------------ 加固应用兼容修复

    private void openCompatSheet() {
        snack(L.s(R.string.compat_checking_fix), true);
        CompatFix.query((ok, msg, st) -> {
            if (isFinishing() || isDestroyed()) return;
            snack.setVisibility(View.GONE);
            if (!ok || st == null) {
                snack(msg, false);
                updateCompatTool(false, null);
                return;
            }
            Sheet s = new Sheet(this, u).groupedSurface().title(L.s(R.string.compat_title),
                    L.s(st.active ? R.string.compat_cur_on : R.string.compat_cur_off));
            if (!st.active && st.residueExists) {
                s.add(s.diagCard(null, java.util.Collections.singletonList(L.s(R.string.compat_residue_warn))),
                        Ui.lp(-1, -2, 0, 0, 0, u.dp(10)));
            }
            s.add(sheetTextCard(s, L.s(R.string.compat_explain), u.dim), Ui.lp(-1, -2, 0, 0, 0, 0));
            if (st.active) {
                s.actionRow(Sheet.Btn.of(L.s(R.string.compat_disable), Sheet.DANGER, () -> runCompat(false)));
            } else if (st.residueExists) {
                s.actionRow(
                        Sheet.Btn.of(L.s(R.string.compat_clean_residue), Sheet.PRIMARY, () -> runCompat(false)),
                        Sheet.Btn.of(L.s(R.string.compat_enable), Sheet.DANGER, () ->
                                confirm(L.s(R.string.compat_enable_warn_title),
                                        L.s(R.string.compat_enable_warn_msg),
                                        L.s(R.string.compat_enable_confirm),
                                        () -> runCompat(true)))
                );
            } else {
                s.actionRow(Sheet.Btn.of(L.s(R.string.compat_enable), Sheet.DANGER, () ->
                        confirm(L.s(R.string.compat_enable_warn_title),
                                L.s(R.string.compat_enable_warn_msg),
                                L.s(R.string.compat_enable_confirm),
                                () -> runCompat(true))));
            }
            s.show();
        });
    }

    private void runCompat(boolean enable) {
        snack(L.s(enable ? R.string.enabling : R.string.restoring), true);
        CompatFix.set(enable, (ok, msg, st) -> {
            if (isFinishing() || isDestroyed()) return;
            snack(msg, ok);
            updateCompatTool(ok || st != null, st);
        });
    }

    // ------------------------------------------------------------------ VPN 隐身

    /** 本地名单（UI 的事实来源）。旧 MODE_WORLD_READABLE 重定向在 targetSdk 35 上不可靠，弃用。 */
    private SharedPreferences hidePrefs() {
        return getSharedPreferences("hide", MODE_PRIVATE);
    }

    /**
     * 把名单写到 /data/system/thermalhunter/vpnhide.json（system 所有、system_server 可读），
     * VPN 隐身的唯一依据：system_server 层按名单对目标应用抹掉 VPN 标志，无需逐个配置 LSPosed 作用域。
     * 旧「私有 prefs 改世界可读」在本机行不通（0660 + SELinux 跨应用隔离），故改走 root 写系统目录。
     */
    private void syncVpnHideConfig() {
        syncVpnHideConfig(null);
    }

    private void syncVpnHideConfig(Runnable onDone) {
        final java.util.Set<String> pkgs = vpnHidePkgs();
        new Thread(() -> {
            try {
                org.json.JSONArray arr = new org.json.JSONArray();
                for (String p : pkgs) arr.put(p);
                String b64 = android.util.Base64.encodeToString(
                        arr.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        android.util.Base64.NO_WRAP);
                // 目录必须归 system 所有：Stats.flush 以 uid 1000 写 stats.json，
                // 若 fresh install 时本进程(root)先建目录而不 chown，system 写不进 → 归因统计静默失效。
                String cmd = "mkdir -p /data/system/thermalhunter; "
                        + "chown system:system /data/system/thermalhunter; "
                        + "chmod 700 /data/system/thermalhunter; echo '" + b64
                        + "' | base64 -d > /data/system/thermalhunter/vpnhide.json; "
                        + "chown system:system /data/system/thermalhunter/vpnhide.json; "
                        + "chmod 600 /data/system/thermalhunter/vpnhide.json";
                Process pr = new ProcessBuilder("su", "-c", cmd).start();
                if (!pr.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) pr.destroyForcibly();
            } catch (Throwable ignored) {
            } finally {
                if (onDone != null) ui.post(onDone);
            }
        }, "vpnhide-sync").start();
    }

    private java.util.Set<String> vpnHidePkgs() {
        return new java.util.HashSet<>(hidePrefs().getStringSet("vpn_pkgs", java.util.Collections.emptySet()));
    }

    int mergeVpnHidePkgs(java.util.Set<String> pkgs, Runnable onDone) {
        if (pkgs == null || pkgs.isEmpty()) {
            if (onDone != null) ui.post(onDone);
            return 0;
        }
        java.util.Set<String> cur = vpnHidePkgs();
        int before = cur.size();
        cur.addAll(pkgs);
        hidePrefs().edit().putStringSet("vpn_pkgs", cur).commit();
        syncVpnHideConfig(onDone);
        updateVpnTool();
        return cur.size() - before;
    }

    void openVpnHidePicker() {
        openAppPicker(L.s(R.string.vpn_hide), L.s(R.string.vpn_sub), L.s(R.string.vpn_note),
                vpnHidePkgs(), working -> {
                    hidePrefs().edit().putStringSet("vpn_pkgs", working).commit();
                    syncVpnHideConfig();
                    updateVpnTool();
                    snack(working.isEmpty() ? L.s(R.string.vpn_cleared) : L.s(R.string.vpn_saved, working.size()), true);
                });
    }

    // ------------------------------------------------------------------ 应用选择列表

    /** 点击温度卡片：展示本次会话温度峰值与实时各温区传感器明细。 */
    private void showThermalSheet() {
        Analyzer.Result r = result;
        if (r == null) return;
        Sheet s = new Sheet(this, u).groupedSurface().title(L.s(R.string.sec_thermal_zones, r.thermalZones.size()),
                L.s(R.string.thermal_sheet_sub));
        if (r.peakTemp > -999) {
            String peakMsg;
            if (r.peakCulprit != null && !r.peakCulprit.isEmpty() && r.peakCulpritCpu >= 1.0) {
                Object[] info = u.appInfo(r.peakCulprit);
                String culpritName = info[0] != null ? (String) info[0] : r.peakCulprit;
                peakMsg = L.s(R.string.thermal_session_peak, Analyzer.fmt(r.peakTemp), culpritName, Analyzer.fmt(r.peakCulpritCpu));
            } else {
                peakMsg = L.s(R.string.thermal_session_peak_simple, Analyzer.fmt(r.peakTemp));
            }
            LinearLayout peakCard = s.card();
            peakCard.addView(limitStatusRow(peakMsg, u.heatColor(r.peakTemp)), new LinearLayout.LayoutParams(-1, -2));
            s.add(peakCard, Ui.lp(-1, -2, 0, 0, 0, u.dp(10)));
        }
        if (!r.thermalZones.isEmpty()) {
            LinearLayout box = s.card();
            int limit = Math.min(25, r.thermalZones.size());
            for (int i = 0; i < limit; i++) {
                if (i > 0) box.addView(s.divider(14));
                Analyzer.ThermalZone z = r.thermalZones.get(i);
                LinearLayout row = u.row();
                row.setPadding(u.dp(14), u.dp(9), u.dp(14), u.dp(9));
                TextView name = u.text(z.type, 13, u.fg, false);
                name.setSingleLine(true);
                name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                row.addView(name, Ui.weight(1));
                TextView val = u.text(Analyzer.fmt(z.temp) + "°C", 13, u.heatColor(z.temp), true);
                val.setFontFeatureSettings("tnum");
                row.addView(val, Ui.lp(-2, -2, u.dp(8), 0, 0, 0));
                box.addView(row, new LinearLayout.LayoutParams(-1, -2));
            }
            s.add(box, Ui.lp(-1, -2, 0, 0, 0, 0));
        }
        s.show();
    }

    /** 应用限制总览：先展示当前已生效的后台/联网限制列表，便于回看与解除，再提供选择其他应用入口。 */
    private void openAppLimitsOverview() {
        mon.call("APP_LIMITS_LIST", r -> {
            if (isFinishing() || isDestroyed()) return;
            JSONArray items = r.optBoolean("ok") ? r.optJSONArray("items") : null;
            int n = items == null ? 0 : items.length();
            updateLimitsTool(n);
            if (n == 0) {
                openAppLimitsPicker();
                return;
            }
            Sheet s = new Sheet(this, u).groupedSurface().title(L.s(R.string.limits_title), L.s(R.string.limits_active_sec, n));
            LinearLayout box = s.card();
            int added = 0;
            for (int i = 0; i < n; i++) {
                JSONObject it = items.optJSONObject(i);
                if (it == null) continue;
                if (added++ > 0) box.addView(s.divider(60));
                String pkg = it.optString("pkg");
                int user = it.optInt("user", 0);
                boolean bg = it.optBoolean("bgBlocked");
                String net = it.optString("network", "allowed");
                Object[] info = u.appInfo(pkg);
                String label = info[0] != null ? (String) info[0] : pkg;
                if (user > 0) label = L.s(R.string.an_scope_user, label, String.valueOf(user));
                final String finalLabel = label;

                LinearLayout row = u.row();
                row.setPadding(u.dp(14), u.dp(11), u.dp(14), u.dp(11));
                row.setBackground(s.rowRipple());
                FrameLayout av = u.avatar(36);
                u.bindAvatar(av, (android.graphics.drawable.Drawable) info[1], label, 0xFF10B981);
                row.addView(av, Ui.lp(u.dp(36), u.dp(36), 0, 0, u.dp(10), 0));
                LinearLayout tc = u.col();
                TextView tv = u.text(label, 14, u.fg, true);
                tv.setSingleLine(true);
                tv.setEllipsize(TextUtils.TruncateAt.END);
                tc.addView(tv);
                TextView pv = u.text(pkg, 11, u.dim, false);
                pv.setSingleLine(true);
                pv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                tc.addView(pv, Ui.lp(-1, -2, 0, u.dp(1), 0, 0));
                row.addView(tc, Ui.weight(1));
                if (bg) {
                    row.addView(u.chip(L.s(R.string.limits_active_bg), u.warn), Ui.lp(-2, -2, u.dp(6), 0, 0, 0));
                }
                if ("blocked".equals(net)) {
                    row.addView(u.chip(L.s(R.string.limits_active_net), u.bad), Ui.lp(-2, -2, u.dp(6), 0, 0, 0));
                } else if ("partial".equals(net)) {
                    row.addView(u.chip(L.s(R.string.limits_active_net_partial), u.warn), Ui.lp(-2, -2, u.dp(6), 0, 0, 0));
                }
                row.setOnClickListener(v -> {
                    s.dismiss();
                    showAppLimits(pkg, user, finalLabel);
                });
                box.addView(row, new LinearLayout.LayoutParams(-1, -2));
            }
            s.add(box, Ui.lp(-1, -2, 0, 0, 0, 0));
            s.actionRow(Sheet.Btn.of(L.s(R.string.limits_pick_other), Sheet.PRIMARY, this::openAppLimitsPicker)).show();
        });
    }

    private void openAppLimitsPicker() {
        appPicker.open(L.s(R.string.limits_title), L.s(R.string.limits_pick_app), L.s(R.string.limits_note),
                java.util.Collections.emptySet(), null,
                app -> showAppLimits(app.pkg, app.info.uid / 100_000, app.label));
    }

    private void openAppPicker(String title, String sub, String note, java.util.Set<String> selected,
                               java.util.function.Consumer<java.util.Set<String>> onSave) {
        appPicker.open(title, sub, note, selected, onSave, null);
    }

    // ------------------------------------------------------------------ 截图限制解除

    /** 截图解锁名单的本地存储（UI 事实来源）。 */
    private SharedPreferences shotPrefs() {
        return getSharedPreferences("screenshot", MODE_PRIVATE);
    }

    /** 把名单写到 /data/system/thermalhunter/screenshot.json，system_server 层按名单解除 FLAG_SECURE。 */
    private void syncScreenshotConfig() {
        final java.util.Set<String> pkgs = shotPkgs();
        new Thread(() -> {
            try {
                org.json.JSONArray arr = new org.json.JSONArray();
                for (String p : pkgs) arr.put(p);
                String b64 = android.util.Base64.encodeToString(
                        arr.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        android.util.Base64.NO_WRAP);
                String cmd = "mkdir -p /data/system/thermalhunter; "
                        + "chown system:system /data/system/thermalhunter; "
                        + "chmod 700 /data/system/thermalhunter; echo '" + b64
                        + "' | base64 -d > /data/system/thermalhunter/screenshot.json; "
                        + "chown system:system /data/system/thermalhunter/screenshot.json; "
                        + "chmod 600 /data/system/thermalhunter/screenshot.json";
                Process pr = new ProcessBuilder("su", "-c", cmd).start();
                if (!pr.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) pr.destroyForcibly();
            } catch (Throwable ignored) {
            }
        }, "shot-sync").start();
    }

    private java.util.Set<String> shotPkgs() {
        return new java.util.HashSet<>(shotPrefs().getStringSet("pkgs", java.util.Collections.emptySet()));
    }

    private void openShotPicker() {
        openAppPicker(L.s(R.string.shot_title), L.s(R.string.shot_sub), L.s(R.string.shot_note),
                shotPkgs(), working -> {
                    shotPrefs().edit().putStringSet("pkgs", working).commit();
                    syncScreenshotConfig();
                    updateShotTool();
                    snack(working.isEmpty() ? L.s(R.string.shot_cleared) : L.s(R.string.shot_saved, working.size()), true);
                });
    }

    // ------------------------------------------------------------------ 悬浮窗

    private void toggleFloat() {
        if (FloatService.isRunning()) {
            FloatService.stop(this);
            return;
        }
        if (!Settings.canDrawOverlays(this)) {
            pendingFloat = true;
            snack(L.s(R.string.float_allow_overlay), true);
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            } catch (Throwable t) {
                pendingFloat = false;
                snack(L.s(R.string.float_open_settings_failed), false);
            }
            return;
        }
        startFloat();
    }

    private void startFloat() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        FloatService.start(this);
    }

    private void updateFloatBtn() {
        boolean on = FloatService.isRunning();
        floatBtn.setColorFilter(on ? Color.WHITE : u.fg);
        floatBtn.setBackground(u.ripple(on ? Ui.round(u.accent, u.dp(21)) : u.card(u.dp(21))));
        setToolSub(toolFloatDesc, L.s(R.string.tool_float_sub), u.dim);
        syncFloatSwitch(on);
    }

    // ------------------------------------------------------------------ 列表

    private final class EntityAdapter extends BaseAdapter {
        final List<Entity> items = new ArrayList<>();
        private final java.util.HashMap<String, Long> stableIds = new java.util.HashMap<>();
        private long nextStableId = 1L;
        private GradientDrawable disabledBadgeBg;

        void set(List<Entity> l) {
            if (list != null && Analyzer.sameKeyOrder(items, l)) {
                items.clear();
                items.addAll(l);
                updateVisibleRowsInPlace();
                return;
            }
            items.clear();
            items.addAll(l);
            notifyDataSetChanged();
        }

        private void updateVisibleRowsInPlace() {
            int headers = list.getHeaderViewsCount();
            int first = list.getFirstVisiblePosition();
            int count = list.getChildCount();
            for (int i = 0; i < count; i++) {
                int adapterPos = first + i - headers;
                if (adapterPos < 0 || adapterPos >= items.size()) continue;
                View child = list.getChildAt(i);
                Object tag = child == null ? null : child.getTag();
                if (tag instanceof Holder) {
                    bindHolder((Holder) tag, items.get(adapterPos));
                }
            }
        }

        @Override
        public boolean hasStableIds() {
            return true;
        }

        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public Object getItem(int i) {
            return items.get(i);
        }

        @Override
        public long getItemId(int i) {
            String key = items.get(i).key;
            if (key == null) return i;
            Long id = stableIds.get(key);
            if (id == null) {
                id = nextStableId++;
                stableIds.put(key, id);
            }
            return id;
        }

        @Override
        public View getView(int pos, View convert, ViewGroup parent) {
            Holder h;
            if (convert == null) {
                h = new Holder();
                LinearLayout row = new LinearLayout(MainActivity.this);
                row.setPadding(u.dp(12), u.dp(10), u.dp(12), u.dp(10));
                row.setGravity(Gravity.TOP);
                row.setDuplicateParentStateEnabled(true); // 让卡片水波纹响应列表点击

                h.avatar = u.avatar(38);
                LinearLayout.LayoutParams avLp = Ui.lp(u.dp(38), u.dp(38), 0, u.dp(2), u.dp(11), 0);
                avLp.gravity = Gravity.CENTER_VERTICAL;
                row.addView(h.avatar, avLp);

                LinearLayout colv = u.col();
                LinearLayout top = u.row();
                h.title = u.text("", 14.5f, u.fg, true);
                h.title.setSingleLine(true);
                h.title.setEllipsize(TextUtils.TruncateAt.END);
                top.addView(h.title, Ui.weight(1));
                h.badge = u.chip("", u.bad);
                h.badge.setTextSize(10);
                top.addView(h.badge, Ui.lp(-2, -2, u.dp(6), 0, 0, 0));
                colv.addView(top);

                // 诊断结论置顶于名称正下方（无异常时回退显示类型与包名）
                h.reasons = u.text("", 12, u.bad, false);
                h.reasons.setMaxLines(2);
                h.reasons.setEllipsize(TextUtils.TruncateAt.END);
                h.reasons.setLineSpacing(u.dp(1), 1f);
                colv.addView(h.reasons, Ui.lp(-1, -2, 0, u.dp(2), 0, 0));

                h.metrics = u.text("", 11, u.dim, false);
                h.metrics.setSingleLine(true);
                h.metrics.setEllipsize(TextUtils.TruncateAt.END);
                colv.addView(h.metrics, Ui.lp(-1, -2, 0, u.dp(2), 0, 0));

                h.bar = new Ui.Bar(MainActivity.this, u.track);
                colv.addView(h.bar, Ui.lp(-1, u.dp(2.5f), 0, u.dp(6), 0, 0));
                row.addView(colv, Ui.weight(1));

                LinearLayout valCol = u.col();
                valCol.setGravity(Gravity.END);
                h.value = u.text("", 16, u.fg, true);
                h.value.setFontFeatureSettings("tnum");
                h.caption = u.text("", 10, u.dim, false);
                valCol.addView(h.value);
                valCol.addView(h.caption);
                row.addView(valCol, Ui.lp(-2, -2, u.dp(10), 0, 0, 0));

                LinearLayout wrap = new LinearLayout(MainActivity.this);
                wrap.setPadding(u.dp(16), u.dp(4), u.dp(16), u.dp(4));
                wrap.addView(row, new LinearLayout.LayoutParams(-1, -2));
                h.card = row;
                wrap.setTag(h);
                convert = wrap;
            } else {
                h = (Holder) convert.getTag();
            }
            bindHolder(h, items.get(pos));
            return convert;
        }

        private void bindHolder(Holder h, Entity e) {
            String name = u.labelCached(e);
            setTextIfChanged(h.title, name);

            // 右侧主数值 + 占用条
            String valText, capText;
            double frac;
            if (tab == 3) {
                valText = e.wlFrac >= 0 ? Math.round(e.wlFrac * 100) + "%" : "--";
                capText = L.s(R.string.cap_wl);
                frac = Math.max(0, e.wlFrac);
            } else if (e.type == Analyzer.KSU && e.measuredCpu > 0.05) {
                double v = e.cpuAvg + e.measuredCpu;
                valText = Analyzer.fmt(v) + "%";
                capText = L.s(R.string.cap_cpu_injected);
                frac = v / 100;
            } else if (e.type == Analyzer.LSP && e.measuredCpu >= 0) {
                valText = Analyzer.fmt(e.measuredCpu) + "%";
                capText = L.s(R.string.cap_measured);
                frac = e.measuredCpu / 100;
            } else if (e.type == Analyzer.LSP) {
                if (hasAppHost(e)) {
                    valText = Analyzer.fmt(e.scopeCpu) + "%";
                    capText = L.s(R.string.st_host_cpu);
                    frac = e.scopeCpu / 100;
                } else if (e.injectsSystem && e.systemCpu >= 0) {
                    valText = Analyzer.fmt(e.systemCpu) + "%";
                    capText = L.s(R.string.cap_shared);
                    frac = 0;
                } else {
                    valText = "--";
                    capText = L.s(R.string.cap_host_idle);
                    frac = 0;
                }
            } else if (tab == 0 && e.type == Analyzer.APP && e.level == Analyzer.BAD && e.cpuAvg < 3.0
                    && e.wlFrac >= Analyzer.WL_FRAC_BAD) {
                valText = Math.round(e.wlFrac * 100) + "%";
                capText = L.s(R.string.cap_wl);
                frac = Math.max(0, e.wlFrac);
            } else if (tab == 0 && e.type == Analyzer.APP && e.level == Analyzer.BAD && e.cpuAvg < 3.0
                    && e.alarmsPerMin >= Analyzer.ALARM_PER_MIN_BAD) {
                valText = Analyzer.fmt(e.alarmsPerMin);
                capText = L.s(R.string.cap_alarms);
                frac = Math.min(1.0, e.alarmsPerMin / 20.0);
            } else {
                valText = Analyzer.fmt(e.cpuAvg) + "%";
                capText = "CPU";
                frac = e.cpuAvg / 100;
            }
            setTextIfChanged(h.value, valText);
            setTextIfChanged(h.caption, capText);
            int lc = u.levelColor(e.level);
            boolean sharedOnly = e.type == Analyzer.LSP && e.measuredCpu < 0 && !hasAppHost(e);
            int valColor = sharedOnly ? u.dim : e.level == Analyzer.OK ? u.fg : lc;
            if (h.value.getCurrentTextColor() != valColor) h.value.setTextColor(valColor);
            h.bar.set((float) Math.min(1, frac), lc);

            // 诊断优先：异常/可疑时直接把诊断理由展示在名称正下方（去掉冗余表情符号）
            List<String> diagLines = new ArrayList<>();
            diagLines.addAll(e.reasons);
            diagLines.addAll(e.warnings);
            if (!diagLines.isEmpty()) {
                setTextIfChanged(h.reasons, TextUtils.join(" · ", diagLines));
                int rColor = e.level == Analyzer.BAD ? u.bad : u.warn;
                if (h.reasons.getCurrentTextColor() != rColor) h.reasons.setTextColor(rColor);
                setVis(h.reasons, View.VISIBLE);
            } else {
                String sub = Ui.typeName(e) + " · " + (e.type == Analyzer.KSU ? e.sub : e.title);
                if (!e.enabled) sub = L.s(R.string.tag_disabled) + " · " + sub;
                setTextIfChanged(h.reasons, sub);
                if (h.reasons.getCurrentTextColor() != u.dim) h.reasons.setTextColor(u.dim);
                setVis(h.reasons, View.VISIBLE);
            }

            // 次要指标 + 标签合并为干净单行（非普通应用在异常置顶时保留类型前缀）
            List<String> metaParts = new ArrayList<>();
            if (!diagLines.isEmpty() && e.type != Analyzer.APP) metaParts.add(Ui.typeName(e));
            String m = metrics(e);
            if (!m.isEmpty()) metaParts.add(m.replace('\n', ' '));
            for (String tg : e.tags) if (!metaParts.contains(tg)) metaParts.add(tg);
            if (e.isProtected) metaParts.add(L.s(R.string.chip_protected));
            String meta = TextUtils.join(" · ", metaParts);
            setTextIfChanged(h.metrics, meta);
            setVis(h.metrics, meta.isEmpty() ? View.GONE : View.VISIBLE);

            // 仅禁用态显示小标签（复用 Drawable，避免每次滚动分配）
            if (!e.enabled) {
                setTextIfChanged(h.badge, L.s(R.string.tag_disabled));
                if (h.badge.getCurrentTextColor() != u.dim) h.badge.setTextColor(u.dim);
                if (disabledBadgeBg == null) disabledBadgeBg = Ui.round(Ui.tint(u.dim), u.dp(8));
                if (h.badge.getBackground() != disabledBadgeBg) h.badge.setBackground(disabledBadgeBg);
                setVis(h.badge, View.VISIBLE);
            } else {
                setVis(h.badge, View.GONE);
            }
            u.bindAvatarAsync(h.avatar, e, name, h.title);

            boolean badCard = e.level == Analyzer.BAD;
            if (h.badBg == null || h.badBg != badCard) {
                h.badBg = badCard;
                GradientDrawable bgd = Ui.round(badCard ? u.badCard : u.card, u.dp(14));
                bgd.setStroke(u.dp(1), badCard ? Ui.alpha(u.bad, 0x44) : u.stroke);
                h.card.setBackground(u.ripple(bgd));
            }
            float wantAlpha = e.enabled ? 1f : 0.55f;
            if (h.card.getAlpha() != wantAlpha) h.card.setAlpha(wantAlpha);
        }
    }

    private static final class Holder {
        LinearLayout card;
        FrameLayout avatar;
        Ui.Bar bar;
        TextView title, metrics, reasons, badge, value, caption;
        Boolean badBg;
    }

    /** 温度微趋势线：用会话内已采集的温度点绘制轻量折线（零外部依赖）。 */
    private static final class TempSparkline extends View {
        private final android.graphics.Paint line = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Paint fill = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Path path = new android.graphics.Path();
        private final android.graphics.Path area = new android.graphics.Path();
        private float[] vals = new float[0];
        private int lastColor;

        TempSparkline(android.content.Context ctx) {
            super(ctx);
            line.setStyle(android.graphics.Paint.Style.STROKE);
            line.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            line.setStrokeJoin(android.graphics.Paint.Join.ROUND);
            line.setStrokeWidth(ctx.getResources().getDisplayMetrics().density * 1.6f);
            fill.setStyle(android.graphics.Paint.Style.FILL);
        }

        void setData(List<Analyzer.HistoryPoint> hist, int color) {
            int n = Math.min(24, hist.size());
            int start = hist.size() - n;
            boolean changed = (vals.length != n || color != lastColor);
            if (vals.length != n) vals = new float[n];
            for (int i = 0; i < n; i++) {
                float v = (float) hist.get(start + i).temp;
                if (vals[i] != v) {
                    vals[i] = v;
                    changed = true;
                }
            }
            if (!changed) return;
            lastColor = color;
            line.setColor(color);
            fill.setColor(Ui.alpha(color, 0x22));
            invalidate();
        }

        @Override
        protected void onDraw(android.graphics.Canvas cv) {
            if (vals.length < 2) return;
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float min = vals[0], max = vals[0];
            for (float v : vals) {
                if (v < min) min = v;
                if (v > max) max = v;
            }
            float mid = (min + max) / 2f;
            float half = Math.max(2f, (max - min) / 2f);
            float lo = mid - half;
            float span = half * 2f;
            float pad = line.getStrokeWidth();
            float usableW = Math.max(1f, w - pad * 2);
            float usableH = Math.max(1f, h - pad * 2);
            path.reset();
            area.reset();
            for (int i = 0; i < vals.length; i++) {
                float x = pad + i * usableW / (vals.length - 1);
                float y = h - pad - ((vals[i] - lo) / span) * usableH;
                if (i == 0) {
                    path.moveTo(x, y);
                    area.moveTo(x, h);
                    area.lineTo(x, y);
                } else {
                    path.lineTo(x, y);
                    area.lineTo(x, y);
                }
            }
            area.lineTo(pad + usableW, h);
            area.close();
            cv.drawPath(area, fill);
            cv.drawPath(path, line);
        }
    }
}

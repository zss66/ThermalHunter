package com.thermalhunter.ui;

import android.app.Dialog;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import com.thermalhunter.R;
import com.thermalhunter.core.L;
import com.thermalhunter.core.Monitor;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Full-screen dashboard UI for ThermalHunter's non-injecting Root Hiding & Diagnostics Center.
 * Drives all HIDE_* root commands, companion KSU module install/config, and soft reboot.
 */
final class RootHideUi {

    private static final String MODULE_ASSET = "thermalhunter_hide.zip";

    private final MainActivity activity;
    private final Ui u;
    private final Monitor mon;
    private final AppPicker picker;
    private final Runnable onSummaryChanged;
    private final Handler main = new Handler(Looper.getMainLooper());

    private Dialog dialog;
    private LinearLayout content;
    private TextView dialogSnack;
    private final Runnable hideDialogSnack = () -> {
        if (dialogSnack == null) return;
        dialogSnack.animate().alpha(0f).translationY(20f).setDuration(200)
                .withEndAction(() -> {
                    if (dialogSnack != null) dialogSnack.setVisibility(View.GONE);
                }).start();
    };
    private int sessionId;
    private boolean screenOpen;
    private boolean busy;
    private boolean pendingRefresh;
    private JSONObject lastDiag;
    private JSONObject stateConfig;
    private String lastSummary;
    private int[] lastSummaryCounts;
    private long lastSummaryAtMs;

    RootHideUi(MainActivity activity, Ui ui, Monitor mon, AppPicker picker, Runnable onSummaryChanged) {
        this.activity = activity;
        this.u = ui;
        this.mon = mon;
        this.picker = picker;
        this.onSummaryChanged = onSummaryChanged;
    }

    /** Returns the latest {bad, warn, ok} diagnostic counts, or null if unavailable. */
    int[] lastSummaryCounts() {
        return lastSummaryCounts;
    }

    /** Lightweight summary refresh for the Tools tab card. */
    void querySummary(Consumer<String> cb) {
        if (lastSummary != null && android.os.SystemClock.elapsedRealtime() - lastSummaryAtMs < 2_000L) {
            cb.accept(lastSummary);
            return;
        }
        mon.call("HIDE_DIAG", r -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            if (!r.optBoolean("ok")) {
                lastSummaryCounts = null;
                String err = r.optString("error", "");
                cb.accept(err.isEmpty() ? L.s(R.string.need_root_tap) : err);
                return;
            }
            JSONObject sum = r.optJSONObject("summary");
            String s = formatSummary(sum);
            lastSummary = s;
            lastSummaryCounts = extractSummaryCounts(sum);
            lastSummaryAtMs = android.os.SystemClock.elapsedRealtime();
            cb.accept(s);
        });
    }

    /** Opens the full-screen Root Hiding & Diagnostics dashboard and immediately runs HIDE_DIAG. */
    void open() {
        close();
        final int sid = ++sessionId;
        screenOpen = true;
        busy = true;
        pendingRefresh = false;
        lastDiag = null;
        stateConfig = null;

        Dialog d = new Dialog(activity, R.style.AppTheme);
        dialog = d;

        FrameLayout frame = new FrameLayout(activity);
        frame.setBackgroundColor(u.bg);
        frame.setFitsSystemWindows(true);

        LinearLayout root = u.col();
        frame.addView(root, new FrameLayout.LayoutParams(-1, -1));

        // 顶栏：返回按钮 + 标题 + 刷新图标按钮
        LinearLayout nav = u.row();
        nav.setPadding(u.dp(16), u.dp(10), u.dp(16), u.dp(10));
        nav.addView(navIconBtn(R.drawable.ic_back, L.s(R.string.close), () -> {
            if (dialog != null) dialog.dismiss();
        }), Ui.lp(u.dp(36), u.dp(36), 0, 0, u.dp(10), 0));

        TextView titleTv = u.text(L.s(R.string.hide_title), 19, u.fg, true);
        titleTv.setSingleLine(true);
        titleTv.setEllipsize(TextUtils.TruncateAt.END);
        nav.addView(titleTv, Ui.weight(1));

        nav.addView(navIconBtn(R.drawable.ic_refresh, L.s(R.string.hide_refresh), () -> {
            if (busy || isStale(sid)) return;
            busy = true;
            showNotice(L.s(R.string.hide_diag_loading), true);
            refreshDiag(sid);
        }), Ui.lp(u.dp(36), u.dp(36), u.dp(10), 0, 0, 0));
        root.addView(nav, new LinearLayout.LayoutParams(-1, -2));

        // 主滚动内容区
        ScrollView sv = new ScrollView(activity);
        sv.setFillViewport(true);
        sv.setVerticalScrollBarEnabled(false);
        content = u.col();
        content.setPadding(u.dp(16), u.dp(2), u.dp(16), u.dp(24));
        sv.addView(content, new ViewGroup.LayoutParams(-1, -2));
        root.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1f));

        // 页内轻提示条（显示在当前全屏 Dialog 顶层，避免被遮挡）
        dialogSnack = u.text("", 13, Color.WHITE, false);
        dialogSnack.setPadding(u.dp(16), u.dp(12), u.dp(16), u.dp(12));
        dialogSnack.setLineSpacing(u.dp(2), 1f);
        dialogSnack.setElevation(u.dp(6));
        dialogSnack.setVisibility(View.GONE);
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        sp.setMargins(u.dp(16), 0, u.dp(16), u.dp(20));
        frame.addView(dialogSnack, sp);

        d.setContentView(frame);
        Window w = d.getWindow();
        if (w != null) {
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            w.setStatusBarColor(u.bg);
            w.setNavigationBarColor(u.bg);
        }
        d.setOnDismissListener(di -> {
            main.removeCallbacks(hideDialogSnack);
            sessionId++;
            screenOpen = false;
            busy = false;
            pendingRefresh = false;
            dialog = null;
            content = null;
            dialogSnack = null;
        });

        renderLoading(sid);
        d.show();
        refreshDiag(sid);
    }

    /** Refreshes diagnostics when the dashboard is open (e.g. after returning from PIN lockscreen unlock). */
    void refreshIfOpen() {
        if (!screenOpen || dialog == null || !dialog.isShowing()) return;
        if (busy) {
            pendingRefresh = true;
            return;
        }
        pendingRefresh = false;
        busy = true;
        refreshDiag(sessionId);
    }

    /** Invalidates pending callbacks and safely dismisses any open screen on Activity destroy. */
    void close() {
        main.removeCallbacks(hideDialogSnack);
        sessionId++;
        screenOpen = false;
        busy = false;
        pendingRefresh = false;
        Dialog d = dialog;
        dialog = null;
        content = null;
        dialogSnack = null;
        if (d != null) {
            try {
                d.dismiss();
            } catch (Throwable ignored) {
            }
        }
    }

    private void showNotice(String msg, boolean ok) {
        if (dialogSnack != null && screenOpen) {
            dialogSnack.setText(msg);
            dialogSnack.setBackground(Ui.round(ok ? (u.night ? 0xFF2A2F36 : 0xFF1F2328) : u.bad, u.dp(14)));
            main.removeCallbacks(hideDialogSnack);
            dialogSnack.animate().cancel();
            dialogSnack.setVisibility(View.VISIBLE);
            dialogSnack.setAlpha(0f);
            dialogSnack.setTranslationY(20f);
            dialogSnack.animate().alpha(1f).translationY(0f).setDuration(200).start();
            main.postDelayed(hideDialogSnack, 2800);
        } else {
            activity.snack(msg, ok);
        }
    }

    private boolean isStale(int sid) {
        return sid != sessionId || !screenOpen || content == null || activity.isFinishing() || activity.isDestroyed();
    }

    private void refreshDiag(int sid) {
        if (isStale(sid)) return;
        mon.call("HIDE_DIAG", r -> {
            if (isStale(sid)) return;
            busy = false;
            if (!r.optBoolean("ok")) {
                renderError(r.optString("error", L.s(R.string.need_root_tap)), sid);
            } else {
                lastDiag = r;
                JSONObject sum = r.optJSONObject("summary");
                lastSummary = formatSummary(sum);
                lastSummaryCounts = extractSummaryCounts(sum);
                lastSummaryAtMs = android.os.SystemClock.elapsedRealtime();
                JSONObject cfg = r.optJSONObject("config");
                if (cfg != null) stateConfig = copyJson(cfg);
                renderDiag(r, sid);
                if (onSummaryChanged != null) onSummaryChanged.run();
            }
            if (pendingRefresh && !isStale(sid)) {
                pendingRefresh = false;
                busy = true;
                refreshDiag(sid);
            }
        });
    }

    private void renderLoading(int sid) {
        if (isStale(sid)) return;
        content.removeAllViews();
        content.addView(u.note(L.s(R.string.hide_diag_loading), u.dim));
    }

    private void renderError(String err, int sid) {
        if (isStale(sid)) return;
        content.removeAllViews();
        content.addView(u.note(err, u.bad));
        content.addView(button(L.s(R.string.hide_refresh), u.accent, true, () -> {
            if (busy || isStale(sid)) return;
            busy = true;
            renderLoading(sid);
            refreshDiag(sid);
        }), Ui.lp(-1, -2, 0, u.dp(12), 0, 0));
    }

    private void renderDiag(JSONObject diag, int sid) {
        if (isStale(sid)) return;
        content.removeAllViews();

        JSONObject summary = diag.optJSONObject("summary");
        int bad = summary == null ? 0 : summary.optInt("bad");
        int warn = summary == null ? 0 : summary.optInt("warn");
        int ok = summary == null ? 0 : summary.optInt("ok");
        int total = Math.max(1, bad + warn + ok);
        boolean hookActive = summary != null && summary.optBoolean("hookActive", false);
        boolean hmaActive = diag.optBoolean("hmaActive", false);

        JSONObject mod = diag.optJSONObject("module");
        boolean modInstalled = mod != null && mod.optBoolean("installed", false);
        boolean modEnabled = mod != null && mod.optBoolean("enabled", false);
        int modVc = mod == null ? 0 : mod.optInt("versionCode", 0);
        String modVer = mod == null ? "" : mod.optString("version", "");
        boolean modSafeMode = mod != null && mod.optBoolean("safeMode", false);
        JSONObject modStatus = mod == null ? null : mod.optJSONObject("status");
        long appVc = appVersionCode();
        String appVer = appVersionName();
        boolean modOutdated = modInstalled && modVc > 0 && appVc > 0 && modVc < appVc;

        // 分类检查结果：风险置顶 -> 提示其次 -> 已通过折叠
        List<JSONObject> issueChecks = new ArrayList<>();
        List<JSONObject> warnChecks = new ArrayList<>();
        List<JSONObject> okChecks = new ArrayList<>();
        JSONArray checks = diag.optJSONArray("checks");
        if (checks != null) {
            for (int i = 0; i < checks.length(); i++) {
                JSONObject c = checks.optJSONObject(i);
                if (c == null) continue;
                String lvl = c.optString("level", "ok");
                if ("bad".equals(lvl)) issueChecks.add(c);
                else if ("warn".equals(lvl)) warnChecks.add(c);
                else okChecks.add(c);
            }
        }
        issueChecks.addAll(warnChecks);

        // 1. 顶部安全仪表盘卡：环形进度 + 结论与状态胶囊 + 异常清单 + 已通过折叠栏
        LinearLayout heroCard = groupCard(18);
        LinearLayout heroTop = u.row();
        heroTop.setPadding(u.dp(16), u.dp(16), u.dp(16), u.dp(16));

        int statusColor = bad > 0 ? u.bad : warn > 0 ? u.warn : u.good;
        FrameLayout ringWrap = new FrameLayout(activity);
        ScoreRingView ring = new ScoreRingView(activity, u.track, statusColor, (float) ok / total);
        ringWrap.addView(ring, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout ringCenter = u.col();
        ringCenter.setGravity(Gravity.CENTER);
        TextView ringNum = u.text(ok + "/" + total, 19, statusColor, true);
        ringNum.setFontFeatureSettings("tnum");
        ringCenter.addView(ringNum, Ui.lp(-2, -2, 0, 0, 0, 0));
        TextView ringSub = u.text(L.s(R.string.hide_ring_ok_label), 10, u.dim, false);
        ringCenter.addView(ringSub, Ui.lp(-2, -2, 0, u.dp(1), 0, 0));
        ringWrap.addView(ringCenter, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        heroTop.addView(ringWrap, Ui.lp(u.dp(76), u.dp(76), 0, 0, u.dp(16), 0));

        LinearLayout heroInfo = u.col();
        String verdict = bad > 0 ? L.s(R.string.hide_verdict_bad, bad)
                : warn > 0 ? L.s(R.string.hide_verdict_warn, warn)
                : L.s(R.string.hide_verdict_ok);
        TextView verdictTv = u.text(verdict, 16, u.fg, true);
        verdictTv.setSingleLine(true);
        verdictTv.setEllipsize(TextUtils.TruncateAt.END);
        heroInfo.addView(verdictTv);

        LinearLayout pills = u.row();
        pills.addView(statusPill(L.s(R.string.hide_pill_bad, bad), bad > 0 ? u.bad : u.good));
        pills.addView(statusPill(L.s(R.string.hide_pill_warn, warn), warn > 0 ? u.warn : u.dim),
                Ui.lp(-2, -2, u.dp(6), 0, 0, 0));
        pills.addView(statusPill(L.s(R.string.hide_pill_ok, ok), u.dim),
                Ui.lp(-2, -2, u.dp(6), 0, 0, 0));
        heroInfo.addView(pills, Ui.lp(-1, -2, 0, u.dp(6), 0, 0));

        String modVerShort = modVer.isEmpty() ? ("v" + modVc) : modVer;
        String stackMeta = (modInstalled ? "thermalhunter_hide " + modVerShort : L.s(R.string.hide_mod_not_installed_short))
                + " · " + (hookActive ? "Hook ON" : "Hook OFF");
        TextView metaTv = u.text(stackMeta, 11, u.dim, false);
        metaTv.setSingleLine(true);
        metaTv.setEllipsize(TextUtils.TruncateAt.END);
        heroInfo.addView(metaTv, Ui.lp(-1, -2, 0, u.dp(6), 0, 0));

        heroTop.addView(heroInfo, Ui.weight(1));
        heroCard.addView(heroTop, new LinearLayout.LayoutParams(-1, -2));

        for (JSONObject c : issueChecks) {
            heroCard.addView(cardDivider(14));
            heroCard.addView(checkRow(c, sid), new LinearLayout.LayoutParams(-1, -2));
        }
        if (!okChecks.isEmpty()) {
            heroCard.addView(cardDivider(14));
            heroCard.addView(passedChecksFooter(okChecks, sid), new LinearLayout.LayoutParams(-1, -2));
        }
        content.addView(heroCard);

        // 2. 核心隐身配置：2×2 状态卡片网格 + VPN 同步行
        JSONObject cfg = stateConfig != null ? stateConfig : new JSONObject();
        Set<String> targets = jsonArrayToSet(cfg.optJSONArray("targets"));
        Set<String> hiddenPkgs = jsonArrayToSet(cfg.optJSONArray("hiddenPkgs"));
        hiddenPkgs.add(activity.getPackageName());
        Set<String> detected = jsonArrayToSet(diag.optJSONArray("detectedSensitivePkgs"));
        boolean appListHide = cfg.optBoolean("appListHide", !hmaActive);
        boolean debugHide = cfg.optBoolean("debugHide", true);
        boolean api30Plus = Build.VERSION.SDK_INT >= 30;

        content.addView(u.sectionTitle(L.s(R.string.hide_sec_core)),
                Ui.lp(-1, -2, u.dp(2), u.dp(16), 0, u.dp(8)));

        LinearLayout gridRow1 = u.row();
        gridRow1.setBaselineAligned(false);
        gridRow1.setGravity(Gravity.TOP);
        gridRow1.addView(navTile(
                R.drawable.ic_vpn, u.accent,
                L.s(R.string.hide_tile_targets),
                String.valueOf(targets.size()),
                L.s(R.string.hide_unit_items),
                L.s(R.string.hide_tile_targets_sub),
                () -> {
                    if (busy || isStale(sid)) return;
                    picker.open(
                            L.s(R.string.hide_targets_title),
                            L.s(R.string.hide_targets_sub),
                            L.s(R.string.hide_targets_note),
                            targets,
                            working -> {
                                if (isStale(sid)) return;
                                saveUpdatedConfig(sid, next -> next.put("targets", toJsonArray(working)));
                            },
                            null);
                }), new LinearLayout.LayoutParams(0, -1, 1f));
        LinearLayout.LayoutParams rightTileLp = new LinearLayout.LayoutParams(0, -1, 1f);
        rightTileLp.leftMargin = u.dp(10);
        gridRow1.addView(navTile(
                R.drawable.ic_eye_off, u.accent,
                L.s(R.string.hide_tile_sensitive),
                String.valueOf(hiddenPkgs.size()),
                L.s(R.string.hide_unit_items),
                L.s(R.string.hide_tile_sensitive_sub),
                () -> {
                    if (busy || isStale(sid)) return;
                    Set<String> pre = new LinkedHashSet<>(hiddenPkgs);
                    pre.add(activity.getPackageName());
                    picker.open(
                            L.s(R.string.hide_sensitive_title),
                            L.s(R.string.hide_sensitive_sub),
                            L.s(R.string.hide_sensitive_note),
                            pre,
                            working -> {
                                if (isStale(sid)) return;
                                saveUpdatedConfig(sid, next -> {
                                    Set<String> out = new LinkedHashSet<>(working);
                                    out.add(activity.getPackageName());
                                    next.put("hiddenPkgs", toJsonArray(out));
                                });
                            },
                            null);
                }), rightTileLp);
        content.addView(gridRow1, new LinearLayout.LayoutParams(-1, -2));

        boolean hmaConflict = api30Plus && hmaActive && appListHide;
        int hmaIconColor = hmaConflict ? u.warn : (api30Plus && appListHide ? u.accent : u.dim);
        String hmaSub = !api30Plus ? L.s(R.string.hide_applist_desc_api29)
                : hmaConflict ? L.s(R.string.hide_tile_hma_conflict)
                : appListHide ? L.s(R.string.hide_tile_hma_on)
                : L.s(R.string.hide_tile_hma_off);

        LinearLayout gridRow2 = u.row();
        gridRow2.setBaselineAligned(false);
        gridRow2.setGravity(Gravity.TOP);
        gridRow2.addView(switchTile(
                R.drawable.ic_layers, hmaIconColor,
                L.s(R.string.hide_tile_hma),
                hmaSub,
                hmaConflict ? u.warn : u.dim,
                api30Plus && appListHide,
                api30Plus,
                on -> saveUpdatedConfig(sid, next -> next.put("appListHide", on))),
                new LinearLayout.LayoutParams(0, -1, 1f));
        LinearLayout.LayoutParams rightTileLp2 = new LinearLayout.LayoutParams(0, -1, 1f);
        rightTileLp2.leftMargin = u.dp(10);
        gridRow2.addView(switchTile(
                R.drawable.ic_terminal, debugHide ? u.good : u.dim,
                L.s(R.string.hide_tile_debug),
                L.s(debugHide ? R.string.hide_tile_debug_on : R.string.hide_tile_debug_off),
                u.dim,
                debugHide,
                true,
                on -> saveUpdatedConfig(sid, next -> next.put("debugHide", on))),
                rightTileLp2);
        content.addView(gridRow2, Ui.lp(-1, -2, 0, u.dp(10), 0, 0));

        // 检测到新的敏感包时提供一键补充入口
        Set<String> missingDetected = new LinkedHashSet<>();
        for (String pkg : detected) {
            if (!hiddenPkgs.contains(pkg)) missingDetected.add(pkg);
        }
        if (!missingDetected.isEmpty()) {
            LinearLayout addCard = groupCard(14);
            addCard.addView(actionRow(
                    L.s(R.string.hide_add_detected, missingDetected.size()),
                    u.accent,
                    () -> saveUpdatedConfig(sid, next -> {
                        Set<String> out = new LinkedHashSet<>(hiddenPkgs);
                        out.addAll(missingDetected);
                        out.add(activity.getPackageName());
                        next.put("hiddenPkgs", toJsonArray(out));
                    })));
            content.addView(addCard, Ui.lp(-1, -2, 0, u.dp(10), 0, 0));
        }

        // 检测到尚未保护的金融/RASP 风控应用时提供一键保护入口（同步加入 Root 隐身与 VPN 隐身）
        Set<String> recommendedTargets = jsonArrayToSet(diag.optJSONArray("recommendedTargets"));
        recommendedTargets.removeAll(targets);
        if (!recommendedTargets.isEmpty()) {
            LinearLayout recCard = groupCard(14);
            recCard.addView(actionRow(
                    L.s(R.string.hide_add_recommended_targets, recommendedTargets.size()),
                    u.accent,
                    () -> dispatchFix("HIDE_ADD_RECOMMENDED_TARGETS", false, sid)));
            content.addView(recCard, Ui.lp(-1, -2, 0, u.dp(10), 0, 0));
        }

        // 同步到 VPN 隐身名单行
        LinearLayout vpnSyncCard = groupCard(14);
        vpnSyncCard.addView(actionRow(L.s(R.string.hide_sync_vpn), u.accent, () -> {
            if (busy || isStale(sid)) return;
            if (targets.isEmpty()) {
                showNotice(L.s(R.string.hide_sync_vpn_empty), false);
                return;
            }
            busy = true;
            int added = activity.mergeVpnHidePkgs(targets, () -> {
                if (isStale(sid)) return;
                refreshDiag(sid);
            });
            showNotice(added > 0
                    ? L.s(R.string.hide_sync_vpn_done, added)
                    : L.s(R.string.hide_sync_vpn_none), true);
        }));
        content.addView(vpnSyncCard, Ui.lp(-1, -2, 0, u.dp(10), 0, 0));

        // 3. 配套 KSU 模块：状态头 + 五项开机开关合并为单张分组卡
        content.addView(u.sectionTitle(L.s(R.string.hide_sec_module)),
                Ui.lp(-1, -2, u.dp(2), u.dp(16), 0, u.dp(8)));

        boolean needsInstallHighlight = !modInstalled || modOutdated || modSafeMode;
        LinearLayout modCard = groupCard(18);
        LinearLayout modHead = u.col();
        modHead.setPadding(u.dp(14), u.dp(12), u.dp(14), u.dp(12));

        String modTitle;
        int modColor;
        if (!modInstalled) {
            modTitle = L.s(R.string.hide_mod_not_installed_short);
            modColor = u.warn;
        } else if (!modEnabled) {
            modTitle = L.s(R.string.hide_mod_disabled, modVerShort);
            modColor = u.warn;
        } else {
            modTitle = "thermalhunter_hide " + modVerShort;
            modColor = u.good;
        }

        LinearLayout modTopRow = new LinearLayout(activity);
        modTopRow.setOrientation(LinearLayout.HORIZONTAL);
        modTopRow.setGravity(Gravity.TOP);
        modTopRow.addView(statusDot(modSafeMode ? u.bad : modColor), Ui.lp(u.dp(7), u.dp(7), 0, u.dp(6), u.dp(9), 0));

        LinearLayout modInfoCol = u.col();
        modInfoCol.addView(u.text(modTitle, 14, modSafeMode ? u.bad : u.fg, true));
        if (modInstalled && modStatus != null && modStatus.length() > 0) {
            JSONArray propsArr = modStatus.optJSONArray("propsModified");
            int propsN = propsArr == null ? 0 : propsArr.length();
            String postFs = L.s(modStatus.optBoolean("postFsRan", false) ? R.string.hide_bool_yes : R.string.hide_bool_no);
            String service = L.s(modStatus.optBoolean("serviceRan", false) ? R.string.hide_bool_yes : R.string.hide_bool_no);
            TextView bs = u.text(
                    L.s(R.string.hide_mod_boot_summary,
                            postFs, service, propsN,
                            modStatus.optInt("susfsApplied", 0),
                            modStatus.optInt("trickySynced", 0)),
                    11, u.dim, false);
            bs.setLineSpacing(u.dp(1.5f), 1f);
            bs.setFontFeatureSettings("tnum");
            modInfoCol.addView(bs, Ui.lp(-1, -2, 0, u.dp(2), 0, 0));
        } else if (!modInstalled) {
            TextView sub = u.text(L.s(R.string.hide_mod_not_installed), 12, u.dim, false);
            sub.setLineSpacing(u.dp(1.5f), 1f);
            modInfoCol.addView(sub, Ui.lp(-1, -2, 0, u.dp(2), 0, 0));
        }
        modTopRow.addView(modInfoCol, Ui.weight(1));

        if (!needsInstallHighlight) {
            TextView reinstallLink = u.text(L.s(R.string.hide_mod_reinstall), 12, u.accent, true);
            reinstallLink.setPadding(u.dp(8), u.dp(4), u.dp(4), u.dp(4));
            reinstallLink.setBackground(u.ripple(Ui.round(Color.TRANSPARENT, u.dp(8))));
            reinstallLink.setOnClickListener(v -> installModule(sid));
            modTopRow.addView(reinstallLink, Ui.lp(-2, -2, u.dp(6), 0, 0, 0));
        }
        modHead.addView(modTopRow);

        if (modSafeMode) {
            TextView sm = u.text(L.s(R.string.hide_mod_safemode), 12, u.bad, false);
            sm.setLineSpacing(u.dp(1.5f), 1f);
            modHead.addView(sm, Ui.lp(-1, -2, u.dp(16), u.dp(6), 0, 0));
        }
        if (modOutdated) {
            TextView od = u.text(L.s(R.string.hide_mod_outdated, modVc, appVc), 12, u.warn, true);
            modHead.addView(od, Ui.lp(-1, -2, u.dp(16), u.dp(4), 0, 0));
        }
        if (needsInstallHighlight) {
            modHead.addView(button(L.s(R.string.hide_mod_install), u.accent, true, () -> installModule(sid)),
                    Ui.lp(-1, -2, 0, u.dp(10), 0, 0));
        }
        modCard.addView(modHead);

        JSONObject mc = cfg.optJSONObject("moduleConf");
        if (mc == null) mc = new JSONObject();

        modCard.addView(cardDivider(14));
        modCard.addView(moduleSwitch(mc, "PROP_SPOOF", true,
                L.s(R.string.hide_mod_prop_spoof), L.s(R.string.hide_mod_prop_spoof_desc), sid));
        modCard.addView(cardDivider(14));
        modCard.addView(moduleSwitch(mc, "SPOOF_DEBUG_PROPS", false,
                L.s(R.string.hide_mod_debug_props), L.s(R.string.hide_mod_debug_props_desc), sid));
        modCard.addView(cardDivider(14));
        modCard.addView(moduleSwitch(mc, "CLEAN_COMPAT_RESIDUE", true,
                L.s(R.string.hide_mod_clean_compat), L.s(R.string.hide_mod_clean_compat_desc), sid));
        modCard.addView(cardDivider(14));
        modCard.addView(moduleSwitch(mc, "SUSFS_AUTO", true,
                L.s(R.string.hide_mod_susfs_auto), L.s(R.string.hide_mod_susfs_auto_desc), sid));
        modCard.addView(cardDivider(14));
        modCard.addView(moduleSwitch(mc, "TRICKY_SYNC", false,
                L.s(R.string.hide_mod_tricky_sync), L.s(R.string.hide_mod_tricky_sync_desc), sid));
        content.addView(modCard);

        // 4. 底部热重启入口（独立扁平白卡，风格与设置页一致）
        LinearLayout rebootCard = groupCard(16);
        TextView rebootRow = u.text(L.s(R.string.soft_reboot_footer), 14, u.bad, true);
        rebootRow.setGravity(Gravity.CENTER);
        rebootRow.setMinimumHeight(u.dp(48));
        rebootRow.setPadding(u.dp(14), u.dp(13), u.dp(14), u.dp(13));
        rebootRow.setBackground(rowRipple());
        rebootRow.setOnClickListener(v -> activity.confirm(
                L.s(R.string.soft_reboot_confirm),
                L.s(R.string.soft_reboot_msg),
                L.s(R.string.soft_reboot),
                () -> activity.run("SOFT_REBOOT")));
        rebootCard.addView(rebootRow, new LinearLayout.LayoutParams(-1, -2));
        content.addView(rebootCard, Ui.lp(-1, -2, 0, u.dp(12), 0, 0));
    }

    private View moduleSwitch(JSONObject mc, String key, boolean defVal, String title, String desc, int sid) {
        return switchItem(title, desc, mc.optBoolean(key, defVal), true, on ->
                saveUpdatedConfig(sid, next -> {
                    JSONObject nextMc = next.optJSONObject("moduleConf");
                    if (nextMc == null) {
                        nextMc = new JSONObject();
                        next.put("moduleConf", nextMc);
                    }
                    nextMc.put(key, on);
                }));
    }

    private View checkRow(JSONObject c, int sid) {
        String level = c.optString("level", "ok");
        String title = c.optString("title", "");
        String detail = c.optString("detail", "");
        String fixAction = c.optString("fixAction", "");
        String fixLabel = c.optString("fixLabel", "");
        boolean needsSoftReboot = c.optBoolean("needsSoftReboot", false);

        boolean isBad = "bad".equals(level);
        boolean isOk = "ok".equals(level);
        int color = isBad ? u.bad : isOk ? u.good : u.warn;

        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.TOP);
        row.setPadding(u.dp(14), u.dp(11), u.dp(14), u.dp(11));
        if (isBad) row.setBackgroundColor(u.badCard);

        row.addView(circleBadge(isOk ? "✓" : "!", color, 20),
                Ui.lp(u.dp(20), u.dp(20), 0, u.dp(1), u.dp(10), 0));

        LinearLayout col = u.col();
        col.addView(u.text(title, 14, u.fg, true));
        if (!detail.isEmpty()) {
            TextView dt = u.text(detail, 12, isOk ? u.dim : u.fg, false);
            dt.setLineSpacing(u.dp(1.5f), 1f);
            col.addView(dt, Ui.lp(-1, -2, 0, u.dp(2), 0, 0));
        }
        if (!fixAction.isEmpty() && !fixLabel.isEmpty()) {
            int btnColor = isBad ? u.bad : u.accent;
            TextView btn = u.text(fixLabel, 12, Color.WHITE, true);
            btn.setPadding(u.dp(12), u.dp(6), u.dp(12), u.dp(6));
            btn.setBackground(u.ripple(Ui.round(btnColor, u.dp(10))));
            btn.setOnClickListener(v -> dispatchFix(fixAction, needsSoftReboot, sid));
            col.addView(btn, Ui.lp(-2, -2, 0, u.dp(7), 0, 0));
        }
        row.addView(col, Ui.weight(1));
        return row;
    }

    private View passedChecksFooter(List<JSONObject> okChecks, int sid) {
        LinearLayout wrap = u.col();
        LinearLayout head = u.row();
        head.setMinimumHeight(u.dp(44));
        head.setPadding(u.dp(14), u.dp(11), u.dp(14), u.dp(11));
        head.setBackground(rowRipple());

        head.addView(circleBadge("✓", u.good, 18), Ui.lp(u.dp(18), u.dp(18), 0, 0, u.dp(8), 0));
        head.addView(u.text(L.s(R.string.hide_passed_core, okChecks.size()), 13, u.dim, true), Ui.weight(1));
        TextView toggleLabel = u.text(L.s(R.string.hide_expand), 12, u.dim, false);
        head.addView(toggleLabel, Ui.lp(-2, -2, u.dp(6), 0, 0, 0));
        ImageView chev = new ImageView(activity);
        chev.setImageResource(R.drawable.ic_back);
        chev.setColorFilter(u.dim);
        chev.setRotation(-90f);
        head.addView(chev, Ui.lp(u.dp(15), u.dp(15), u.dp(2), 0, 0, 0));
        wrap.addView(head, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout list = u.col();
        list.setVisibility(View.GONE);
        for (JSONObject c : okChecks) {
            list.addView(cardDivider(14));
            list.addView(checkRow(c, sid), new LinearLayout.LayoutParams(-1, -2));
        }
        wrap.addView(list, new LinearLayout.LayoutParams(-1, -2));

        head.setOnClickListener(v -> {
            boolean show = list.getVisibility() != View.VISIBLE;
            list.setVisibility(show ? View.VISIBLE : View.GONE);
            toggleLabel.setText(L.s(show ? R.string.hide_collapse : R.string.hide_expand));
            chev.setRotation(show ? 90f : -90f);
        });
        return wrap;
    }

    private void dispatchFix(String fixAction, boolean checkNeedsReboot, int sid) {
        if (busy || isStale(sid)) return;
        if ("OPEN_VPN_HIDE".equals(fixAction)) {
            if (dialog != null) dialog.dismiss();
            activity.openVpnHidePicker();
            return;
        }
        if ("OPEN_APPLIST_PICKER".equals(fixAction)) {
            JSONObject cfg = stateConfig != null ? stateConfig : new JSONObject();
            Set<String> hidden = jsonArrayToSet(cfg.optJSONArray("hiddenPkgs"));
            hidden.add(activity.getPackageName());
            picker.open(
                    L.s(R.string.hide_sensitive_title),
                    L.s(R.string.hide_sensitive_sub),
                    L.s(R.string.hide_sensitive_note),
                    hidden,
                    working -> {
                        if (isStale(sid)) return;
                        saveUpdatedConfig(sid, next -> {
                            Set<String> out = new LinkedHashSet<>(working);
                            out.add(activity.getPackageName());
                            next.put("hiddenPkgs", toJsonArray(out));
                        });
                    },
                    null);
            return;
        }
        if ("HIDE_MODULE_INSTALL".equals(fixAction)) {
            installModule(sid);
            return;
        }
        if ("HIDE_ADD_RECOMMENDED_TARGETS".equals(fixAction)) {
            busy = true;
            showNotice(L.s(R.string.hide_working), true);
            mon.call("HIDE_ADD_RECOMMENDED_TARGETS", r -> {
                if (isStale(sid)) return;
                Set<String> addedPkgs = jsonArrayToSet(r.optJSONArray("addedPkgs"));
                if (r.optBoolean("ok", false) && !addedPkgs.isEmpty()) {
                    activity.mergeVpnHidePkgs(addedPkgs, null);
                }
                handleActionResult(r, false, sid);
            });
            return;
        }
        if ("HIDE_FIX_KEYSTORE_RECOVER".equals(fixAction)) {
            activity.confirm(
                    L.s(R.string.hide_ks_recover_title),
                    L.s(R.string.hide_ks_recover_msg),
                    L.s(R.string.hide_ks_recover_confirm),
                    () -> {
                        if (busy || isStale(sid)) return;
                        busy = true;
                        showNotice(L.s(R.string.hide_working), true);
                        mon.call("HIDE_FIX_KEYSTORE_RECOVER", r -> {
                            if (isStale(sid)) return;
                            handleActionResult(r, false, sid);
                        });
                    });
            return;
        }
        String cmd = fixAction;
        if ("HIDE_FIX_LSP_SCOPES".equals(fixAction)) {
            JSONArray targets = stateConfig == null ? new JSONArray() : stateConfig.optJSONArray("targets");
            if (targets == null) targets = new JSONArray();
            String b64 = Base64.encodeToString(
                    targets.toString().getBytes(StandardCharsets.UTF_8),
                    Base64.NO_WRAP);
            cmd = "HIDE_FIX_LSP_SCOPES " + b64;
        }
        busy = true;
        showNotice(L.s(R.string.hide_working), true);
        mon.call(cmd, r -> {
            if (isStale(sid)) return;
            handleActionResult(r, checkNeedsReboot, sid);
        });
    }

    private void installModule(int sid) {
        if (busy || isStale(sid)) return;
        busy = true;
        showNotice(L.s(R.string.hide_mod_installing), true);
        new Thread(() -> {
            File tmp = null;
            try {
                tmp = File.createTempFile("thermalhunter_hide_", ".zip", activity.getCacheDir());
                try (InputStream in = activity.getAssets().open(MODULE_ASSET);
                     FileOutputStream out = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[16 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    out.getFD().sync();
                }
            } catch (Throwable e) {
                if (tmp != null) tmp.delete();
                main.post(() -> {
                    if (isStale(sid)) return;
                    busy = false;
                    showNotice(L.s(R.string.op_failed, e.getMessage()), false);
                });
                return;
            }
            final File zipTmp = tmp;
            String path = zipTmp.getAbsolutePath();
            main.post(() -> {
                if (isStale(sid)) {
                    zipTmp.delete();
                    return;
                }
                mon.call("HIDE_MODULE_INSTALL " + path, r -> {
                    zipTmp.delete();
                    if (isStale(sid)) return;
                    handleActionResult(r, false, sid);
                });
            });
        }, "hide-mod-install").start();
    }

    private void handleActionResult(JSONObject r, boolean fallbackNeedsSoftReboot, int sid) {
        boolean ok = r.optBoolean("ok", false);
        String msg = ok ? r.optString("msg", "") : r.optString("error", L.s(R.string.set_failed));
        if (!msg.isEmpty()) showNotice(msg, ok);
        boolean needsSoftReboot = ok && (r.optBoolean("needsSoftReboot", false) || fallbackNeedsSoftReboot);
        refreshDiag(sid);
        if (needsSoftReboot) {
            activity.confirm(
                    L.s(R.string.hide_need_soft_reboot_title),
                    L.s(R.string.hide_need_soft_reboot_msg),
                    L.s(R.string.soft_reboot),
                    () -> activity.run("SOFT_REBOOT"));
        }
    }

    private interface ConfigMutator {
        void mutate(JSONObject cfg) throws JSONException;
    }

    private boolean saveUpdatedConfig(int sid, ConfigMutator mutator) {
        if (busy || isStale(sid)) return false;
        JSONObject next = stateConfig != null ? copyJson(stateConfig) : new JSONObject();
        try {
            mutator.mutate(next);
        } catch (JSONException e) {
            showNotice(L.s(R.string.op_failed, e.getMessage()), false);
            return false;
        }
        String b64 = Base64.encodeToString(
                next.toString().getBytes(StandardCharsets.UTF_8),
                Base64.NO_WRAP);
        busy = true;
        showNotice(L.s(R.string.hide_config_saving), true);
        mon.call("HIDE_SAVE_CONFIG " + b64, r -> {
            if (isStale(sid)) return;
            boolean ok = r.optBoolean("ok", false);
            if (!ok) {
                busy = false;
                showNotice(r.optString("error", L.s(R.string.set_failed)), false);
                if (lastDiag != null) renderDiag(lastDiag, sid);
                return;
            }
            JSONObject saved = r.optJSONObject("config");
            if (saved != null) stateConfig = copyJson(saved);
            showNotice(r.optString("msg", L.s(R.string.save)), true);
            refreshDiag(sid);
        });
        return true;
    }

    // ------------------------------------------------------------------ UI building blocks

    private View navIconBtn(int iconRes, String contentDesc, Runnable onClick) {
        FrameLayout btn = new FrameLayout(activity);
        btn.setBackground(u.ripple(u.card(u.dp(18))));
        btn.setContentDescription(contentDesc);
        ImageView iv = new ImageView(activity);
        iv.setImageResource(iconRes);
        iv.setColorFilter(u.fg);
        btn.addView(iv, new FrameLayout.LayoutParams(u.dp(18), u.dp(18), Gravity.CENTER));
        btn.setOnClickListener(v -> onClick.run());
        return btn;
    }

    private LinearLayout groupCard(int radiusDp) {
        LinearLayout card = u.col();
        card.setBackground(u.card(u.dp(radiusDp)));
        card.setClipToOutline(true);
        return card;
    }

    private View cardDivider(int leftDp) {
        View div = new View(activity);
        div.setBackgroundColor(u.stroke);
        div.setLayoutParams(Ui.lp(-1, u.dp(1), u.dp(leftDp), 0, u.dp(leftDp > 0 ? 14 : 0), 0));
        return div;
    }

    private View statusDot(int color) {
        View dot = new View(activity);
        GradientDrawable dd = new GradientDrawable();
        dd.setShape(GradientDrawable.OVAL);
        dd.setColor(color);
        dot.setBackground(dd);
        return dot;
    }

    private TextView circleBadge(String symbol, int color, int sizeDp) {
        TextView tv = u.text(symbol, sizeDp <= 18 ? 11 : 12, color, true);
        tv.setGravity(Gravity.CENTER);
        tv.setBackground(Ui.round(Ui.tint(color), u.dp(sizeDp / 2f)));
        return tv;
    }

    private TextView statusPill(String label, int color) {
        TextView tv = u.text(label, 11, color, true);
        tv.setSingleLine(true);
        tv.setFontFeatureSettings("tnum");
        tv.setPadding(u.dp(8), u.dp(3), u.dp(8), u.dp(3));
        tv.setBackground(Ui.round(color == u.dim ? u.sunken : Ui.tint(color), u.dp(10)));
        return tv;
    }

    private Drawable rowRipple() {
        return new RippleDrawable(ColorStateList.valueOf(Ui.alpha(u.fg, 0x1F)), null, Ui.round(Color.WHITE, 0));
    }

    /** 2×2 导航型状态卡片（受保护应用 / 隐藏敏感包）。 */
    private View navTile(int iconRes, int iconColor, String title, String value, String unit, String sub, Runnable onClick) {
        LinearLayout tile = u.col();
        tile.setMinimumHeight(u.dp(106));
        tile.setPadding(u.dp(13), u.dp(13), u.dp(13), u.dp(12));
        tile.setBackground(u.ripple(u.card(u.dp(16))));

        LinearLayout top = u.row();
        ImageView iv = new ImageView(activity);
        iv.setImageResource(iconRes);
        iv.setColorFilter(iconColor);
        top.addView(iv, Ui.lp(u.dp(19), u.dp(19), 0, 0, 0, 0));
        top.addView(new View(activity), new LinearLayout.LayoutParams(0, u.dp(1), 1f));
        top.addView(u.text("›", 17, u.dim, false));
        tile.addView(top, Ui.lp(-1, -2, 0, 0, 0, u.dp(10)));

        TextView titleTv = u.text(title, 13, u.fg, true);
        titleTv.setSingleLine(true);
        titleTv.setEllipsize(TextUtils.TruncateAt.END);
        tile.addView(titleTv);

        LinearLayout valRow = new LinearLayout(activity);
        valRow.setOrientation(LinearLayout.HORIZONTAL);
        valRow.setBaselineAligned(true);
        TextView valTv = u.text(value, 20, u.fg, true);
        valTv.setFontFeatureSettings("tnum");
        valRow.addView(valTv);
        if (unit != null && !unit.isEmpty()) {
            valRow.addView(u.text(" " + unit, 12, u.dim, false));
        }
        tile.addView(valRow, Ui.lp(-1, -2, 0, u.dp(2), 0, 0));

        TextView subTv = u.text(sub, 11, u.dim, false);
        subTv.setSingleLine(true);
        subTv.setEllipsize(TextUtils.TruncateAt.END);
        tile.addView(subTv, Ui.lp(-1, -2, 0, u.dp(3), 0, 0));

        tile.setOnClickListener(v -> onClick.run());
        return tile;
    }

    /** 2×2 开关型状态卡片（内置轻量 HMA / ADB 隐藏）。 */
    private View switchTile(int iconRes, int iconColor, String title, String sub, int subColor,
                            boolean checked, boolean enabled, Predicate<Boolean> onToggle) {
        LinearLayout tile = u.col();
        tile.setMinimumHeight(u.dp(106));
        tile.setPadding(u.dp(13), u.dp(12), u.dp(11), u.dp(12));
        tile.setBackground(u.ripple(u.card(u.dp(16))));
        tile.setAlpha(enabled ? 1f : 0.55f);

        LinearLayout top = u.row();
        ImageView iv = new ImageView(activity);
        iv.setImageResource(iconRes);
        iv.setColorFilter(iconColor);
        top.addView(iv, Ui.lp(u.dp(19), u.dp(19), 0, 0, 0, 0));
        top.addView(new View(activity), new LinearLayout.LayoutParams(0, u.dp(1), 1f));
        Switch sw = new Switch(activity);
        sw.setChecked(checked);
        sw.setEnabled(enabled);
        if (enabled) {
            final boolean[] reverting = {false};
            sw.setOnCheckedChangeListener((b, on) -> {
                if (reverting[0]) return;
                if (busy || !onToggle.test(on)) {
                    reverting[0] = true;
                    sw.setChecked(!on);
                    reverting[0] = false;
                }
            });
            tile.setOnClickListener(v -> {
                if (busy) return;
                sw.toggle();
            });
        }
        top.addView(sw);
        tile.addView(top, Ui.lp(-1, -2, 0, 0, 0, u.dp(10)));

        TextView titleTv = u.text(title, 13, u.fg, true);
        titleTv.setSingleLine(true);
        titleTv.setEllipsize(TextUtils.TruncateAt.END);
        tile.addView(titleTv);

        TextView subTv = u.text(sub, 11, subColor, false);
        subTv.setMaxLines(2);
        subTv.setLineSpacing(u.dp(1.5f), 1f);
        subTv.setEllipsize(TextUtils.TruncateAt.END);
        tile.addView(subTv, Ui.lp(-1, -2, 0, u.dp(5), 0, 0));

        return tile;
    }

    private View actionRow(String label, int color, Runnable onClick) {
        LinearLayout r = u.row();
        r.setMinimumHeight(u.dp(46));
        r.setPadding(u.dp(14), u.dp(11), u.dp(12), u.dp(11));
        r.setBackground(rowRipple());
        TextView tv = u.text(label, 14, color, true);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        r.addView(tv, Ui.weight(1));
        r.addView(u.text("›", 17, color, false), Ui.lp(-2, -2, u.dp(6), 0, 0, 0));
        r.setOnClickListener(v -> onClick.run());
        return r;
    }

    private View switchItem(String title, String desc, boolean checked, boolean enabled, Predicate<Boolean> onToggle) {
        LinearLayout r = u.row();
        r.setMinimumHeight(u.dp(50));
        r.setPadding(u.dp(14), u.dp(11), u.dp(12), u.dp(11));
        r.setBackground(rowRipple());
        r.setAlpha(enabled ? 1f : 0.55f);
        LinearLayout c = u.col();
        c.addView(u.text(title, 14, u.fg, true));
        TextView d = u.text(desc, 12, u.dim, false);
        d.setLineSpacing(u.dp(1), 1f);
        c.addView(d, Ui.lp(-1, -2, 0, u.dp(2), 0, 0));
        r.addView(c, Ui.weight(1));
        Switch sw = new Switch(activity);
        sw.setChecked(checked);
        sw.setEnabled(enabled);
        if (enabled) {
            final boolean[] reverting = {false};
            sw.setOnCheckedChangeListener((b, on) -> {
                if (reverting[0]) return;
                if (busy || !onToggle.test(on)) {
                    reverting[0] = true;
                    sw.setChecked(!on);
                    reverting[0] = false;
                }
            });
            r.setOnClickListener(v -> {
                if (busy) return;
                sw.toggle();
            });
        }
        r.addView(sw, Ui.lp(-2, -2, u.dp(8), 0, 0, 0));
        return r;
    }

    private View button(String label, int color, boolean filled, Runnable onClick) {
        TextView b = u.text(label, 14, filled ? Color.WHITE : color, true);
        b.setGravity(Gravity.CENTER);
        b.setPadding(u.dp(14), u.dp(11), u.dp(14), u.dp(11));
        b.setBackground(u.ripple(Ui.round(filled ? color : Ui.tint(color), u.dp(12))));
        b.setOnClickListener(v -> onClick.run());
        return b;
    }

    /** 轻量 Canvas 环形健康进度条（零依赖）。 */
    private static final class ScoreRingView extends View {
        private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint arcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF oval = new RectF();
        private final float fraction;
        private final float strokePx;

        ScoreRingView(Context ctx, int trackColor, int arcColor, float fraction) {
            super(ctx);
            this.fraction = Math.max(0f, Math.min(1f, fraction));
            this.strokePx = 6.5f * ctx.getResources().getDisplayMetrics().density;
            trackPaint.setStyle(Paint.Style.STROKE);
            trackPaint.setStrokeWidth(strokePx);
            trackPaint.setColor(trackColor);
            arcPaint.setStyle(Paint.Style.STROKE);
            arcPaint.setStrokeWidth(strokePx);
            arcPaint.setStrokeCap(Paint.Cap.ROUND);
            arcPaint.setColor(arcColor);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float half = strokePx / 2f;
            oval.set(half, half, getWidth() - half, getHeight() - half);
            canvas.drawArc(oval, 0, 360, false, trackPaint);
            float sweep = fraction > 0f ? Math.max(12f, fraction * 360f) : 0f;
            if (sweep > 0f) {
                canvas.drawArc(oval, -90f, sweep, false, arcPaint);
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    private static int[] extractSummaryCounts(JSONObject summary) {
        if (summary == null) return null;
        return new int[]{summary.optInt("bad"), summary.optInt("warn"), summary.optInt("ok")};
    }

    private static String formatSummary(JSONObject summary) {
        if (summary == null) return L.s(R.string.hide_summary_loading);
        int bad = summary.optInt("bad");
        int warn = summary.optInt("warn");
        int ok = summary.optInt("ok");
        if (bad == 0 && warn == 0) {
            return L.s(R.string.hide_summary_ok, ok);
        }
        return L.s(R.string.hide_summary_counts, bad, warn, ok);
    }

    private long appVersionCode() {
        try {
            PackageInfo pi = activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0);
            return pi.getLongVersionCode();
        } catch (Throwable e) {
            return 0L;
        }
    }

    private String appVersionName() {
        try {
            PackageInfo pi = activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0);
            return pi.versionName == null ? "" : pi.versionName;
        } catch (Throwable e) {
            return "";
        }
    }

    private static JSONObject copyJson(JSONObject src) {
        try {
            return new JSONObject(src.toString());
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    private static Set<String> jsonArrayToSet(JSONArray arr) {
        Set<String> out = new LinkedHashSet<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            String s = arr.optString(i, "").trim();
            if (!s.isEmpty()) out.add(s);
        }
        return out;
    }

    private static JSONArray toJsonArray(Set<String> set) {
        List<String> sorted = new ArrayList<>(set);
        Collections.sort(sorted);
        JSONArray arr = new JSONArray();
        for (String s : sorted) arr.put(s);
        return arr;
    }
}

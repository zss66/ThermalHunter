package com.thermalhunter.ui;

import android.content.pm.PackageInfo;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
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
import android.widget.LinearLayout;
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
 * Bottom-sheet UI for ThermalHunter's non-injecting Root Hiding & Diagnostics Center.
 * Drives all HIDE_* root commands, companion KSU module install/config, and hot reboot.
 */
final class RootHideUi {

    private static final String MODULE_ASSET = "thermalhunter_hide.zip";

    private final MainActivity activity;
    private final Ui u;
    private final Monitor mon;
    private final AppPicker picker;
    private final Runnable onSummaryChanged;
    private final Handler main = new Handler(Looper.getMainLooper());

    private Sheet sheet;
    private LinearLayout content;
    private int sessionId;
    private boolean sheetOpen;
    private boolean busy;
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

    /** Opens the Root Hiding & Diagnostics sheet and immediately runs HIDE_DIAG. */
    void open() {
        final int sid = ++sessionId;
        sheetOpen = true;
        busy = true;
        lastDiag = null;
        stateConfig = null;

        content = u.col();
        sheet = new Sheet(activity, u)
                .groupedSurface()
                .horizontalActions()
                .title(L.s(R.string.hide_title), L.s(R.string.hide_sheet_sub))
                .add(content, new LinearLayout.LayoutParams(-1, -2))
                .action(L.s(R.string.hide_refresh), Sheet.NORMAL, false, () -> {
                    if (busy || isStale(sid)) return;
                    busy = true;
                    activity.snack(L.s(R.string.hide_diag_loading), true);
                    refreshDiag(sid);
                })
                .action(L.s(R.string.soft_reboot_footer), Sheet.DANGER, () ->
                        activity.confirm(
                                L.s(R.string.soft_reboot_confirm),
                                L.s(R.string.soft_reboot_msg),
                                L.s(R.string.soft_reboot),
                                () -> activity.run("SOFT_REBOOT")))
                .onDismiss(() -> {
                    sessionId++;
                    sheetOpen = false;
                    busy = false;
                    sheet = null;
                    content = null;
                });
        renderLoading(sid);
        sheet.show();
        refreshDiag(sid);
    }

    /** Invalidates pending callbacks and safely dismisses any open sheet on Activity destroy. */
    void close() {
        sessionId++;
        sheetOpen = false;
        busy = false;
        Sheet s = sheet;
        sheet = null;
        content = null;
        if (s != null) {
            try {
                s.dismiss();
            } catch (Throwable ignored) {
            }
        }
    }

    private boolean isStale(int sid) {
        return sid != sessionId || !sheetOpen || content == null || activity.isFinishing() || activity.isDestroyed();
    }

    private void refreshDiag(int sid) {
        if (isStale(sid)) return;
        mon.call("HIDE_DIAG", r -> {
            if (isStale(sid)) return;
            busy = false;
            if (!r.optBoolean("ok")) {
                renderError(r.optString("error", L.s(R.string.need_root_tap)), sid);
                return;
            }
            lastDiag = r;
            JSONObject sum = r.optJSONObject("summary");
            lastSummary = formatSummary(sum);
            lastSummaryCounts = extractSummaryCounts(sum);
            lastSummaryAtMs = android.os.SystemClock.elapsedRealtime();
            JSONObject cfg = r.optJSONObject("config");
            if (cfg != null) stateConfig = copyJson(cfg);
            renderDiag(r, sid);
            if (onSummaryChanged != null) onSummaryChanged.run();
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
        boolean hmaActive = diag.optBoolean("hmaActive", false);

        // 1. 实时体检：风险/提示置顶展开，已通过项折叠收起
        content.addView(u.sectionTitle(L.s(R.string.hide_diag_section)),
                Ui.lp(-1, -2, u.dp(2), 0, 0, u.dp(6)));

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

        LinearLayout diagCard = groupCard();
        // 摘要状态头行
        LinearLayout sumRow = u.row();
        sumRow.setPadding(u.dp(14), u.dp(11), u.dp(14), u.dp(11));
        int statusColor = bad > 0 ? u.bad : warn > 0 ? u.warn : u.good;
        sumRow.addView(statusDot(statusColor, 8), Ui.lp(u.dp(8), u.dp(8), 0, 0, u.dp(9), 0));
        String sumLabel = (bad == 0 && warn == 0)
                ? L.s(R.string.hide_summary_ok, ok)
                : L.s(R.string.hide_pill_counts, bad, warn, ok);
        TextView sumTv = u.text(sumLabel, 14, statusColor, true);
        sumTv.setFontFeatureSettings("tnum");
        sumRow.addView(sumTv, Ui.weight(1));
        diagCard.addView(sumRow, new LinearLayout.LayoutParams(-1, -2));

        // 风险与提示条目（优先展示，无需向下翻找）
        for (JSONObject c : issueChecks) {
            diagCard.addView(cardDivider(14));
            diagCard.addView(checkRow(c, sid), new LinearLayout.LayoutParams(-1, -2));
        }

        // 已通过的检查（折叠为单行披露项，点击就地展开）
        if (!okChecks.isEmpty()) {
            diagCard.addView(cardDivider(14));
            diagCard.addView(passedChecksDisclosure(okChecks, sid), new LinearLayout.LayoutParams(-1, -2));
        }
        content.addView(diagCard);

        // 2. 系统框架层隐身（统一收进单张白底分组卡）
        JSONObject cfg = stateConfig != null ? stateConfig : new JSONObject();
        Set<String> targets = jsonArrayToSet(cfg.optJSONArray("targets"));
        Set<String> hiddenPkgs = jsonArrayToSet(cfg.optJSONArray("hiddenPkgs"));
        hiddenPkgs.add(activity.getPackageName());
        Set<String> detected = jsonArrayToSet(diag.optJSONArray("detectedSensitivePkgs"));
        boolean appListHide = cfg.optBoolean("appListHide", !hmaActive);
        boolean debugHide = cfg.optBoolean("debugHide", true);

        content.addView(u.sectionTitle(L.s(R.string.hide_sec_system)),
                Ui.lp(-1, -2, u.dp(2), u.dp(14), 0, u.dp(6)));

        LinearLayout sysCard = groupCard();
        String targetsVal = targets.isEmpty() ? L.s(R.string.tool_none) : L.s(R.string.tool_apps_n, targets.size());
        sysCard.addView(navRow(
                L.s(R.string.hide_targets_title),
                targets.isEmpty() ? L.s(R.string.hide_targets_none) : null,
                targetsVal,
                targets.isEmpty() ? u.dim : u.accent,
                !targets.isEmpty(),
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
                }));

        boolean api30Plus = Build.VERSION.SDK_INT >= 30;
        sysCard.addView(cardDivider(14));
        sysCard.addView(switchItem(
                L.s(R.string.hide_applist_title),
                L.s(api30Plus ? R.string.hide_applist_desc : R.string.hide_applist_desc_api29),
                api30Plus && appListHide,
                api30Plus,
                on -> saveUpdatedConfig(sid, next -> next.put("appListHide", on))));

        if (api30Plus && hmaActive && appListHide) {
            TextView hmaWarn = u.text(L.s(R.string.hide_applist_hma_warn), 12, u.warn, false);
            hmaWarn.setLineSpacing(u.dp(1.5f), 1f);
            hmaWarn.setPadding(u.dp(14), u.dp(8), u.dp(14), u.dp(10));
            hmaWarn.setBackgroundColor(Ui.tint(u.warn));
            sysCard.addView(hmaWarn, new LinearLayout.LayoutParams(-1, -2));
        }

        sysCard.addView(cardDivider(14));
        sysCard.addView(navRow(
                L.s(R.string.hide_sensitive_title),
                null,
                L.s(R.string.hide_pkgs_n, hiddenPkgs.size()),
                u.accent,
                true,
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
                }));

        Set<String> missingDetected = new LinkedHashSet<>();
        for (String pkg : detected) {
            if (!hiddenPkgs.contains(pkg)) missingDetected.add(pkg);
        }
        if (!missingDetected.isEmpty()) {
            sysCard.addView(cardDivider(14));
            sysCard.addView(actionRow(
                    L.s(R.string.hide_add_detected, missingDetected.size()),
                    u.accent,
                    () -> saveUpdatedConfig(sid, next -> {
                        Set<String> out = new LinkedHashSet<>(hiddenPkgs);
                        out.addAll(missingDetected);
                        out.add(activity.getPackageName());
                        next.put("hiddenPkgs", toJsonArray(out));
                    })));
        }

        sysCard.addView(cardDivider(14));
        sysCard.addView(switchItem(
                L.s(R.string.hide_debug_title),
                L.s(R.string.hide_debug_desc),
                debugHide,
                true,
                on -> saveUpdatedConfig(sid, next -> next.put("debugHide", on))));

        sysCard.addView(cardDivider(14));
        sysCard.addView(actionRow(L.s(R.string.hide_sync_vpn), u.accent, () -> {
            if (busy || isStale(sid)) return;
            if (targets.isEmpty()) {
                activity.snack(L.s(R.string.hide_sync_vpn_empty), false);
                return;
            }
            busy = true;
            int added = activity.mergeVpnHidePkgs(targets, () -> {
                if (isStale(sid)) return;
                refreshDiag(sid);
            });
            activity.snack(added > 0
                    ? L.s(R.string.hide_sync_vpn_done, added)
                    : L.s(R.string.hide_sync_vpn_none), true);
        }));
        content.addView(sysCard);

        // 3. 配套 KSU 模块（状态与安装卡 + 五项开关分组卡）
        content.addView(u.sectionTitle(L.s(R.string.hide_sec_module)),
                Ui.lp(-1, -2, u.dp(2), u.dp(14), 0, u.dp(6)));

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
        boolean needsInstallHighlight = !modInstalled || modOutdated;

        LinearLayout modCard = groupCard();
        LinearLayout modHead = u.col();
        modHead.setPadding(u.dp(14), u.dp(12), u.dp(14), u.dp(12));

        String modLine;
        int modColor;
        if (!modInstalled) {
            modLine = L.s(R.string.hide_mod_not_installed);
            modColor = u.warn;
        } else if (!modEnabled) {
            modLine = L.s(R.string.hide_mod_disabled, modVer.isEmpty() ? ("v" + modVc) : modVer);
            modColor = u.warn;
        } else {
            modLine = L.s(R.string.hide_mod_status, modVer.isEmpty() ? ("v" + modVc) : modVer, appVer);
            modColor = u.good;
        }
        LinearLayout modTitleRow = u.row();
        modTitleRow.addView(statusDot(modSafeMode ? u.bad : modColor, 7), Ui.lp(u.dp(7), u.dp(7), 0, 0, u.dp(8), 0));
        modTitleRow.addView(u.text(modLine, 14, modSafeMode ? u.bad : u.fg, true), Ui.weight(1));
        modHead.addView(modTitleRow);

        if (modSafeMode) {
            TextView sm = u.text(L.s(R.string.hide_mod_safemode), 12, u.bad, false);
            sm.setLineSpacing(u.dp(1.5f), 1f);
            modHead.addView(sm, Ui.lp(-1, -2, u.dp(15), u.dp(4), 0, 0));
        }
        if (modOutdated) {
            TextView od = u.text(L.s(R.string.hide_mod_outdated, modVc, appVc), 12, u.warn, true);
            modHead.addView(od, Ui.lp(-1, -2, u.dp(15), u.dp(4), 0, 0));
        }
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
            modHead.addView(bs, Ui.lp(-1, -2, u.dp(15), u.dp(4), 0, 0));
        }
        modCard.addView(modHead);

        modCard.addView(cardDivider(14));
        if (needsInstallHighlight) {
            LinearLayout ctaWrap = u.col();
            ctaWrap.setPadding(u.dp(12), u.dp(10), u.dp(12), u.dp(10));
            ctaWrap.addView(button(L.s(R.string.hide_mod_install), u.accent, true, () -> installModule(sid)));
            modCard.addView(ctaWrap);
        } else {
            modCard.addView(actionRow(L.s(R.string.hide_mod_install), u.accent, () -> installModule(sid)));
        }
        content.addView(modCard);

        JSONObject mc = cfg.optJSONObject("moduleConf");
        if (mc == null) mc = new JSONObject();

        LinearLayout modSwitches = groupCard();
        modSwitches.addView(moduleSwitch(mc, "PROP_SPOOF", true,
                L.s(R.string.hide_mod_prop_spoof), L.s(R.string.hide_mod_prop_spoof_desc), sid));
        modSwitches.addView(cardDivider(14));
        modSwitches.addView(moduleSwitch(mc, "SPOOF_DEBUG_PROPS", false,
                L.s(R.string.hide_mod_debug_props), L.s(R.string.hide_mod_debug_props_desc), sid));
        modSwitches.addView(cardDivider(14));
        modSwitches.addView(moduleSwitch(mc, "CLEAN_COMPAT_RESIDUE", true,
                L.s(R.string.hide_mod_clean_compat), L.s(R.string.hide_mod_clean_compat_desc), sid));
        modSwitches.addView(cardDivider(14));
        modSwitches.addView(moduleSwitch(mc, "SUSFS_AUTO", true,
                L.s(R.string.hide_mod_susfs_auto), L.s(R.string.hide_mod_susfs_auto_desc), sid));
        modSwitches.addView(cardDivider(14));
        modSwitches.addView(moduleSwitch(mc, "TRICKY_SYNC", false,
                L.s(R.string.hide_mod_tricky_sync), L.s(R.string.hide_mod_tricky_sync_desc), sid));
        content.addView(modSwitches, Ui.lp(-1, -2, 0, u.dp(10), 0, 0));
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

        int color = "bad".equals(level) ? u.bad : "warn".equals(level) ? u.warn : u.good;
        LinearLayout box = u.col();
        box.setPadding(u.dp(14), u.dp(11), u.dp(14), u.dp(11));
        if ("bad".equals(level)) {
            box.setBackgroundColor(u.badCard);
        }

        LinearLayout head = u.row();
        head.addView(statusDot(color, 7), Ui.lp(u.dp(7), u.dp(7), 0, 0, u.dp(9), 0));
        head.addView(u.text(title, 14, u.fg, true), Ui.weight(1));
        box.addView(head);

        if (!detail.isEmpty()) {
            TextView dt = u.text(detail, 12, "ok".equals(level) ? u.dim : u.fg, false);
            dt.setLineSpacing(u.dp(1.5f), 1f);
            box.addView(dt, Ui.lp(-1, -2, u.dp(16), u.dp(3), 0, 0));
        }

        if (!fixAction.isEmpty() && !fixLabel.isEmpty()) {
            int btnColor = "bad".equals(level) ? u.bad : u.accent;
            TextView btn = u.text(fixLabel, 12, Color.WHITE, true);
            btn.setPadding(u.dp(12), u.dp(6), u.dp(12), u.dp(6));
            btn.setBackground(u.ripple(Ui.round(btnColor, u.dp(10))));
            btn.setOnClickListener(v -> dispatchFix(fixAction, needsSoftReboot, sid));
            box.addView(btn, Ui.lp(-2, -2, u.dp(16), u.dp(7), 0, 0));
        }
        return box;
    }

    private View passedChecksDisclosure(List<JSONObject> okChecks, int sid) {
        LinearLayout wrap = u.col();
        LinearLayout head = u.row();
        head.setMinimumHeight(u.dp(46));
        head.setPadding(u.dp(14), u.dp(11), u.dp(12), u.dp(11));
        head.setBackground(rowRipple());
        head.addView(statusDot(u.good, 7), Ui.lp(u.dp(7), u.dp(7), 0, 0, u.dp(9), 0));
        head.addView(u.text(L.s(R.string.hide_passed_checks), 14, u.fg, true), Ui.weight(1));
        TextView count = u.text(L.s(R.string.hide_count_items, okChecks.size()), 13, u.good, true);
        count.setFontFeatureSettings("tnum");
        head.addView(count, Ui.lp(-2, -2, u.dp(8), 0, 0, 0));
        TextView chev = u.text("⌄", 16, u.dim, false);
        chev.setGravity(Gravity.CENTER);
        head.addView(chev, Ui.lp(u.dp(16), u.dp(20), u.dp(6), 0, 0, 0));
        wrap.addView(head, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout list = u.col();
        list.setVisibility(View.GONE);
        for (JSONObject c : okChecks) {
            list.addView(cardDivider(30));
            list.addView(checkRow(c, sid), new LinearLayout.LayoutParams(-1, -2));
        }
        wrap.addView(list, new LinearLayout.LayoutParams(-1, -2));

        head.setOnClickListener(v -> {
            boolean show = list.getVisibility() != View.VISIBLE;
            list.setVisibility(show ? View.VISIBLE : View.GONE);
            chev.setRotation(show ? 180f : 0f);
        });
        return wrap;
    }

    private void dispatchFix(String fixAction, boolean checkNeedsReboot, int sid) {
        if (busy || isStale(sid)) return;
        if ("OPEN_VPN_HIDE".equals(fixAction)) {
            if (sheet != null) sheet.dismiss();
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
        activity.snack(L.s(R.string.hide_working), true);
        mon.call(cmd, r -> {
            if (isStale(sid)) return;
            handleActionResult(r, checkNeedsReboot, sid);
        });
    }

    private void installModule(int sid) {
        if (busy || isStale(sid)) return;
        busy = true;
        activity.snack(L.s(R.string.hide_mod_installing), true);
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
                    activity.snack(L.s(R.string.op_failed, e.getMessage()), false);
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
        if (!msg.isEmpty()) activity.snack(msg, ok);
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
            activity.snack(L.s(R.string.op_failed, e.getMessage()), false);
            return false;
        }
        String b64 = Base64.encodeToString(
                next.toString().getBytes(StandardCharsets.UTF_8),
                Base64.NO_WRAP);
        busy = true;
        activity.snack(L.s(R.string.hide_config_saving), true);
        mon.call("HIDE_SAVE_CONFIG " + b64, r -> {
            if (isStale(sid)) return;
            boolean ok = r.optBoolean("ok", false);
            if (!ok) {
                busy = false;
                activity.snack(r.optString("error", L.s(R.string.set_failed)), false);
                if (lastDiag != null) renderDiag(lastDiag, sid);
                return;
            }
            JSONObject saved = r.optJSONObject("config");
            if (saved != null) stateConfig = copyJson(saved);
            activity.snack(r.optString("msg", L.s(R.string.save)), true);
            refreshDiag(sid);
        });
        return true;
    }

    // ------------------------------------------------------------------ UI building blocks

    private LinearLayout groupCard() {
        LinearLayout card = u.col();
        card.setBackground(u.card(u.dp(16)));
        card.setClipToOutline(true);
        return card;
    }

    private View cardDivider(int leftDp) {
        View div = new View(activity);
        div.setBackgroundColor(u.stroke);
        div.setLayoutParams(Ui.lp(-1, u.dp(1), u.dp(leftDp), 0, u.dp(14), 0));
        return div;
    }

    private View statusDot(int color, int sizeDp) {
        View dot = new View(activity);
        GradientDrawable dd = new GradientDrawable();
        dd.setShape(GradientDrawable.OVAL);
        dd.setColor(color);
        dot.setBackground(dd);
        return dot;
    }

    private Drawable rowRipple() {
        return new RippleDrawable(ColorStateList.valueOf(Ui.alpha(u.fg, 0x1F)), null, Ui.round(Color.WHITE, 0));
    }

    private View navRow(String title, String desc, String val, int valColor, boolean valBold, Runnable onClick) {
        LinearLayout r = u.row();
        r.setMinimumHeight(u.dp(48));
        r.setPadding(u.dp(14), u.dp(11), u.dp(12), u.dp(11));
        r.setBackground(rowRipple());
        LinearLayout c = u.col();
        TextView tv = u.text(title, 14, u.fg, true);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        c.addView(tv);
        if (desc != null && !desc.isEmpty()) {
            TextView d = u.text(desc, 12, u.dim, false);
            d.setLineSpacing(u.dp(1), 1f);
            c.addView(d, Ui.lp(-1, -2, 0, u.dp(2), 0, 0));
        }
        r.addView(c, Ui.weight(1));
        if (val != null && !val.isEmpty()) {
            TextView vt = u.text(val, 13, valColor, valBold);
            vt.setSingleLine(true);
            vt.setFontFeatureSettings("tnum");
            r.addView(vt, Ui.lp(-2, -2, u.dp(8), 0, 0, 0));
        }
        r.addView(u.text("›", 18, u.dim, false), Ui.lp(-2, -2, u.dp(6), 0, 0, 0));
        r.setOnClickListener(v -> onClick.run());
        return r;
    }

    private View actionRow(String label, int color, Runnable onClick) {
        LinearLayout r = u.row();
        r.setMinimumHeight(u.dp(48));
        r.setPadding(u.dp(14), u.dp(11), u.dp(12), u.dp(11));
        r.setBackground(rowRipple());
        TextView tv = u.text(label, 14, color, true);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        r.addView(tv, Ui.weight(1));
        r.addView(u.text("›", 18, color, false), Ui.lp(-2, -2, u.dp(6), 0, 0, 0));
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

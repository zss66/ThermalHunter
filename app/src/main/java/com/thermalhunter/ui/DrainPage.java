package com.thermalhunter.ui;

import com.thermalhunter.core.L;
import android.Manifest;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.text.format.DateFormat;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.thermalhunter.R;
import com.thermalhunter.core.DrainStats;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 「耗电」页：自上次充满电以来的长时耗电统计（数据来自系统 batterystats）。
 * 只在进入本页或手动刷新时读取一次，不参与 3 秒一次的实时采样。
 */
final class DrainPage {

    private static final long MIN = 60_000L, HOUR = 3_600_000L;
    /** 距上次读取超过这个时间，再次进入本页时自动刷新。 */
    private static final long STALE_MS = 2 * MIN;

    private final MainActivity a;
    private final Ui u;
    final ScrollView view;
    private final LinearLayout body;
    private final TextView sub;
    private JSONObject report;
    private long fetchedAt;
    private boolean loading, askedNotify;

    DrainPage(MainActivity a, Ui u) {
        this.a = a;
        this.u = u;
        view = new ScrollView(a);
        view.setVerticalScrollBarEnabled(false);
        view.setFillViewport(true);
        LinearLayout col = u.col();
        col.setPadding(u.dp(16), u.dp(10), u.dp(16), u.dp(20));

        LinearLayout top = u.row();
        LinearLayout tc = u.col();
        tc.addView(u.text(L.s(R.string.dp_title), 22, u.fg, true));
        sub = u.text(L.s(R.string.dp_sub_default), 11, u.dim, false);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.END);
        tc.addView(sub, Ui.lp(-1, -2, 0, u.dp(2), 0, 0));
        top.addView(tc, Ui.weight(1));
        top.addView(u.iconButton(R.drawable.ic_refresh, L.s(R.string.refresh), v -> refresh()), Ui.lp(u.dp(42), u.dp(42), u.dp(8), 0, 0, 0));
        col.addView(top);

        body = u.col();
        col.addView(body, Ui.lp(-1, -2, 0, u.dp(10), 0, 0));
        view.addView(col, new ViewGroup.LayoutParams(-1, -2));

        // 先展示上次保存的报告，读取完成后替换
        JSONObject last = DrainWatcher.lastReport(a);
        if (last != null && last.optBoolean("ok")) {
            try {
                DrainStats.analyze(last, a.getPackageName());
                report = last;
            } catch (Exception ignored) {
            }
        }
        render();
    }

    /** 切到本页时调用：数据过旧则自动刷新。 */
    void onShown() {
        if (System.currentTimeMillis() - fetchedAt > STALE_MS) refresh();
        // 后台提醒需要通知权限：第一次进入本页时申请一次
        if (!askedNotify && DrainWatcher.enabled(a) && Build.VERSION.SDK_INT >= 33
                && a.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            askedNotify = true;
            a.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 2);
        }
    }

    void refresh() {
        if (loading) return;
        loading = true;
        sub.setText(L.s(R.string.dp_loading_sub));
        a.mon().call("DRAIN", r -> {
            loading = false;
            fetchedAt = System.currentTimeMillis();
            if (!r.optBoolean("ok")) {
                showReadError(r.optString("error"));
                return;
            }
            try {
                DrainStats.analyze(r, a.getPackageName());
            } catch (Exception e) {
                showReadError(e.toString());
                return;
            }
            report = r;
            render();
            final android.content.Context app = a.getApplicationContext();
            new Thread(() -> DrainWatcher.record(app, r), "drain-record").start();
        });
    }

    private void showReadError(String error) {
        if (report == null) render();
        sub.setText(L.s(R.string.dp_read_failed));
        a.snack(L.s(R.string.dp_read_failed_msg, error), false);
    }

    /** 底部导航上的提示点：有严重异常时为 true。 */
    boolean hasBad() {
        if (report == null) return false;
        if (report.optInt("badApps") > 0) return true;
        JSONArray is = report.optJSONArray("issues");
        for (int i = 0; is != null && i < is.length(); i++) {
            if (is.optJSONObject(i).optInt("level") == DrainStats.BAD) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ 渲染

    private void render() {
        body.removeAllViews();
        JSONObject r = report;
        if (r == null) {
            TextView t = u.text(L.s(loading ? R.string.loading : R.string.dp_no_data), 13, u.dim, false);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, u.dp(48), 0, u.dp(48));
            body.addView(t, new LinearLayout.LayoutParams(-1, -2));
            body.addView(watchRow(), Ui.lp(-1, -2, 0, u.dp(8), 0, 0));
            return;
        }
        long age = System.currentTimeMillis() - r.optLong("t");
        if (!loading) {
            sub.setText(L.s(R.string.dp_sub_updated, age < MIN ? L.s(R.string.just_updated) : L.s(R.string.updated_ago, ago(age))));
        }

        body.addView(summaryCard(r));

        // 应用：异常在前，其余按耗电排序
        JSONArray apps = r.optJSONArray("apps");
        List<JSONObject> flagged = new ArrayList<>(), rest = new ArrayList<>();
        for (int i = 0; apps != null && i < apps.length(); i++) {
            JSONObject o = apps.optJSONObject(i);
            (o.optInt("level") != DrainStats.OK ? flagged : rest).add(o);
        }
        flagged.sort((x, y) -> Integer.compare(y.optInt("level"), x.optInt("level")));
        boolean appPowerAvailable = r.optBoolean("appPowerAvailable");
        double total = appPowerAvailable ? Math.max(1, r.optDouble("uidMah", 0)) : 0;

        String rankingFootnote = null;
        if (!appPowerAvailable) {
            rankingFootnote = L.s(R.string.dp_app_power_unavailable);
        } else {
            JSONArray excluded = r.optJSONArray("excludedPowerComponents");
            if (excluded != null && excluded.length() > 0) {
                List<String> names = new ArrayList<>();
                for (int i = 0; i < excluded.length(); i++) {
                    String n = excluded.optString(i);
                    if (!n.isEmpty()) names.add(n);
                }
                if (!names.isEmpty()) {
                    rankingFootnote = L.s(R.string.dp_excluded_power_note,
                            TextUtils.join(L.s(R.string.list_sep), names));
                }
            }
        }

        if (!flagged.isEmpty()) {
            section(L.s(R.string.dp_sec_flagged, flagged.size()), 14);
            for (int i = 0; i < flagged.size(); i++) {
                body.addView(appCard(flagged.get(i), total, false),
                        Ui.lp(-1, -2, 0, 0, 0, i + 1 < flagged.size() ? u.dp(8) : 0));
            }
        }

        section(L.s(R.string.dp_sec_ranking), 14);
        if (rankingFootnote != null) {
            TextView fn = u.text(rankingFootnote, 11, u.dim, false);
            fn.setLineSpacing(u.dp(1), 1f);
            body.addView(fn, Ui.lp(-1, -2, u.dp(4), 0, u.dp(4), u.dp(8)));
        }

        LinearLayout rankGroup = u.col();
        rankGroup.setBackground(u.card(u.dp(16)));
        int shown = 0;
        for (JSONObject o : rest) {
            if (shown >= 25) break;
            if (shown > 0) {
                View div = new View(a);
                div.setBackgroundColor(u.stroke);
                rankGroup.addView(div, Ui.lp(-1, u.dp(1), u.dp(60), 0, u.dp(12), 0));
            }
            rankGroup.addView(appCard(o, total, true));
            shown++;
        }
        if (shown > 0) {
            body.addView(rankGroup);
        } else {
            body.addView(u.text(L.s(flagged.isEmpty() ? R.string.dp_no_app_data : R.string.dp_rest_low), 13, u.dim, false),
                    Ui.lp(-1, -2, u.dp(4), 0, 0, 0));
        }

        JSONArray comps = r.optJSONArray("components");
        if (comps != null && comps.length() > 0) {
            section(L.s(R.string.dp_sec_components), 18);
            body.addView(barBox(comps, "mah", " mAh", 6));
        }
        JSONArray reasons = r.optJSONArray("wakeReasons");
        if (reasons != null && reasons.length() > 0) {
            section(L.s(R.string.dp_sec_wakeup_src), 18);
            body.addView(timeBox(reasons));
        }
        JSONArray kwl = r.optJSONArray("kernelWakelocks");
        if (kwl != null && kwl.length() > 0) {
            section(L.s(R.string.dp_sec_kernel_wl), 18);
            body.addView(timeBox(kwl));
        }

        JSONArray hist = DrainWatcher.history(a);
        if (hist.length() > 0) {
            section(L.s(R.string.dp_sec_history), 18);
            for (int i = 0; i < hist.length() && i < 10; i++) {
                body.addView(historyCard(hist.optJSONObject(i)), Ui.lp(-1, -2, 0, 0, 0, u.dp(8)));
            }
        }

        section(L.s(R.string.dp_sec_watch), 18);
        body.addView(watchRow());
        body.addView(u.note(L.s(R.string.dp_note), u.dim), Ui.lp(-1, -2, 0, u.dp(10), 0, 0));
    }

    private void section(String s, int topDp) {
        body.addView(u.sectionTitle(s), Ui.lp(-1, -2, 0, u.dp(topDp), 0, u.dp(7)));
    }

    private View summaryCard(JSONObject r) {
        LinearLayout c = u.col();
        c.setBackground(u.card(u.dp(18)));
        int level = overallLevel(r);
        int statusColor = level == DrainStats.BAD ? u.bad : level == DrainStats.WARN ? u.warn : u.good;

        // 上半区：已耗电主数值 + 状态标签 + 亮/熄屏占比条
        LinearLayout upper = u.col();
        upper.setPadding(u.dp(14), u.dp(12), u.dp(14), u.dp(11));

        LinearLayout top = new LinearLayout(a);
        top.setGravity(Gravity.TOP);
        LinearLayout l = u.col();
        LinearLayout labelRow = u.row();
        View sdot = new View(a);
        GradientDrawable sdd = new GradientDrawable();
        sdd.setShape(GradientDrawable.OVAL);
        sdd.setColor(statusColor);
        sdot.setBackground(sdd);
        labelRow.addView(sdot, Ui.lp(u.dp(6), u.dp(6), 0, 0, u.dp(6), 0));
        labelRow.addView(u.text(L.s(R.string.dp_used), 12, u.dim, false));
        l.addView(labelRow);

        long pct = r.optLong("dischargePct");
        TextView big = u.text(pct + "%", 32, level == DrainStats.OK ? u.fg : statusColor, true);
        big.setFontFeatureSettings("tnum");
        l.addView(big, Ui.lp(-2, -2, 0, u.dp(1), 0, 0));

        String mah = r.optLong("dischargeMah") > 0 ? L.s(R.string.dp_approx_mah, r.optLong("dischargeMah")) : "";
        TextView span = u.text(L.s(R.string.dp_on_battery, DrainStats.dur(r.optLong("onBatteryMs")), mah), 12, u.dim, false);
        span.setFontFeatureSettings("tnum");
        span.setSingleLine(true);
        span.setEllipsize(TextUtils.TruncateAt.END);
        l.addView(span, Ui.lp(-1, -2, 0, u.dp(2), 0, 0));
        top.addView(l, Ui.weight(1));

        TextView verdict = u.chip(L.s(level == DrainStats.BAD ? R.string.dp_verdict_bad : level == DrainStats.WARN ? R.string.dp_verdict_warn : R.string.dp_verdict_ok),
                statusColor);
        top.addView(verdict, Ui.lp(-2, -2, u.dp(8), u.dp(2), 0, 0));
        upper.addView(top);

        // 亮屏 / 熄屏 时长比例条
        long on = r.optLong("screenOnMs"), off = r.optLong("screenOffMs");
        if (on + off > 0) {
            Ui.Bar bar = new Ui.Bar(a, u.track);
            bar.set(on / (float) (on + off), u.accent);
            upper.addView(bar, Ui.lp(-1, u.dp(4), 0, u.dp(10), 0, u.dp(5)));
            LinearLayout lg = u.row();
            TextView onTv = u.text(L.s(R.string.dp_screen_on, DrainStats.dur(on)), 11, u.dim, false);
            onTv.setFontFeatureSettings("tnum");
            lg.addView(onTv, Ui.weight(1));
            TextView offTv = u.text(L.s(R.string.dp_screen_off, DrainStats.dur(off)), 11, u.dim, false);
            offTv.setFontFeatureSettings("tnum");
            lg.addView(offTv);
            upper.addView(lg);
        }
        c.addView(upper);

        // 内部分隔线 + 三列核心指标条
        View div1 = new View(a);
        div1.setBackgroundColor(u.stroke);
        c.addView(div1, Ui.lp(-1, u.dp(1), u.dp(14), 0, u.dp(14), 0));

        LinearLayout tiles = new LinearLayout(a);
        tiles.setPadding(u.dp(14), u.dp(9), u.dp(14), u.dp(10));
        double active = r.optDouble("activeRate", -1), standby = r.optDouble("standbyRate", -1);
        double awake = r.optDouble("awakeRatio", -1);
        int standbyColor = standby >= 3.0 ? u.bad : standby >= 1.5 ? u.warn : u.fg;
        int deepColor = awake >= 0 && (1 - awake) < 0.75 ? u.bad : awake >= 0 && (1 - awake) < 0.9 ? u.warn : u.fg;
        tiles.addView(metricCol(L.s(R.string.dp_tile_active), active >= 0 ? fmtRate(active) : "--", u.fg), Ui.weight(1));
        tiles.addView(vRule(), Ui.lp(u.dp(1), u.dp(28), u.dp(6), u.dp(4), u.dp(6), 0));
        tiles.addView(metricCol(L.s(R.string.dp_tile_standby), standby >= 0 ? fmtRate(standby) : "--", standbyColor), Ui.weight(1));
        tiles.addView(vRule(), Ui.lp(u.dp(1), u.dp(28), u.dp(6), u.dp(4), u.dp(6), 0));
        tiles.addView(metricCol(L.s(R.string.dp_tile_deep), awake >= 0 ? Math.round((1 - awake) * 100) + "%" : "--", deepColor), Ui.weight(1));
        c.addView(tiles);

        // 内联周期告警与短周期提示（收进摘要卡底栏，不拆成高占用横幅）
        List<Object[]> alerts = new ArrayList<>();
        long onBattery = r.optLong("onBatteryMs");
        if (onBattery < 30 * MIN) {
            alerts.add(new Object[]{L.s(R.string.dp_too_short, DrainStats.dur(onBattery)), u.accent});
        }
        JSONArray issues = r.optJSONArray("issues");
        for (int i = 0; issues != null && i < issues.length(); i++) {
            JSONObject o = issues.optJSONObject(i);
            alerts.add(new Object[]{o.optString("msg"), o.optInt("level") == DrainStats.BAD ? u.bad : u.warn});
        }
        if (!alerts.isEmpty()) {
            View div2 = new View(a);
            div2.setBackgroundColor(u.stroke);
            c.addView(div2, Ui.lp(-1, u.dp(1), u.dp(14), 0, u.dp(14), 0));
            LinearLayout alertBox = u.col();
            alertBox.setPadding(u.dp(14), u.dp(8), u.dp(14), u.dp(10));
            for (int i = 0; i < alerts.size(); i++) {
                String msg = (String) alerts.get(i)[0];
                int col = (int) alerts.get(i)[1];
                LinearLayout ar = new LinearLayout(a);
                ar.setGravity(Gravity.TOP);
                View dot = new View(a);
                GradientDrawable dd = new GradientDrawable();
                dd.setShape(GradientDrawable.OVAL);
                dd.setColor(col);
                dot.setBackground(dd);
                ar.addView(dot, Ui.lp(u.dp(6), u.dp(6), 0, u.dp(5), u.dp(8), 0));
                TextView tv = u.text(msg, 12, col, false);
                tv.setLineSpacing(u.dp(1), 1f);
                ar.addView(tv, Ui.weight(1));
                alertBox.addView(ar, Ui.lp(-1, -2, 0, i > 0 ? u.dp(5) : 0, 0, 0));
            }
            c.addView(alertBox);
        }
        return c;
    }

    private View vRule() {
        View v = new View(a);
        v.setBackgroundColor(u.stroke);
        return v;
    }

    private View metricCol(String label, String value, int valueColor) {
        LinearLayout t = u.col();
        TextView l = u.text(label, 11, u.dim, false);
        l.setSingleLine(true);
        TextView v = u.text(value, 15, valueColor, true);
        v.setFontFeatureSettings("tnum");
        v.setSingleLine(true);
        t.addView(l);
        t.addView(v, Ui.lp(-2, -2, 0, u.dp(2), 0, 0));
        return t;
    }

    private static int overallLevel(JSONObject r) {
        int lv = r.optInt("badApps") > 0 ? DrainStats.BAD : r.optInt("warnApps") > 0 ? DrainStats.WARN : DrainStats.OK;
        JSONArray is = r.optJSONArray("issues");
        for (int i = 0; is != null && i < is.length(); i++) lv = Math.max(lv, is.optJSONObject(i).optInt("level"));
        return lv;
    }

    // ------------------------------------------------------------------ 应用卡片与详情

    private View appCard(JSONObject o, double total, boolean grouped) {
        String name = DrainWatcher.label(a, o);
        int level = o.optInt("level");
        LinearLayout row = new LinearLayout(a);
        row.setPadding(u.dp(12), u.dp(10), u.dp(12), u.dp(10));
        row.setGravity(Gravity.TOP);
        if (grouped) {
            row.setBackground(new android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(Ui.alpha(u.fg, 0x1F)),
                    null, Ui.round(Color.WHITE, u.dp(12))));
        } else {
            boolean badCard = level == DrainStats.BAD;
            GradientDrawable bgd = Ui.round(badCard ? u.badCard : u.card, u.dp(14));
            bgd.setStroke(u.dp(1), badCard ? Ui.alpha(u.bad, 0x44) : u.stroke);
            row.setBackground(u.ripple(bgd));
        }

        FrameLayout av = u.avatar(38);
        bindAppIconAsync(av, o, name);
        LinearLayout.LayoutParams avLp = Ui.lp(u.dp(38), u.dp(38), 0, u.dp(2), u.dp(11), 0);
        avLp.gravity = Gravity.CENTER_VERTICAL;
        row.addView(av, avLp);

        LinearLayout c = u.col();
        TextView t = u.text(name, 14.5f, u.fg, true);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        c.addView(t);

        // 诊断优先：异常/可疑理由直接置于应用名正下方，去掉表情符号与重复胶囊
        String rs = reasonsText(o);
        if (!rs.isEmpty()) {
            TextView rv = u.text(rs, 12, level == DrainStats.BAD ? u.bad : u.warn, false);
            rv.setMaxLines(2);
            rv.setEllipsize(TextUtils.TruncateAt.END);
            rv.setLineSpacing(u.dp(1), 1f);
            c.addView(rv, Ui.lp(-1, -2, 0, u.dp(2), 0, 0));
        }

        TextView m = u.text(metrics(o), 11, u.dim, false);
        m.setSingleLine(true);
        m.setEllipsize(TextUtils.TruncateAt.END);
        c.addView(m, Ui.lp(-1, -2, 0, u.dp(2), 0, 0));

        double mah = o.optDouble("mah", 0);
        if (total > 0) {
            Ui.Bar bar = new Ui.Bar(a, u.track);
            bar.set((float) (mah / total), level == DrainStats.OK ? u.accent : level == DrainStats.BAD ? u.bad : u.warn);
            c.addView(bar, Ui.lp(-1, u.dp(2.5f), 0, u.dp(6), 0, 0));
        }
        row.addView(c, Ui.weight(1));

        if (total > 0) {
            LinearLayout vc = u.col();
            vc.setGravity(Gravity.END);
            TextView v = u.text(mah >= 10 ? String.valueOf(Math.round(mah)) : String.format(Locale.US, "%.1f", mah),
                    16, level == DrainStats.OK ? u.fg : level == DrainStats.BAD ? u.bad : u.warn, true);
            v.setFontFeatureSettings("tnum");
            vc.addView(v);
            vc.addView(u.text("mAh · " + Math.round(mah / total * 100) + "%", 10, u.dim, false));
            row.addView(vc, Ui.lp(-2, -2, u.dp(10), 0, 0, 0));
        }

        row.setOnClickListener(x -> showDetail(o, name, total));
        return row;
    }

    private void bindAppIconAsync(FrameLayout av, JSONObject o, String name) {
        int color = o.optInt("uid") % 100000 < 10000 ? 0xFF0EA5E9 : 0xFF10B981;
        JSONArray pk = o.optJSONArray("pkgs");
        if (o.optInt("uid") % 100000 < 10000 || pk == null || pk.length() == 0) {
            u.bindAvatar(av, null, name, color);
            return;
        }
        final String pkg = pk.optString(0);
        Object[] cached = u.appInfoCached(pkg);
        if (cached != null) {
            u.bindAvatar(av, (Drawable) cached[1], name, color);
            return;
        }
        u.bindAvatar(av, null, name, color);
        WeakReference<FrameLayout> ref = new WeakReference<>(av);
        u.loadAppInfoAsync(pkg, () -> {
            FrameLayout box = ref.get();
            if (box == null) return;
            Object[] info = u.appInfoCached(pkg);
            if (info != null) u.bindAvatar(box, (Drawable) info[1], name, color);
        });
    }

    private Drawable icon(JSONObject o) {
        JSONArray pk = o.optJSONArray("pkgs");
        if (o.optInt("uid") % 100000 < 10000 || pk == null || pk.length() == 0) return null;
        return (Drawable) u.appInfo(pk.optString(0))[1];
    }

    private static String metrics(JSONObject o) {
        List<String> p = new ArrayList<>();
        p.add(L.s(R.string.dp_m_fg, DrainStats.dur(o.optLong("topMs"))));
        long bgWl = o.optLong("bgWlMs") > 0 ? o.optLong("bgWlMs") : o.optLong("wlMs");
        if (bgWl >= MIN) p.add(L.s(o.optLong("bgWlMs") > 0 ? R.string.dp_m_bg_wl : R.string.dp_m_wl, DrainStats.dur(bgWl)));
        if (o.optLong("alarms") > 0) p.add(L.s(R.string.dp_m_wakeups, o.optLong("alarms")));
        if (o.optLong("cpuMs") >= MIN) p.add("CPU " + DrainStats.dur(o.optLong("cpuMs")));
        if (o.optLong("gpsMs") >= MIN) p.add(L.s(R.string.dp_m_gps, DrainStats.dur(o.optLong("gpsMs"))));
        return TextUtils.join(" · ", p);
    }

    private static String reasonsText(JSONObject o) {
        List<String> parts = new ArrayList<>();
        JSONArray r = o.optJSONArray("reasons"), w = o.optJSONArray("warnings");
        for (int i = 0; r != null && i < r.length(); i++) parts.add(r.optString(i));
        for (int i = 0; w != null && i < w.length(); i++) parts.add(w.optString(i));
        return TextUtils.join(" · ", parts);
    }

    private void showDetail(JSONObject o, String name, double total) {
        Sheet s = new Sheet(a, u).groupedSurface();
        int uid = o.optInt("uid");
        JSONArray pk = o.optJSONArray("pkgs");
        int level = o.optInt("level");

        // 固定顶栏：应用头像 + 名称 + uid/包名 + 级别胶囊
        LinearLayout head = u.row();
        FrameLayout av = u.avatar(44);
        u.bindAvatar(av, icon(o), name, uid % 100000 < 10000 ? 0xFF0EA5E9 : 0xFF10B981);
        head.addView(av, Ui.lp(u.dp(44), u.dp(44), 0, 0, u.dp(12), 0));
        LinearLayout tc = u.col();
        TextView title = u.text(name, 17, u.fg, true);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        tc.addView(title);
        String pkgs = pk == null || pk.length() == 0 ? "" : (pk.length() > 1 ? L.s(R.string.dp_pkgs_more, pk.optString(0), pk.length()) : pk.optString(0));
        TextView st = u.text("uid " + uid + (pkgs.isEmpty() ? "" : " · " + pkgs), 12, u.dim, false);
        st.setSingleLine(true);
        st.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        tc.addView(st, Ui.lp(-1, -2, 0, u.dp(2), 0, 0));
        if (level == DrainStats.BAD || level == DrainStats.WARN) {
            TextView badge = u.chip(
                    L.s(level == DrainStats.BAD ? R.string.level_bad : R.string.level_warn),
                    level == DrainStats.BAD ? u.bad : u.warn);
            tc.addView(badge, Ui.lp(-2, -2, 0, u.dp(5), 0, 0));
        }
        head.addView(tc, Ui.weight(1));
        s.customHeader(head);

        double mah = o.optDouble("mah", 0);
        int lc = level == DrainStats.BAD ? u.bad : level == DrainStats.WARN ? u.warn : u.fg;
        List<Object[]> stats = new ArrayList<>();
        if (total > 0) {
            stats.add(new Object[]{L.s(R.string.st_est_drain), String.format(Locale.US, "%.1f mAh", mah), lc});
            stats.add(new Object[]{L.s(R.string.st_share), Math.round(mah / total * 100) + "%", u.fg});
        }
        stats.add(new Object[]{L.s(R.string.st_fg_use), DrainStats.dur(o.optLong("topMs")), u.fg});
        stats.add(new Object[]{L.s(R.string.st_bg_wl), o.optLong("bgWlMs") > 0 ? DrainStats.dur(o.optLong("bgWlMs")) : "--", u.fg});
        stats.add(new Object[]{L.s(R.string.st_wl_total), DrainStats.dur(o.optLong("wlMs")), u.fg});
        stats.add(new Object[]{L.s(R.string.st_alarms), L.s(R.string.times, o.optLong("alarms")), u.fg});
        stats.add(new Object[]{L.s(R.string.st_cpu_time), DrainStats.dur(o.optLong("cpuMs")), u.fg});
        stats.add(new Object[]{L.s(R.string.comp_location), o.optLong("gpsMs") > 0 ? DrainStats.dur(o.optLong("gpsMs")) : "--", u.fg});
        stats.add(new Object[]{L.s(R.string.st_bg_run), DrainStats.dur(o.optLong("bgMs") + o.optLong("fgsMs")), u.fg});
        s.add(a.statGrid(stats), Ui.lp(-1, -2, 0, 0, 0, 0));

        JSONArray r = o.optJSONArray("reasons"), w = o.optJSONArray("warnings");
        List<String> badList = new ArrayList<>(), warnList = new ArrayList<>();
        for (int i = 0; r != null && i < r.length(); i++) badList.add(r.optString(i));
        for (int i = 0; w != null && i < w.length(); i++) warnList.add(w.optString(i));
        if (!badList.isEmpty() || !warnList.isEmpty()) {
            s.section(L.s(R.string.sec_diagnosis));
            s.add(s.diagCard(badList, warnList), Ui.lp(-1, -2, 0, 0, 0, 0));
        }
        JSONArray wl = o.optJSONArray("wakelocks");
        if (wl != null && wl.length() > 0) {
            s.section(L.s(R.string.dp_sec_wakelocks));
            LinearLayout card = s.card();
            for (int i = 0; i < wl.length(); i++) {
                JSONObject x = wl.optJSONObject(i);
                if (i > 0) card.addView(s.divider(14));
                String v = DrainStats.dur(x.optLong("ms")) + (x.has("n") ? " · " + L.s(R.string.times, x.optLong("n")) : "");
                View row = kvRow(x.optString("name"), v);
                row.setPadding(u.dp(14), u.dp(10), u.dp(14), u.dp(10));
                card.addView(row, new LinearLayout.LayoutParams(-1, -2));
            }
            s.add(card, Ui.lp(-1, -2, 0, 0, 0, 0));
        }
        JSONArray al = o.optJSONArray("alarmTags");
        if (al != null && al.length() > 0) {
            s.section(L.s(R.string.dp_sec_alarms));
            LinearLayout card = s.card();
            for (int i = 0; i < al.length(); i++) {
                JSONObject x = al.optJSONObject(i);
                if (i > 0) card.addView(s.divider(14));
                View row = kvRow(x.optString("name"), L.s(R.string.times, x.optLong("n")));
                row.setPadding(u.dp(14), u.dp(10), u.dp(14), u.dp(10));
                card.addView(row, new LinearLayout.LayoutParams(-1, -2));
            }
            s.add(card, Ui.lp(-1, -2, 0, 0, 0, 0));
        }

        // 操作：仅限单一包名的普通应用（紧凑并排，不再堆叠冗余「关闭」按钮）
        if (uid % 100000 >= 10000 && pk != null && pk.length() == 1 && !pk.optString(0).equals(a.getPackageName())) {
            String pkg = pk.optString(0);
            int user = uid / 100000;
            s.actionRow(
                    Sheet.Btn.of(L.s(R.string.limits_title), Sheet.NORMAL, () -> a.showAppLimits(pkg, user, name)),
                    Sheet.Btn.of(L.s(R.string.act_force_stop), Sheet.PRIMARY, () -> a.run("FORCESTOP " + pkg + " " + user))
            );
            s.actionRow(
                    Sheet.Btn.of(L.s(R.string.act_disable_app), Sheet.DANGER, () -> a.confirm(
                            L.s(R.string.confirm_disable_title, name),
                            L.s(R.string.dp_disable_msg), L.s(R.string.act_disable),
                            () -> a.run("APP_DISABLE " + pkg + " " + user)))
            );
        }
        s.show();
    }

    // ------------------------------------------------------------------ 其他区块

    private View historyCard(JSONObject h) {
        LinearLayout c = u.col();
        c.setPadding(u.dp(14), u.dp(12), u.dp(14), u.dp(12));
        c.setBackground(u.card(u.dp(18)));
        LinearLayout tr = u.row();
        String pattern = DateFormat.getBestDateTimePattern(Locale.getDefault(), "MMMd HH:mm");
        String when = DateFormat.format(pattern, new Date(h.optLong("start"))) + " → "
                + DateFormat.format(pattern, new Date(h.optLong("end")));
        tr.addView(u.text(when, 13, u.fg, true), Ui.weight(1));
        if (h.optInt("badApps") > 0) tr.addView(u.chip(L.s(R.string.dp_bad_count, h.optInt("badApps")), u.bad));
        c.addView(tr);
        List<String> p = new ArrayList<>();
        p.add(L.s(R.string.dp_h_drain, h.optLong("dischargePct"), DrainStats.dur(h.optLong("onBatteryMs"))));
        double sb = h.optDouble("standbyRate", -1), ac = h.optDouble("activeRate", -1), aw = h.optDouble("awakeRatio", -1);
        if (ac >= 0) p.add(L.s(R.string.dp_screen_on, fmtRate(ac)));
        if (sb >= 0) p.add(L.s(R.string.dp_h_standby, fmtRate(sb)));
        if (aw >= 0) p.add(L.s(R.string.dp_h_deep, Math.round((1 - aw) * 100) + "%"));
        TextView m = u.text(TextUtils.join(" · ", p), 12, sb >= 3 ? u.bad : sb >= 1.5 ? u.warn : u.dim, false);
        c.addView(m, Ui.lp(-1, -2, 0, u.dp(3), 0, 0));
        JSONArray top = h.optJSONArray("top");
        if (top != null && top.length() > 0) {
            List<String> t = new ArrayList<>();
            for (int i = 0; i < top.length(); i++) {
                JSONObject x = top.optJSONObject(i);
                double mah = x.optDouble("mah");
                if (mah >= 0 && mah <= DrainStats.MAX_REPORTED_MAH) {
                    t.add(x.optString("name") + " " + Math.round(mah) + "mAh");
                }
            }
            TextView tv = u.text(L.s(R.string.dp_h_top3, TextUtils.join(L.s(R.string.list_sep), t)), 12, u.dim, false);
            c.addView(tv, Ui.lp(-1, -2, 0, u.dp(2), 0, 0));
        }
        return c;
    }

    private View watchRow() {
        boolean root = !"shell".equals(a.connMode());
        String desc = L.s(R.string.watch_desc) + (root ? "" : L.s(R.string.watch_need_root));
        return a.switchRow(L.s(R.string.watch_title), desc, DrainWatcher.enabled(a), on -> {
            DrainWatcher.setEnabled(a, on);
            a.snack(L.s(on ? R.string.watch_on : R.string.watch_off), true);
        });
    }

    private LinearLayout box() {
        LinearLayout box = u.col();
        box.setPadding(u.dp(14), u.dp(10), u.dp(14), u.dp(10));
        box.setBackground(u.card(u.dp(16)));
        return box;
    }

    private View kvRow(String k, String v) {
        LinearLayout r = u.row();
        TextView n = u.text(k, 12, u.fg, false);
        n.setSingleLine(true);
        n.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        r.addView(n, Ui.weight(1));
        TextView vv = u.text(v, 12, u.dim, false);
        vv.setFontFeatureSettings("tnum");
        r.addView(vv, Ui.lp(-2, -2, u.dp(10), 0, 0, 0));
        return r;
    }

    /** {name, ms, n?} 列表：名称 + 时长（+ 次数）。 */
    private View timeBox(JSONArray arr) {
        LinearLayout box = box();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject x = arr.optJSONObject(i);
            String v = DrainStats.dur(x.optLong("ms")) + (x.has("n") ? " · " + L.s(R.string.times, x.optLong("n")) : "");
            box.addView(kvRow(x.optString("name"), v), Ui.lp(-1, -2, 0, i > 0 ? u.dp(5) : 0, 0, 0));
        }
        return box;
    }

    /** 名称 + 数值 + 占比条。 */
    private View barBox(JSONArray arr, String key, String unit, int max) {
        LinearLayout box = box();
        double top = 0;
        for (int i = 0; i < arr.length(); i++) top = Math.max(top, arr.optJSONObject(i).optDouble(key));
        for (int i = 0; i < arr.length() && i < max; i++) {
            JSONObject x = arr.optJSONObject(i);
            double v = x.optDouble(key);
            box.addView(kvRow(x.optString("name"), Math.round(v) + unit), Ui.lp(-1, -2, 0, i > 0 ? u.dp(8) : 0, 0, 0));
            Ui.Bar b = new Ui.Bar(a, u.track);
            b.set(top > 0 ? (float) (v / top) : 0, u.accent);
            box.addView(b, Ui.lp(-1, u.dp(3), 0, u.dp(4), 0, 0));
        }
        return box;
    }

    private static String fmtRate(double r) {
        return L.s(R.string.rate_h, String.format(Locale.US, r >= 10 ? "%.0f" : "%.1f", r));
    }

    private static String ago(long ms) {
        if (ms < HOUR) return L.s(R.string.ago_min, ms / MIN);
        if (ms < 24 * HOUR) return L.s(R.string.ago_hour, ms / HOUR);
        return L.s(R.string.ago_day, ms / (24 * HOUR));
    }
}

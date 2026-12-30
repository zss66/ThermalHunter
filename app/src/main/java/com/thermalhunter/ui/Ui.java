package com.thermalhunter.ui;

import com.thermalhunter.core.L;
import com.thermalhunter.R;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.thermalhunter.core.Analyzer;
import com.thermalhunter.core.Analyzer.Entity;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 配色与通用组件：主界面、底部面板、悬浮窗共用，保证风格统一。 */
final class Ui {

    // 温度渐变：无数据 / 正常 / 偏热 / 过热
    static final int[] GRAD_NONE = {0xFF64748B, 0xFF94A3B8};
    static final int[] GRAD_COOL = {0xFF2563EB, 0xFF06B6D4};
    static final int[] GRAD_WARM = {0xFFF59E0B, 0xFFF97316};
    static final int[] GRAD_HOT = {0xFFEF4444, 0xFFDB2777};

    final Context ctx;
    final boolean night;
    final int bg, card, stroke, sunken, track, fg, dim, accent, good, warn, bad, badCard;

    Ui(Context ctx) {
        this(ctx, (ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES);
    }

    Ui(Context ctx, boolean night) {
        this.ctx = ctx;
        this.night = night;
        if (night) {
            bg = 0xFF0E1013; card = 0xFF181B20; stroke = 0xFF262A31; sunken = 0xFF21252B; track = 0xFF2E333B;
            fg = 0xFFE8EAED; dim = 0xFF9AA0A6; accent = 0xFF5B8CFF;
            good = 0xFF4ADE80; warn = 0xFFFBBF24; bad = 0xFFF87171; badCard = 0xFF24181B;
        } else {
            bg = 0xFFF4F5F9; card = 0xFFFFFFFF; stroke = 0xFFE7E9F0; sunken = 0xFFF4F5F9; track = 0xFFE4E7EE;
            fg = 0xFF111827; dim = 0xFF6B7280; accent = 0xFF3B6EF5;
            good = 0xFF16A34A; warn = 0xFFD97706; bad = 0xFFDC2626; badCard = 0xFFFFF6F6;
        }
    }

    // ------------------------------------------------------------------ 基础

    int dp(float v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    TextView text(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(ctx);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    LinearLayout col() {
        LinearLayout l = new LinearLayout(ctx);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    LinearLayout row() {
        LinearLayout l = new LinearLayout(ctx);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    static LinearLayout.LayoutParams lp(int w, int h, int l, int t, int r, int b) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.setMargins(l, t, r, b);
        return p;
    }

    static LinearLayout.LayoutParams weight(float w) {
        return new LinearLayout.LayoutParams(0, -2, w);
    }

    static GradientDrawable round(int color, int radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radius);
        return g;
    }

    /** 带细描边的卡片背景。 */
    GradientDrawable card(int radius) {
        GradientDrawable g = round(card, radius);
        g.setStroke(dp(1), stroke);
        return g;
    }

    Drawable ripple(Drawable content) {
        return new RippleDrawable(ColorStateList.valueOf(alpha(fg, 0x1F)), content, null);
    }

    static GradientDrawable gradient(int[] colors, int radius) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR, colors);
        g.setCornerRadius(radius);
        return g;
    }

    static int alpha(int color, int a) {
        return (color & 0x00FFFFFF) | (a << 24);
    }

    /** 同色系浅底（标签、提示条）。 */
    static int tint(int color) {
        return alpha(color, 0x24);
    }

    /** 浅底彩字的小标签。 */
    TextView chip(String s, int color) {
        TextView t = text(s, 11, color, true);
        t.setPadding(dp(9), dp(3), dp(9), dp(3));
        t.setBackground(round(tint(color), dp(10)));
        return t;
    }

    /** 浅底彩字的说明块（诊断、提示）。 */
    TextView note(String s, int color) {
        TextView t = text(s, 13, color, false);
        t.setLineSpacing(dp(2), 1f);
        t.setPadding(dp(12), dp(10), dp(12), dp(10));
        t.setBackground(round(tint(color), dp(12)));
        return t;
    }

    /** 小数据块：标题 + 数值，用于详情页指标网格（白底细描边卡片）。 */
    LinearLayout tile(String label, String value, int valueColor) {
        LinearLayout t = col();
        t.setPadding(dp(11), dp(10), dp(11), dp(10));
        t.setBackground(card(dp(14)));
        TextView l = text(label, 11, dim, false);
        l.setSingleLine(true);
        l.setEllipsize(TextUtils.TruncateAt.END);
        TextView v = text(value, 15, valueColor, true);
        v.setFontFeatureSettings("tnum");
        v.setSingleLine(true);
        v.setEllipsize(TextUtils.TruncateAt.END);
        t.addView(l);
        t.addView(v, lp(-1, -2, 0, dp(3), 0, 0));
        return t;
    }

    int levelColor(int level) {
        return level == Analyzer.BAD ? bad : level == Analyzer.WARN ? warn : accent;
    }

    int heatColor(double t) {
        if (t <= -999) return dim;
        return t >= 50 ? bad : t >= 42 ? warn : good;
    }

    static int[] heatGradient(double t) {
        return t <= -999 ? GRAD_NONE : t >= 50 ? GRAD_HOT : t >= 42 ? GRAD_WARM : GRAD_COOL;
    }

    // ------------------------------------------------------------------ 实体展示

    private static final Map<String, Object[]> APP_INFO = new HashMap<>(); // pkg -> {label, icon}
    private static final Map<String, List<Runnable>> PENDING_INFO = new HashMap<>();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService INFO_LOADER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(() -> {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            r.run();
        }, "th-icon-loader");
        t.setDaemon(true);
        return t;
    });

    Object[] appInfo(String pkg) {
        synchronized (APP_INFO) {
            Object[] cached = APP_INFO.get(pkg);
            if (cached != null) return cached;
        }
        Object[] v = loadAppInfoFromPm(pkg);
        synchronized (APP_INFO) {
            APP_INFO.put(pkg, v);
        }
        return v;
    }

    /** 仅查内存缓存，不触发主线程 PackageManager IPC / 图标解码。 */
    Object[] appInfoCached(String pkg) {
        if (pkg == null || pkg.isEmpty()) return null;
        synchronized (APP_INFO) {
            return APP_INFO.get(pkg);
        }
    }

    private Object[] loadAppInfoFromPm(String pkg) {
        Object[] v = new Object[]{null, null};
        try {
            PackageManager pm = ctx.getApplicationContext().getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            v[0] = pm.getApplicationLabel(ai).toString();
            v[1] = pm.getApplicationIcon(ai);
        } catch (Throwable ignored) {
        }
        return v;
    }

    /** 异步加载包名对应的应用名与图标；加载完毕在主线程回调（合并同包名并发请求）。 */
    void loadAppInfoAsync(String pkg, Runnable onReady) {
        if (pkg == null || pkg.isEmpty()) return;
        boolean needSubmit;
        synchronized (APP_INFO) {
            if (APP_INFO.containsKey(pkg)) {
                if (onReady != null) onReady.run();
                return;
            }
            List<Runnable> waiters = PENDING_INFO.get(pkg);
            needSubmit = (waiters == null);
            if (waiters == null) {
                waiters = new ArrayList<>(2);
                PENDING_INFO.put(pkg, waiters);
            }
            if (onReady != null) waiters.add(onReady);
        }
        if (!needSubmit) return;
        INFO_LOADER.execute(() -> {
            Object[] v = loadAppInfoFromPm(pkg);
            List<Runnable> callbacks;
            synchronized (APP_INFO) {
                APP_INFO.put(pkg, v);
                callbacks = PENDING_INFO.remove(pkg);
            }
            if (callbacks != null && !callbacks.isEmpty()) {
                MAIN.post(() -> {
                    for (Runnable cb : callbacks) cb.run();
                });
            }
        });
    }

    String label(Entity e) {
        if (e.type == Analyzer.APP || e.type == Analyzer.LSP) {
            Object[] info = appInfo(e.pkg);
            if (info[0] != null) return (String) info[0];
        }
        return e.title;
    }

    /** 仅从内存缓存取名称（主线程热路径用，未命中先返回包名，避免同步 IPC 卡帧）。 */
    String labelCached(Entity e) {
        if (e.type == Analyzer.APP || e.type == Analyzer.LSP) {
            Object[] info = appInfoCached(e.pkg);
            if (info != null && info[0] != null) return (String) info[0];
        }
        return e.title;
    }

    Drawable appIcon(Entity e) {
        if (e.type == Analyzer.APP || e.type == Analyzer.LSP) return (Drawable) appInfo(e.pkg)[1];
        return null;
    }

    /** 实体头像：有应用图标用图标，否则为类型色块 + 首字。 */
    FrameLayout avatar(int sizeDp) {
        FrameLayout box = new FrameLayout(ctx);
        ImageView icon = new ImageView(ctx);
        box.addView(icon, new FrameLayout.LayoutParams(-1, -1));
        TextView letter = text("", sizeDp * 0.4f, Color.WHITE, true);
        letter.setGravity(Gravity.CENTER);
        box.addView(letter, new FrameLayout.LayoutParams(-1, -1));
        box.setTag(new View[]{icon, letter});
        return box;
    }

    void bindAvatar(FrameLayout box, Entity e, String name) {
        bindAvatar(box, appIcon(e), name, typeColor(e));
    }

    /**
     * 列表专用异步绑定：缓存命中时零 IPC 直接复用，未命中先显示首字占位并转后台加载，
     * 完成后若视图仍对应同一包名再回填图标与中文名，彻底消除主线程图标解码卡顿。
     */
    void bindAvatarAsync(FrameLayout box, Entity e, String fallbackName, TextView titleView) {
        View[] v = (View[]) box.getTag();
        ImageView icon = (ImageView) v[0];
        int color = typeColor(e);
        if (e.type != Analyzer.APP && e.type != Analyzer.LSP) {
            icon.setTag(null);
            if (titleView != null) titleView.setTag(null);
            bindAvatar(box, null, fallbackName, color);
            return;
        }
        final String pkg = e.pkg;
        icon.setTag(pkg);
        if (titleView != null) titleView.setTag(pkg);
        Object[] cached = appInfoCached(pkg);
        if (cached != null) {
            String resolved = cached[0] != null ? (String) cached[0] : fallbackName;
            if (titleView != null && !TextUtils.equals(titleView.getText(), resolved)) {
                titleView.setText(resolved);
            }
            bindAvatar(box, (Drawable) cached[1], resolved, color);
            return;
        }
        bindAvatar(box, null, fallbackName, color);
        WeakReference<FrameLayout> boxRef = new WeakReference<>(box);
        WeakReference<TextView> titleRef = titleView != null ? new WeakReference<>(titleView) : null;
        loadAppInfoAsync(pkg, () -> {
            FrameLayout b = boxRef.get();
            if (b == null) return;
            View[] views = (View[]) b.getTag();
            if (!pkg.equals(views[0].getTag())) return;
            Object[] info = appInfoCached(pkg);
            if (info == null) return;
            String resolved = info[0] != null ? (String) info[0] : fallbackName;
            TextView tv = titleRef != null ? titleRef.get() : null;
            if (tv != null && pkg.equals(tv.getTag()) && !TextUtils.equals(tv.getText(), resolved)) {
                tv.setText(resolved);
            }
            bindAvatar(b, (Drawable) info[1], resolved, color);
        });
    }

    /** 有图标用图标，否则为 color 色块 + 名称首字（复用已有 Drawable，未变化时不触发重排）。 */
    void bindAvatar(FrameLayout box, Drawable d, String name, int color) {
        View[] v = (View[]) box.getTag();
        ImageView icon = (ImageView) v[0];
        TextView letter = (TextView) v[1];
        if (d != null) {
            if (icon.getDrawable() != d) icon.setImageDrawable(d);
            if (icon.getBackground() != null) icon.setBackground(null);
            if (letter.getVisibility() != View.GONE) letter.setVisibility(View.GONE);
            letter.setTag(null);
        } else {
            if (icon.getDrawable() != null) icon.setImageDrawable(null);
            Drawable bg = icon.getBackground();
            Integer prevColor = (letter.getTag() instanceof Integer) ? (Integer) letter.getTag() : null;
            if (!(bg instanceof GradientDrawable)) {
                icon.setBackground(round(color, dp(12)));
                letter.setTag(color);
            } else if (prevColor == null || prevColor != color) {
                ((GradientDrawable) bg).setColor(color);
                letter.setTag(color);
            }
            String init = initial(name);
            if (!TextUtils.equals(letter.getText(), init)) letter.setText(init);
            if (letter.getVisibility() != View.VISIBLE) letter.setVisibility(View.VISIBLE);
        }
    }

    static String typeName(Entity e) {
        switch (e.type) {
            case Analyzer.APP: return L.s(R.string.type_app);
            case Analyzer.NATIVE: return L.s(e.ksuId != null ? R.string.type_module_proc : R.string.type_system_proc);
            case Analyzer.KERNEL: return L.s(R.string.type_kernel);
            case Analyzer.KSU: return L.s(R.string.type_ksu);
            default: return L.s(R.string.type_lsp);
        }
    }

    static int typeColor(Entity e) {
        switch (e.type) {
            case Analyzer.KSU: return 0xFF8B5CF6;
            case Analyzer.KERNEL: return 0xFF64748B;
            case Analyzer.NATIVE: return e.ksuId != null ? 0xFF8B5CF6 : 0xFF0EA5E9;
            case Analyzer.LSP: return 0xFFF59E0B;
            default: return 0xFF10B981;
        }
    }

    /** 名称里第一个字母/数字/汉字，用作无图标对象的头像。 */
    static String initial(String name) {
        if (name != null) {
            for (int i = 0; i < name.length(); ) {
                int cp = name.codePointAt(i);
                if (Character.isLetterOrDigit(cp)) return new String(Character.toChars(Character.toUpperCase(cp)));
                i += Character.charCount(cp);
            }
        }
        return "?";
    }

    /** 页面内的分组标题。 */
    TextView sectionTitle(String s) {
        TextView t = text(s, 13, dim, true);
        t.setPadding(dp(4), 0, 0, 0);
        return t;
    }

    /** 带圆角背景的图标按钮（顶栏刷新、悬浮窗等）。 */
    ImageView iconButton(int icon, String desc, View.OnClickListener l) {
        ImageView b = new ImageView(ctx);
        b.setImageResource(icon);
        b.setColorFilter(fg);
        b.setPadding(dp(10), dp(10), dp(10), dp(10));
        b.setBackground(ripple(card(dp(21))));
        b.setContentDescription(desc);
        b.setOnClickListener(l);
        return b;
    }

    static String adjName(int adj) {
        if (adj < 0) return L.s(R.string.adj_persistent);
        if (adj == 0) return L.s(R.string.adj_fg);
        if (adj < 200) return L.s(R.string.adj_visible);
        if (adj < 300) return L.s(R.string.adj_fg_service);
        if (adj < 900) return L.s(R.string.adj_bg_service);
        return L.s(R.string.adj_cached);
    }

    static String dur(long ms) {
        long s = ms / 1000;
        if (s < 60) return L.s(R.string.dur_s, s);
        if (s < 3600) return L.s(R.string.dur_ms, s / 60, s % 60);
        return L.s(R.string.dur_hm, s / 3600, s % 3600 / 60);
    }

    static String freq(long mhz) {
        if (mhz <= 0) return "--";
        return mhz >= 1000 ? String.format(Locale.US, "%.2fG", mhz / 1000.0) : mhz + "M";
    }

    /** "4 5 6" → "4-6"；不连续时用逗号。 */
    static String cpuRange(String cpus) {
        String[] f = cpus.trim().split("[\\s,]+");
        try {
            int a = Integer.parseInt(f[0]), b = Integer.parseInt(f[f.length - 1]);
            if (f.length == 1) return String.valueOf(a);
            if (b - a + 1 == f.length) return a + "-" + b;
        } catch (NumberFormatException ignored) {
        }
        return TextUtils.join(",", f);
    }

    /** 主温度：SoC → 机身 → 电池，依次回退。返回 {温度, 名称}。 */
    static Object[] mainTemp(Analyzer.Result r) {
        if (r.maxTemp > -999) return new Object[]{r.maxTemp, L.s(R.string.temp_soc)};
        if (r.skinTemp > -999) return new Object[]{r.skinTemp, L.s(R.string.temp_skin)};
        return new Object[]{r.batteryTemp, L.s(R.string.temp_battery)};
    }

    // ------------------------------------------------------------------ 圆角细进度条

    static final class Bar extends View {
        private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private float frac = -1f;
        private int fillColor;

        Bar(Context ctx, int trackColor) {
            super(ctx);
            track.setColor(trackColor);
        }

        void set(float f, int color) {
            float clamped = Math.max(0f, Math.min(1f, f));
            if (Math.abs(clamped - frac) < 0.002f && color == fillColor) return;
            frac = clamped;
            fillColor = color;
            fill.setColor(color);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas cv) {
            float w = getWidth(), h = getHeight(), r = h / 2f;
            rect.set(0, 0, w, h);
            cv.drawRoundRect(rect, r, r, track);
            if (frac > 0) {
                rect.set(0, 0, Math.max(h, w * frac), h);
                cv.drawRoundRect(rect, r, r, fill);
            }
        }
    }
}

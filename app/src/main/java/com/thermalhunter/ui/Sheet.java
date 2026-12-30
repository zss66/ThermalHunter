package com.thermalhunter.ui;

import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.thermalhunter.R;

import java.util.List;

/** 统一风格的底部弹出面板，替代系统 AlertDialog。 */
final class Sheet {
    static final int NORMAL = 0, PRIMARY = 1, DANGER = 2, DANGER_FILLED = 3;

    static final class Btn {
        final String label;
        final int style;
        final boolean dismissOnClick;
        final Runnable onClick;

        private Btn(String label, int style, boolean dismissOnClick, Runnable onClick) {
            this.label = label;
            this.style = style;
            this.dismissOnClick = dismissOnClick;
            this.onClick = onClick;
        }

        static Btn of(String label, int style, Runnable onClick) {
            return new Btn(label, style, true, onClick);
        }

        static Btn of(String label, int style, boolean dismissOnClick, Runnable onClick) {
            return new Btn(label, style, dismissOnClick, onClick);
        }
    }

    private final Context ctx;
    private final Ui u;
    private final Dialog dialog;
    private final LinearLayout panel, headerWrap, body, actionsWrap, actions;
    private final View headerDivider, actionsDivider;
    private final ScrollView sv;
    private boolean grouped;
    private boolean horizontal;

    Sheet(Context ctx, Ui u) {
        this.ctx = ctx;
        this.u = u;
        dialog = new Dialog(ctx, R.style.SheetTheme);
        panel = u.col();
        panel.setBackground(sheetBg(u.card));

        // 顶部抓手条
        LinearLayout handleWrap = u.col();
        handleWrap.setPadding(0, u.dp(10), 0, u.dp(6));
        View handle = new View(ctx);
        handle.setBackground(Ui.round(u.track, u.dp(2)));
        LinearLayout.LayoutParams hl = new LinearLayout.LayoutParams(u.dp(36), u.dp(4));
        hl.gravity = Gravity.CENTER_HORIZONTAL;
        handleWrap.addView(handle, hl);
        panel.addView(handleWrap, new LinearLayout.LayoutParams(-1, -2));

        // 固定标题栏（调用 title() 或 customHeader() 后显示，滚动内容时始终固定在顶部）
        headerWrap = u.col();
        headerWrap.setPadding(u.dp(20), u.dp(4), u.dp(16), u.dp(12));
        headerWrap.setVisibility(View.GONE);
        panel.addView(headerWrap, new LinearLayout.LayoutParams(-1, -2));

        headerDivider = new View(ctx);
        headerDivider.setBackgroundColor(u.stroke);
        headerDivider.setVisibility(View.GONE);
        panel.addView(headerDivider, new LinearLayout.LayoutParams(-1, u.dp(1)));

        // 可滚动主体区
        sv = new ScrollView(ctx);
        sv.setVerticalScrollBarEnabled(false);
        body = u.col();
        body.setPadding(u.dp(20), u.dp(12), u.dp(20), u.dp(16));
        sv.addView(body, new ViewGroup.LayoutParams(-1, -2));
        panel.addView(sv, new LinearLayout.LayoutParams(-1, -2, 1f));

        // 固定底部操作栏
        actionsDivider = new View(ctx);
        actionsDivider.setBackgroundColor(u.stroke);
        actionsDivider.setVisibility(View.GONE);
        panel.addView(actionsDivider, new LinearLayout.LayoutParams(-1, u.dp(1)));

        actionsWrap = u.col();
        actionsWrap.setPadding(u.dp(16), u.dp(12), u.dp(16), u.dp(16));
        actionsWrap.setVisibility(View.GONE);
        actions = u.col();
        actionsWrap.addView(actions, new LinearLayout.LayoutParams(-1, -2));
        panel.addView(actionsWrap, new LinearLayout.LayoutParams(-1, -2));

        dialog.setContentView(panel);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setGravity(Gravity.BOTTOM);
            w.setWindowAnimations(android.R.style.Animation_InputMethod);
        }
    }

    private GradientDrawable sheetBg(int color) {
        GradientDrawable bgd = new GradientDrawable();
        bgd.setColor(color);
        float r = u.dp(24);
        bgd.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        return bgd;
    }

    /** 使用浅灰画布承载白底分组卡片（与一级页面和 Root 隐身页保持一致的层次）。 */
    Sheet groupedSurface() {
        grouped = true;
        sv.setBackgroundColor(u.bg);
        body.setPadding(u.dp(16), u.dp(12), u.dp(16), u.dp(18));
        actionsWrap.setBackgroundColor(u.card);
        return this;
    }

    /** 将底部操作栏切换为单行多按钮横向排布，释放纵向空间。 */
    Sheet horizontalActions() {
        horizontal = true;
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        return this;
    }

    private TextView closeButton() {
        TextView close = u.text("×", 20, u.dim, false);
        close.setGravity(Gravity.CENTER);
        close.setContentDescription(ctx.getString(R.string.close));
        close.setBackground(u.ripple(Ui.round(u.sunken, u.dp(16))));
        close.setOnClickListener(v -> dialog.dismiss());
        return close;
    }

    Sheet title(String title, String sub) {
        headerWrap.removeAllViews();
        LinearLayout row = u.row();
        LinearLayout tc = u.col();
        TextView t = u.text(title, 18, u.fg, true);
        t.setMaxLines(2);
        t.setEllipsize(TextUtils.TruncateAt.END);
        tc.addView(t);
        if (sub != null && !sub.isEmpty()) {
            TextView s = u.text(sub, 12, u.dim, false);
            s.setLineSpacing(u.dp(1.5f), 1f);
            tc.addView(s, Ui.lp(-1, -2, 0, u.dp(3), 0, 0));
        }
        row.addView(tc, Ui.weight(1));
        row.addView(closeButton(), Ui.lp(u.dp(32), u.dp(32), u.dp(12), 0, 0, 0));

        headerWrap.addView(row, new LinearLayout.LayoutParams(-1, -2));
        headerWrap.setVisibility(View.VISIBLE);
        headerDivider.setVisibility(View.VISIBLE);
        return this;
    }

    /** 固定顶栏使用自定义内容（如应用头像 + 名称 + 状态标签），右侧自动附带圆形关闭按钮。 */
    Sheet customHeader(View headerContent) {
        headerWrap.removeAllViews();
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.TOP);
        row.addView(headerContent, Ui.weight(1));
        row.addView(closeButton(), Ui.lp(u.dp(32), u.dp(32), u.dp(10), u.dp(2), 0, 0));

        headerWrap.addView(row, new LinearLayout.LayoutParams(-1, -2));
        headerWrap.setVisibility(View.VISIBLE);
        headerDivider.setVisibility(View.VISIBLE);
        return this;
    }

    /** 白底描边圆角分组卡（配合 groupedSurface 使用，风格与 RootHideUi 一致）。 */
    LinearLayout card() {
        LinearLayout c = u.col();
        c.setBackground(u.card(u.dp(16)));
        c.setClipToOutline(true);
        return c;
    }

    /** 卡片内 1dp 内缩分割线。 */
    View divider(int leftDp) {
        View div = new View(ctx);
        div.setBackgroundColor(u.stroke);
        div.setLayoutParams(Ui.lp(-1, u.dp(1), u.dp(leftDp), 0, u.dp(leftDp > 0 ? 14 : 0), 0));
        return div;
    }

    /** 卡片行内点击涟漪。 */
    Drawable rowRipple() {
        return new RippleDrawable(ColorStateList.valueOf(Ui.alpha(u.fg, 0x1F)), null, Ui.round(Color.WHITE, 0));
    }

    /** 统一风格的诊断列表卡（圆形 ! 徽标 + 文本 + 内缩分割线，与 RootHideUi 体检行一致）。 */
    LinearLayout diagCard(List<String> badList, List<String> warnList) {
        LinearLayout c = card();
        int count = 0;
        if (badList != null) {
            for (String msg : badList) {
                if (count++ > 0) c.addView(divider(14));
                c.addView(diagRow(msg, u.bad), new LinearLayout.LayoutParams(-1, -2));
            }
        }
        if (warnList != null) {
            for (String msg : warnList) {
                if (count++ > 0) c.addView(divider(14));
                c.addView(diagRow(msg, u.warn), new LinearLayout.LayoutParams(-1, -2));
            }
        }
        return c;
    }

    private View diagRow(String msg, int color) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.TOP);
        row.setPadding(u.dp(14), u.dp(11), u.dp(14), u.dp(11));

        TextView badge = u.text("!", 12, color, true);
        badge.setGravity(Gravity.CENTER);
        badge.setBackground(Ui.round(Ui.tint(color), u.dp(10)));
        row.addView(badge, Ui.lp(u.dp(20), u.dp(20), 0, u.dp(1), u.dp(10), 0));

        TextView tv = u.text(msg, 13, u.fg, false);
        tv.setLineSpacing(u.dp(2), 1f);
        row.addView(tv, Ui.weight(1));
        return row;
    }

    Sheet section(String title) {
        TextView tv = u.text(title, 12, u.dim, true);
        tv.setPadding(u.dp(2), 0, 0, 0);
        body.addView(tv, Ui.lp(-1, -2, 0, u.dp(14), 0, u.dp(6)));
        return this;
    }

    Sheet message(String msg) {
        TextView t = u.text(msg, 14, u.fg, false);
        t.setLineSpacing(u.dp(3), 1f);
        body.addView(t, Ui.lp(-1, -2, 0, u.dp(8), 0, 0));
        return this;
    }

    Sheet add(View v) {
        return add(v, Ui.lp(-1, -2, 0, u.dp(8), 0, 0));
    }

    Sheet add(View v, LinearLayout.LayoutParams lp) {
        body.addView(v, lp);
        return this;
    }

    Sheet action(String label, int style, Runnable r) {
        return addAction(label, style, true, r);
    }

    /** 添加底部按钮，可选点击后是否关闭面板（如原位刷新按钮）。 */
    Sheet action(String label, int style, boolean dismissOnClick, Runnable r) {
        return addAction(label, style, dismissOnClick, r);
    }

    /** 添加一行横向等宽按钮（1-3 个并排），避免多操作纵向堆叠挤压内容区。 */
    Sheet actionRow(Btn... btns) {
        if (btns == null || btns.length == 0) return this;
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        for (int i = 0; i < btns.length; i++) {
            Btn spec = btns[i];
            if (spec == null) continue;
            TextView b = buildButton(spec.label, spec.style, spec.dismissOnClick, spec.onClick);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
            if (row.getChildCount() > 0) lp.leftMargin = u.dp(10);
            row.addView(b, lp);
        }
        if (row.getChildCount() > 0) {
            actions.addView(row, Ui.lp(-1, -2, 0, actions.getChildCount() > 0 ? u.dp(8) : 0, 0, 0));
        }
        return this;
    }

    private TextView buildButton(String label, int style, boolean dismissOnClick, Runnable r) {
        TextView b = u.text(label, 14, u.fg, true);
        b.setGravity(Gravity.CENTER);
        b.setSingleLine(true);
        b.setEllipsize(TextUtils.TruncateAt.END);
        b.setMinimumHeight(u.dp(44));
        b.setPadding(u.dp(12), u.dp(11), u.dp(12), u.dp(11));
        int radius = u.dp(13);
        switch (style) {
            case PRIMARY:
                b.setTextColor(Color.WHITE);
                b.setBackground(u.ripple(Ui.round(u.accent, radius)));
                break;
            case DANGER_FILLED:
                b.setTextColor(Color.WHITE);
                b.setBackground(u.ripple(Ui.round(u.bad, radius)));
                break;
            case DANGER:
                b.setTextColor(u.bad);
                b.setBackground(u.ripple(Ui.round(Ui.tint(u.bad), radius)));
                break;
            default:
                b.setBackground(u.ripple(Ui.round(u.sunken, radius)));
        }
        b.setOnClickListener(v -> {
            if (dismissOnClick) dialog.dismiss();
            if (r != null) r.run();
        });
        return b;
    }

    private Sheet addAction(String label, int style, boolean dismissOnClick, Runnable r) {
        TextView b = buildButton(label, style, dismissOnClick, r);
        if (horizontal) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
            if (actions.getChildCount() > 0) lp.leftMargin = u.dp(10);
            actions.addView(b, lp);
        } else {
            actions.addView(b, Ui.lp(-1, -2, 0, actions.getChildCount() > 0 ? u.dp(8) : 0, 0, 0));
        }
        return this;
    }

    Sheet cancelable(boolean c) {
        dialog.setCancelable(c);
        dialog.setCanceledOnTouchOutside(c);
        return this;
    }

    /** 固定在滚动区上方、不随列表滚动的视图（如搜索框）。 */
    Sheet pin(View v) {
        LinearLayout wrap = u.col();
        wrap.setPadding(u.dp(20), u.dp(10), u.dp(20), u.dp(6));
        wrap.addView(v, new LinearLayout.LayoutParams(-1, -2));
        panel.addView(wrap, panel.indexOfChild(sv), new LinearLayout.LayoutParams(-1, -2));
        return this;
    }

    /** Give a recycled list its own bounded scroll area below the fixed header. */
    Sheet listContent(View content) {
        int at = panel.indexOfChild(sv);
        sv.removeView(body);
        panel.removeView(sv);
        if (body.getChildCount() > 0) {
            body.setPadding(u.dp(20), u.dp(6), u.dp(20), u.dp(6));
            panel.addView(body, at, new LinearLayout.LayoutParams(-1, -2));
            at++;
        }
        int height = Math.min(440, panel.getResources().getConfiguration().screenHeightDp / 2);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, u.dp(height), 1f);
        lp.leftMargin = u.dp(20);
        lp.rightMargin = u.dp(20);
        lp.topMargin = u.dp(6);
        panel.addView(content, at, lp);
        dialog.getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        panel.setFocusableInTouchMode(true);
        panel.requestFocus();
        return this;
    }

    /** 面板关闭（按钮、返回键或点外部）时回调。 */
    Sheet onDismiss(Runnable r) {
        dialog.setOnDismissListener(d -> r.run());
        return this;
    }

    void show() {
        boolean hasActions = actions.getChildCount() > 0;
        actionsWrap.setVisibility(hasActions ? View.VISIBLE : View.GONE);
        actionsDivider.setVisibility(hasActions && (grouped || headerWrap.getVisibility() == View.VISIBLE)
                ? View.VISIBLE : View.GONE);
        dialog.show();
    }

    void dismiss() {
        dialog.dismiss();
    }
}

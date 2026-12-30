package com.thermalhunter.ui;

import android.app.Activity;
import android.app.Dialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.Switch;
import android.widget.TextView;

import com.thermalhunter.R;
import com.thermalhunter.core.L;
import com.thermalhunter.core.Protect;

import java.lang.ref.WeakReference;
import java.text.CollationKey;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/** Shares a preloaded application inventory across all pickers in the activity. */
final class AppPicker {
    static final class Item {
        final ApplicationInfo info;
        final String pkg, label, search;
        final CollationKey sortKey;
        Drawable icon;
        boolean iconLoading, iconLoaded;
        WeakReference<ImageView> iconTarget;

        Item(ApplicationInfo info, String label, Collator collator) {
            this.info = info;
            this.pkg = info.packageName;
            this.label = label;
            search = (label + " " + pkg).toLowerCase(Locale.ROOT);
            sortKey = collator.getCollationKey(label);
        }
    }

    private final Activity activity;
    private final Ui ui;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService appWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService iconWorker = Executors.newSingleThreadExecutor();
    private final PackageManager packages;
    private final BroadcastReceiver packageChanges = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            generation++;
            items = null;
            if (visible != null) warm();
        }
    };

    private List<Item> items;
    private PickerAdapter visible;
    private int generation;
    private boolean loading, closed;

    AppPicker(Activity activity, Ui ui) {
        this.activity = activity;
        this.ui = ui;
        packages = activity.getPackageManager();
        IntentFilter changes = new IntentFilter();
        changes.addAction(Intent.ACTION_PACKAGE_ADDED);
        changes.addAction(Intent.ACTION_PACKAGE_REMOVED);
        changes.addAction(Intent.ACTION_PACKAGE_REPLACED);
        changes.addAction(Intent.ACTION_PACKAGE_CHANGED);
        changes.addDataScheme("package");
        if (Build.VERSION.SDK_INT >= 33) {
            activity.registerReceiver(packageChanges, changes, Context.RECEIVER_NOT_EXPORTED);
        } else {
            activity.registerReceiver(packageChanges, changes);
        }
    }

    void warm() {
        if (closed || loading || items != null) return;
        loading = true;
        int requestedGeneration = generation;
        Locale locale = activity.getResources().getConfiguration().getLocales().get(0);
        appWorker.execute(() -> {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            List<Item> loaded;
            try {
                loaded = load(locale);
            } catch (RuntimeException e) {
                android.util.Log.w("ThermalHunter", "Application inventory unavailable", e);
                loaded = null;
            }
            List<Item> result = loaded;
            main.post(() -> {
                if (closed) return;
                loading = false;
                if (generation != requestedGeneration) {
                    warm();
                    return;
                }
                items = result;
                if (visible != null) visible.setItems(result);
            });
        });
    }

    private List<Item> load(Locale locale) {
        Collator collator = Collator.getInstance(locale);
        List<Item> result = new ArrayList<>();
        for (ApplicationInfo info : packages.getInstalledApplications(0)) {
            if (Thread.currentThread().isInterrupted()) break;
            boolean system = (info.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
            if (activity.getPackageName().equals(info.packageName)
                    || (system && (info.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0)) continue;
            String label;
            try {
                label = info.loadLabel(packages).toString();
            } catch (RuntimeException e) {
                label = info.packageName;
            }
            result.add(new Item(info, label, collator));
        }
        result.sort(Comparator.comparing((Item app) -> app.sortKey).thenComparing(app -> app.pkg));
        return result;
    }

    void open(String title, String subtitle, String note, Set<String> selected,
              Consumer<Set<String>> onSave, Consumer<Item> onApp) {
        boolean multi = onSave != null;
        Dialog dialog = new Dialog(activity, R.style.AppTheme);

        LinearLayout root = ui.col();
        root.setBackgroundColor(ui.bg);
        root.setFitsSystemWindows(true);
        root.setFocusableInTouchMode(true);
        root.requestFocus();

        // 1. 固定顶栏：圆形返回按钮 + 标题 / 副标题（与 RootHideUi 一致）
        LinearLayout topBar = ui.row();
        topBar.setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(8));
        topBar.setMinimumHeight(ui.dp(52));

        FrameLayout backBtn = new FrameLayout(activity);
        backBtn.setBackground(ui.ripple(ui.card(ui.dp(18))));
        backBtn.setContentDescription(L.s(R.string.cancel));
        ImageView backIv = new ImageView(activity);
        backIv.setImageResource(R.drawable.ic_back);
        backIv.setColorFilter(ui.fg);
        backBtn.addView(backIv, new FrameLayout.LayoutParams(ui.dp(18), ui.dp(18), Gravity.CENTER));
        backBtn.setOnClickListener(v -> dialog.dismiss());
        topBar.addView(backBtn, Ui.lp(ui.dp(36), ui.dp(36), 0, 0, ui.dp(12), 0));

        LinearLayout titleCol = ui.col();
        TextView titleTv = ui.text(title, 18, ui.fg, true);
        titleTv.setSingleLine(true);
        titleTv.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(titleTv);
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView subTv = ui.text(subtitle, 12, ui.dim, false);
            subTv.setSingleLine(true);
            subTv.setEllipsize(TextUtils.TruncateAt.END);
            titleCol.addView(subTv, Ui.lp(-1, -2, 0, ui.dp(1), 0, 0));
        }
        topBar.addView(titleCol, Ui.weight(1));
        root.addView(topBar, new LinearLayout.LayoutParams(-1, -2));

        // 2. 固定白底描边搜索栏（含搜索图标与清除按钮）
        LinearLayout searchWrap = ui.row();
        searchWrap.setBackground(ui.card(ui.dp(14)));
        searchWrap.setMinimumHeight(ui.dp(44));
        searchWrap.setPadding(ui.dp(12), ui.dp(2), ui.dp(6), ui.dp(2));

        ImageView searchIv = new ImageView(activity);
        searchIv.setImageResource(R.drawable.ic_search);
        searchIv.setColorFilter(ui.dim);
        searchWrap.addView(searchIv, Ui.lp(ui.dp(18), ui.dp(18), 0, 0, ui.dp(8), 0));

        EditText search = new EditText(activity);
        search.setHint(L.s(R.string.search_apps));
        search.setSingleLine(true);
        search.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        search.setTextSize(14);
        search.setTextColor(ui.fg);
        search.setHintTextColor(ui.dim);
        search.setBackground(null);
        search.setPadding(0, ui.dp(8), 0, ui.dp(8));
        searchWrap.addView(search, Ui.weight(1));

        TextView clearBtn = ui.text("×", 18, ui.dim, false);
        clearBtn.setGravity(Gravity.CENTER);
        clearBtn.setBackground(ui.ripple(Ui.round(Color.TRANSPARENT, ui.dp(16))));
        clearBtn.setVisibility(View.GONE);
        clearBtn.setOnClickListener(v -> search.setText(""));
        searchWrap.addView(clearBtn, Ui.lp(ui.dp(32), ui.dp(32), ui.dp(4), 0, 0, 0));
        root.addView(searchWrap, Ui.lp(-1, -2, ui.dp(16), ui.dp(4), ui.dp(16), ui.dp(8)));

        // 3. 多选筛选胶囊（全部 / 已选）
        TextView chipAll = null;
        TextView chipSel = null;
        if (multi) {
            LinearLayout filterRow = ui.row();
            chipAll = filterChip(L.s(R.string.picker_filter_all, 0), true);
            chipSel = filterChip(L.s(R.string.picker_filter_selected, selected.size()), false);
            filterRow.addView(chipAll, Ui.lp(-2, -2, 0, 0, ui.dp(8), 0));
            filterRow.addView(chipSel, Ui.lp(-2, -2, 0, 0, 0, 0));
            root.addView(filterRow, Ui.lp(-1, -2, ui.dp(16), 0, ui.dp(16), ui.dp(8)));
        }

        // 4. 轻量说明行（替代笨重灰块，释放列表高度）
        if (note != null && !note.isEmpty()) {
            TextView noteTv = ui.text(note, 12, ui.dim, false);
            noteTv.setLineSpacing(ui.dp(2), 1f);
            root.addView(noteTv, Ui.lp(-1, -2, ui.dp(18), 0, ui.dp(18), ui.dp(8)));
        }

        // 5. 白底圆角分组列表卡（内缩分割线与图标文字左缘对齐）
        FrameLayout listCard = new FrameLayout(activity);
        listCard.setBackground(ui.card(ui.dp(18)));
        listCard.setClipToOutline(true);

        ListView list = new ListView(activity);
        list.setDivider(new InsetDrawable(new ColorDrawable(ui.stroke), ui.dp(62), 0, ui.dp(14), 0));
        list.setDividerHeight(ui.dp(1));
        list.setSelector(new ColorDrawable(Color.TRANSPARENT));
        list.setItemsCanFocus(true);
        list.setOverScrollMode(View.OVER_SCROLL_NEVER);

        TextView status = ui.text(L.s(R.string.reading_apps), 13, ui.dim, false);
        status.setGravity(Gravity.CENTER);
        status.setPadding(ui.dp(24), ui.dp(24), ui.dp(24), ui.dp(24));

        listCard.addView(list, new FrameLayout.LayoutParams(-1, -1));
        listCard.addView(status, new FrameLayout.LayoutParams(-1, -1));
        list.setEmptyView(status);
        root.addView(listCard, Ui.lp(-1, 0, ui.dp(16), 0, ui.dp(16), multi ? ui.dp(10) : ui.dp(16)));
        ((LinearLayout.LayoutParams) listCard.getLayoutParams()).weight = 1f;

        // 6. 底部固定保存栏（仅多选模式显示，实时带选中数量）
        TextView saveBtn = null;
        if (multi) {
            View barDiv = new View(activity);
            barDiv.setBackgroundColor(ui.stroke);
            root.addView(barDiv, new LinearLayout.LayoutParams(-1, ui.dp(1)));

            LinearLayout bar = ui.col();
            bar.setBackgroundColor(ui.card);
            bar.setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(14));
            saveBtn = ui.text(saveLabel(selected.size()), 15, Color.WHITE, true);
            saveBtn.setGravity(Gravity.CENTER);
            saveBtn.setFontFeatureSettings("tnum");
            saveBtn.setMinimumHeight(ui.dp(46));
            saveBtn.setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12));
            saveBtn.setBackground(ui.ripple(Ui.round(ui.accent, ui.dp(14))));
            bar.addView(saveBtn, new LinearLayout.LayoutParams(-1, -2));
            root.addView(bar, new LinearLayout.LayoutParams(-1, -2));
        }

        final TextView fChipAll = chipAll;
        final TextView fChipSel = chipSel;
        final TextView fSaveBtn = saveBtn;

        PickerAdapter adapter = new PickerAdapter(selected, list, status,
                onApp == null ? null : app -> {
                    dialog.dismiss();
                    onApp.accept(app);
                },
                null);
        Runnable syncCounts = () -> {
            if (!multi) return;
            int total = adapter.ordered.size();
            int sel = adapter.working.size();
            if (fChipAll != null) fChipAll.setText(L.s(R.string.picker_filter_all, total));
            if (fChipSel != null) fChipSel.setText(L.s(R.string.picker_filter_selected, sel));
            if (fSaveBtn != null) fSaveBtn.setText(saveLabel(sel));
        };
        adapter.onCountsChanged = syncCounts;
        list.setAdapter(adapter);

        if (multi && fChipAll != null && fChipSel != null) {
            fChipAll.setOnClickListener(v -> {
                if (!adapter.onlySelected) return;
                adapter.onlySelected = false;
                styleFilterChip(fChipAll, true);
                styleFilterChip(fChipSel, false);
                adapter.filter();
            });
            fChipSel.setOnClickListener(v -> {
                if (adapter.onlySelected) return;
                adapter.onlySelected = true;
                styleFilterChip(fChipAll, false);
                styleFilterChip(fChipSel, true);
                adapter.filter();
            });
        }
        if (fSaveBtn != null) {
            fSaveBtn.setOnClickListener(v -> {
                dialog.dismiss();
                onSave.accept(adapter.working);
            });
        }

        visible = adapter;
        if (items != null) adapter.setItems(items);
        else warm();

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable text) {
                String q = text.toString().trim().toLowerCase(Locale.ROOT);
                clearBtn.setVisibility(q.isEmpty() ? View.GONE : View.VISIBLE);
                adapter.query = q;
                adapter.filter();
            }
        });

        dialog.setContentView(root);
        dialog.setOnDismissListener(d -> {
            if (visible == adapter) visible = null;
        });
        Window w = dialog.getWindow();
        if (w != null) {
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            w.setStatusBarColor(ui.bg);
            w.setNavigationBarColor(multi ? ui.card : ui.bg);
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        }
        dialog.show();
    }

    private String saveLabel(int count) {
        return count > 0 ? L.s(R.string.picker_save_count, count) : L.s(R.string.save);
    }

    private TextView filterChip(String text, boolean active) {
        TextView tv = ui.text(text, 12, active ? ui.accent : ui.dim, active);
        tv.setFontFeatureSettings("tnum");
        tv.setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(6));
        styleFilterChip(tv, active);
        return tv;
    }

    private void styleFilterChip(TextView tv, boolean active) {
        tv.setTextColor(active ? ui.accent : ui.dim);
        tv.setTypeface(null, active ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        tv.setBackground(ui.ripple(active ? Ui.round(Ui.tint(ui.accent), ui.dp(14)) : ui.card(ui.dp(14))));
    }

    void close() {
        closed = true;
        visible = null;
        activity.unregisterReceiver(packageChanges);
        appWorker.shutdownNow();
        iconWorker.shutdownNow();
    }

    private void bindIcon(Item item, ImageView image) {
        image.setTag(item);
        image.setImageDrawable(item.icon);
        if (item.iconLoaded || closed) return;
        item.iconTarget = new WeakReference<>(image);
        if (item.iconLoading) return;
        item.iconLoading = true;
        iconWorker.execute(() -> {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            Drawable icon = null;
            try {
                icon = item.info.loadIcon(packages);
            } catch (RuntimeException ignored) {
            }
            Drawable loaded = icon;
            main.post(() -> {
                if (closed) return;
                item.icon = loaded;
                item.iconLoaded = true;
                item.iconLoading = false;
                ImageView target = item.iconTarget.get();
                if (target != null && target.getTag() == item) target.setImageDrawable(loaded);
                item.iconTarget = null;
            });
        });
    }

    private final class PickerAdapter extends BaseAdapter {
        private final Set<String> selected, working;
        private final ListView list;
        private final TextView status;
        private final Consumer<Item> onApp;
        private final List<Item> ordered = new ArrayList<>();
        private List<Item> shown = Collections.emptyList();
        private String query = "";
        private boolean onlySelected;
        Runnable onCountsChanged;

        PickerAdapter(Set<String> selected, ListView list, TextView status, Consumer<Item> onApp, Runnable onCountsChanged) {
            this.selected = new HashSet<>(selected);
            this.working = new HashSet<>(selected);
            this.list = list;
            this.status = status;
            this.onApp = onApp;
            this.onCountsChanged = onCountsChanged;
        }

        void setItems(List<Item> all) {
            ordered.clear();
            if (all != null) {
                for (Item item : all) if (selected.contains(item.pkg)) ordered.add(item);
                for (Item item : all) {
                    if (selected.contains(item.pkg)) continue;
                    if (onApp != null && ((item.info.flags & ApplicationInfo.FLAG_SYSTEM) != 0
                            || Protect.PKGS.contains(item.pkg))) continue;
                    ordered.add(item);
                }
            }
            status.setText(L.s(all == null ? R.string.app_list_failed : R.string.no_match));
            if (onCountsChanged != null) onCountsChanged.run();
            filter();
        }

        void filter() {
            if (query.isEmpty() && !onlySelected) {
                shown = ordered;
            } else {
                shown = new ArrayList<>();
                for (Item item : ordered) {
                    if (onlySelected && !working.contains(item.pkg)) continue;
                    if (!query.isEmpty() && !item.search.contains(query)) continue;
                    shown.add(item);
                }
            }
            notifyDataSetChanged();
            list.setSelection(0);
        }

        @Override public int getCount() { return shown.size(); }
        @Override public Item getItem(int position) { return shown.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            Row row = convertView == null ? new Row(onApp == null) : (Row) convertView.getTag();
            Item item = getItem(position);
            row.label.setText(item.label);
            row.packageName.setText(item.pkg);
            bindIcon(item, row.icon);
            if (row.toggle == null) {
                row.view.setOnClickListener(v -> onApp.accept(item));
            } else {
                row.toggle.setContentDescription(item.label);
                row.toggle.setOnCheckedChangeListener(null);
                row.toggle.setChecked(working.contains(item.pkg));
                row.toggle.setOnCheckedChangeListener((button, checked) -> {
                    if (checked) working.add(item.pkg);
                    else working.remove(item.pkg);
                    if (onCountsChanged != null) onCountsChanged.run();
                });
                row.view.setOnClickListener(v -> row.toggle.toggle());
            }
            return row.view;
        }
    }

    private final class Row {
        final LinearLayout view = ui.row();
        final ImageView icon = new ImageView(activity);
        final TextView label = ui.text("", 14, ui.fg, true);
        final TextView packageName = ui.text("", 11, ui.dim, false);
        final Switch toggle;

        Row(boolean multiSelect) {
            view.setTag(this);
            view.setMinimumHeight(ui.dp(58));
            view.setPadding(ui.dp(14), ui.dp(11), ui.dp(14), ui.dp(11));
            view.setBackground(new RippleDrawable(
                    ColorStateList.valueOf(Ui.alpha(ui.fg, 0x1F)), null, Ui.round(Color.WHITE, 0)));
            view.addView(icon, Ui.lp(ui.dp(36), ui.dp(36), 0, 0, ui.dp(12), 0));
            LinearLayout labels = ui.col();
            label.setSingleLine(true);
            label.setEllipsize(TextUtils.TruncateAt.END);
            labels.addView(label);
            packageName.setSingleLine(true);
            packageName.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            labels.addView(packageName, Ui.lp(-1, -2, 0, ui.dp(1), 0, 0));
            view.addView(labels, Ui.weight(1));
            toggle = multiSelect ? new Switch(activity) : null;
            if (toggle != null) {
                view.addView(toggle, Ui.lp(-2, -2, ui.dp(8), 0, 0, 0));
            } else {
                ImageView chev = new ImageView(activity);
                chev.setImageResource(R.drawable.ic_back);
                chev.setColorFilter(ui.dim);
                chev.setRotation(180f);
                view.addView(chev, Ui.lp(ui.dp(16), ui.dp(16), ui.dp(8), 0, 0, 0));
            }
        }
    }
}

package com.thermalhunter.ui;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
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
        Sheet sheet = new Sheet(activity, ui).title(title, subtitle);
        EditText search = new EditText(activity);
        search.setHint(L.s(R.string.search_apps));
        search.setSingleLine(true);
        search.setTextSize(14);
        search.setTextColor(ui.fg);
        search.setHintTextColor(ui.dim);
        search.setBackground(Ui.round(ui.sunken, ui.dp(12)));
        search.setPadding(ui.dp(14), ui.dp(11), ui.dp(14), ui.dp(11));
        sheet.add(search);
        sheet.add(ui.note(note, ui.dim));

        ListView list = new ListView(activity);
        list.setDivider(new ColorDrawable(Color.TRANSPARENT));
        list.setDividerHeight(ui.dp(8));
        list.setSelector(new ColorDrawable(Color.TRANSPARENT));
        list.setItemsCanFocus(true);
        TextView status = ui.text(L.s(R.string.reading_apps), 13, ui.dim, false);
        status.setGravity(Gravity.CENTER);
        FrameLayout content = new FrameLayout(activity);
        content.addView(list, new FrameLayout.LayoutParams(-1, -1));
        content.addView(status, new FrameLayout.LayoutParams(-1, -1));
        list.setEmptyView(status);

        PickerAdapter adapter = new PickerAdapter(selected, list, status,
                onApp == null ? null : app -> {
                    sheet.dismiss();
                    onApp.accept(app);
                });
        list.setAdapter(adapter);
        visible = adapter;
        if (items != null) adapter.setItems(items);
        else warm();

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable text) {
                adapter.query = text.toString().trim().toLowerCase(Locale.ROOT);
                adapter.filter();
            }
        });
        sheet.listContent(content);
        if (onSave != null) sheet.action(L.s(R.string.save), Sheet.PRIMARY, () -> onSave.accept(adapter.working));
        sheet.action(L.s(R.string.cancel), Sheet.NORMAL, null);
        sheet.onDismiss(() -> {
            if (visible == adapter) visible = null;
        }).show();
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

        PickerAdapter(Set<String> selected, ListView list, TextView status, Consumer<Item> onApp) {
            this.selected = new HashSet<>(selected);
            this.working = new HashSet<>(selected);
            this.list = list;
            this.status = status;
            this.onApp = onApp;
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
            filter();
        }

        void filter() {
            if (query.isEmpty()) {
                shown = ordered;
            } else {
                shown = new ArrayList<>();
                for (Item item : ordered) if (item.search.contains(query)) shown.add(item);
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
            view.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10));
            view.setBackground(ui.ripple(Ui.round(ui.sunken, ui.dp(14))));
            view.addView(icon, Ui.lp(ui.dp(34), ui.dp(34), 0, 0, ui.dp(10), 0));
            LinearLayout labels = ui.col();
            label.setSingleLine(true);
            label.setEllipsize(TextUtils.TruncateAt.END);
            labels.addView(label);
            packageName.setSingleLine(true);
            packageName.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            labels.addView(packageName);
            view.addView(labels, Ui.weight(1));
            toggle = multiSelect ? new Switch(activity) : null;
            if (toggle != null) view.addView(toggle, Ui.lp(-2, -2, ui.dp(8), 0, 0, 0));
            else view.addView(ui.text("›", 20, ui.dim, true));
        }
    }
}

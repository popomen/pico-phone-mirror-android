package com.picomirror.ui;

import android.app.Dialog;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import com.picomirror.app.R;
import com.picomirror.scrcpy.RemoteAppInfo;
import com.picomirror.scrcpy.ScrcpyClient;
import com.picomirror.storage.DeviceStore;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;

/**
 * Spatial phone app launcher modal with search, pinned favorites ("常用"),
 * quick virtual-display presets, and per-app "当前屏" / "副屏新窗" actions.
 */
public final class AppLauncherDialog {
    public interface Listener {
        void onLaunchInCurrentScreen(RemoteAppInfo app);
        void onLaunchInVirtualDisplay(RemoteAppInfo app, String newDisplaySpec);
        void onOpenBlankVirtualDisplay(String newDisplaySpec, String label);
    }

    public static final String LANDSCAPE_SPEC = "1600x960/320";
    public static final String PORTRAIT_SPEC = "900x1800/360";

    private AppLauncherDialog() {}

    public static void show(
            Context context,
            ScrcpyClient client,
            DeviceStore store,
            ExecutorService executor,
            Listener listener
    ) {
        float density = context.getResources().getDisplayMetrics().density;
        Handler mainHandler = new Handler(Looper.getMainLooper());

        Dialog dialog = new Dialog(context, R.style.Theme_PicoMirror_Dialog);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_glass_card);
        card.setPadding(dp(density, 18), dp(density, 16), dp(density, 18), dp(density, 14));

        // Header
        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(context);
        title.setText("手机应用启动器");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
        title.setTextColor(0xFFF5F8FF);
        title.setPaintFlags(title.getPaintFlags() | android.graphics.Paint.FAKE_BOLD_TEXT_FLAG);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView closeBtn = new TextView(context);
        closeBtn.setText("✕");
        closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        closeBtn.setTextColor(0xFFB8C4DC);
        closeBtn.setGravity(Gravity.CENTER);
        closeBtn.setBackgroundResource(R.drawable.bg_icon_btn);
        closeBtn.setOnClickListener(v -> dialog.dismiss());
        header.addView(closeBtn, new LinearLayout.LayoutParams(dp(density, 38), dp(density, 38)));
        card.addView(header);

        // Quick virtual display preset bar
        LinearLayout presetRow = new LinearLayout(context);
        presetRow.setOrientation(LinearLayout.HORIZONTAL);
        presetRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams presetLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        presetLp.topMargin = dp(density, 10);

        TextView landscapePreset = makeCompactBtn(context, density, "横屏大副屏 (1600×960)", true);
        landscapePreset.setOnClickListener(v -> {
            dialog.dismiss();
            if (listener != null) {
                listener.onOpenBlankVirtualDisplay(LANDSCAPE_SPEC, "横屏大副屏");
            }
        });
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp1.rightMargin = dp(density, 6);
        presetRow.addView(landscapePreset, lp1);

        TextView portraitPreset = makeCompactBtn(context, density, "竖屏副屏 (900×1800)", false);
        portraitPreset.setOnClickListener(v -> {
            dialog.dismiss();
            if (listener != null) {
                listener.onOpenBlankVirtualDisplay(PORTRAIT_SPEC, "竖屏副屏");
            }
        });
        presetRow.addView(portraitPreset, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(presetRow, presetLp);

        // Search filter input
        EditText searchInput = new EditText(context);
        searchInput.setHint("搜索应用名称或包名…");
        searchInput.setHintTextColor(0x8894A3BC);
        searchInput.setTextColor(0xFFF5F8FF);
        searchInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        searchInput.setSingleLine(true);
        searchInput.setBackgroundResource(R.drawable.bg_input_field);
        searchInput.setPadding(dp(density, 12), dp(density, 9), dp(density, 12), dp(density, 9));
        searchInput.setMinHeight(dp(density, 40));
        LinearLayout.LayoutParams searchLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        searchLp.topMargin = dp(density, 10);
        searchLp.bottomMargin = dp(density, 8);
        card.addView(searchInput, searchLp);

        // Loading / error banner
        LinearLayout loadingRow = new LinearLayout(context);
        loadingRow.setOrientation(LinearLayout.HORIZONTAL);
        loadingRow.setGravity(Gravity.CENTER);
        loadingRow.setPadding(dp(density, 8), dp(density, 18), dp(density, 8), dp(density, 18));
        ProgressBar spinner = new ProgressBar(context);
        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(dp(density, 22), dp(density, 22));
        spLp.rightMargin = dp(density, 8);
        loadingRow.addView(spinner, spLp);
        TextView loadingText = new TextView(context);
        loadingText.setText("正在读取手机已安装应用…");
        loadingText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        loadingText.setTextColor(0xFFA8B8D4);
        loadingRow.addView(loadingText);
        card.addView(loadingRow);

        // App list container
        ScrollView scroll = new ScrollView(context);
        LinearLayout listContainer = new LinearLayout(context);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(listContainer, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        scroll.setVisibility(View.GONE);
        card.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        final List<RemoteAppInfo> allApps = new ArrayList<>();
        final Set<String> pinnedPackages = new LinkedHashSet<>(store.loadPinnedApps());

        final Runnable[] renderRef = new Runnable[1];
        renderRef[0] = () -> {
            listContainer.removeAllViews();
            String query = searchInput.getText() == null
                    ? ""
                    : searchInput.getText().toString().trim().toLowerCase(Locale.ROOT);

            List<RemoteAppInfo> pinnedList = new ArrayList<>();
            List<RemoteAppInfo> otherList = new ArrayList<>();

            for (RemoteAppInfo app : allApps) {
                if (!query.isEmpty()) {
                    String l = app.label == null ? "" : app.label.toLowerCase(Locale.ROOT);
                    String p = app.packageName == null ? "" : app.packageName.toLowerCase(Locale.ROOT);
                    if (!l.contains(query) && !p.contains(query)) {
                        continue;
                    }
                }
                if (pinnedPackages.contains(app.packageName)) {
                    pinnedList.add(app);
                } else {
                    otherList.add(app);
                }
            }

            if (pinnedList.isEmpty() && otherList.isEmpty()) {
                TextView empty = new TextView(context);
                empty.setText(query.isEmpty() ? "未找到第三方应用" : "没有匹配「" + query + "」的应用");
                empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
                empty.setTextColor(0xFF8B9AB6);
                empty.setGravity(Gravity.CENTER);
                empty.setPadding(dp(density, 12), dp(density, 22), dp(density, 12), dp(density, 22));
                listContainer.addView(empty);
                return;
            }

            if (!pinnedList.isEmpty()) {
                listContainer.addView(sectionLabel(context, density, "常用 (" + pinnedList.size() + ")"));
                for (RemoteAppInfo app : pinnedList) {
                    listContainer.addView(buildAppRow(
                            context, density, app, true, dialog, store, pinnedPackages, listener, renderRef[0]));
                }
            }

            if (!otherList.isEmpty()) {
                listContainer.addView(sectionLabel(context, density,
                        pinnedList.isEmpty() ? "全部应用 (" + otherList.size() + ")" : "其他应用 (" + otherList.size() + ")"));
                for (RemoteAppInfo app : otherList) {
                    listContainer.addView(buildAppRow(
                            context, density, app, false, dialog, store, pinnedPackages, listener, renderRef[0]));
                }
            }
        };

        searchInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                renderRef[0].run();
            }

            @Override
            public void afterTextChanged(Editable s) {}
        });

        // Load apps asynchronously
        executor.execute(() -> {
            try {
                List<RemoteAppInfo> loaded = client.listInstalledApps();
                mainHandler.post(() -> {
                    if (!dialog.isShowing()) return;
                    allApps.clear();
                    if (loaded != null) {
                        allApps.addAll(loaded);
                    }
                    loadingRow.setVisibility(View.GONE);
                    scroll.setVisibility(View.VISIBLE);
                    renderRef[0].run();
                });
            } catch (Throwable t) {
                mainHandler.post(() -> {
                    if (!dialog.isShowing()) return;
                    spinner.setVisibility(View.GONE);
                    loadingText.setTextColor(0xFFFCA5A5);
                    loadingText.setText("读取应用列表失败：" + (t.getMessage() != null ? t.getMessage() : "连接不可用"));
                });
            }
        });

        dialog.setContentView(card);
        Window win = dialog.getWindow();
        if (win != null) {
            int maxW = Math.min(dp(density, 440),
                    Math.round(context.getResources().getDisplayMetrics().widthPixels * 0.92f));
            int maxH = Math.round(context.getResources().getDisplayMetrics().heightPixels * 0.84f);
            win.setLayout(maxW, maxH);
            win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        }
        dialog.show();
    }

    private static View buildAppRow(
            Context ctx,
            float density,
            RemoteAppInfo app,
            boolean pinned,
            Dialog dialog,
            DeviceStore store,
            Set<String> pinnedPackages,
            Listener listener,
            Runnable rerender
    ) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackgroundResource(R.drawable.bg_device_row);
        row.setPadding(dp(density, 10), dp(density, 9), dp(density, 10), dp(density, 9));
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.bottomMargin = dp(density, 6);
        row.setLayoutParams(rowLp);

        TextView starBtn = new TextView(ctx);
        starBtn.setText(pinned ? "★" : "☆");
        starBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        starBtn.setTextColor(pinned ? 0xFFFBBF24 : 0xFF7B8BA8);
        starBtn.setGravity(Gravity.CENTER);
        starBtn.setBackgroundResource(R.drawable.bg_icon_btn);
        starBtn.setOnClickListener(v -> {
            if (pinnedPackages.contains(app.packageName)) {
                pinnedPackages.remove(app.packageName);
            } else {
                pinnedPackages.add(app.packageName);
            }
            store.savePinnedApps(new ArrayList<>(pinnedPackages));
            rerender.run();
        });
        LinearLayout.LayoutParams starLp = new LinearLayout.LayoutParams(dp(density, 34), dp(density, 34));
        starLp.rightMargin = dp(density, 6);
        row.addView(starBtn, starLp);

        LinearLayout info = new LinearLayout(ctx);
        info.setOrientation(LinearLayout.VERTICAL);
        TextView nameTv = new TextView(ctx);
        nameTv.setText(app.label != null && !app.label.isEmpty() ? app.label : app.packageName);
        nameTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        nameTv.setTextColor(0xFFF6F9FF);
        nameTv.setSingleLine(true);
        nameTv.setEllipsize(TextUtils.TruncateAt.END);
        nameTv.setPaintFlags(nameTv.getPaintFlags() | android.graphics.Paint.FAKE_BOLD_TEXT_FLAG);

        TextView pkgTv = new TextView(ctx);
        pkgTv.setText(app.packageName);
        pkgTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        pkgTv.setTextColor(0xFF8393AF);
        pkgTv.setSingleLine(true);
        pkgTv.setEllipsize(TextUtils.TruncateAt.END);

        info.addView(nameTv);
        info.addView(pkgTv);
        LinearLayout.LayoutParams infoLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        infoLp.rightMargin = dp(density, 6);
        row.addView(info, infoLp);

        TextView currentBtn = makeRowAction(ctx, density, "当前屏", false);
        currentBtn.setOnClickListener(v -> {
            dialog.dismiss();
            if (listener != null) listener.onLaunchInCurrentScreen(app);
        });
        LinearLayout.LayoutParams curLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        curLp.rightMargin = dp(density, 4);
        row.addView(currentBtn, curLp);

        TextView portBtn = makeRowAction(ctx, density, "竖屏窗", true);
        portBtn.setOnClickListener(v -> {
            dialog.dismiss();
            if (listener != null) listener.onLaunchInVirtualDisplay(app, PORTRAIT_SPEC);
        });
        LinearLayout.LayoutParams portLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        portLp.rightMargin = dp(density, 4);
        row.addView(portBtn, portLp);

        TextView landBtn = makeRowAction(ctx, density, "横屏窗", true);
        landBtn.setOnClickListener(v -> {
            dialog.dismiss();
            if (listener != null) listener.onLaunchInVirtualDisplay(app, LANDSCAPE_SPEC);
        });
        row.addView(landBtn);

        return row;
    }

    private static TextView sectionLabel(Context ctx, float density, String label) {
        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tv.setTextColor(0xFF9FB0CE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(density, 6);
        lp.bottomMargin = dp(density, 5);
        tv.setLayoutParams(lp);
        return tv;
    }

    private static TextView makeCompactBtn(Context ctx, float density, String label, boolean primary) {
        TextView btn = new TextView(ctx);
        btn.setText(label);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        btn.setTextColor(0xFFFFFFFF);
        btn.setGravity(Gravity.CENTER);
        btn.setSingleLine(true);
        btn.setEllipsize(TextUtils.TruncateAt.END);
        btn.setBackgroundResource(primary ? R.drawable.bg_btn_primary : R.drawable.bg_btn_secondary);
        btn.setPadding(dp(density, 10), dp(density, 8), dp(density, 10), dp(density, 8));
        btn.setMinHeight(dp(density, 38));
        return btn;
    }

    private static TextView makeRowAction(Context ctx, float density, String label, boolean primary) {
        TextView btn = new TextView(ctx);
        btn.setText(label);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        btn.setTextColor(0xFFFFFFFF);
        btn.setGravity(Gravity.CENTER);
        btn.setBackgroundResource(primary ? R.drawable.bg_btn_primary : R.drawable.bg_btn_secondary);
        btn.setPadding(dp(density, 10), dp(density, 7), dp(density, 10), dp(density, 7));
        btn.setMinHeight(dp(density, 34));
        return btn;
    }

    private static int dp(float density, float v) {
        return Math.round(v * density);
    }
}

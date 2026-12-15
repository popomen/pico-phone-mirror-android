package com.picomirror.ui;

import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.picomirror.app.R;

/**
 * Clean dark-glass modal for managing the localhost (127.0.0.1) AI Agent & MCP Bridge.
 */
public final class AgentBridgeDialog {
    public interface Listener {
        /**
         * Called when the user toggles the local AI Agent bridge on or off.
         * Returns true if the server is now actively running.
         */
        boolean onToggleBridge(boolean enabled);
    }

    private AgentBridgeDialog() {}

    public static void show(
            Context context,
            boolean currentlyEnabled,
            boolean currentlyRunning,
            int port,
            String authToken,
            Listener listener
    ) {
        float density = context.getResources().getDisplayMetrics().density;
        final String baseUrl = "http://127.0.0.1:" + port;
        final String mcpUrl = baseUrl + "/mcp";
        final String token = authToken == null ? "" : authToken;

        Dialog dialog = new Dialog(context, R.style.Theme_PicoMirror_Dialog);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_glass_card);
        card.setPadding(dp(density, 18), dp(density, 16), dp(density, 18), dp(density, 16));

        // Header
        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(context);
        title.setText("本地 AI Agent / MCP 操控桥");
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

        // Status pill
        TextView statusBadge = new TextView(context);
        statusBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        statusBadge.setPadding(dp(density, 11), dp(density, 5), dp(density, 11), dp(density, 5));
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        badgeLp.topMargin = dp(density, 8);
        card.addView(statusBadge, badgeLp);
        updateStatusBadge(statusBadge, currentlyRunning);

        // Main Toggle Row
        LinearLayout toggleRow = new LinearLayout(context);
        toggleRow.setOrientation(LinearLayout.HORIZONTAL);
        toggleRow.setGravity(Gravity.CENTER_VERTICAL);
        toggleRow.setBackgroundResource(R.drawable.bg_device_row);
        toggleRow.setPadding(dp(density, 12), dp(density, 10), dp(density, 12), dp(density, 10));
        LinearLayout.LayoutParams trLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        trLp.topMargin = dp(density, 10);

        LinearLayout toggleCol = new LinearLayout(context);
        toggleCol.setOrientation(LinearLayout.VERTICAL);
        TextView toggleTitle = new TextView(context);
        toggleTitle.setText("开启本地 AI 操控桥 (127.0.0.1)");
        toggleTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        toggleTitle.setTextColor(0xFFF5F8FF);
        TextView toggleSub = new TextView(context);
        toggleSub.setText("仅绑定本机回环地址，允许本机 Agent 截屏、读 UI 树、点击与读取通知");
        toggleSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        toggleSub.setTextColor(0xFF93A3BE);
        toggleCol.addView(toggleTitle);
        toggleCol.addView(toggleSub);
        LinearLayout.LayoutParams tcLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tcLp.rightMargin = dp(density, 10);
        toggleRow.addView(toggleCol, tcLp);

        Switch enableSwitch = new Switch(context);
        enableSwitch.setChecked(currentlyEnabled);
        enableSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            boolean runningNow = listener != null && listener.onToggleBridge(isChecked);
            updateStatusBadge(statusBadge, runningNow);
        });
        toggleRow.addView(enableSwitch);
        card.addView(toggleRow, trLp);

        // Endpoint info box
        LinearLayout infoBox = new LinearLayout(context);
        infoBox.setOrientation(LinearLayout.VERTICAL);
        infoBox.setBackgroundResource(R.drawable.bg_input_field);
        infoBox.setPadding(dp(density, 12), dp(density, 10), dp(density, 12), dp(density, 10));
        LinearLayout.LayoutParams ibLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ibLp.topMargin = dp(density, 10);

        infoBox.addView(makeKeyValueLine(context, density, "REST 入口", baseUrl));
        infoBox.addView(makeKeyValueLine(context, density, "MCP 入口", mcpUrl));

        // Token row with mask/show toggle
        final boolean[] tokenVisible = new boolean[]{ false };
        LinearLayout tokenRow = new LinearLayout(context);
        tokenRow.setOrientation(LinearLayout.HORIZONTAL);
        tokenRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams tkLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tkLp.topMargin = dp(density, 6);

        TextView tokenLabel = new TextView(context);
        tokenLabel.setText("Bearer Token");
        tokenLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tokenLabel.setTextColor(0xFF8D9DB8);
        LinearLayout.LayoutParams tklLp = new LinearLayout.LayoutParams(dp(density, 84), ViewGroup.LayoutParams.WRAP_CONTENT);
        tokenRow.addView(tokenLabel, tklLp);

        TextView tokenValue = new TextView(context);
        tokenValue.setText(maskToken(token));
        tokenValue.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tokenValue.setTextColor(0xFFE0F2FE);
        tokenValue.setTypeface(Typeface.MONOSPACE);
        tokenValue.setSingleLine(true);
        tokenRow.addView(tokenValue, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView revealBtn = new TextView(context);
        revealBtn.setText("显示");
        revealBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        revealBtn.setTextColor(0xFF93C5FD);
        revealBtn.setBackgroundResource(R.drawable.bg_icon_btn);
        revealBtn.setPadding(dp(density, 8), dp(density, 4), dp(density, 8), dp(density, 4));
        revealBtn.setOnClickListener(v -> {
            tokenVisible[0] = !tokenVisible[0];
            tokenValue.setText(tokenVisible[0] ? token : maskToken(token));
            revealBtn.setText(tokenVisible[0] ? "隐藏" : "显示");
        });
        tokenRow.addView(revealBtn);
        infoBox.addView(tokenRow, tkLp);
        card.addView(infoBox, ibLp);

        // Quick copy action buttons
        LinearLayout actions = new LinearLayout(context);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actLp.topMargin = dp(density, 12);

        TextView copyTokenBtn = makeBtn(context, density, "复制 Token", true);
        copyTokenBtn.setOnClickListener(v -> copyText(context, "Agent Token", token, "已复制 Bearer Token"));
        LinearLayout.LayoutParams b1Lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        b1Lp.rightMargin = dp(density, 6);
        actions.addView(copyTokenBtn, b1Lp);

        TextView copyCurlBtn = makeBtn(context, density, "复制 curl 示例", false);
        copyCurlBtn.setOnClickListener(v -> {
            String curl = "curl -sS -H \"Authorization: Bearer " + token + "\" "
                    + baseUrl + "/screen.png -o phone.png";
            copyText(context, "Agent curl", curl, "已复制 curl 截屏命令");
        });
        LinearLayout.LayoutParams b2Lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        b2Lp.rightMargin = dp(density, 6);
        actions.addView(copyCurlBtn, b2Lp);

        TextView copyMcpBtn = makeBtn(context, density, "复制 MCP URL", false);
        copyMcpBtn.setOnClickListener(v -> copyText(context, "MCP URL", mcpUrl, "已复制 MCP 端点地址"));
        actions.addView(copyMcpBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(actions, actLp);

        dialog.setContentView(card);
        Window win = dialog.getWindow();
        if (win != null) {
            int maxW = Math.min(dp(density, 440),
                    Math.round(context.getResources().getDisplayMetrics().widthPixels * 0.92f));
            win.setLayout(maxW, ViewGroup.LayoutParams.WRAP_CONTENT);
            win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        }
        dialog.show();
    }

    private static void updateStatusBadge(TextView badge, boolean running) {
        if (running) {
            badge.setText("● 运行中 · 仅本机 127.0.0.1 可访问");
            badge.setTextColor(0xFFA7F3D0);
            badge.setBackgroundResource(R.drawable.bg_pill_emerald);
        } else {
            badge.setText("○ 未启动 · 打开下方开关即可启用");
            badge.setTextColor(0xFFA6B4CC);
            badge.setBackgroundResource(R.drawable.bg_device_row);
        }
    }

    private static View makeKeyValueLine(Context ctx, float density, String key, String value) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(density, 4);
        row.setLayoutParams(lp);

        TextView k = new TextView(ctx);
        k.setText(key);
        k.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        k.setTextColor(0xFF8D9DB8);
        row.addView(k, new LinearLayout.LayoutParams(dp(density, 84), ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView v = new TextView(ctx);
        v.setText(value);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        v.setTextColor(0xFFF5F8FF);
        v.setTypeface(Typeface.MONOSPACE);
        v.setSingleLine(true);
        row.addView(v, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return row;
    }

    private static String maskToken(String token) {
        if (token == null || token.length() <= 6) return "••••••••";
        return token.substring(0, 4) + "••••••••••••" + token.substring(token.length() - 4);
    }

    private static void copyText(Context ctx, String label, String value, String toast) {
        ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, value));
            Toast.makeText(ctx, toast, Toast.LENGTH_SHORT).show();
        }
    }

    private static TextView makeBtn(Context ctx, float density, String label, boolean primary) {
        TextView btn = new TextView(ctx);
        btn.setText(label);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        btn.setTextColor(0xFFFFFFFF);
        btn.setGravity(Gravity.CENTER);
        btn.setBackgroundResource(primary ? R.drawable.bg_btn_primary : R.drawable.bg_btn_secondary);
        btn.setPadding(dp(density, 8), dp(density, 9), dp(density, 8), dp(density, 9));
        btn.setMinHeight(dp(density, 40));
        return btn;
    }

    private static int dp(float density, float v) {
        return Math.round(v * density);
    }
}

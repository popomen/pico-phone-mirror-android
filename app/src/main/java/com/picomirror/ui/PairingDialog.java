package com.picomirror.ui;

import android.app.Dialog;
import android.content.Context;
import android.net.ssl.SSLSockets;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.Switch;
import android.widget.TextView;

import com.picomirror.adb.AdbConnection;
import com.picomirror.adb.AdbKeyPair;
import com.picomirror.adb.AdbPairingClient;
import com.picomirror.adb.WifiDirectNetwork;
import com.picomirror.app.R;

import java.io.File;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.concurrent.ExecutorService;

import javax.crypto.AEADBadTagException;

/**
 * Clean obsidian-glass modal for Android 11+ Wireless Debugging pairing (_adb-tls-pairing._tcp).
 */
public final class PairingDialog {
    public interface Listener {
        /**
         * Called on main thread when wireless pairing completes.
         *
         * @param host           paired phone IP
         * @param connectPort    resolved connect port (>0 if known or switched to 5555, else -1)
         * @param peerName       friendly peer identifier if returned
         * @param switchedTo5555 true if tcpip:5555 was activated automatically
         */
        void onPairingSucceeded(String host, int connectPort, String peerName, boolean switchedTo5555);
    }

    private PairingDialog() {}

    public static void show(
            Context context,
            String initialEndpoint,
            int knownConnectPort,
            File keyDir,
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
        card.setPadding(dp(density, 18), dp(density, 16), dp(density, 18), dp(density, 16));

        // Header
        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(context);
        title.setText("无线调试配对码配对");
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

        TextView guide = new TextView(context);
        guide.setText("在手机「开发者选项 → 无线调试 → 使用配对码配对设备」中查看配对地址与 6 位配对码，全程无需电脑。");
        guide.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        guide.setTextColor(0xFF9AA9C4);
        guide.setLineSpacing(dp(density, 2), 1f);
        LinearLayout.LayoutParams guideLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        guideLp.topMargin = dp(density, 6);
        guideLp.bottomMargin = dp(density, 12);
        card.addView(guide, guideLp);

        // Endpoint input
        card.addView(fieldLabel(context, density, "IP:配对端口"));
        EditText endpointInput = makeInput(context, density, "如 192.168.1.100:37123");
        if (initialEndpoint != null && !initialEndpoint.trim().isEmpty()) {
            endpointInput.setText(initialEndpoint.trim());
        }
        card.addView(endpointInput, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 6-digit pairing code input
        card.addView(fieldLabel(context, density, "6 位配对码"));
        EditText codeInput = makeInput(context, density, "输入手机显示的 6 位数字配对码");
        codeInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        card.addView(codeInput, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Optional switch: switch to fixed port 5555 after pairing
        LinearLayout swRow = new LinearLayout(context);
        swRow.setOrientation(LinearLayout.HORIZONTAL);
        swRow.setGravity(Gravity.CENTER_VERTICAL);
        swRow.setBackgroundResource(R.drawable.bg_device_row);
        swRow.setPadding(dp(density, 12), dp(density, 10), dp(density, 12), dp(density, 10));
        LinearLayout.LayoutParams swRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        swRowLp.topMargin = dp(density, 12);

        LinearLayout swTextCol = new LinearLayout(context);
        swTextCol.setOrientation(LinearLayout.VERTICAL);
        TextView swTitle = new TextView(context);
        swTitle.setText("配对后自动切换至固定端口 5555（可选）");
        swTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        swTitle.setTextColor(0xFFF5F8FF);
        TextView swSub = new TextView(context);
        swSub.setText(knownConnectPort > 0
                ? "已发现无线调试端口 " + knownConnectPort + "，配对后可自动开启固定 5555"
                : "便于后续跨网段/重启无线调试后免重新查端口");
        swSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        swSub.setTextColor(0xFF93A3BE);
        swTextCol.addView(swTitle);
        swTextCol.addView(swSub);
        LinearLayout.LayoutParams swColLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        swColLp.rightMargin = dp(density, 8);
        swRow.addView(swTextCol, swColLp);

        Switch switch5555 = new Switch(context);
        switch5555.setChecked(knownConnectPort > 0);
        swRow.addView(switch5555);
        card.addView(swRow, swRowLp);

        // Status / Error line
        LinearLayout statusRow = new LinearLayout(context);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusRow.setVisibility(View.GONE);
        LinearLayout.LayoutParams statusRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        statusRowLp.topMargin = dp(density, 10);

        ProgressBar progress = new ProgressBar(context);
        LinearLayout.LayoutParams progLp = new LinearLayout.LayoutParams(dp(density, 18), dp(density, 18));
        progLp.rightMargin = dp(density, 8);
        statusRow.addView(progress, progLp);

        TextView statusText = new TextView(context);
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        statusText.setTextColor(0xFF93C5FD);
        statusText.setLineSpacing(dp(density, 2), 1f);
        statusRow.addView(statusText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(statusRow, statusRowLp);

        // Footer
        LinearLayout footer = new LinearLayout(context);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams footerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        footerLp.topMargin = dp(density, 14);

        TextView cancelBtn = makeBtn(context, density, "取消", false);
        cancelBtn.setOnClickListener(v -> dialog.dismiss());
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cLp.rightMargin = dp(density, 8);
        footer.addView(cancelBtn, cLp);

        TextView pairBtn = makeBtn(context, density, "开始配对", true);
        footer.addView(pairBtn);
        card.addView(footer, footerLp);

        pairBtn.setOnClickListener(v -> {
            if (Build.VERSION.SDK_INT < 33) {
                statusRow.setVisibility(View.VISIBLE);
                progress.setVisibility(View.GONE);
                statusText.setTextColor(0xFFFCA5A5);
                statusText.setText("当前头显系统低于 Android 13，不支持 TLS 配对码导出；请改用 USB-C 连线一键开启 5555。");
                return;
            }

            String rawEp = endpointInput.getText() == null ? "" : endpointInput.getText().toString().trim();
            String code = codeInput.getText() == null ? "" : codeInput.getText().toString().trim();
            int colon = rawEp.lastIndexOf(':');
            if (colon <= 0 || colon >= rawEp.length() - 1) {
                statusRow.setVisibility(View.VISIBLE);
                progress.setVisibility(View.GONE);
                statusText.setTextColor(0xFFFCA5A5);
                statusText.setText("请输入完整的 IP:配对端口（例如 192.168.1.100:37123）");
                return;
            }
            String host = rawEp.substring(0, colon).trim();
            int pairPort;
            try {
                pairPort = Integer.parseInt(rawEp.substring(colon + 1).trim());
            } catch (NumberFormatException e) {
                statusRow.setVisibility(View.VISIBLE);
                progress.setVisibility(View.GONE);
                statusText.setTextColor(0xFFFCA5A5);
                statusText.setText("配对端口格式不正确");
                return;
            }
            if (host.isEmpty() || pairPort < 1 || pairPort > 65535) {
                statusRow.setVisibility(View.VISIBLE);
                progress.setVisibility(View.GONE);
                statusText.setTextColor(0xFFFCA5A5);
                statusText.setText("请输入有效的 IP 地址和端口 (1-65535)");
                return;
            }
            if (code.length() != 6) {
                statusRow.setVisibility(View.VISIBLE);
                progress.setVisibility(View.GONE);
                statusText.setTextColor(0xFFFCA5A5);
                statusText.setText("请输入手机显示的 6 位数字配对码");
                return;
            }

            boolean wantTcpip5555 = switch5555.isChecked();
            pairBtn.setEnabled(false);
            pairBtn.setAlpha(0.55f);
            statusRow.setVisibility(View.VISIBLE);
            progress.setVisibility(View.VISIBLE);
            statusText.setTextColor(0xFF93C5FD);
            statusText.setText("正在与 " + host + ":" + pairPort + " 执行 TLS/SPAKE2 配对…");

            executor.execute(() -> {
                try {
                    if (!keyDir.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        keyDir.mkdirs();
                    }
                    AdbKeyPair keyPair = AdbKeyPair.loadOrCreate(keyDir);
                    WifiDirectNetwork.RoutePlan routePlan = WifiDirectNetwork.resolveRoutePlan(context, host);

                    AdbPairingClient.KeyingMaterialExporter exporter = (sock, label, ctx, len) -> {
                        byte[] exported = SSLSockets.exportKeyingMaterial(sock, label, ctx, len);
                        if (exported == null || exported.length != len) {
                            throw new IOException("TLS 密钥材料导出失败");
                        }
                        return exported;
                    };

                    AdbPairingClient.PairingResult result = AdbPairingClient.pair(
                            host,
                            pairPort,
                            code,
                            keyPair,
                            routePlan.primarySocketFactory,
                            exporter,
                            15000
                    );

                    int resolvedPort = knownConnectPort;
                    boolean switched5555 = false;

                    if (wantTcpip5555 && knownConnectPort > 0) {
                        mainHandler.post(() -> statusText.setText("配对成功，正在自动切换至固定端口 5555…"));
                        AdbConnection conn = null;
                        try {
                            conn = new AdbConnection(
                                    host,
                                    knownConnectPort,
                                    keyPair,
                                    null,
                                    routePlan.primarySocketFactory,
                                    routePlan.fallbackSocketFactory,
                                    routePlan.vpnActive
                            );
                            conn.connect(8000, 15000);
                            conn.enableTcpip(5555, 5000);
                            resolvedPort = 5555;
                            switched5555 = true;
                        } catch (Throwable ignored) {
                            // Pairing already succeeded; fall back gracefully to discovered connect port
                        } finally {
                            if (conn != null) {
                                try {
                                    conn.close();
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                    }

                    final int finalPort = resolvedPort;
                    final boolean finalSwitched = switched5555;
                    final String peerName = result != null && result.peerGuid != null ? result.peerGuid : "";

                    mainHandler.post(() -> {
                        if (dialog.isShowing()) {
                            dialog.dismiss();
                        }
                        if (listener != null) {
                            listener.onPairingSucceeded(host, finalPort, peerName, finalSwitched);
                        }
                    });
                } catch (Throwable t) {
                    String friendly = formatPairingError(t);
                    mainHandler.post(() -> {
                        if (!dialog.isShowing()) return;
                        pairBtn.setEnabled(true);
                        pairBtn.setAlpha(1f);
                        progress.setVisibility(View.GONE);
                        statusText.setTextColor(0xFFFCA5A5);
                        statusText.setText(friendly);
                    });
                }
            });
        });

        dialog.setContentView(card);
        Window win = dialog.getWindow();
        if (win != null) {
            int maxW = Math.min(dp(density, 420),
                    Math.round(context.getResources().getDisplayMetrics().widthPixels * 0.92f));
            win.setLayout(maxW, ViewGroup.LayoutParams.WRAP_CONTENT);
            win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN);
        }
        dialog.show();
    }

    private static String formatPairingError(Throwable t) {
        if (t instanceof AEADBadTagException || t instanceof GeneralSecurityException) {
            return "配对码校验失败或已过期，请在手机重新打开「使用配对码配对设备」获取最新 6 位码和端口";
        }
        String msg = t.getMessage() == null ? "" : t.getMessage();
        String lower = msg.toLowerCase();
        if (lower.contains("refused") || lower.contains("reset") || lower.contains("eof") || lower.contains("closed")) {
            return "配对端口已关闭或配对码已过期，请保持手机配对码弹窗打开后重试";
        }
        if (lower.contains("timeout") || lower.contains("timed out")) {
            return "连接超时：请确认头显与手机处于同一 Wi-Fi 局域网（或已关闭 VPN 拦截）";
        }
        return "配对失败：" + (msg.isEmpty() ? t.getClass().getSimpleName() : msg);
    }

    private static TextView fieldLabel(Context ctx, float density, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tv.setTextColor(0xFFB4C2DA);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(density, 8);
        lp.bottomMargin = dp(density, 4);
        tv.setLayoutParams(lp);
        return tv;
    }

    private static EditText makeInput(Context ctx, float density, String hint) {
        EditText et = new EditText(ctx);
        et.setHint(hint);
        et.setHintTextColor(0x8894A3BC);
        et.setTextColor(0xFFF5F8FF);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        et.setSingleLine(true);
        et.setBackgroundResource(R.drawable.bg_input_field);
        et.setPadding(dp(density, 13), dp(density, 10), dp(density, 13), dp(density, 10));
        et.setMinHeight(dp(density, 44));
        return et;
    }

    private static TextView makeBtn(Context ctx, float density, String label, boolean primary) {
        TextView btn = new TextView(ctx);
        btn.setText(label);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        btn.setTextColor(0xFFFFFFFF);
        btn.setGravity(Gravity.CENTER);
        btn.setBackgroundResource(primary ? R.drawable.bg_btn_primary : R.drawable.bg_btn_secondary);
        btn.setPadding(dp(density, 16), dp(density, 10), dp(density, 16), dp(density, 10));
        btn.setMinHeight(dp(density, 42));
        return btn;
    }

    private static int dp(float density, float v) {
        return Math.round(v * density);
    }
}

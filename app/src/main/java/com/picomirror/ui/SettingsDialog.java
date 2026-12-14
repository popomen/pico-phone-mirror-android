package com.picomirror.ui;

import android.app.Dialog;
import android.content.Context;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import com.picomirror.app.R;
import com.picomirror.storage.MirrorSettings;

import java.util.ArrayList;
import java.util.List;

/**
 * Spatial obsidian settings modal built purely with Android Framework Views.
 */
public final class SettingsDialog {
    public interface Listener {
        void onSettingsSaved(MirrorSettings newSettings, boolean reconnectRequested);
    }

    private SettingsDialog() {}

    public static void show(
            Context context,
            MirrorSettings current,
            boolean isSessionActive,
            Listener listener
    ) {
        MirrorSettings draft = current == null ? new MirrorSettings() : current.copy();
        float density = context.getResources().getDisplayMetrics().density;

        Dialog dialog = new Dialog(context, R.style.Theme_PicoMirror_Dialog);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_glass_card);
        int pad = dp(density, 18);
        card.setPadding(pad, dp(density, 16), pad, dp(density, 14));

        // Header
        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(context);
        title.setText("画质与空间操控设置");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
        title.setTextColor(0xFFF5F8FF);
        title.setPaintFlags(title.getPaintFlags() | android.graphics.Paint.FAKE_BOLD_TEXT_FLAG);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        header.addView(title, titleLp);

        TextView closeBtn = new TextView(context);
        closeBtn.setText("✕");
        closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        closeBtn.setTextColor(0xFFB8C4DC);
        closeBtn.setGravity(Gravity.CENTER);
        closeBtn.setBackgroundResource(R.drawable.bg_icon_btn);
        closeBtn.setOnClickListener(v -> dialog.dismiss());
        header.addView(closeBtn, new LinearLayout.LayoutParams(dp(density, 40), dp(density, 40)));
        card.addView(header);

        // Scrollable Body
        ScrollView scroll = new ScrollView(context);
        LinearLayout body = new LinearLayout(context);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(0, dp(density, 10), 0, dp(density, 8));
        scroll.addView(body, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Video resolution
        body.addView(sectionTitle(context, density, "分辨率预设"));
        SegmentedGroup resGroup = new SegmentedGroup(context, density);
        resGroup.addOption("720p", 720);
        resGroup.addOption("1080p", 1080);
        resGroup.addOption("1280p", 1280);
        resGroup.addOption("1600p", 1600);
        resGroup.setSelectedValue(draft.maxSize);
        resGroup.setOnSelected(v -> draft.maxSize = (Integer) v);
        body.addView(resGroup.view);

        // FPS
        body.addView(sectionTitle(context, density, "目标帧率 (FPS)"));
        SegmentedGroup fpsGroup = new SegmentedGroup(context, density);
        fpsGroup.addOption("30", 30);
        fpsGroup.addOption("60", 60);
        fpsGroup.addOption("90", 90);
        fpsGroup.addOption("120", 120);
        fpsGroup.setSelectedValue(draft.maxFps);
        fpsGroup.setOnSelected(v -> draft.maxFps = (Integer) v);
        body.addView(fpsGroup.view);

        // Bitrate slider
        TextView bitrateValue = new TextView(context);
        bitrateValue.setText(draft.bitRateMbps + " Mbps");
        bitrateValue.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        bitrateValue.setTextColor(0xFF93C5FD);
        body.addView(rangeHeader(context, density, "视频码率", bitrateValue));
        SeekBar bitrateSeek = new SeekBar(context);
        bitrateSeek.setMax(18); // 2..20
        bitrateSeek.setProgress(Math.max(0, draft.bitRateMbps - 2));
        bitrateSeek.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                draft.bitRateMbps = progress + 2;
                bitrateValue.setText(draft.bitRateMbps + " Mbps");
            }
        });
        body.addView(bitrateSeek);

        // Video codec
        body.addView(sectionTitle(context, density, "视频编码"));
        SegmentedGroup vCodecGroup = new SegmentedGroup(context, density);
        vCodecGroup.addOption("H.264 兼容性最佳", "h264");
        vCodecGroup.addOption("H.265 省带宽", "h265");
        vCodecGroup.setSelectedValue(draft.videoCodec);
        vCodecGroup.setOnSelected(v -> draft.videoCodec = (String) v);
        body.addView(vCodecGroup.view);

        // Audio toggle + codec
        Switch swAudio = addSwitchRow(context, density, body,
                "传输手机音频", "低延迟同步手机媒体声音至 PICO", draft.audio,
                val -> draft.audio = val);

        body.addView(sectionTitle(context, density, "音频编码模式"));
        SegmentedGroup aCodecGroup = new SegmentedGroup(context, density);
        aCodecGroup.addOption("Opus 低延迟", "opus");
        aCodecGroup.addOption("RAW PCM", "raw");
        aCodecGroup.setSelectedValue(draft.audioCodec);
        aCodecGroup.setOnSelected(v -> draft.audioCodec = (String) v);
        body.addView(aCodecGroup.view);

        // Power & Lock-screen toggles
        Switch swStayAwake = addSwitchRow(context, density, body,
                "充电时保持不锁屏 (stay_awake)", "镜像连接期间充电时不自动息屏锁屏", draft.stayAwake,
                val -> draft.stayAwake = val);

        Switch swTurnScreenOff = addSwitchRow(context, density, body,
                "镜像时关闭手机物理屏幕", "类 MacBook iPhone 镜像：省电且保护隐私", draft.turnScreenOff,
                val -> draft.turnScreenOff = val);

        Switch swAutoPattern = addSwitchRow(context, density, body,
                "锁屏自动显示九宫格解锁辅助", "适配 Android 16 防截屏锁屏黑屏，自动对齐点阵", draft.autoShowPatternGuide,
                val -> draft.autoShowPatternGuide = val);

        // VR Anti-Jitter
        Switch swAntiJitter = addSwitchRow(context, density, body,
                "VR 射线防抖动点击", "过滤 PICO 手柄射线与手势捏合微小抖动", draft.antiJitter,
                val -> draft.antiJitter = val);

        TextView dzValue = new TextView(context);
        dzValue.setText(draft.tapDeadzoneDp + " dp");
        dzValue.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        dzValue.setTextColor(0xFF93C5FD);
        body.addView(rangeHeader(context, density, "防抖死区半径", dzValue));
        SeekBar dzSeek = new SeekBar(context);
        dzSeek.setMax(14);
        dzSeek.setProgress(draft.tapDeadzoneDp);
        dzSeek.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                draft.tapDeadzoneDp = progress;
                dzValue.setText(draft.tapDeadzoneDp + " dp");
            }
        });
        body.addView(dzSeek);

        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        card.addView(scroll, scrollLp);

        // Footer buttons
        LinearLayout footer = new LinearLayout(context);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams footerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        footerLp.topMargin = dp(density, 12);

        TextView resetBtn = makeActionBtn(context, density, "恢复默认", false);
        resetBtn.setOnClickListener(v -> {
            MirrorSettings def = new MirrorSettings();
            draft.maxSize = def.maxSize;
            draft.maxFps = def.maxFps;
            draft.bitRateMbps = def.bitRateMbps;
            draft.videoCodec = def.videoCodec;
            draft.audio = def.audio;
            draft.audioCodec = def.audioCodec;
            draft.stayAwake = def.stayAwake;
            draft.turnScreenOff = def.turnScreenOff;
            draft.antiJitter = def.antiJitter;
            draft.tapDeadzoneDp = def.tapDeadzoneDp;
            draft.autoShowPatternGuide = def.autoShowPatternGuide;

            resGroup.setSelectedValue(draft.maxSize);
            fpsGroup.setSelectedValue(draft.maxFps);
            bitrateSeek.setProgress(draft.bitRateMbps - 2);
            vCodecGroup.setSelectedValue(draft.videoCodec);
            swAudio.setChecked(draft.audio);
            aCodecGroup.setSelectedValue(draft.audioCodec);
            swStayAwake.setChecked(draft.stayAwake);
            swTurnScreenOff.setChecked(draft.turnScreenOff);
            swAutoPattern.setChecked(draft.autoShowPatternGuide);
            swAntiJitter.setChecked(draft.antiJitter);
            dzSeek.setProgress(draft.tapDeadzoneDp);
        });
        footer.addView(resetBtn);

        View spacer = new View(context);
        footer.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        TextView saveBtn = makeActionBtn(context, density, isSessionActive ? "保存并生效" : "保存设置", true);
        saveBtn.setOnClickListener(v -> {
            boolean streamChanged = isSessionActive && current != null && (
                    draft.maxSize != current.maxSize
                            || draft.maxFps != current.maxFps
                            || draft.bitRateMbps != current.bitRateMbps
                            || !draft.videoCodec.equals(current.videoCodec)
                            || draft.audio != current.audio
                            || !draft.audioCodec.equals(current.audioCodec)
                            || draft.stayAwake != current.stayAwake
            );
            dialog.dismiss();
            if (listener != null) {
                listener.onSettingsSaved(draft, streamChanged);
            }
        });
        footer.addView(saveBtn);

        card.addView(footer, footerLp);

        dialog.setContentView(card);
        Window win = dialog.getWindow();
        if (win != null) {
            int maxW = Math.min(dp(density, 420),
                    Math.round(context.getResources().getDisplayMetrics().widthPixels * 0.92f));
            int maxH = Math.round(context.getResources().getDisplayMetrics().heightPixels * 0.84f);
            win.setLayout(maxW, maxH);
            win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        }
        dialog.show();
    }

    private static TextView sectionTitle(Context ctx, float density, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tv.setTextColor(0xFFB0BDD6);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(density, 12);
        lp.bottomMargin = dp(density, 6);
        tv.setLayoutParams(lp);
        return tv;
    }

    private static LinearLayout rangeHeader(Context ctx, float density, String label, TextView valueView) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(density, 12);
        lp.bottomMargin = dp(density, 4);
        row.setLayoutParams(lp);

        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        tv.setTextColor(0xFFE6EEFF);
        row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(valueView);
        return row;
    }

    private interface BoolConsumer {
        void accept(boolean value);
    }

    private static Switch addSwitchRow(
            Context ctx,
            float density,
            LinearLayout parent,
            String title,
            String subtitle,
            boolean checked,
            BoolConsumer onChange
    ) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackgroundResource(R.drawable.bg_device_row);
        int p = dp(density, 12);
        row.setPadding(p, dp(density, 10), p, dp(density, 10));
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(density, 10);

        LinearLayout textCol = new LinearLayout(ctx);
        textCol.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(ctx);
        t.setText(title);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        t.setTextColor(0xFFF5F8FF);
        TextView sub = new TextView(ctx);
        sub.setText(subtitle);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        sub.setTextColor(0xFF93A2BC);
        textCol.addView(t);
        textCol.addView(sub);

        LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        colLp.rightMargin = dp(density, 10);
        row.addView(textCol, colLp);

        Switch sw = new Switch(ctx);
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener((buttonView, isChecked) -> onChange.accept(isChecked));
        row.addView(sw);

        parent.addView(row, rowLp);
        return sw;
    }

    private static TextView makeActionBtn(Context ctx, float density, String label, boolean primary) {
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

    private abstract static class SimpleSeekListener implements SeekBar.OnSeekBarChangeListener {
        @Override
        public void onStartTrackingTouch(SeekBar seekBar) {}

        @Override
        public void onStopTrackingTouch(SeekBar seekBar) {}
    }

    private static final class SegmentedGroup {
        interface OnSelected {
            void onSelected(Object value);
        }

        final LinearLayout view;
        private final List<TextView> buttons = new ArrayList<>();
        private final List<Object> values = new ArrayList<>();
        private OnSelected listener;
        private final float density;

        SegmentedGroup(Context ctx, float density) {
            this.density = density;
            this.view = new LinearLayout(ctx);
            this.view.setOrientation(LinearLayout.HORIZONTAL);
            this.view.setBackgroundResource(R.drawable.bg_input_field);
            int p = dp(density, 4);
            this.view.setPadding(p, p, p, p);
        }

        void addOption(String label, Object value) {
            TextView btn = new TextView(view.getContext());
            btn.setText(label);
            btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            btn.setGravity(Gravity.CENTER);
            btn.setMinHeight(dp(density, 36));
            btn.setPadding(dp(density, 6), dp(density, 6), dp(density, 6), dp(density, 6));
            btn.setOnClickListener(v -> {
                setSelectedValue(value);
                if (listener != null) listener.onSelected(value);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.leftMargin = dp(density, 2);
            lp.rightMargin = dp(density, 2);
            view.addView(btn, lp);
            buttons.add(btn);
            values.add(value);
        }

        void setOnSelected(OnSelected listener) {
            this.listener = listener;
        }

        void setSelectedValue(Object selected) {
            for (int i = 0; i < buttons.size(); i++) {
                boolean match = values.get(i).equals(selected);
                TextView btn = buttons.get(i);
                btn.setBackgroundResource(match ? R.drawable.bg_icon_btn_active : R.drawable.bg_icon_btn);
                btn.setTextColor(match ? 0xFFFFFFFF : 0xFFA6B4CC);
            }
        }
    }
}

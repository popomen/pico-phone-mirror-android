package com.picomirror.ui;

import android.content.Context;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.picomirror.app.R;

/**
 * Floating native Chinese / Emoji IME Input Bar.
 * Lets PICO Space Pro users type Chinese sentences with the PICO virtual keyboard or Bluetooth IME
 * and inject them directly into the mirrored phone via ScrcpyClient.sendText().
 */
public final class ImeBarController {
    public interface Listener {
        void onSendText(String text, boolean sendEnterAfter);
        void onVoiceInputRequested();
        void onVisibilityChanged(boolean visible);
    }

    private final Context context;
    private final LinearLayout barView;
    private final EditText editText;
    private final Listener listener;

    public ImeBarController(Context context, Listener listener) {
        this.context = context;
        this.listener = listener;
        float density = context.getResources().getDisplayMetrics().density;

        this.barView = new LinearLayout(context);
        this.barView.setOrientation(LinearLayout.HORIZONTAL);
        this.barView.setGravity(Gravity.CENTER_VERTICAL);
        this.barView.setBackgroundResource(R.drawable.bg_floating_bar);
        int padH = dp(density, 10);
        int padV = dp(density, 7);
        this.barView.setPadding(padH, padV, padH, padV);
        this.barView.setVisibility(View.GONE);

        this.editText = new EditText(context);
        this.editText.setHint(R.string.ime_hint);
        this.editText.setHintTextColor(0x8894A3BC);
        this.editText.setTextColor(0xFFF5F8FF);
        this.editText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        this.editText.setSingleLine(true);
        this.editText.setImeOptions(EditorInfo.IME_ACTION_SEND);
        this.editText.setBackgroundResource(R.drawable.bg_input_field);
        this.editText.setPadding(dp(density, 12), dp(density, 8), dp(density, 12), dp(density, 8));
        this.editText.setMinHeight(dp(density, 42));

        this.editText.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    && event.getAction() == KeyEvent.ACTION_DOWN)) {
                submit(false);
                return true;
            }
            return false;
        });

        LinearLayout.LayoutParams editLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        editLp.rightMargin = dp(density, 6);
        this.barView.addView(editText, editLp);

        ImageButton micBtn = new ImageButton(context);
        micBtn.setImageResource(R.drawable.ic_mic);
        micBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        micBtn.setBackgroundResource(R.drawable.bg_icon_btn);
        micBtn.setPadding(dp(density, 8), dp(density, 8), dp(density, 8), dp(density, 8));
        micBtn.setContentDescription(context.getString(R.string.ime_voice_desc));
        micBtn.setOnClickListener(v -> {
            if (listener != null) {
                listener.onVoiceInputRequested();
            }
        });
        LinearLayout.LayoutParams micLp = new LinearLayout.LayoutParams(dp(density, 40), dp(density, 40));
        micLp.rightMargin = dp(density, 6);
        this.barView.addView(micBtn, micLp);

        TextView sendBtn = new TextView(context);
        sendBtn.setText(R.string.ime_send);
        sendBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        sendBtn.setTextColor(0xFFFFFFFF);
        sendBtn.setGravity(Gravity.CENTER);
        sendBtn.setBackgroundResource(R.drawable.bg_btn_primary);
        sendBtn.setPadding(dp(density, 14), dp(density, 9), dp(density, 14), dp(density, 9));
        sendBtn.setMinHeight(dp(density, 42));
        sendBtn.setOnClickListener(v -> submit(false));
        LinearLayout.LayoutParams sendLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sendLp.rightMargin = dp(density, 6);
        this.barView.addView(sendBtn, sendLp);

        TextView sendEnterBtn = new TextView(context);
        sendEnterBtn.setText("回车");
        sendEnterBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        sendEnterBtn.setTextColor(0xFFDCE8FF);
        sendEnterBtn.setGravity(Gravity.CENTER);
        sendEnterBtn.setBackgroundResource(R.drawable.bg_btn_secondary);
        sendEnterBtn.setPadding(dp(density, 10), dp(density, 9), dp(density, 10), dp(density, 9));
        sendEnterBtn.setMinHeight(dp(density, 42));
        sendEnterBtn.setOnClickListener(v -> submit(true));
        LinearLayout.LayoutParams enterLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        enterLp.rightMargin = dp(density, 4);
        this.barView.addView(sendEnterBtn, enterLp);

        ImageButton closeBtn = new ImageButton(context);
        closeBtn.setImageResource(R.drawable.ic_close);
        closeBtn.setBackgroundResource(R.drawable.bg_icon_btn);
        closeBtn.setContentDescription("收起中文输入栏");
        closeBtn.setOnClickListener(v -> hide());
        this.barView.addView(closeBtn, new LinearLayout.LayoutParams(dp(density, 40), dp(density, 40)));
    }

    public View getView() {
        return barView;
    }

    public boolean isVisible() {
        return barView.getVisibility() == View.VISIBLE;
    }

    public void show() {
        if (!isVisible()) {
            barView.setVisibility(View.VISIBLE);
            if (listener != null) listener.onVisibilityChanged(true);
        }
        editText.requestFocus();
        editText.post(() -> {
            InputMethodManager imm = (InputMethodManager) context.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.showSoftInput(editText, InputMethodManager.SHOW_IMPLICIT);
            }
        });
    }

    public void hide() {
        if (!isVisible()) return;
        InputMethodManager imm = (InputMethodManager) context.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.hideSoftInputFromWindow(editText.getWindowToken(), 0);
        }
        editText.clearFocus();
        barView.setVisibility(View.GONE);
        if (listener != null) listener.onVisibilityChanged(false);
    }

    public void setDraftText(String text) {
        String value = text == null ? "" : text;
        editText.setText(value);
        editText.setSelection(value.length());
    }

    public void toggle() {
        if (isVisible()) hide();
        else show();
    }

    private void submit(boolean sendEnterAfter) {
        String text = editText.getText() == null ? "" : editText.getText().toString();
        if (text.isEmpty() && !sendEnterAfter) return;
        if (listener != null) {
            listener.onSendText(text, sendEnterAfter);
        }
        editText.setText("");
        editText.requestFocus();
    }

    private static int dp(float density, float v) {
        return Math.round(v * density);
    }
}

package com.picomirror.ui;

import android.app.Dialog;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.MimeTypeMap;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.picomirror.adb.AdbSyncClient;
import com.picomirror.app.R;
import com.picomirror.scrcpy.ScrcpyClient;

import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;

/**
 * Bidirectional phone file & album browser modal.
 * Supports browsing /sdcard/DCIM/Camera, /sdcard/Pictures/Screenshots, /sdcard/Download,
 * pulling files directly into PICO MediaStore, and uploading local files to the phone.
 */
public final class RemoteFileBrowserDialog {
    public interface Listener {
        void onUploadFileRequested();
    }

    private static final String DIR_CAMERA = "/sdcard/DCIM/Camera";
    private static final String DIR_SCREENSHOTS = "/sdcard/Pictures/Screenshots";
    private static final String DIR_DOWNLOAD = "/sdcard/Download";

    private RemoteFileBrowserDialog() {}

    public static void show(
            Context context,
            ScrcpyClient client,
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
        title.setText("手机文件与相册");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
        title.setTextColor(0xFFF5F8FF);
        title.setPaintFlags(title.getPaintFlags() | android.graphics.Paint.FAKE_BOLD_TEXT_FLAG);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView uploadBtn = makeCompactBtn(context, density, "上传文件", true);
        uploadBtn.setOnClickListener(v -> {
            dialog.dismiss();
            if (listener != null) listener.onUploadFileRequested();
        });
        LinearLayout.LayoutParams upLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        upLp.rightMargin = dp(density, 8);
        header.addView(uploadBtn, upLp);

        TextView closeBtn = new TextView(context);
        closeBtn.setText("✕");
        closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        closeBtn.setTextColor(0xFFB8C4DC);
        closeBtn.setGravity(Gravity.CENTER);
        closeBtn.setBackgroundResource(R.drawable.bg_icon_btn);
        closeBtn.setOnClickListener(v -> dialog.dismiss());
        header.addView(closeBtn, new LinearLayout.LayoutParams(dp(density, 38), dp(density, 38)));
        card.addView(header);

        // 3 quick directory tabs
        LinearLayout tabBar = new LinearLayout(context);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setBackgroundResource(R.drawable.bg_input_field);
        int tabPad = dp(density, 4);
        tabBar.setPadding(tabPad, tabPad, tabPad, tabPad);
        LinearLayout.LayoutParams tabBarLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tabBarLp.topMargin = dp(density, 10);

        TextView tabCamera = makeTab(context, density, "相册");
        TextView tabShots = makeTab(context, density, "截图");
        TextView tabDownload = makeTab(context, density, "下载");
        LinearLayout.LayoutParams tabLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tabLp.leftMargin = dp(density, 2);
        tabLp.rightMargin = dp(density, 2);
        tabBar.addView(tabCamera, tabLp);
        tabBar.addView(tabShots, tabLp);
        tabBar.addView(tabDownload, tabLp);
        card.addView(tabBar, tabBarLp);

        // Path & Up row
        LinearLayout navRow = new LinearLayout(context);
        navRow.setOrientation(LinearLayout.HORIZONTAL);
        navRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams navLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        navLp.topMargin = dp(density, 8);
        navLp.bottomMargin = dp(density, 6);

        TextView upBtn = makeCompactBtn(context, density, "↑ 上级", false);
        LinearLayout.LayoutParams upDirLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        upDirLp.rightMargin = dp(density, 8);
        navRow.addView(upBtn, upDirLp);

        TextView pathText = new TextView(context);
        pathText.setText(DIR_CAMERA);
        pathText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        pathText.setTextColor(0xFFA8B8D4);
        pathText.setSingleLine(true);
        pathText.setEllipsize(TextUtils.TruncateAt.START);
        navRow.addView(pathText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(navRow, navLp);

        // Status / transfer feedback bar
        LinearLayout statusBanner = new LinearLayout(context);
        statusBanner.setOrientation(LinearLayout.HORIZONTAL);
        statusBanner.setGravity(Gravity.CENTER_VERTICAL);
        statusBanner.setBackgroundResource(R.drawable.bg_device_row);
        statusBanner.setPadding(dp(density, 10), dp(density, 8), dp(density, 10), dp(density, 8));
        statusBanner.setVisibility(View.GONE);
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sbLp.bottomMargin = dp(density, 6);

        ProgressBar transferSpinner = new ProgressBar(context);
        LinearLayout.LayoutParams tsLp = new LinearLayout.LayoutParams(dp(density, 16), dp(density, 16));
        tsLp.rightMargin = dp(density, 8);
        statusBanner.addView(transferSpinner, tsLp);

        TextView transferText = new TextView(context);
        transferText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        transferText.setTextColor(0xFF93C5FD);
        transferText.setSingleLine(true);
        transferText.setEllipsize(TextUtils.TruncateAt.END);
        statusBanner.addView(transferText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(statusBanner, sbLp);

        // File list scroll
        ScrollView scroll = new ScrollView(context);
        LinearLayout listContainer = new LinearLayout(context);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(listContainer, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        final String[] currentDir = new String[]{ DIR_CAMERA };
        final boolean[] downloading = new boolean[]{ false };

        final Runnable updateTabs = () -> {
            styleTab(tabCamera, currentDir[0].startsWith(DIR_CAMERA));
            styleTab(tabShots, currentDir[0].startsWith(DIR_SCREENSHOTS));
            styleTab(tabDownload, currentDir[0].startsWith(DIR_DOWNLOAD));
        };

        final StringCallback[] loadDirRef = new StringCallback[1];
        loadDirRef[0] = dir -> {
            String normalized = normalizePath(dir);
            currentDir[0] = normalized;
            pathText.setText(normalized);
            updateTabs.run();
            listContainer.removeAllViews();

            TextView loading = new TextView(context);
            loading.setText("正在读取目录…");
            loading.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            loading.setTextColor(0xFF93A3BE);
            loading.setGravity(Gravity.CENTER);
            loading.setPadding(dp(density, 12), dp(density, 22), dp(density, 12), dp(density, 22));
            listContainer.addView(loading);

            executor.execute(() -> {
                try {
                    List<AdbSyncClient.RemoteFile> files = client.listRemoteFiles(normalized);
                    mainHandler.post(() -> {
                        if (!dialog.isShowing() || !normalized.equals(currentDir[0])) return;
                        listContainer.removeAllViews();
                        if (files == null || files.isEmpty()) {
                            TextView empty = new TextView(context);
                            empty.setText("该目录为空或暂无可访问文件");
                            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
                            empty.setTextColor(0xFF8B9AB6);
                            empty.setGravity(Gravity.CENTER);
                            empty.setPadding(dp(density, 12), dp(density, 24), dp(density, 12), dp(density, 24));
                            listContainer.addView(empty);
                            return;
                        }
                        for (AdbSyncClient.RemoteFile file : files) {
                            listContainer.addView(buildFileRow(
                                    context, density, file,
                                    () -> {
                                        if (file.isDirectory) {
                                            loadDirRef[0].call(file.fullPath);
                                        } else {
                                            if (downloading[0]) {
                                                Toast.makeText(context, "已有文件正在下载，请稍候…", Toast.LENGTH_SHORT).show();
                                                return;
                                            }
                                            downloading[0] = true;
                                            statusBanner.setVisibility(View.VISIBLE);
                                            transferSpinner.setVisibility(View.VISIBLE);
                                            transferText.setTextColor(0xFF93C5FD);
                                            transferText.setText("正在保存到本机：" + file.name);
                                            pullFileToMediaStore(
                                                    context, client, executor, mainHandler,
                                                    file,
                                                    progressMsg -> {
                                                        if (dialog.isShowing()) {
                                                            transferText.setText(progressMsg);
                                                        }
                                                    },
                                                    (ok, resultMsg) -> {
                                                        downloading[0] = false;
                                                        if (dialog.isShowing()) {
                                                            transferSpinner.setVisibility(View.GONE);
                                                            transferText.setTextColor(ok ? 0xFF6EE7B7 : 0xFFFCA5A5);
                                                            transferText.setText(resultMsg);
                                                        }
                                                        Toast.makeText(context, resultMsg, Toast.LENGTH_SHORT).show();
                                                    }
                                            );
                                        }
                                    }
                            ));
                        }
                    });
                } catch (Throwable t) {
                    mainHandler.post(() -> {
                        if (!dialog.isShowing()) return;
                        listContainer.removeAllViews();
                        TextView err = new TextView(context);
                        err.setText("读取目录失败：" + (t.getMessage() != null ? t.getMessage() : "目录不存在或无权限"));
                        err.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
                        err.setTextColor(0xFFFCA5A5);
                        err.setGravity(Gravity.CENTER);
                        err.setPadding(dp(density, 12), dp(density, 22), dp(density, 12), dp(density, 22));
                        listContainer.addView(err);
                    });
                }
            });
        };

        tabCamera.setOnClickListener(v -> loadDirRef[0].call(DIR_CAMERA));
        tabShots.setOnClickListener(v -> loadDirRef[0].call(DIR_SCREENSHOTS));
        tabDownload.setOnClickListener(v -> loadDirRef[0].call(DIR_DOWNLOAD));
        upBtn.setOnClickListener(v -> {
            String cur = currentDir[0];
            if ("/sdcard".equals(cur) || "/".equals(cur)) {
                loadDirRef[0].call("/sdcard");
                return;
            }
            int slash = cur.lastIndexOf('/');
            String parent = slash > 0 ? cur.substring(0, slash) : "/sdcard";
            if (!parent.startsWith("/sdcard")) parent = "/sdcard";
            loadDirRef[0].call(parent);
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
        loadDirRef[0].call(DIR_CAMERA);
    }

    private interface StringCallback {
        void call(String value);
    }

    private interface PullDoneCallback {
        void onDone(boolean ok, String message);
    }

    private static void pullFileToMediaStore(
            Context context,
            ScrcpyClient client,
            ExecutorService executor,
            Handler mainHandler,
            AdbSyncClient.RemoteFile file,
            java.util.function.Consumer<String> onProgress,
            PullDoneCallback onDone
    ) {
        executor.execute(() -> {
            ContentResolver resolver = context.getContentResolver();
            Uri insertedUri = null;
            try {
                String name = file.name == null || file.name.isEmpty() ? "remote_file.bin" : file.name;
                String ext = getExtension(name);
                String mime = guessMimeType(ext);
                boolean isImage = isImageExt(ext);
                boolean isVideo = isVideoExt(ext);

                Uri collection;
                String relDir;
                if (isImage) {
                    collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
                    relDir = Environment.DIRECTORY_PICTURES + "/PicoPhoneMirror";
                } else if (isVideo) {
                    collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
                    relDir = Environment.DIRECTORY_MOVIES + "/PicoPhoneMirror";
                } else {
                    collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
                    relDir = Environment.DIRECTORY_DOWNLOADS + "/PicoPhoneMirror";
                }

                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                values.put(MediaStore.MediaColumns.RELATIVE_PATH, relDir);
                values.put(MediaStore.MediaColumns.IS_PENDING, 1);

                insertedUri = resolver.insert(collection, values);
                if (insertedUri == null) {
                    throw new IllegalStateException("无法创建本机保存条目");
                }

                final long[] lastUpdateMs = new long[]{ 0L };
                long received;
                try (OutputStream out = resolver.openOutputStream(insertedUri)) {
                    if (out == null) throw new IllegalStateException("无法打开本机文件输出流");
                    received = client.pullRemoteFile(file.fullPath, out, (bytes, total) -> {
                        long now = System.currentTimeMillis();
                        if (now - lastUpdateMs[0] >= 200L) {
                            lastUpdateMs[0] = now;
                            String label = "正在保存 " + name + " (" + formatSize(bytes) + ")";
                            mainHandler.post(() -> onProgress.accept(label));
                        }
                    });
                }

                ContentValues doneValues = new ContentValues();
                doneValues.put(MediaStore.MediaColumns.IS_PENDING, 0);
                resolver.update(insertedUri, doneValues, null, null);

                String savedMsg = "已保存至 " + relDir + "/" + name + " (" + formatSize(received) + ")";
                mainHandler.post(() -> onDone.onDone(true, savedMsg));
            } catch (Throwable t) {
                if (insertedUri != null) {
                    try {
                        resolver.delete(insertedUri, null, null);
                    } catch (Throwable ignored) {
                    }
                }
                String errMsg = "拉取文件失败：" + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
                mainHandler.post(() -> onDone.onDone(false, errMsg));
            }
        });
    }

    private static View buildFileRow(
            Context ctx,
            float density,
            AdbSyncClient.RemoteFile file,
            Runnable onClick
    ) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackgroundResource(R.drawable.bg_device_row);
        row.setPadding(dp(density, 11), dp(density, 9), dp(density, 11), dp(density, 9));
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.bottomMargin = dp(density, 6);
        row.setLayoutParams(rowLp);
        row.setOnClickListener(v -> onClick.run());

        TextView badge = new TextView(ctx);
        badge.setText(file.isDirectory ? "目录" : fileTypeBadge(file.name));
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        badge.setTextColor(file.isDirectory ? 0xFFFDE68A : 0xFF93C5FD);
        badge.setGravity(Gravity.CENTER);
        badge.setBackgroundResource(R.drawable.bg_input_field);
        badge.setPadding(dp(density, 7), dp(density, 4), dp(density, 7), dp(density, 4));
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                dp(density, 44), ViewGroup.LayoutParams.WRAP_CONTENT);
        badgeLp.rightMargin = dp(density, 9);
        row.addView(badge, badgeLp);

        LinearLayout info = new LinearLayout(ctx);
        info.setOrientation(LinearLayout.VERTICAL);
        TextView nameTv = new TextView(ctx);
        nameTv.setText(file.name);
        nameTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        nameTv.setTextColor(0xFFF6F9FF);
        nameTv.setSingleLine(true);
        nameTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);

        TextView metaTv = new TextView(ctx);
        String dateStr = file.mtime > 0
                ? new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date(file.mtime * 1000L))
                : "";
        String meta = file.isDirectory
                ? (dateStr.isEmpty() ? "文件夹 · 点击进入" : "文件夹 · " + dateStr)
                : (formatSize(file.size) + (dateStr.isEmpty() ? "" : " · " + dateStr));
        metaTv.setText(meta);
        metaTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        metaTv.setTextColor(0xFF8C9CB8);
        metaTv.setSingleLine(true);

        info.addView(nameTv);
        info.addView(metaTv);
        row.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView action = new TextView(ctx);
        action.setText(file.isDirectory ? "打开 ›" : "保存");
        action.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        action.setTextColor(file.isDirectory ? 0xFFB8C4DC : 0xFF93C5FD);
        action.setPadding(dp(density, 8), dp(density, 4), dp(density, 2), dp(density, 4));
        row.addView(action);

        return row;
    }

    private static String normalizePath(String path) {
        if (path == null || path.trim().isEmpty()) return "/sdcard";
        String p = path.trim();
        while (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        return p;
    }

    private static String getExtension(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return "";
        return name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static boolean isImageExt(String ext) {
        return "jpg".equals(ext) || "jpeg".equals(ext) || "png".equals(ext)
                || "webp".equals(ext) || "gif".equals(ext) || "heic".equals(ext) || "bmp".equals(ext);
    }

    private static boolean isVideoExt(String ext) {
        return "mp4".equals(ext) || "mkv".equals(ext) || "mov".equals(ext)
                || "webm".equals(ext) || "3gp".equals(ext);
    }

    private static String fileTypeBadge(String name) {
        String ext = getExtension(name == null ? "" : name);
        if (isImageExt(ext)) return "图片";
        if (isVideoExt(ext)) return "视频";
        if ("pdf".equals(ext)) return "PDF";
        if ("apk".equals(ext)) return "APK";
        return "文件";
    }

    private static String guessMimeType(String ext) {
        if (ext != null && !ext.isEmpty()) {
            String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
            if (mime != null && !mime.isEmpty()) return mime;
        }
        return "application/octet-stream";
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024L * 1024L) return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
        return String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
    }

    private static TextView makeTab(Context ctx, float density, String label) {
        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tv.setGravity(Gravity.CENTER);
        tv.setMinHeight(dp(density, 34));
        tv.setPadding(dp(density, 8), dp(density, 6), dp(density, 8), dp(density, 6));
        return tv;
    }

    private static void styleTab(TextView tab, boolean active) {
        tab.setBackgroundResource(active ? R.drawable.bg_icon_btn_active : R.drawable.bg_icon_btn);
        tab.setTextColor(active ? 0xFFFFFFFF : 0xFFA6B4CC);
    }

    private static TextView makeCompactBtn(Context ctx, float density, String label, boolean primary) {
        TextView btn = new TextView(ctx);
        btn.setText(label);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        btn.setTextColor(0xFFFFFFFF);
        btn.setGravity(Gravity.CENTER);
        btn.setBackgroundResource(primary ? R.drawable.bg_btn_primary : R.drawable.bg_btn_secondary);
        btn.setPadding(dp(density, 12), dp(density, 7), dp(density, 12), dp(density, 7));
        btn.setMinHeight(dp(density, 36));
        return btn;
    }

    private static int dp(float density, float v) {
        return Math.round(v * density);
    }
}

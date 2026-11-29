package app.hushgram.extension.instagram.download;

import android.app.Activity;
import android.app.DialogFragment;
import android.app.Fragment;
import android.app.FragmentManager;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.VideoView;

import androidx.annotation.Nullable;

import java.io.File;
import java.io.InputStream;
import java.util.Locale;

import app.hushgram.extension.shared.L10n;
import app.hushgram.extension.shared.Logger;
import app.hushgram.extension.shared.Utils;
import app.hushgram.extension.shared.diagnostics.DiagnosticCategory;

/**
 * In-process DialogFragment equivalent of {@link GalleryPickActivity} for Vector runtime mode.
 * Launches Android's system photo/video picker, hosts {@link CropView} (photos) or
 * {@link VideoTrimView} + {@link VideoTrimmer} (videos), and delivers the result directly to
 * {@link InstantsGallery} without requiring any manifest entry in stock Meta-signed Instagram.
 */
@SuppressWarnings("deprecation")
public final class GalleryPickFragment extends DialogFragment {
    private static final String SOURCE = "GalleryPickFragment";
    private static final String TAG = "hushgram_gallery_pick";
    private static final String ARG_VIDEO = "hushgram_video";
    private static final int MAX_SIDE = 1440;
    private static final int REQUEST = 0x4853;

    private boolean video;
    private boolean pickerLaunched;
    private FrameLayout container;
    @Nullable
    private VideoView videoView;
    @Nullable
    private VideoTrimView trimView;
    private long trimStartMs;
    private long trimEndMs;

    private final Runnable trimWatcher = new Runnable() {
        @Override
        public void run() {
            VideoView view = videoView;
            if (view == null) return;
            try {
                if (view.isPlaying()) {
                    int position = view.getCurrentPosition();
                    VideoTrimView timeline = trimView;
                    if (timeline != null) {
                        int shown = Math.max((int) trimStartMs, Math.min(position, (int) trimEndMs));
                        timeline.setPlayhead(shown);
                    }
                    if (position >= trimEndMs) {
                        view.pause();
                        view.seekTo((int) trimEndMs);
                    }
                }
            } catch (Throwable ignored) {
            }
            view.postDelayed(this, 100);
        }
    };

    public static boolean launch(Context context, boolean video) {
        Activity host = unwrapActivity(context);
        if (host == null) host = Utils.getActivity();
        if (host == null || host.isFinishing() || host.isDestroyed()) return false;
        FragmentManager fm = host.getFragmentManager();
        if (fm == null || fm.isStateSaved()) return false;
        Fragment existing = fm.findFragmentByTag(TAG);
        if (existing instanceof DialogFragment) {
            ((DialogFragment) existing).dismissAllowingStateLoss();
        }
        GalleryPickFragment frag = new GalleryPickFragment();
        Bundle args = new Bundle();
        args.putBoolean(ARG_VIDEO, video);
        frag.setArguments(args);
        frag.show(fm, TAG);
        return true;
    }

    @Nullable
    private static Activity unwrapActivity(@Nullable Context ctx) {
        while (ctx instanceof ContextWrapper) {
            if (ctx instanceof Activity) return (Activity) ctx;
            ctx = ((ContextWrapper) ctx).getBaseContext();
        }
        return null;
    }

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        video = getArguments() != null && getArguments().getBoolean(ARG_VIDEO, false);
        setStyle(STYLE_NO_TITLE, android.R.style.Theme_Translucent_NoTitleBar);
    }

    @Override
    public View onCreateView(LayoutInflater inflater, @Nullable ViewGroup parent, @Nullable Bundle savedInstanceState) {
        container = new FrameLayout(getActivity());
        return container;
    }

    @Override
    public void onStart() {
        super.onStart();
        if (getDialog() != null && getDialog().getWindow() != null) {
            getDialog().getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        }
        if (!pickerLaunched) {
            pickerLaunched = true;
            try {
                String type = video ? "video/*" : "image/*";
                Intent pick;
                if (Build.VERSION.SDK_INT >= 33) {
                    pick = new Intent(android.provider.MediaStore.ACTION_PICK_IMAGES);
                    pick.setType(type);
                } else {
                    pick = new Intent(Intent.ACTION_GET_CONTENT);
                    pick.addCategory(Intent.CATEGORY_OPENABLE);
                    pick.setType(type);
                }
                startActivityForResult(pick, REQUEST);
            } catch (Throwable t) {
                Logger.printException(() -> "Could not open the media picker", t);
                failed();
                dismissAllowingStateLoss();
            }
        }
    }

    @Override
    public void onActivityResult(int request, int result, @Nullable Intent data) {
        super.onActivityResult(request, result, data);
        Activity host = getActivity();
        if (request != REQUEST || host == null) {
            dismissAllowingStateLoss();
            return;
        }
        try {
            Uri picked = result == Activity.RESULT_OK && data != null ? data.getData() : null;
            String mime = picked == null ? null : host.getContentResolver().getType(picked);
            if (video && picked != null && (mime == null || !mime.startsWith("video/"))) {
                failedVideo();
                dismissAllowingStateLoss();
                return;
            }
            if (picked != null && mime != null && mime.startsWith("video/")) {
                if (!InstantsGallery.hasVideoCapture()) {
                    Utils.showToastLong(L10n.t("Take one normal Instants video first"));
                    dismissAllowingStateLoss();
                    return;
                }
                showTrim(host, picked);
                return;
            }
            if (video) {
                dismissAllowingStateLoss();
                return;
            }
            Bitmap bitmap = picked == null ? null : decode(host, picked);
            if (bitmap == null) {
                if (result == Activity.RESULT_OK) failed();
                dismissAllowingStateLoss();
                return;
            }
            if (!InstantsGallery.hasCapture()) {
                Utils.showToastLong(L10n.t("Take one normal Instants photo first"));
                dismissAllowingStateLoss();
                return;
            }
            showFraming(host, bitmap);
        } catch (Throwable t) {
            Logger.printException(() -> "Could not read the picked media", t);
            failed();
            dismissAllowingStateLoss();
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        VideoView view = videoView;
        if (view != null) view.pause();
    }

    @Override
    public void onDestroy() {
        VideoView view = videoView;
        videoView = null;
        trimView = null;
        if (view != null) {
            view.removeCallbacks(trimWatcher);
            try {
                view.stopPlayback();
            } catch (Throwable ignored) {
            }
        }
        super.onDestroy();
    }

    private void showFraming(Activity host, Bitmap bitmap) {
        CropView crop = new CropView(host);
        crop.setPicture(bitmap);

        container.removeAllViews();
        container.setBackgroundColor(Color.BLACK);
        container.addView(crop, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        LinearLayout bar = new LinearLayout(host);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(host, 12), dp(host, 12), dp(host, 12), dp(host, 48));
        bar.setBackgroundColor(0xF2000000);

        TextView cancel = button(host, L10n.t("Cancel"));
        cancel.setOnClickListener(v -> dismissAllowingStateLoss());
        TextView save = button(host, L10n.t("Save"));
        save.setOnClickListener(v -> {
            Bitmap framed = crop.crop();
            if (framed == null || !InstantsGallery.capture(host, framed)) {
                failed();
            }
            dismissAllowingStateLoss();
        });
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp1.setMargins(dp(host, 6), 0, dp(host, 6), 0);
        bar.addView(cancel, lp1);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp2.setMargins(dp(host, 6), 0, dp(host, 6), 0);
        bar.addView(save, lp2);
        container.addView(bar, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        makeDialogOpaqueBlack();
    }

    private void showTrim(Activity host, Uri picked) {
        long duration = durationOf(host, picked);
        if (duration < 1000) {
            handoffVideo(host, picked);
            return;
        }
        trimStartMs = 0;
        trimEndMs = duration;

        container.removeAllViews();
        container.setBackgroundColor(Color.BLACK);
        LinearLayout column = new LinearLayout(host);
        column.setOrientation(LinearLayout.VERTICAL);
        container.addView(column, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        FrameLayout videoFrame = new FrameLayout(host);
        VideoView view = new VideoView(host);
        videoView = view;
        view.setVideoURI(picked);
        videoFrame.addView(view, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        LinearLayout overlay = new LinearLayout(host);
        overlay.setOrientation(LinearLayout.VERTICAL);
        overlay.setPadding(dp(host, 10), dp(host, 8), dp(host, 10), dp(host, 10));
        overlay.setBackgroundColor(0x66000000);
        TextView rangeLabel = label(host, "");
        updateTrimLabels(rangeLabel);
        VideoTrimView timeline = new VideoTrimView(host, picked, duration);
        trimView = timeline;
        timeline.setPlayhead(trimStartMs);
        timeline.setListener(new VideoTrimView.Listener() {
            @Override
            public void onSeek(long positionMs) {
                view.seekTo((int) positionMs);
            }

            @Override
            public void onRangeChanged(long startMs, long endMs) {
                trimStartMs = startMs;
                trimEndMs = endMs;
                updateTrimLabels(rangeLabel);
                if (view.getCurrentPosition() < trimStartMs) {
                    view.seekTo((int) trimStartMs);
                    timeline.setPlayhead(trimStartMs);
                } else if (view.getCurrentPosition() > trimEndMs) {
                    view.seekTo((int) trimEndMs);
                    timeline.setPlayhead(trimEndMs);
                }
            }

            @Override
            public void onHandleReleased(long startMs) {
                trimStartMs = startMs;
                playVideoFrom(startMs);
            }
        });
        overlay.addView(rangeLabel, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams timelineParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(host, 58));
        timelineParams.topMargin = dp(host, 4);
        overlay.addView(timeline, timelineParams);
        FrameLayout.LayoutParams overlayParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        overlayParams.setMargins(dp(host, 8), 0, dp(host, 8), dp(host, 8));
        videoFrame.addView(overlay, overlayParams);

        view.setOnPreparedListener(player -> {
            player.setLooping(false);
            view.seekTo((int) trimStartMs);
            timeline.setPlayhead(trimStartMs);
            view.postDelayed(trimWatcher, 100);
        });
        view.setOnCompletionListener(player -> {
            view.seekTo((int) trimStartMs);
            timeline.setPlayhead(trimStartMs);
        });
        view.setOnClickListener(v -> {
            if (view.isPlaying()) {
                view.pause();
            } else {
                long position = view.getCurrentPosition();
                if (position < trimStartMs || position >= trimEndMs) position = trimStartMs;
                playVideoFrom(position);
            }
        });
        column.addView(videoFrame, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout controls = new LinearLayout(host);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setPadding(dp(host, 16), dp(host, 10), dp(host, 16), dp(host, 40));
        controls.setBackgroundColor(0xF2000000);

        TextView title = new TextView(host);
        title.setText(L10n.t("Trim video"));
        title.setTextColor(Color.WHITE);
        title.setTextSize(18);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, 0, 0, dp(host, 6));
        controls.addView(title);

        LinearLayout actions = new LinearLayout(host);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        TextView cancel = button(host, L10n.t("Cancel"));
        cancel.setOnClickListener(v -> dismissAllowingStateLoss());
        TextView full = button(host, L10n.t("Use full video"));
        full.setOnClickListener(v -> {
            view.pause();
            handoffVideo(host, picked);
        });
        TextView trim = button(host, L10n.t("Trim"));
        trim.setOnClickListener(v -> {
            view.pause();
            if (trimStartMs <= 0 && trimEndMs >= duration - 100) {
                handoffVideo(host, picked);
            } else {
                trimAndSend(host, picked, trimStartMs, trimEndMs, trim);
            }
        });
        for (TextView btn : new TextView[]{cancel, full, trim}) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            lp.setMargins(dp(host, 4), dp(host, 6), dp(host, 4), 0);
            actions.addView(btn, lp);
        }
        controls.addView(actions);
        column.addView(controls, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        makeDialogOpaqueBlack();
    }

    private void trimAndSend(Activity host, Uri picked, long startMs, long endMs, TextView trimButton) {
        File temp;
        try {
            temp = File.createTempFile("hushgram-trim-", ".mp4", host.getCacheDir());
        } catch (Throwable t) {
            Logger.printException(() -> "Could not create the trimmed video", t);
            failedTrim();
            return;
        }
        trimButton.setEnabled(false);
        trimButton.setText(L10n.t("Trimming video…"));
        new Thread(() -> {
            boolean trimmed = false;
            try {
                trimmed = VideoTrimmer.trim(host, picked, startMs, endMs, temp);
            } catch (Throwable t) {
                Logger.printException(() -> "Could not trim the picked video", t);
            }
            boolean result = trimmed;
            host.runOnUiThread(() -> {
                if (host.isFinishing() || !isAdded()) {
                    //noinspection ResultOfMethodCallIgnored
                    temp.delete();
                    return;
                }
                if (!result) {
                    trimButton.setEnabled(true);
                    trimButton.setText(L10n.t("Trim"));
                    //noinspection ResultOfMethodCallIgnored
                    temp.delete();
                    failedTrim();
                    return;
                }
                boolean taken = InstantsGallery.captureVideoFile(temp);
                if (!taken) {
                    //noinspection ResultOfMethodCallIgnored
                    temp.delete();
                    failedVideo();
                }
                dismissAllowingStateLoss();
            });
        }, "hushgram-video-trim").start();
    }

    private void handoffVideo(Activity host, Uri picked) {
        if (!InstantsGallery.captureVideo(host, picked)) {
            failedVideo();
        }
        dismissAllowingStateLoss();
    }

    private void makeDialogOpaqueBlack() {
        if (getDialog() != null && getDialog().getWindow() != null) {
            getDialog().getWindow().setBackgroundDrawable(new ColorDrawable(Color.BLACK));
            getDialog().getWindow().setStatusBarColor(Color.BLACK);
            getDialog().getWindow().setNavigationBarColor(Color.BLACK);
        }
    }

    private long durationOf(Activity host, Uri picked) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(host, picked);
            String value = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            return value == null ? 0 : Long.parseLong(value);
        } catch (Throwable t) {
            return 0;
        } finally {
            try {
                retriever.release();
            } catch (Throwable ignored) {
            }
        }
    }

    private void updateTrimLabels(TextView label) {
        label.setText(L10n.t("Start") + "  " + clock(trimStartMs) + "    " + L10n.t("End") + "  " + clock(trimEndMs));
    }

    private void playVideoFrom(long positionMs) {
        VideoView view = videoView;
        if (view == null) return;
        long target = Math.max(0, positionMs);
        try {
            int duration = view.getDuration();
            if (duration > 0) target = Math.min(target, duration);
            view.pause();
            view.seekTo((int) target);
        } catch (Throwable ignored) {
        }
        VideoTrimView timeline = trimView;
        if (timeline != null) timeline.setPlayhead(target);
        long wanted = target;
        int[] attempts = {0};
        Runnable startWhenSeeked = new Runnable() {
            @Override
            public void run() {
                VideoView current = videoView;
                if (current == null) return;
                int now = current.getCurrentPosition();
                if (Math.abs(now - wanted) <= 350 || attempts[0]++ >= 12) {
                    try {
                        current.start();
                        Logger.diagnosticInfo(DiagnosticCategory.DOWNLOADS, SOURCE, () ->
                                "trim playback started at " + wanted + ", player at " + now);
                    } catch (Throwable ignored) {
                    }
                } else {
                    current.postDelayed(this, 50);
                }
            }
        };
        view.postDelayed(startWhenSeeked, 200);
    }

    private static String clock(long ms) {
        long seconds = Math.max(0, ms) / 1000;
        return String.format(Locale.US, "%d:%02d", seconds / 60, seconds % 60);
    }

    private static TextView label(Context ctx, String text) {
        TextView label = new TextView(ctx);
        label.setText(text);
        label.setTextColor(Color.WHITE);
        label.setTextSize(14);
        label.setPadding(dp(ctx, 4), dp(ctx, 8), dp(ctx, 4), 0);
        return label;
    }

    private static TextView button(Context ctx, String label) {
        TextView text = new TextView(ctx);
        text.setText(label);
        text.setTextColor(Color.WHITE);
        text.setTextSize(16);
        text.setGravity(Gravity.CENTER);
        text.setPadding(dp(ctx, 12), dp(ctx, 14), dp(ctx, 12), dp(ctx, 14));
        text.setClickable(true);
        text.setFocusable(true);
        GradientDrawable background = new GradientDrawable();
        background.setColor(0x33FFFFFF);
        background.setCornerRadius(dp(ctx, 22));
        text.setBackground(background);
        return text;
    }

    private static int dp(Context ctx, int value) {
        return Math.round(value * ctx.getResources().getDisplayMetrics().density);
    }

    @Nullable
    private static Bitmap decode(Activity host, Uri picked) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream input = host.getContentResolver().openInputStream(picked)) {
            BitmapFactory.decodeStream(input, null, bounds);
        } catch (Throwable t) {
            return null;
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        int sample = 1;
        while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_SIDE) sample *= 2;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        try (InputStream input = host.getContentResolver().openInputStream(picked)) {
            return BitmapFactory.decodeStream(input, null, options);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void failed() {
        try {
            Utils.showToastShort(L10n.t("That photo couldn't be read"));
        } catch (Throwable ignored) {
        }
    }

    private static void failedVideo() {
        try {
            Utils.showToastShort(L10n.t("That video couldn't be read"));
        } catch (Throwable ignored) {
        }
    }

    private static void failedTrim() {
        try {
            Utils.showToastShort(L10n.t("The video couldn't be trimmed"));
        } catch (Throwable ignored) {
        }
    }
}

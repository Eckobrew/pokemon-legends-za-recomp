package org.nx2a;

import android.app.Dialog;
import android.app.NativeActivity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** Optional Java shell: native IME, GPU driver picker, OBB extraction progress, and safe inset handling. */
public class GameActivity extends NativeActivity {
    static { System.loadLibrary("dmhost"); }
    private static native void nativeContinueBoot(boolean ok);
    private final GameKeyboard keyboard = new GameKeyboard(this);
    private Dialog obbDialog;
    private ProgressBar obbBar;
    private TextView obbDetail;

    static Bitmap loadAssetBitmap(Context ctx, String path) {
        try (InputStream in = ctx.getAssets().open(path)) {
            return BitmapFactory.decodeStream(in);
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    private static String text(byte[] value) {
        return value == null ? "" : new String(value, StandardCharsets.UTF_8);
    }

    private void applyCutoutMode(Window w) {
        if (w == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                WindowManager.LayoutParams lp = w.getAttributes();
                if (lp != null) {
                    lp.layoutInDisplayCutoutMode = Build.VERSION.SDK_INT >= 30
                        ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                        : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                    w.setAttributes(lp);
                }
            }
        } catch (RuntimeException ignored) {
        }
    }

    private void applySystemBars() {
        try {
            Window w = getWindow();
            if (w == null) return;
            applyCutoutMode(w);
            w.setStatusBarColor(Color.TRANSPARENT);
            w.setNavigationBarColor(Color.TRANSPARENT);
            if (Build.VERSION.SDK_INT >= 29) {
                w.setStatusBarContrastEnforced(false);
                w.setNavigationBarContrastEnforced(false);
            }
            if (Build.VERSION.SDK_INT >= 30) {
                w.setDecorFitsSystemWindows(false);
                WindowInsetsController c = w.getInsetsController();
                if (c != null) {
                    c.hide(WindowInsets.Type.systemBars());
                    c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                }
            }
        } catch (RuntimeException ignored) {
        }
    }

    @Override protected void onCreate(Bundle savedInstanceState) {
        applyCutoutMode(getWindow());
        super.onCreate(savedInstanceState);
        applySystemBars();
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applySystemBars();
    }

    // Guest callers wait off the UI thread. Ordinary UTF-8, not JNI modified UTF-8.
    public byte[] readKeyboard(byte[] title, byte[] subtitle, byte[] guide, byte[] initial, int min, int max) {
        return keyboard.read(text(title), text(subtitle), text(guide), text(initial), min, max);
    }

    public void openDriverMenu() {
        runOnUiThread(() -> DriverManager.showPicker(this));
    }

    public void showObbProgress(long done, long total, String detail) {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            try {
                if (obbDialog == null) {
                    obbDialog = buildObbDialog();
                    obbDialog.show();
                }
                if (obbBar != null && total > 0) {
                    int permille = (int) Math.max(0L, Math.min(1000L, (done * 1000L) / total));
                    obbBar.setIndeterminate(false);
                    obbBar.setProgress(permille);
                }
                if (obbDetail != null && detail != null) {
                    obbDetail.setText(detail);
                }
            } catch (RuntimeException e) {
                android.util.Log.w("dmhost", "showObbProgress failed", e);
            }
        });
    }

    public void hideObbProgress() {
        runOnUiThread(() -> {
            if (obbDialog != null) {
                try { obbDialog.dismiss(); } catch (RuntimeException ignored) {}
                obbDialog = null;
                obbBar = null;
                obbDetail = null;
            }
        });
    }

    public void onObbFinished(boolean ok) {
        android.util.Log.i("dmhost", "GameActivity.onObbFinished(" + ok + ")");
        runOnUiThread(() -> {
            android.util.Log.i("dmhost", "GameActivity.runOnUiThread calling nativeContinueBoot(" + ok + ")");
            nativeContinueBoot(ok);
        });
    }

    private Dialog buildObbDialog() {
        Dialog d = new Dialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        d.setCancelable(false);
        d.setCanceledOnTouchOutside(false);

        float density = getResources().getDisplayMetrics().density;
        int pad = Math.round(24 * density);

        FrameLayout outer = new FrameLayout(this);
        outer.setBackgroundColor(Color.parseColor("#DC242638"));
        outer.setPadding(pad, pad, pad, pad);

        FrameLayout cardFrame = new FrameLayout(this);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(Color.parseColor("#F7F9FC"));
        cardBg.setCornerRadius(16 * density);
        cardBg.setStroke(Math.max(2, Math.round(2f * density)), Color.parseColor("#36364C"));
        cardFrame.setBackground(cardBg);
        cardFrame.setClipToOutline(true);

        Bitmap bgBmp = loadAssetBitmap(this, "ui/menu_bg.png");
        if (bgBmp != null) {
            ImageView bgView = new ImageView(this);
            bgView.setImageBitmap(bgBmp);
            bgView.setScaleType(ImageView.ScaleType.CENTER_CROP);
            bgView.setAlpha(0.90f);
            cardFrame.addView(bgView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        }

        View topBar = new View(this);
        topBar.setBackgroundColor(Color.parseColor("#B5D64D"));
        cardFrame.addView(topBar, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, Math.max(4, Math.round(4 * density)), Gravity.TOP));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(pad, pad, pad, pad);

        Bitmap logoBmp = loadAssetBitmap(this, "ui/menu_logo.png");
        if (logoBmp != null) {
            ImageView logo = new ImageView(this);
            logo.setImageBitmap(logoBmp);
            logo.setAdjustViewBounds(true);
            logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
            LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, Math.round(64 * density));
            llp.bottomMargin = Math.round(12 * density);
            card.addView(logo, llp);
        }

        TextView title = new TextView(this);
        title.setText("UNPACKING GAME DATA");
        title.setTextColor(Color.parseColor("#36364C"));
        title.setTextSize(17);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setLetterSpacing(0.08f);
        title.setGravity(Gravity.CENTER);
        card.addView(title);

        TextView sub = new TextView(this);
        sub.setText("First launch setup — please keep the app open");
        sub.setTextColor(Color.parseColor("#5E657E"));
        sub.setTextSize(13);
        sub.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = Math.round(6 * density);
        subLp.bottomMargin = Math.round(16 * density);
        card.addView(sub, subLp);

        ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        bar.setIndeterminate(true);
        GradientDrawable track = new GradientDrawable();
        track.setColor(Color.parseColor("#36364C"));
        track.setCornerRadius(8 * density);
        GradientDrawable fill = new GradientDrawable();
        fill.setColor(Color.parseColor("#B5D64D"));
        fill.setCornerRadius(8 * density);
        ClipDrawable clip = new ClipDrawable(fill, Gravity.START, ClipDrawable.HORIZONTAL);
        LayerDrawable layers = new LayerDrawable(new android.graphics.drawable.Drawable[] { track, clip });
        layers.setId(0, android.R.id.background);
        layers.setId(1, android.R.id.progress);
        bar.setProgressDrawable(layers);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, Math.round(14 * density));
        card.addView(bar, barLp);
        obbBar = bar;

        TextView detail = new TextView(this);
        detail.setText("Preparing archive...");
        detail.setTextColor(Color.parseColor("#36364C"));
        detail.setTextSize(13);
        detail.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        detail.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams detLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        detLp.topMargin = Math.round(12 * density);
        card.addView(detail, detLp);
        obbDetail = detail;

        cardFrame.addView(card, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));

        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
            Math.round(Math.min(480 * density, getResources().getDisplayMetrics().widthPixels * 0.88f)),
            FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        outer.addView(cardFrame, cardLp);
        d.setContentView(outer);

        Window w = d.getWindow();
        if (w != null) {
            applyCutoutMode(w);
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
            if (Build.VERSION.SDK_INT >= 30) {
                w.setDecorFitsSystemWindows(false);
                WindowInsetsController c = w.getInsetsController();
                if (c != null) {
                    c.hide(WindowInsets.Type.systemBars());
                    c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                }
            }
        }
        return d;
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        DriverManager.onActivityResult(this, requestCode, resultCode, data);
    }

    @Override protected void onResume() { super.onResume(); applySystemBars(); keyboard.pause(false); }
    @Override protected void onPause() { keyboard.pause(true); super.onPause(); }
    @Override protected void onDestroy() {
        keyboard.pause(true);
        hideObbProgress();
        DriverManager.dismiss();
        super.onDestroy();
    }
}

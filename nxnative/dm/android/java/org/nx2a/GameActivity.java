package org.nx2a;

import android.app.Dialog;
import android.app.NativeActivity;
import android.content.Intent;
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
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import java.nio.charset.StandardCharsets;

/** Optional Java shell: native IME, GPU driver picker, OBB extraction progress, and safe inset handling. */
public class GameActivity extends NativeActivity {
    private static native void nativeContinueBoot(boolean ok);
    private final GameKeyboard keyboard = new GameKeyboard(this);
    private Dialog obbDialog;
    private ProgressBar obbBar;
    private TextView obbDetail;

    private static String text(byte[] value) {
        return value == null ? "" : new String(value, StandardCharsets.UTF_8);
    }

    private void applySystemBars() {
        try {
            Window w = getWindow();
            if (w == null) return;
            if (Build.VERSION.SDK_INT >= 28) {
                WindowManager.LayoutParams lp = w.getAttributes();
                if (lp != null) {
                    lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                    w.setAttributes(lp);
                }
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
            } catch (RuntimeException ignored) {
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
        runOnUiThread(() -> nativeContinueBoot(ok));
    }

    private Dialog buildObbDialog() {
        Dialog d = new Dialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        d.setCancelable(false);
        d.setCanceledOnTouchOutside(false);

        float density = getResources().getDisplayMetrics().density;
        int pad = Math.round(24 * density);

        FrameLayout outer = new FrameLayout(this);
        outer.setBackgroundColor(Color.parseColor("#E609111B"));
        outer.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                Insets sb = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                v.setPadding(sb.left + pad, sb.top + pad, sb.right + pad, sb.bottom + pad);
            } else {
                v.setPadding(pad, pad, pad, pad);
            }
            return insets;
        });

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(pad, pad, pad, pad);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(Color.parseColor("#F2101E2E"));
        cardBg.setCornerRadius(16 * density);
        cardBg.setStroke(Math.max(2, Math.round(1.5f * density)), Color.parseColor("#F5C451"));
        card.setBackground(cardBg);

        TextView title = new TextView(this);
        title.setText("UNPACKING GAME DATA");
        title.setTextColor(Color.parseColor("#EEF5FA"));
        title.setTextSize(18);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setLetterSpacing(0.08f);
        title.setGravity(Gravity.CENTER);
        card.addView(title);

        TextView sub = new TextView(this);
        sub.setText("First launch setup — please keep the app open");
        sub.setTextColor(Color.parseColor("#93A8B9"));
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
        track.setColor(Color.parseColor("#1B2D40"));
        track.setCornerRadius(8 * density);
        GradientDrawable fill = new GradientDrawable();
        fill.setColor(Color.parseColor("#00E5B0"));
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
        detail.setTextColor(Color.parseColor("#00E5B0"));
        detail.setTextSize(13);
        detail.setTypeface(Typeface.MONOSPACE);
        detail.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams detLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        detLp.topMargin = Math.round(12 * density);
        card.addView(detail, detLp);
        obbDetail = detail;

        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
            Math.round(460 * density), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        outer.addView(card, cardLp);
        d.setContentView(outer);

        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
            if (Build.VERSION.SDK_INT >= 30) w.setDecorFitsSystemWindows(false);
        }
        return d;
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        DriverManager.onActivityResult(this, requestCode, resultCode, data);
    }

    @Override protected void onResume() { super.onResume(); keyboard.pause(false); }
    @Override protected void onPause() { keyboard.pause(true); super.onPause(); }
    @Override protected void onDestroy() {
        keyboard.pause(true);
        hideObbProgress();
        DriverManager.dismiss();
        super.onDestroy();
    }
}

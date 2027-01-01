package org.nx2a;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.provider.OpenableColumns;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.json.JSONException;
import org.json.JSONObject;

/** Pure Android SDK GPU driver picker with bundled, system, and imported arm64 Vulkan drivers. */
final class DriverManager {
    private static final int REQUEST_IMPORT = 0x4452;
    private static final int EM_AARCH64 = 183;
    private static final Set<String> OWN_LIBS = new HashSet<>(Arrays.asList(
        "libdmhost.so",
        "libadrenotools.so",
        "libhook_impl.so",
        "libmain_hook.so",
        "libfile_redirect_hook.so",
        "libgsl_alloc_hook.so",
        "libVkLayer_khronos_validation.so"
    ));

    private static final int BG_BACKDROP = Color.parseColor("#DC242638");
    private static final int BG_CARD = Color.parseColor("#F7F9FC");
    private static final int BG_ROW = Color.parseColor("#FFFFFF");
    private static final int BG_ROW_ACTIVE = Color.parseColor("#36364C");
    private static final int ACCENT = Color.parseColor("#B5D64D");
    private static final int INDIGO = Color.parseColor("#36364C");
    private static final int ROW_BORDER = Color.parseColor("#D6DCE8");
    private static final int TEXT_MAIN = Color.parseColor("#36364C");
    private static final int TEXT_DIM = Color.parseColor("#646B84");
    private static final int TEXT_ON_DARK = Color.parseColor("#FFFFFF");
    private static final int TEXT_DIM_ON_DARK = Color.parseColor("#D4DCE8");

    private static Dialog activeDialog;

    private static final class Entry {
        final String label;
        final String detail;
        final String driverName;
        final String driverDir;
        final File importedFolder;

        Entry(String label, String detail, String driverName, String driverDir, File importedFolder) {
            this.label = label;
            this.detail = detail;
            this.driverName = driverName;
            this.driverDir = driverDir;
            this.importedFolder = importedFolder;
        }
    }

    private DriverManager() {}

    static void dismiss() {
        if (activeDialog != null) {
            try { activeDialog.dismiss(); } catch (RuntimeException ignored) {}
            activeDialog = null;
        }
    }

    private static File dataRoot(Activity a) {
        File ext = a.getExternalFilesDir(null);
        return ext != null ? ext : a.getFilesDir();
    }

    private static File settingsFile(Activity a) {
        return new File(dataRoot(a), "settings.txt");
    }

    private static File driversRoot(Activity a) {
        return new File(a.getFilesDir(), "gpu_drivers");
    }

    private static String[] readActiveDriver(Activity a) {
        String name = "", dir = "";
        File sf = settingsFile(a);
        if (sf.isFile()) {
            try {
                for (String line : readText(sf).split("\n")) {
                    if (line.startsWith("vk_driver=")) name = line.substring(10).trim();
                    else if (line.startsWith("vk_driver_dir=")) dir = line.substring(14).trim();
                }
            } catch (IOException ignored) {}
        }
        if (name.isEmpty()) {
            File ef = new File(dataRoot(a), "env.txt");
            if (ef.isFile()) {
                try {
                    for (String line : readText(ef).split("\n")) {
                        if (line.startsWith("DM_VK_DRIVER=")) name = line.substring(13).trim();
                        else if (line.startsWith("DM_VK_DRIVER_DIR=")) dir = line.substring(17).trim();
                    }
                } catch (IOException ignored) {}
            }
        }
        return new String[] { name, dir };
    }

    private static void saveDriverSetting(Activity a, String driverName, String driverDir) throws IOException {
        File sf = settingsFile(a);
        List<String> lines = new ArrayList<>();
        if (sf.isFile()) {
            for (String line : readText(sf).split("\n")) {
                if (line.isEmpty() || line.startsWith("vk_driver=") || line.startsWith("vk_driver_dir=")) continue;
                lines.add(line);
            }
        }
        if (driverName != null && !driverName.isEmpty()) lines.add("vk_driver=" + driverName);
        if (driverDir != null && !driverDir.isEmpty()) {
            String d = driverDir.endsWith("/") ? driverDir : (driverDir + "/");
            lines.add("vk_driver_dir=" + d);
        }
        File tmp = new File(sf.getParentFile(), sf.getName() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            StringBuilder sb = new StringBuilder();
            for (String ln : lines) sb.append(ln).append('\n');
            fos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            fos.getFD().sync();
        }
        if (!tmp.renameTo(sf)) {
            try (FileOutputStream fos = new FileOutputStream(sf)) {
                fos.write(readText(tmp).getBytes(StandardCharsets.UTF_8));
            }
            tmp.delete();
        }
    }

    private static List<Entry> discover(Activity a) {
        List<Entry> out = new ArrayList<>();
        out.add(new Entry("System Vulkan driver", "Built-in device GPU driver", "system", "", null));

        String nativeDir = a.getApplicationInfo().nativeLibraryDir;
        if (nativeDir != null) {
            File[] libs = new File(nativeDir).listFiles();
            if (libs != null) {
                Arrays.sort(libs);
                JSONObject bundledMeta = readAssetMeta(a);
                for (File f : libs) {
                    String n = f.getName();
                    if (!n.endsWith(".so") || OWN_LIBS.contains(n)) continue;
                    String label = bundledMeta != null ? bundledMeta.optString("name", n) : n;
                    String ver = bundledMeta != null ? bundledMeta.optString("driverVersion", "") : "";
                    String auth = bundledMeta != null ? bundledMeta.optString("author", "") : "";
                    String detail = "Bundled · " + n;
                    if (!ver.isEmpty()) detail += " · " + ver;
                    if (!auth.isEmpty()) detail += " · " + auth;
                    out.add(new Entry(label, detail, n, "", null));
                }
            }
        }

        File root = driversRoot(a);
        File[] dirs = root.listFiles();
        if (dirs != null) {
            Arrays.sort(dirs);
            for (File d : dirs) {
                if (!d.isDirectory()) continue;
                JSONObject meta = readJsonFile(new File(d, "meta.json"));
                String libName = meta != null ? meta.optString("libraryName", "") : "";
                File lib = libName.isEmpty() ? findSingleSo(d) : new File(d, libName);
                if (lib == null || !lib.isFile()) continue;
                String label = meta != null ? meta.optString("name", d.getName()) : d.getName();
                String ver = meta != null ? meta.optString("driverVersion", "") : "";
                String auth = meta != null ? meta.optString("author", "") : "";
                String detail = "Imported · " + lib.getName();
                if (!ver.isEmpty()) detail += " · " + ver;
                if (!auth.isEmpty()) detail += " · " + auth;
                String dirPath = d.getAbsolutePath();
                if (!dirPath.endsWith("/")) dirPath += "/";
                out.add(new Entry(label, detail, lib.getName(), dirPath, d));
            }
        }
        return out;
    }

    private static boolean matchesActive(Entry e, String activeName, String activeDir) {
        String normActive = activeName.isEmpty() ? "system" : activeName;
        if (!e.driverName.equals(normActive)) return false;
        String ad = activeDir.isEmpty() ? "" : (activeDir.endsWith("/") ? activeDir : activeDir + "/");
        return e.driverDir.equals(ad);
    }

    private static void applyFullScreen(Window w) {
        if (w == null) return;
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = w.getAttributes();
            if (lp != null) {
                lp.layoutInDisplayCutoutMode = Build.VERSION.SDK_INT >= 30
                    ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                w.setAttributes(lp);
            }
        }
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

    static void showPicker(Activity a) {
        if (a.isFinishing() || a.isDestroyed()) return;
        dismiss();

        float d = a.getResources().getDisplayMetrics().density;
        int pad = Math.round(18 * d);
        String[] active = readActiveDriver(a);
        List<Entry> entries = discover(a);

        Dialog dialog = new Dialog(a);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(true);

        FrameLayout outer = new FrameLayout(a);
        outer.setBackgroundColor(BG_BACKDROP);
        outer.setOnClickListener(v -> dismiss());
        outer.setPadding(pad, pad, pad, pad);

        FrameLayout cardFrame = new FrameLayout(a);
        cardFrame.setClickable(true);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(BG_CARD);
        cardBg.setCornerRadius(16 * d);
        cardBg.setStroke(Math.max(2, Math.round(2f * d)), INDIGO);
        cardFrame.setBackground(cardBg);
        cardFrame.setClipToOutline(true);

        Bitmap bgBmp = GameActivity.loadAssetBitmap(a, "ui/menu_bg.png");
        if (bgBmp != null) {
            ImageView bgView = new ImageView(a);
            bgView.setImageBitmap(bgBmp);
            bgView.setScaleType(ImageView.ScaleType.CENTER_CROP);
            bgView.setAlpha(0.90f);
            cardFrame.addView(bgView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        }

        View topBar = new View(a);
        topBar.setBackgroundColor(ACCENT);
        cardFrame.addView(topBar, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, Math.max(4, Math.round(4 * d)), Gravity.TOP));

        LinearLayout card = new LinearLayout(a);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(pad, pad, pad, pad);

        Bitmap logoBmp = GameActivity.loadAssetBitmap(a, "ui/menu_logo.png");
        if (logoBmp != null) {
            ImageView logo = new ImageView(a);
            logo.setImageBitmap(logoBmp);
            logo.setAdjustViewBounds(true);
            logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
            LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, Math.round(50 * d));
            llp.gravity = Gravity.CENTER_HORIZONTAL;
            llp.bottomMargin = Math.round(8 * d);
            card.addView(logo, llp);
        }

        TextView title = new TextView(a);
        title.setText("GPU DRIVER");
        title.setTextColor(TEXT_MAIN);
        title.setTextSize(19);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setLetterSpacing(0.08f);
        card.addView(title);

        TextView hint = new TextView(a);
        hint.setText("Changes take effect on restart. Shader cache rebuilds automatically per driver.");
        hint.setTextColor(TEXT_DIM);
        hint.setTextSize(12);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hintLp.topMargin = Math.round(4 * d);
        hintLp.bottomMargin = Math.round(12 * d);
        card.addView(hint, hintLp);

        ScrollView scroll = new ScrollView(a);
        LinearLayout list = new LinearLayout(a);
        list.setOrientation(LinearLayout.VERTICAL);
        for (Entry e : entries) {
            boolean isActive = matchesActive(e, active[0], active[1]);
            LinearLayout row = new LinearLayout(a);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            int rp = Math.round(12 * d);
            row.setPadding(rp, rp, rp, rp);
            GradientDrawable rowBg = new GradientDrawable();
            rowBg.setColor(isActive ? BG_ROW_ACTIVE : BG_ROW);
            rowBg.setCornerRadius(10 * d);
            rowBg.setStroke(Math.max(1, Math.round((isActive ? 2f : 1f) * d)),
                isActive ? ACCENT : ROW_BORDER);
            row.setBackground(rowBg);

            LinearLayout info = new LinearLayout(a);
            info.setOrientation(LinearLayout.VERTICAL);
            TextView nm = new TextView(a);
            nm.setText((isActive ? "\u25CF  " : "") + e.label);
            nm.setTextColor(isActive ? ACCENT : TEXT_MAIN);
            nm.setTextSize(14);
            nm.setTypeface(Typeface.DEFAULT_BOLD);
            info.addView(nm);

            TextView dt = new TextView(a);
            dt.setText(e.detail);
            dt.setTextColor(isActive ? TEXT_DIM_ON_DARK : TEXT_DIM);
            dt.setTextSize(11);
            info.addView(dt);
            row.addView(info, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            if (e.importedFolder != null) {
                Button del = makeButton(a, "Delete", Color.parseColor("#FCECEE"), Color.parseColor("#C83646"), d);
                GradientDrawable dgd = (GradientDrawable) del.getBackground();
                dgd.setStroke(Math.max(1, Math.round(d)), Color.parseColor("#E8B2BA"));
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, Math.round(36 * d));
                dlp.leftMargin = Math.round(8 * d);
                del.setOnClickListener(v -> {
                    deleteDir(e.importedFolder);
                    if (matchesActive(e, active[0], active[1])) {
                        try { saveDriverSetting(a, "system", ""); } catch (IOException ignored) {}
                    }
                    showPicker(a);
                });
                row.addView(del, dlp);
            }

            row.setOnClickListener(v -> {
                try {
                    saveDriverSetting(a, e.driverName, e.driverDir);
                    dismiss();
                    promptRestart(a, e.label);
                } catch (IOException ex) {
                    Toast.makeText(a, "Could not save driver: " + ex.getMessage(), Toast.LENGTH_LONG).show();
                }
            });

            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rlp.bottomMargin = Math.round(8 * d);
            list.addView(row, rlp);
        }
        scroll.addView(list);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        card.addView(scroll, slp);

        LinearLayout footer = new LinearLayout(a);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.END);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        flp.topMargin = Math.round(12 * d);

        Button imp = makeButton(a, "Import driver (.zip / .so)...", ACCENT, INDIGO, d);
        imp.setOnClickListener(v -> openImportDocument(a));
        footer.addView(imp, new LinearLayout.LayoutParams(0, Math.round(42 * d), 1f));

        Button close = makeButton(a, "Close", INDIGO, TEXT_ON_DARK, d);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, Math.round(42 * d));
        clp.leftMargin = Math.round(10 * d);
        close.setOnClickListener(v -> dismiss());
        footer.addView(close, clp);

        card.addView(footer, flp);
        cardFrame.addView(card, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        int maxW = Math.round(Math.min(540 * d, a.getResources().getDisplayMetrics().widthPixels * 0.90f));
        int maxH = Math.round(a.getResources().getDisplayMetrics().heightPixels * 0.88f);
        outer.addView(cardFrame, new FrameLayout.LayoutParams(maxW, maxH, Gravity.CENTER));
        dialog.setContentView(outer);
        applyFullScreen(dialog.getWindow());
        activeDialog = dialog;
        try { dialog.show(); } catch (RuntimeException e) { Log.w("dmhost", "DriverManager.showPicker failed", e); activeDialog = null; }
    }

    private static Button makeButton(Activity a, String text, int bg, int fg, float d) {
        Button b = new Button(a);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(fg);
        b.setTextSize(13);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        int hp = Math.round(14 * d);
        b.setPadding(hp, 0, hp, 0);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bg);
        gd.setCornerRadius(10 * d);
        b.setBackground(gd);
        return b;
    }

    private static void openImportDocument(Activity a) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[] { "application/zip", "application/octet-stream", "*/*" });
        try {
            a.startActivityForResult(i, REQUEST_IMPORT);
        } catch (RuntimeException e) {
            Toast.makeText(a, "Cannot open file picker: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    static void onActivityResult(Activity a, int req, int res, Intent data) {
        if (req != REQUEST_IMPORT || res != Activity.RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        new Thread(() -> {
            try {
                Entry imported = importUri(a, uri);
                saveDriverSetting(a, imported.driverName, imported.driverDir);
                a.runOnUiThread(() -> {
                    dismiss();
                    promptRestart(a, imported.label);
                });
            } catch (Exception e) {
                a.runOnUiThread(() -> Toast.makeText(a, "Driver import failed: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }, "driver-import").start();
    }

    private static Entry importUri(Activity a, Uri uri) throws IOException {
        String displayName = queryName(a, uri);
        String lower = displayName.toLowerCase(Locale.US);
        String baseId = sanitizeId(displayName.replaceAll("\\.(zip|so)$", ""));
        if (baseId.isEmpty()) baseId = "driver";
        File root = driversRoot(a);
        if (!root.isDirectory() && !root.mkdirs()) throw new IOException("Cannot create gpu_drivers directory");
        File dest = new File(root, baseId + "-" + (System.currentTimeMillis() % 100000L));
        if (!dest.mkdirs()) throw new IOException("Cannot create driver directory");

        try {
            if (lower.endsWith(".so")) {
                String libName = displayName.endsWith(".so") ? displayName : (baseId + ".so");
                File out = new File(dest, libName);
                try (InputStream in = a.getContentResolver().openInputStream(uri)) {
                    if (in == null) throw new IOException("Cannot open selected file");
                    copyToFile(in, out);
                }
                validateArm64Elf(out);
                markExecutable(out);
                writeMeta(new File(dest, "meta.json"), baseId, libName);
                return new Entry(baseId, "Imported · " + libName, libName, dest.getAbsolutePath() + "/", dest);
            }

            // Treat as .zip (AdrenoTools / Mesa driver package).
            String destCanon = dest.getCanonicalPath() + File.separator;
            int extracted = 0;
            try (InputStream raw = a.getContentResolver().openInputStream(uri);
                 ZipInputStream zis = new ZipInputStream(new BufferedInputStream(raw))) {
                if (raw == null) throw new IOException("Cannot open selected archive");
                ZipEntry ze;
                while ((ze = zis.getNextEntry()) != null) {
                    if (ze.isDirectory()) { zis.closeEntry(); continue; }
                    String name = ze.getName().replace('\\', '/');
                    if (name.startsWith("/") || name.contains("..")) {
                        throw new IOException("Unsafe path in zip: " + name);
                    }
                    String leaf = new File(name).getName();
                    if (!leaf.endsWith(".so") && !leaf.equals("meta.json") && !leaf.equalsIgnoreCase("NOTICE.txt")) {
                        zis.closeEntry();
                        continue;
                    }
                    File out = new File(dest, leaf);
                    if (!out.getCanonicalPath().startsWith(destCanon)) {
                        throw new IOException("Path escapes target directory: " + name);
                    }
                    copyToFile(zis, out);
                    if (leaf.endsWith(".so")) {
                        validateArm64Elf(out);
                        markExecutable(out);
                    }
                    extracted++;
                    zis.closeEntry();
                }
            }
            if (extracted == 0) throw new IOException("Archive contains no arm64 .so driver library");
            JSONObject meta = readJsonFile(new File(dest, "meta.json"));
            String libName = meta != null ? meta.optString("libraryName", "") : "";
            File lib = libName.isEmpty() ? findSingleSo(dest) : new File(dest, libName);
            if (lib == null || !lib.isFile()) throw new IOException("Could not determine driver .so library");
            String label = meta != null ? meta.optString("name", baseId) : baseId;
            return new Entry(label, "Imported · " + lib.getName(), lib.getName(), dest.getAbsolutePath() + "/", dest);
        } catch (IOException | RuntimeException e) {
            deleteDir(dest);
            throw e;
        }
    }

    private static void validateArm64Elf(File f) throws IOException {
        byte[] h = new byte[20];
        try (FileInputStream fis = new FileInputStream(f)) {
            if (fis.read(h) != h.length) throw new IOException(f.getName() + " is not a valid ELF library");
        }
        if (h[0] != 0x7f || h[1] != 'E' || h[2] != 'L' || h[3] != 'F' || h[4] != 2 || h[5] != 1) {
            throw new IOException(f.getName() + " is not a 64-bit little-endian ELF library");
        }
        int machine = (h[18] & 0xff) | ((h[19] & 0xff) << 8);
        if (machine != EM_AARCH64) {
            throw new IOException(f.getName() + " is not an arm64 (AArch64) library");
        }
    }

    private static void markExecutable(File f) {
        f.setReadable(true, false);
        f.setExecutable(true, false);
    }

    private static void promptRestart(Activity a, String label) {
        if (a.isFinishing() || a.isDestroyed()) return;
        dismiss();
        float d = a.getResources().getDisplayMetrics().density;
        int pad = Math.round(20 * d);
        Dialog dialog = new Dialog(a);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(true);

        FrameLayout outer = new FrameLayout(a);
        outer.setBackgroundColor(BG_BACKDROP);
        outer.setOnClickListener(v -> dismiss());
        outer.setPadding(pad, pad, pad, pad);

        FrameLayout cardFrame = new FrameLayout(a);
        cardFrame.setClickable(true);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(BG_CARD);
        cardBg.setCornerRadius(16 * d);
        cardBg.setStroke(Math.max(2, Math.round(2f * d)), INDIGO);
        cardFrame.setBackground(cardBg);
        cardFrame.setClipToOutline(true);

        View topBar = new View(a);
        topBar.setBackgroundColor(ACCENT);
        cardFrame.addView(topBar, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, Math.max(4, Math.round(4 * d)), Gravity.TOP));

        LinearLayout card = new LinearLayout(a);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(a);
        title.setText("DRIVER SELECTED");
        title.setTextColor(TEXT_MAIN);
        title.setTextSize(17);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setLetterSpacing(0.08f);
        card.addView(title);

        TextView msg = new TextView(a);
        msg.setText(label + " is saved. Restart now to apply it?");
        msg.setTextColor(TEXT_DIM);
        msg.setTextSize(13);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = Math.round(8 * d);
        mlp.bottomMargin = Math.round(16 * d);
        card.addView(msg, mlp);

        LinearLayout btns = new LinearLayout(a);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.END);
        Button later = makeButton(a, "Next launch", INDIGO, TEXT_ON_DARK, d);
        later.setOnClickListener(v -> dismiss());
        btns.addView(later, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, Math.round(40 * d)));

        Button now = makeButton(a, "Restart now", ACCENT, INDIGO, d);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, Math.round(40 * d));
        nlp.leftMargin = Math.round(10 * d);
        now.setOnClickListener(v -> restartApp(a));
        btns.addView(now, nlp);
        card.addView(btns);
        cardFrame.addView(card, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));

        int maxW = Math.round(Math.min(440 * d, a.getResources().getDisplayMetrics().widthPixels * 0.88f));
        outer.addView(cardFrame, new FrameLayout.LayoutParams(maxW, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        dialog.setContentView(outer);
        applyFullScreen(dialog.getWindow());
        activeDialog = dialog;
        try { dialog.show(); } catch (RuntimeException e) { Log.w("dmhost", "DriverManager.promptRestart failed", e); activeDialog = null; }
    }

    private static void restartApp(Activity a) {
        Intent launch = a.getPackageManager().getLaunchIntentForPackage(a.getPackageName());
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            a.startActivity(launch);
        }
        System.exit(0);
    }

    private static String queryName(Activity a, Uri uri) {
        Cursor c = null;
        try {
            c = a.getContentResolver().query(uri, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null);
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.isEmpty()) return n;
            }
        } catch (RuntimeException ignored) {
        } finally {
            if (c != null) c.close();
        }
        String last = uri.getLastPathSegment();
        return last == null ? "driver.zip" : last;
    }

    private static String sanitizeId(String s) {
        return s.toLowerCase(Locale.US).replaceAll("[^a-z0-9._-]+", "-").replaceAll("^-+|-+$", "");
    }

    private static File findSingleSo(File dir) {
        File[] files = dir.listFiles();
        if (files == null) return null;
        List<File> sos = new ArrayList<>();
        for (File f : files) if (f.isFile() && f.getName().endsWith(".so")) sos.add(f);
        Collections.sort(sos);
        return sos.isEmpty() ? null : sos.get(0);
    }

    private static JSONObject readAssetMeta(Activity a) {
        try (InputStream in = a.getAssets().open("driver/meta.json")) {
            return new JSONObject(readStream(in));
        } catch (IOException | JSONException ignored) {
            return null;
        }
    }

    private static JSONObject readJsonFile(File f) {
        if (!f.isFile()) return null;
        try { return new JSONObject(readText(f)); }
        catch (IOException | JSONException ignored) { return null; }
    }

    private static void writeMeta(File f, String name, String libName) throws IOException {
        try {
            JSONObject obj = new JSONObject();
            obj.put("name", name);
            obj.put("libraryName", libName);
            try (FileOutputStream fos = new FileOutputStream(f)) {
                fos.write(obj.toString(2).getBytes(StandardCharsets.UTF_8));
            }
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    private static void copyToFile(InputStream in, File out) throws IOException {
        byte[] buf = new byte[65536];
        try (FileOutputStream fos = new FileOutputStream(out)) {
            int n;
            while ((n = in.read(buf)) >= 0) fos.write(buf, 0, n);
        }
    }

    private static String readText(File f) throws IOException {
        try (FileInputStream fis = new FileInputStream(f)) { return readStream(fis); }
    }

    private static String readStream(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) >= 0) bos.write(buf, 0, n);
        return bos.toString(StandardCharsets.UTF_8.name());
    }

    private static void deleteDir(File dir) {
        if (dir == null || !dir.exists()) return;
        File[] kids = dir.listFiles();
        if (kids != null) for (File k : kids) deleteDir(k);
        dir.delete();
    }
}

package ch.plum.theforest;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.AssetManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;

/** Start screen: where the game data is, importing it, graphics preset / JIT cache, and starting the game. */
public class Launcher extends Activity {
    private static final int PICK_FOLDER = 1, PICK_PACK = 2, PICK_DRIVER = 3, PICK_EXPORT_LOG = 4;
    static final String PREFS = "theforest";
    static final String PREF_FULL_RES = "full_res";
    private TextView status;
    private ProgressBar bar;
    private Button play, importBtn, packBtn, clearJitBtn, driverBtn, importDrvBtn, removeDrvBtn, copyLogBtn, exportLogBtn;
    private CustomDriverManager customDrivers;
    private android.os.ParcelFileDescriptor packFd;
    private GameImporter importer;
    private final Handler ui = new Handler(Looper.getMainLooper());

    static File importDir(Activity a) { return new File(a.getExternalFilesDir(null), "game"); }
    static File obbDir(Activity a) { return a.getObbDir(); }
    static File gameDir(Activity a) {
        File imp = importDir(a);
        if (GameImporter.installed(imp)) return imp;
        File obb = obbDir(a);
        if (obb != null && GameImporter.installed(obb)) return obb;
        return imp;
    }
    static File userDir(Activity a) { return new File(a.getExternalFilesDir(null), "user"); }

    private static long dirSize(File f) {
        if (f == null || !f.exists()) return 0;
        if (f.isFile()) return f.length();
        long sum = 0;
        File[] list = f.listFiles();
        if (list != null) for (File c : list) sum += dirSize(c);
        return sum;
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] list = f.listFiles();
        if (list != null) for (File c : list) deleteTree(c);
        f.delete();
    }

    private void updateJitCacheButton() {
        if (clearJitBtn == null) return;
        long bytes = dirSize(new File(userDir(this), "jit_cache"));
        String sz = bytes > 0
                ? String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0))
                : getString(R.string.status_jit_cache_empty);
        clearJitBtn.setText(getString(R.string.btn_clear_jit_cache, sz));
        clearJitBtn.setEnabled(bytes > 0);
    }

    /** Extract bundled open-source Mono 4.8 BCL DLLs into userDir/mono_bcl (refreshed on APK update). */
    static void ensureMonoBcl(Context ctx, File userDir) {
        File dst = new File(userDir, "mono_bcl");
        dst.mkdirs();
        try {
            long apkTs = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).lastUpdateTime;
            File stamp = new File(dst, ".apk_ts_" + apkTs);
            boolean refresh = !stamp.isFile();
            AssetManager am = ctx.getAssets();
            String[] names = am.list("mono_bcl");
            if (names == null) return;
            byte[] buf = new byte[65536];
            for (String n : names) {
                File out = new File(dst, n);
                if (!refresh && out.isFile() && out.length() > 0) continue;
                try (InputStream in = am.open("mono_bcl/" + n);
                     OutputStream os = new FileOutputStream(out)) {
                    int k;
                    while ((k = in.read(buf)) > 0) os.write(buf, 0, k);
                }
            }
            if (refresh) {
                File[] old = dst.listFiles();
                if (old != null) for (File f : old) if (f.getName().startsWith(".apk_ts_")) f.delete();
                try (FileOutputStream os = new FileOutputStream(stamp)) { os.write('1'); }
            }
        } catch (Exception e) {
            Log.e("TheForest", "ensureMonoBcl failed: " + e.getMessage());
        }
    }

    private void updateDriverControls() {
        if (driverBtn == null || customDrivers == null) return;
        String mode = customDrivers.getMode();
        String modeLabel;
        if ("system".equals(mode)) {
            modeLabel = getString(R.string.drv_mode_system);
        } else if ("turnip".equals(mode) && customDrivers.hasBundledTurnip()) {
            modeLabel = getString(R.string.drv_mode_turnip);
        } else if ("custom".equals(mode)) {
            modeLabel = customDrivers.hasInstalled()
                    ? getString(R.string.drv_mode_custom, customDrivers.getName())
                    : getString(R.string.drv_mode_custom_none);
        } else {
            modeLabel = getString(R.string.drv_mode_auto);
        }
        driverBtn.setText(getString(R.string.btn_vulkan_driver, modeLabel));
        if (removeDrvBtn != null) {
            boolean has = customDrivers.hasInstalled();
            removeDrvBtn.setVisibility(has ? View.VISIBLE : View.GONE);
            if (has) removeDrvBtn.setText(getString(R.string.btn_remove_driver, customDrivers.getName()));
        }
    }

    private void cycleDriverMode() {
        String[] modes = customDrivers.hasBundledTurnip()
                ? new String[] { "auto", "turnip", "system", "custom" }
                : new String[] { "auto", "system", "custom" };
        String cur = customDrivers.getMode();
        int idx = 0;
        for (int i = 0; i < modes.length; i++) if (modes[i].equals(cur)) idx = i;
        customDrivers.setMode(modes[(idx + 1) % modes.length]);
        updateDriverControls();
    }

    private void pickCustomDriver() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        try {
            startActivityForResult(i, PICK_DRIVER);
        } catch (Exception e) {
            status.setText(getString(R.string.drv_err_read, String.valueOf(e.getMessage())));
        }
    }

    private String buildDiagnosticHeader() {
        String abi = android.os.Build.SUPPORTED_ABIS.length > 0 ? android.os.Build.SUPPORTED_ABIS[0] : "?";
        String customInfo = customDrivers.hasInstalled()
                ? (customDrivers.getName() + " (" + customDrivers.getPath() + ")")
                : "none";
        String lastNative = readSmallFile(new File(userDir(this), "vk_driver_last.txt"), "(not started yet)").trim();
        boolean fullRes = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(PREF_FULL_RES, false);
        return "=== TheForest Diagnostics ===\n"
                + "App: " + BuildConfig.VERSION_NAME + " (versionCode=" + BuildConfig.VERSION_CODE
                + ", mode=" + (BuildConfig.LAZY_JIT ? "Lazy JIT" : "AOT") + ")\n"
                + "Device: " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL
                + " (Android " + android.os.Build.VERSION.RELEASE + ", SDK " + android.os.Build.VERSION.SDK_INT + ", ABI " + abi + ")\n"
                + "Resolution: " + (fullRes ? "Full native" : ("max " + ForestActivity.RENDER_MAX + "px")) + "\n"
                + "Vulkan Driver Config: " + customDrivers.getMode() + " | Custom: " + customInfo + "\n"
                + "Vulkan Driver Last Active: " + lastNative + "\n"
                + "=============================\n";
    }

    private void copyDiagnosticLog() {
        String header = buildDiagnosticHeader();
        String body = LogExporter.readFilteredTail(new File(userDir(this), "runtime.log"), 100);
        android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(android.content.ClipData.newPlainText("TheForest log", header + body));
        }
        status.setText(R.string.status_log_copied);
    }

    private void exportDiagnosticLog() {
        Intent i = LogExporter.createExportIntent("theforest");
        try {
            startActivityForResult(i, PICK_EXPORT_LOG);
        } catch (Exception e) {
            status.setText(getString(R.string.status_log_export_failed, String.valueOf(e.getMessage())));
        }
    }

    private static String readSmallFile(File f, String fallback) {
        if (!f.isFile()) return fallback;
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.min(f.length(), 2048L)];
            int n = in.read(buf);
            return n > 0 ? new String(buf, 0, n, java.nio.charset.StandardCharsets.UTF_8) : fallback;
        } catch (Exception e) {
            return fallback;
        }
    }

    private static String readLogTail100(File f) {
        if (!f.isFile()) return "(no log yet)\n";
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            long len = raf.length();
            int cap = (int) Math.min(len, 32768L);
            raf.seek(len - cap);
            byte[] buf = new byte[cap];
            raf.readFully(buf);
            String[] lines = new String(buf, java.nio.charset.StandardCharsets.UTF_8).split("\n");
            int start = Math.max(0, lines.length - 100);
            StringBuilder sb = new StringBuilder();
            for (int i = start; i < lines.length; i++) sb.append(lines[i]).append('\n');
            return sb.toString();
        } catch (Exception e) {
            return "Log read error: " + e.getMessage() + "\n";
        }
    }

    private int dp(int v) { return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (!isTaskRoot() && Intent.ACTION_MAIN.equals(getIntent().getAction())
                && getIntent().hasCategory(Intent.CATEGORY_LAUNCHER)) {
            finish();
            return;
        }
        importDir(this).mkdirs();
        userDir(this).mkdirs();
        customDrivers = new CustomDriverManager(this, getSharedPreferences(PREFS, MODE_PRIVATE));
        ensureMonoBcl(this, userDir(this));
        QualityPreset.ensureDefault(this, userDir(this));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(32), dp(28), dp(32), dp(28));
        col.setBackgroundColor(Color.rgb(14, 22, 18));

        TextView title = new TextView(this);
        title.setText("THE FOREST");
        title.setTextColor(Color.rgb(225, 232, 220));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 34);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        col.addView(title);
        TextView sub = new TextView(this);
        sub.setText(getString(BuildConfig.LAZY_JIT ? R.string.subtitle_lazy : R.string.subtitle_aot, BuildConfig.VERSION_NAME));
        sub.setTextColor(Color.rgb(155, 180, 160));
        sub.setPadding(0, 0, 0, dp(20));
        col.addView(sub);

        status = new TextView(this);
        status.setTextColor(Color.rgb(230, 235, 230));
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        status.setPadding(0, 0, 0, dp(12));
        col.addView(status);
        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        bar.setVisibility(View.GONE);
        col.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(14)));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(12), 0, 0);
        play = new Button(this);
        play.setText(R.string.btn_play);
        play.setOnClickListener(v -> startGame());
        importBtn = new Button(this);
        importBtn.setText(R.string.btn_import_folder);
        importBtn.setOnClickListener(v -> pickFolder());
        packBtn = new Button(this);
        packBtn.setText(R.string.btn_import_pack);
        packBtn.setOnClickListener(v -> pickPack());
        LinearLayout.LayoutParams wp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(play, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f));
        row.addView(importBtn, wp);
        row.addView(packBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f));
        col.addView(row);

        CheckBox fullRes = new CheckBox(this);
        fullRes.setText(getString(R.string.cb_full_res, ForestActivity.RENDER_MAX));
        fullRes.setTextColor(Color.rgb(225, 232, 225));
        fullRes.setPadding(dp(4), dp(12), 0, 0);
        fullRes.setChecked(getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(PREF_FULL_RES, false));
        fullRes.setOnCheckedChangeListener((v, on) ->
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(PREF_FULL_RES, on).apply());
        col.addView(fullRes);

        LinearLayout drvRow = new LinearLayout(this);
        drvRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = dp(8);
        driverBtn = new Button(this);
        driverBtn.setOnClickListener(v -> cycleDriverMode());
        importDrvBtn = new Button(this);
        importDrvBtn.setText(R.string.btn_import_driver);
        importDrvBtn.setOnClickListener(v -> pickCustomDriver());
        removeDrvBtn = new Button(this);
        removeDrvBtn.setOnClickListener(v -> {
            customDrivers.remove();
            updateDriverControls();
            status.setText(R.string.drv_removed);
        });
        drvRow.addView(driverBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f));
        drvRow.addView(importDrvBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        drvRow.addView(removeDrvBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f));
        col.addView(drvRow, dlp);
        updateDriverControls();

        LinearLayout utilRow = new LinearLayout(this);
        utilRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ulp.topMargin = dp(8);
        Button presetBtn = new Button(this);
        presetBtn.setText(R.string.btn_mobile_preset);
        presetBtn.setOnClickListener(v -> {
            boolean ok = QualityPreset.applyMobilePreset(userDir(this));
            status.setText(ok ? R.string.status_preset_applied : R.string.status_preset_failed);
        });
        utilRow.addView(presetBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        if (BuildConfig.LAZY_JIT) {
            clearJitBtn = new Button(this);
            clearJitBtn.setOnClickListener(v -> {
                deleteTree(new File(userDir(this), "jit_cache"));
                updateJitCacheButton();
                status.setText(R.string.status_jit_cache_cleared);
            });
            LinearLayout.LayoutParams jlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            jlp.leftMargin = dp(8);
            utilRow.addView(clearJitBtn, jlp);
        }
        col.addView(utilRow, ulp);

        LinearLayout logRow = new LinearLayout(this);
        logRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        llp.topMargin = dp(8);
        copyLogBtn = new Button(this);
        copyLogBtn.setText(R.string.btn_copy_log);
        copyLogBtn.setOnClickListener(v -> copyDiagnosticLog());
        logRow.addView(copyLogBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        exportLogBtn = new Button(this);
        exportLogBtn.setText(R.string.btn_export_log);
        exportLogBtn.setOnClickListener(v -> exportDiagnosticLog());
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        elp.leftMargin = dp(8);
        logRow.addView(exportLogBtn, elp);
        col.addView(logRow, llp);

        TextView help = new TextView(this);
        help.setTextColor(Color.rgb(145, 165, 150));
        help.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        help.setPadding(0, dp(20), 0, 0);
        help.setText(getString(R.string.help_text,
                importDir(this).getAbsolutePath(),
                obbDir(this) != null ? obbDir(this).getAbsolutePath() : "Android/obb/ch.plum.theforest",
                userDir(this).getAbsolutePath()));
        col.addView(help);

        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.setBackgroundColor(Color.rgb(14, 22, 18));
        sv.addView(col);
        setContentView(sv);
        refresh();
    }

    @Override protected void onResume() {
        super.onResume();
        if (play != null && importer == null) refresh();
    }

    private void refresh() {
        updateJitCacheButton();
        updateDriverControls();
        boolean ok = GameImporter.installed(gameDir(this));
        File pack = ok ? null : GameImporter.findPack(obbDir(this), GameImporter.HUB_FALLBACK);
        if (pack != null && importer == null) { unpack(pack, pack::delete); return; }
        play.setEnabled(ok);
        if (ok) {
            String src = getString(gameDir(this).equals(importDir(this))
                    ? R.string.status_source_imported : R.string.status_source_hub);
            status.setText(getString(R.string.status_data_found, src));
        } else {
            status.setText(R.string.status_no_data);
        }
    }

    private void unpack(File pack, Runnable afterwards) {
        play.setEnabled(false);
        importBtn.setEnabled(false);
        packBtn.setEnabled(false);
        bar.setVisibility(View.VISIBLE);
        importer = new GameImporter(this, obbDir(this), (file, done, total, bps) -> ui.post(() -> {
            bar.setProgress(total > 0 ? (int) (done * 1000 / total) : 0);
            String rate = bps > 0 ? String.format(Locale.ROOT, " (%.0f MB/s)", bps / 1e6) : "";
            status.setText(getString(R.string.progress_extracting, file, done / 1e9, total / 1e9, rate));
        }));
        final GameImporter imp = importer;
        final android.os.ParcelFileDescriptor pfd = packFd;
        new Thread(() -> {
            GameImporter.Result r;
            if (pfd != null) {
                try (java.io.FileInputStream fis = new java.io.FileInputStream(pfd.getFileDescriptor())) {
                    r = imp.extractPack(fis.getChannel(), afterwards);
                } catch (Exception e) {
                    r = new GameImporter.Result(false, getString(R.string.imp_extract_failed, String.valueOf(e.getMessage())));
                }
            } else {
                r = imp.extractPack(pack, afterwards);
            }
            final GameImporter.Result res = r;
            ui.post(() -> {
                importer = null;
                if (packFd != null) { try { packFd.close(); } catch (Exception ignored) { } packFd = null; }
                bar.setVisibility(View.GONE);
                importBtn.setEnabled(true);
                packBtn.setEnabled(true);
                boolean ok = GameImporter.installed(gameDir(this));
                play.setEnabled(ok);
                status.setText(ok ? getString(R.string.status_ready_to_play, res.message) : res.message);
            });
        }, "unpack").start();
    }

    private void startGame() {
        startActivity(new Intent(this, ForestActivity.class));
    }

    private void pickPack() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[] { "application/zip", "application/x-zip-compressed", "application/octet-stream" });
        startActivityForResult(i, PICK_PACK);
    }

    private void pickFolder() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        startActivityForResult(i, PICK_FOLDER);
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == PICK_EXPORT_LOG) {
            if (res != RESULT_OK || data == null || data.getData() == null) return;
            final Uri dst = data.getData();
            final String hdr = buildDiagnosticHeader();
            final File udir = userDir(this);
            status.setText(R.string.status_log_exporting);
            new Thread(() -> {
                try {
                    String content = LogExporter.buildFullExport(hdr, udir, "runtime.log");
                    long n = LogExporter.writeToUri(getContentResolver(), dst, content);
                    ui.post(() -> status.setText(getString(R.string.status_log_exported, Math.max(1L, (n + 1023L) / 1024L))));
                } catch (Exception e) {
                    ui.post(() -> status.setText(getString(R.string.status_log_export_failed, String.valueOf(e.getMessage()))));
                }
            }, "log-export").start();
            return;
        }
        if (req == PICK_DRIVER) {
            if (res != RESULT_OK || data == null || data.getData() == null) return;
            final Uri drvUri = data.getData();
            status.setText(R.string.drv_importing);
            new Thread(() -> {
                CustomDriverManager.Result r = customDrivers.importUri(drvUri);
                ui.post(() -> {
                    updateDriverControls();
                    status.setText(r.message);
                });
            }, "drv-import").start();
            return;
        }
        if (req == PICK_PACK && res == RESULT_OK && data != null && data.getData() != null) {
            Uri doc = data.getData();
            try {
                packFd = getContentResolver().openFileDescriptor(doc, "r");
                if (packFd == null) { status.setText(R.string.status_pack_unreadable); return; }
                unpack(null, () -> {
                    try { android.provider.DocumentsContract.deleteDocument(getContentResolver(), doc); } catch (Exception ignored) { }
                });
            } catch (Exception e) {
                status.setText(getString(R.string.status_pack_unreadable_err, String.valueOf(e.getMessage())));
            }
            return;
        }
        if (req != PICK_FOLDER || res != RESULT_OK || data == null || data.getData() == null) return;
        Uri tree = data.getData();
        play.setEnabled(false);
        importBtn.setEnabled(false);
        bar.setVisibility(View.VISIBLE);
        importer = new GameImporter(this, importDir(this), (file, done, total, bps) -> ui.post(() -> {
            bar.setProgress(total > 0 ? (int) (done * 1000 / total) : 0);
            String rate = bps > 0 ? String.format(Locale.ROOT, " (%.0f MB/s)", bps / 1e6) : "";
            status.setText(getString(R.string.progress_copying, file, done / 1e9, total / 1e9, rate));
        }));
        new Thread(() -> {
            GameImporter.Result r = importer.importTree(tree);
            ui.post(() -> {
                importer = null;
                bar.setVisibility(View.GONE);
                importBtn.setEnabled(true);
                refresh();
                if (!r.ok || !GameImporter.installed(gameDir(this))) status.setText(r.message);
                else status.setText(getString(R.string.status_ready_to_play, r.message));
            });
        }, "import").start();
    }
}

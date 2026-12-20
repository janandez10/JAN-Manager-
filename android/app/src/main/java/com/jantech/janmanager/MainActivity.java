package com.jantech.janmanager;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.*;

/**
 * JAN Manager (offline). Everything runs on the phone: the web UI is bundled in assets,
 * and the Java side decompiles (manifest, original files, JADX Java), compiles and signs APKs.
 */
public class MainActivity extends Activity {
    private static final int REQ_PICK = 71;

    private WebView web;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private String pickKind = "apk";
    private File pickedApk, pickedZip, outProject, outJava, outApk;
    private String pickedName = "app", manifestText = "";
    private volatile boolean busy = false;

    @SuppressLint("SetJavaScriptEnabled")
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        web = new WebView(this);
        setContentView(web);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        web.setBackgroundColor(0xFF0E1116);
        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient());
        web.addJavascriptInterface(new Bridge(), "Jan");
        web.loadUrl("file:///android_asset/web/index.html");
    }

    @Override public void onBackPressed() { moveTaskToBack(true); }

    // ── events to the page ──
    private void emit(JSONObject o) {
        final String js = "window.onJan && window.onJan(" + o.toString() + ")";
        ui.post(() -> web.evaluateJavascript(js, null));
    }
    private void ev(String t, String k, Object v) {
        try { JSONObject o = new JSONObject(); o.put("t", t); if (k != null) o.put(k, v); emit(o); } catch (Exception ignored) {}
    }
    private void log(String line) { ev("log", "line", line); }

    private File files(String n) { return new File(getCacheDir(), n); }

    // ── bridge ──
    public class Bridge {
        @JavascriptInterface public void pick(String kind) {
            pickKind = kind;
            ui.post(() -> {
                Intent i = new Intent(Intent.ACTION_GET_CONTENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE);
                startActivityForResult(Intent.createChooser(i, "apk".equals(kind) ? "Choose an APK" : "Choose a JAN Manager project .zip"), REQ_PICK);
            });
        }

        @JavascriptInterface public void decompile(boolean withJava) {
            if (pickedApk == null) { ev("error", "message", "Choose an APK first."); return; }
            if (!startBusy()) return;
            final File apk = pickedApk; final String name = pickedName;
            new Thread(null, () -> {
                try {
                    outProject = files("project.zip"); outJava = null;
                    long t0 = System.currentTimeMillis();
                    String nm = Engine.safeName(name);
                    File jz = null; int jn = 0;
                    if (withJava) {
                        try {
                            String mf = Engine.manifestOf(apk);
                            jz = files("java.zip");
                            jn = JavaStage.run(apk, mf, jz, nm, false, MainActivity.this::log);
                            outJava = jz;
                        } catch (Throwable t) {
                            jz = null; outJava = null;
                            ev("javafail", "message", describe(t));
                        }
                    }
                    Engine.Result r = Engine.decompile(apk, outProject, name, MainActivity.this::log, jz);
                    manifestText = r.manifest;
                    JSONObject o = new JSONObject();
                    o.put("t", "stage1"); o.put("name", r.name); o.put("files", r.files); o.put("mb", outProject.length() / 1048576.0);
                    o.put("seconds", (System.currentTimeMillis() - t0) / 1000.0); o.put("manifest", r.manifest.length() > 6000 ? r.manifest.substring(0, 6000) + "\n…" : r.manifest);
                    emit(o);
                    if (jz != null) { JSONObject j = new JSONObject(); j.put("t", "java"); j.put("classes", jn); j.put("mb", jz.length() / 1048576.0); emit(j); }
                    ev("done", null, null);
                } catch (Throwable t) {
                    ev("error", "message", describe(t));
                } finally { busy = false; }
            }, "decompile", 256L * 1024 * 1024).start();
        }

        @JavascriptInterface public void compile() {
            if (pickedZip == null) { ev("error", "message", "Choose a project .zip first."); return; }
            if (!startBusy()) return;
            final File zip = pickedZip;
            new Thread(null, () -> {
                try {
                    File work = files("work"); deleteTree(work);
                    Engine.Result r = Engine.compile(zip, work, new ApkSign(MainActivity.this), MainActivity.this::log, javaCompiler());
                    outApk = r.file;
                    JSONObject o = new JSONObject();
                    o.put("t", "compiled"); o.put("name", r.name); o.put("mb", r.file.length() / 1048576.0);
                    o.put("modified", new org.json.JSONArray(r.modified)); o.put("added", new org.json.JSONArray(r.added)); o.put("deleted", new org.json.JSONArray(r.deleted));
                    o.put("warnings", new org.json.JSONArray(r.warnings));
                    emit(o);
                } catch (Throwable t) {
                    ev("error", "message", describe(t));
                } finally { busy = false; }
            }, "compile", 64L * 1024 * 1024).start();
        }

        @JavascriptInterface public void save(String which) {
            File f = "project".equals(which) ? outProject : "java".equals(which) ? outJava : outApk;
            if (f == null || !f.exists()) { ev("error", "message", "Nothing to save yet."); return; }
            String suffix = "project".equals(which) ? "-project.zip" : "java".equals(which) ? "-java.zip" : "-rebuilt.apk";
            String base = "apk".equals(which) ? pickedZipName() : pickedName;
            final String fname = Engine.safeName(base) + suffix;
            new Thread(() -> {
                try {
                    String where = saveToDownloads(f, fname, "apk".equals(which));
                    ev("saved", "where", where);
                } catch (Throwable t) { ev("error", "message", "Save failed: " + describe(t)); }
            }).start();
        }

        @JavascriptInterface public void search(String query, boolean cs) {
            final File src = pickedZip != null ? pickedZip : outProject;
            if (src == null || !src.exists()) { ev("error", "message", "Decompile an APK or choose a project .zip first, then search it."); return; }
            if (query == null || query.trim().isEmpty()) { ev("error", "message", "Type something to search for."); return; }
            new Thread(() -> {
                try {
                    java.util.List<Search.Hit> hits = Search.run(src, query.trim(), cs, 300);
                    org.json.JSONArray arr = new org.json.JSONArray();
                    for (Search.Hit h : hits) { JSONObject o = new JSONObject(); o.put("f", h.file); o.put("l", h.line); o.put("x", h.text); arr.put(o); }
                    JSONObject o = new JSONObject(); o.put("t", "found"); o.put("hits", arr); o.put("q", query.trim()); emit(o);
                } catch (Throwable t) { ev("error", "message", "Search failed: " + describe(t)); }
            }).start();
        }

        @JavascriptInterface public void installApk() {
            if (outApk == null) return;
            ev("error", "message", "Save the APK, then open it from your Downloads folder to install it.");
        }
    }

    private Engine.JavaCompiler javaCompiler() {
        try {
            File jar = new File(getFilesDir(), "android.jar");
            if (!jar.exists() || jar.length() < 1000000) {
                try (InputStream in = getAssets().open("android.jar"); OutputStream out = new FileOutputStream(jar)) { copy(in, out); }
            }
            return new JavaPatch(jar);
        } catch (Throwable t) { return null; }
    }

    private String pickedZipName() { return pickedName; }

    private boolean startBusy() {
        if (busy) { ev("error", "message", "Still working on the previous task."); return false; }
        busy = true; return true;
    }

    static String describe(Throwable t) {
        if (t instanceof OutOfMemoryError) return "The phone ran out of memory for this app. Close other apps and try again, or turn off the Java option.";
        StringBuilder sb = new StringBuilder();
        int depth = 0;
        for (Throwable c = t; c != null && depth < 6; c = c.getCause(), depth++) {
            sb.append(depth == 0 ? "" : "\nCaused by: ").append(c.getClass().getName());
            if (c.getMessage() != null) sb.append(": ").append(c.getMessage());
            StackTraceElement[] st = c.getStackTrace();
            for (int i = 0; i < Math.min(4, st.length); i++) sb.append("\n  at ").append(st[i]);
        }
        return sb.toString();
    }

    static void deleteTree(File f) { Engine.deleteTree(f); }

    private String saveToDownloads(File src, String name, boolean apk) throws IOException {
        String mime = apk ? "application/vnd.android.package-archive" : "application/zip";
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.Downloads.DISPLAY_NAME, name);
            v.put(MediaStore.Downloads.MIME_TYPE, mime);
            v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/JAN Manager");
            Uri u = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (u == null) throw new IOException("Could not create the file in Downloads");
            try (InputStream in = new FileInputStream(src); OutputStream out = getContentResolver().openOutputStream(u)) { copy(in, out); }
            return "Downloads/JAN Manager/" + name;
        }
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "JAN Manager");
        dir.mkdirs();
        File dst = new File(dir, name);
        try (InputStream in = new FileInputStream(src); OutputStream out = new FileOutputStream(dst)) { copy(in, out); }
        return "Downloads/JAN Manager/" + name;
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] b = new byte[1 << 16]; int n;
        while ((n = in.read(b)) > 0) out.write(b, 0, n);
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_PICK || res != RESULT_OK || data == null || data.getData() == null) return;
        final Uri u = data.getData(); final String kind = pickKind;
        new Thread(() -> {
            try {
                String disp = "app";
                try (Cursor c = getContentResolver().query(u, null, null, null, null)) {
                    if (c != null && c.moveToFirst()) { int i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME); if (i >= 0) disp = c.getString(i); }
                }
                File dst = files("apk".equals(kind) ? "input.apk" : "input.zip");
                ev("log", "line", "Reading " + disp + "…");
                try (InputStream in = getContentResolver().openInputStream(u); OutputStream out = new FileOutputStream(dst)) { copy(in, out); }
                String nm = Engine.safeName(disp);
                if (nm.endsWith("-project")) nm = nm.substring(0, nm.length() - 8);
                JSONObject o = new JSONObject();
                o.put("t", "picked"); o.put("kind", kind); o.put("name", disp); o.put("mb", dst.length() / 1048576.0);
                if ("apk".equals(kind)) { pickedApk = dst; pickedName = nm; } else { pickedZip = dst; pickedName = nm; }
                emit(o);
            } catch (Throwable t) { ev("error", "message", "Could not read that file: " + describe(t)); }
        }).start();
    }
}

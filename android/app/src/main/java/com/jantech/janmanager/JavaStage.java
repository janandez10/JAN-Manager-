package com.jantech.janmanager;

import jadx.api.JadxArgs;
import jadx.api.JadxDecompiler;
import jadx.api.JavaClass;
import jadx.api.security.IJadxSecurity;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.*;

/** Decompiles the app's own classes to readable Java with JADX, running fully on the phone. */
public final class JavaStage {
    private JavaStage() {}

    /** Package prefixes that belong to the app itself (manifest package + component names). */
    static List<String> appPrefixes(String manifest) {
        Set<String> out = new LinkedHashSet<>();
        java.util.regex.Matcher m = Pattern.compile("package=\"([\\w.]+)\"").matcher(manifest);
        String pkg = m.find() ? m.group(1) : null;
        if (pkg != null) out.add(pkg);
        m = Pattern.compile("android:name=\"([\\w.$]+)\"").matcher(manifest);
        while (m.find()) {
            String n = m.group(1);
            if (n.startsWith(".") ) continue;
            if (n.startsWith("android.") || n.startsWith("com.google.") || n.startsWith("androidx.")) continue;
            int i = n.lastIndexOf('.');
            if (i > 0 && n.indexOf('.') != i) out.add(n.substring(0, i));
        }
        return new ArrayList<>(out);
    }

    public static int run(File apk, String manifest, File outZip, String name, boolean everything, Engine.Log log) throws Exception {
        List<String> prefixes = appPrefixes(manifest);
        File tmp = new File(outZip.getParentFile(), "dex");
        MainActivity.deleteTree(tmp); tmp.mkdirs();
        // Decompile one classes*.dex at a time so memory is released in between.
        List<File> dexes = new ArrayList<>();
        try (ZipFile zf = new ZipFile(apk)) {
            for (Enumeration<? extends ZipEntry> en = zf.entries(); en.hasMoreElements();) {
                ZipEntry e = en.nextElement();
                if (!e.getName().matches("classes\\d*\\.dex")) continue;
                File d = new File(tmp, e.getName());
                try (InputStream in = zf.getInputStream(e); OutputStream o = new FileOutputStream(d)) { byte[] b = new byte[1 << 16]; int n; while ((n = in.read(b)) > 0) o.write(b, 0, n); }
                dexes.add(d);
            }
        }
        if (dexes.isEmpty()) throw new IOException("This APK has no code (classes.dex)");
        Collections.sort(dexes);
        int count = 0, failed = 0;
        try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(outZip), 1 << 16))) {
            Set<String> written = new HashSet<>();
            for (File dex : dexes) {
                log.log("Loading " + dex.getName() + "…");
                JadxArgs args = new JadxArgs();
                args.setInputFiles(Collections.singletonList(dex));
                args.setSkipResources(true);
                args.setThreadsCount(1);
                args.setCodeCache(new jadx.api.impl.NoOpCodeCache());
                args.setSecurity(new IJadxSecurity() {
                    @Override public String verifyAppPackage(String appPackage) { return appPackage; }
                    @Override public org.w3c.dom.Document parseXml(InputStream in) {
                        try { return javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(in); }
                        catch (Exception e) { throw new RuntimeException("XML parse failed", e); }
                    }
                });
                try (JadxDecompiler jd = new JadxDecompiler(args)) {
                    jd.load();
                    List<String> names = new ArrayList<>();
                    List<JavaClass> pick = new ArrayList<>();
                    for (JavaClass c : jd.getClasses()) {
                        String fn = c.getFullName();
                        boolean mine = everything;
                        if (!mine) for (String p : prefixes) if (fn.equals(p) || fn.startsWith(p + ".")) { mine = true; break; }
                        if (mine) pick.add(c);
                    }
                    log.log(dex.getName() + ": " + pick.size() + " app classes");
                    int i = 0;
                    for (JavaClass c : pick) {
                        String path = name + "/java/" + c.getFullName().replace('.', '/') + ".java";
                        if (!written.add(path)) continue;
                        String code;
                        try { code = c.getCode(); }
                        catch (OutOfMemoryError oom) { System.gc(); code = "// JAN Manager: ran out of memory decompiling this class\n"; failed++; }
                        catch (Throwable t) { code = "// JAN Manager: could not decompile this class: " + t + "\n"; failed++; }
                        if (code == null) continue;
                        zos.putNextEntry(new ZipEntry(path));
                        zos.write(code.getBytes(StandardCharsets.UTF_8));
                        zos.closeEntry();
                        count++;
                        if (++i % 25 == 0) log.log("  " + i + " / " + pick.size());
                    }
                } catch (OutOfMemoryError oom) {
                    System.gc();
                    log.log("Out of memory loading " + dex.getName() + " — skipped");
                    failed++;
                }
                System.gc();
            }
        }
        MainActivity.deleteTree(tmp);
        if (count == 0) throw new IOException(failed > 0 ? "The phone ran out of memory for this app." : "No app classes found to decompile");
        if (failed > 0) log.log(failed + " class/file(s) could not be decompiled");
        return count;
    }
}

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
        log.log("Loading code…");
        JadxArgs args = new JadxArgs();
        args.setInputFiles(Collections.singletonList(apk));
        args.setSkipResources(true);
        args.setThreadsCount(2);
        // JADX's default security helper uses XML parser features Android's parser rejects; use a plain parser instead.
        args.setSecurity(new IJadxSecurity() {
            @Override public String verifyAppPackage(String appPackage) { return appPackage; }
            @Override public org.w3c.dom.Document parseXml(InputStream in) {
                try {
                    javax.xml.parsers.DocumentBuilderFactory f = javax.xml.parsers.DocumentBuilderFactory.newInstance();
                    return f.newDocumentBuilder().parse(in);
                } catch (Exception e) { throw new RuntimeException("XML parse failed", e); }
            }
        });
        int count = 0;
        try (JadxDecompiler jd = new JadxDecompiler(args);
             ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(outZip), 1 << 16))) {
            jd.load();
            List<JavaClass> classes = new ArrayList<>(jd.getClasses());
            List<JavaClass> pick = new ArrayList<>();
            for (JavaClass c : classes) {
                String fn = c.getFullName();
                boolean mine = everything;
                if (!mine) for (String p : prefixes) if (fn.equals(p) || fn.startsWith(p + ".")) { mine = true; break; }
                if (mine) pick.add(c);
            }
            if (pick.isEmpty() && !everything) { log.log("No classes matched the app's packages — decompiling everything."); pick = classes; }
            log.log("Decompiling " + pick.size() + " classes…");
            int i = 0;
            for (JavaClass c : pick) {
                String code;
                try { code = c.getCode(); } catch (Throwable t) { code = "// JAN Manager: could not decompile this class: " + t + "\n"; }
                if (code == null) continue;
                String path = name + "/java/" + c.getFullName().replace('.', '/') + ".java";
                zos.putNextEntry(new ZipEntry(path));
                zos.write(code.getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
                count++;
                if (++i % 25 == 0) log.log("  " + i + " / " + pick.size());
            }
        }
        if (count == 0) throw new IOException("JADX produced no Java source");
        return count;
    }
}

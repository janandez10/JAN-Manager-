package com.jantech.janmanager;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** CI check: decompile a real APK with Java, edit one class, recompile, verify the result.   args: apk androidJar */
public class E2E {
    public static void main(String[] a) throws Exception {
        File apk = new File(a[0]), androidJar = new File(a[1]);
        File tmp = Files.createTempDirectory("e2e").toFile();
        Engine.Log log = s -> System.out.println("  " + s);
        String mf = Engine.manifestOf(apk);
        File jz = new File(tmp, "j.zip");
        int n = JavaStage.run(apk, mf, jz, "App", false, log);
        System.out.println("java classes: " + n);
        File zip = new File(tmp, "p.zip");
        Engine.decompile(apk, zip, "App", log, jz);
        // pick the smallest non-trivial class to edit
        String pick = null; long best = Long.MAX_VALUE;
        try (ZipFile z = new ZipFile(zip)) {
            for (var e : Collections.list(z.entries())) {
                String nm = e.getName();
                if (!nm.contains("/java/") || !nm.endsWith(".java") || nm.endsWith("/R.java") || nm.contains("$")) continue;
                if (e.getSize() > 300 && e.getSize() < best) { best = e.getSize(); pick = nm; }
            }
        }
        System.out.println("editing " + pick + " (" + best + " bytes)");
        File ed = new File(tmp, "e.zip");
        try (ZipFile z = new ZipFile(zip); ZipOutputStream o = new ZipOutputStream(new FileOutputStream(ed))) {
            for (var e : Collections.list(z.entries())) {
                byte[] d = z.getInputStream(e).readAllBytes();
                if (e.getName().equals(pick)) d = (new String(d, "UTF-8") + "\n// edited by JAN Manager\n").getBytes("UTF-8");
                o.putNextEntry(new ZipEntry(e.getName())); o.write(d); o.closeEntry();
            }
        }
        Engine.Result r = Engine.compile(ed, new File(tmp, "w"), new DesktopSign(), log, new JavaPatch(androidJar));
        System.out.println("changed=" + r.javaChanged + " warnings=" + r.warnings + " apk=" + r.file.length());
        try (ZipFile z = new ZipFile(r.file)) {
            var names = Collections.list(z.entries()).stream().map(ZipEntry::getName).filter(x -> x.matches("classes\\d*\\.dex")).toList();
            System.out.println("dex: " + names);
            if (names.size() < 2) throw new AssertionError("expected a prepended dex");
        }
        var res = com.android.apksig.ApkVerifier.class;
        com.android.apksig.ApkVerifier.Result v = new com.android.apksig.ApkVerifier.Builder(r.file).build().verify();
        System.out.println("signature verified=" + v.isVerified() + " v2=" + v.isVerifiedUsingV2Scheme());
        if (!v.isVerified()) throw new AssertionError("signature");
        System.out.println("E2E OK");
    }
}

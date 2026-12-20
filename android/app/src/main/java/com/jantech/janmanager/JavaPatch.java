package com.jantech.janmanager;

import com.android.tools.r8.CompilationFailedException;
import com.android.tools.r8.D8;
import com.android.tools.r8.D8Command;
import com.android.tools.r8.OutputMode;
import com.googlecode.d2j.dex.Dex2jar;
import org.eclipse.jdt.core.compiler.batch.BatchCompiler;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;
import java.util.zip.*;

/**
 * Recompiles edited .java files:  ECJ (Java → .class, against the app's own classes) → D8 (→ dex).
 * The new dex files are put in front of the original ones, so the edited classes win.
 */
public final class JavaPatch implements Engine.JavaCompiler {
    private final File androidJar;

    public JavaPatch(File androidJar) { this.androidJar = androidJar; }

    @Override
    public List<File> compile(File apk, File srcRoot, List<String> rels, File work, int minSdk, Engine.Log log) throws Exception {
        Engine.deleteTree(work);
        File stubs = new File(work, "stubs"), dexin = new File(work, "dexin"), classes = new File(work, "classes"), dexout = new File(work, "dexout");
        stubs.mkdirs(); dexin.mkdirs(); classes.mkdirs(); dexout.mkdirs();

        // 1. The app's own classes (signatures only) so the edited code can refer to them.
        log.log("Reading the app's classes…");
        List<File> dexes = new ArrayList<>();
        try (ZipFile zf = new ZipFile(apk)) {
            for (Enumeration<? extends ZipEntry> en = zf.entries(); en.hasMoreElements();) {
                ZipEntry e = en.nextElement();
                if (!e.getName().matches("classes\\d*\\.dex")) continue;
                File d = new File(dexin, e.getName());
                try (InputStream in = zf.getInputStream(e); OutputStream o = new FileOutputStream(d)) { byte[] b = new byte[1 << 16]; int n; while ((n = in.read(b)) > 0) o.write(b, 0, n); }
                dexes.add(d);
            }
        }
        Collections.sort(dexes);
        for (File d : dexes) {
            log.log("  " + d.getName());
            Dex2jar.from(d).skipDebug(true).noCode(true).skipExceptions(true).doTranslate(stubs.toPath());
            d.delete();
        }
        File stubJar = new File(work, "stubs.jar");
        zipDir(stubs, stubJar);

        // 2. Java → .class
        log.log("Compiling Java…");
        List<String> args = new ArrayList<>(Arrays.asList("-1.8", "-nowarn", "-proc:none", "-encoding", "UTF-8", "-g:none",
                "-d", classes.getAbsolutePath(), "-bootclasspath", androidJar.getAbsolutePath(), "-cp", stubJar.getAbsolutePath()));
        for (String r : rels) args.add(new File(srcRoot, r).getAbsolutePath());
        StringWriter err = new StringWriter();
        boolean ok = BatchCompiler.compile(args.toArray(new String[0]), new PrintWriter(new StringWriter()), new PrintWriter(err), null);
        if (!ok) throw new IOException("Java compile failed:\n" + trim(err.toString(), 3000));

        // 3. .class → dex
        log.log("Building dex…");
        List<Path> cls = new ArrayList<>();
        try (Stream<Path> s = Files.walk(classes.toPath())) { s.filter(p -> p.toString().endsWith(".class")).forEach(cls::add); }
        if (cls.isEmpty()) throw new IOException("The Java compiler produced no classes.");
        try {
            D8Command cmd = D8Command.builder()
                    .addProgramFiles(cls)
                    .addLibraryFiles(androidJar.toPath())
                    .addClasspathFiles(stubJar.toPath())
                    .setMinApiLevel(minSdk)
                    .setOutput(dexout.toPath(), OutputMode.DexIndexed)
                    .build();
            D8.run(cmd);
        } catch (CompilationFailedException e) {
            throw new IOException("Dex build failed: " + e.getMessage(), e);
        }
        File[] outs = dexout.listFiles((d, n) -> n.matches("classes\\d*\\.dex"));
        if (outs == null || outs.length == 0) throw new IOException("D8 produced no dex output.");
        Arrays.sort(outs, Comparator.comparingInt(f -> { String n = f.getName().replaceAll("\\D", ""); return n.isEmpty() ? 1 : Integer.parseInt(n); }));
        log.log("Recompiled " + cls.size() + " class file(s)");
        return new ArrayList<>(Arrays.asList(outs));
    }

    private static String trim(String s, int max) { return s.length() > max ? s.substring(0, max) + "\n…" : s; }

    private static void zipDir(File dir, File out) throws IOException {
        Path base = dir.toPath();
        try (ZipOutputStream z = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(out)));
             Stream<Path> s = Files.walk(base)) {
            z.setLevel(0);
            for (Path p : (Iterable<Path>) s::iterator) {
                if (Files.isDirectory(p)) continue;
                z.putNextEntry(new ZipEntry(base.relativize(p).toString().replace('\\', '/')));
                Files.copy(p, z); z.closeEntry();
            }
        }
    }
}

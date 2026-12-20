import com.jantech.janmanager.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** Checks Java merging into the project + dex ordering with a fake compiler:  java -cp out JavaTest <apk> */
public class JavaTest {
    public static void main(String[] a) throws Exception {
        File tmp = Files.createTempDirectory("jt").toFile();
        File jz = new File(tmp, "j.zip");
        try (ZipOutputStream o = new ZipOutputStream(new FileOutputStream(jz))) {
            o.putNextEntry(new ZipEntry("Ludo/java/app/Main.java")); o.write("class Main { int x = 1; }".getBytes()); o.closeEntry();
            o.putNextEntry(new ZipEntry("Ludo/java/app/Other.java")); o.write("class Other {}".getBytes()); o.closeEntry();
        }
        File zip = new File(tmp, "p.zip");
        Engine.decompile(new File(a[0]), zip, "Ludo", s -> {}, jz);
        File ed = new File(tmp, "e.zip");
        try (ZipFile z = new ZipFile(zip); ZipOutputStream o = new ZipOutputStream(new FileOutputStream(ed))) {
            for (var e : Collections.list(z.entries())) {
                byte[] d = z.getInputStream(e).readAllBytes();
                if (e.getName().endsWith("java/app/Main.java")) d = "class Main { int x = 2; }".getBytes();
                o.putNextEntry(new ZipEntry(e.getName())); o.write(d); o.closeEntry();
            }
        }
        final List<String> seen = new ArrayList<>();
        Engine.JavaCompiler fake = (apk, src, rels, work, min, log) -> {
            seen.addAll(rels);
            if (!new String(Files.readAllBytes(new File(src, rels.get(0)).toPath())).contains("x = 2")) throw new AssertionError("src");
            work.mkdirs(); File d = new File(work, "classes.dex"); Files.write(d.toPath(), "FAKEDEX".getBytes()); return List.of(d);
        };
        Engine.Result r = Engine.compile(ed, new File(tmp, "w"), (in, out) -> Files.copy(in.toPath(), out.toPath()), s -> {}, fake);
        System.out.println("changed=" + r.javaChanged + " warnings=" + r.warnings);
        if (!seen.equals(List.of("java/app/Main.java"))) throw new AssertionError("changed set " + seen);
        try (ZipFile z = new ZipFile(r.file)) {
            System.out.println("dex entries: " + Collections.list(z.entries()).stream().map(ZipEntry::getName).filter(n -> n.matches("classes\\d*\\.dex")).toList());
            if (!new String(z.getInputStream(z.getEntry("classes.dex")).readAllBytes()).equals("FAKEDEX")) throw new AssertionError("new dex not first");
            if (z.getEntry("classes2.dex") == null) throw new AssertionError("original dex not shifted");
        }
        // no fake compiler → warning only
        Engine.Result r2 = Engine.compile(ed, new File(tmp, "w2"), (in, out) -> Files.copy(in.toPath(), out.toPath()), s -> {});
        if (r2.warnings.isEmpty()) throw new AssertionError("warning expected");
        List<Search.Hit> h = Search.run(ed, "x = 2", true, 50);
        if (h.size() != 1 || !h.get(0).file.endsWith("Main.java") || h.get(0).line != 1) throw new AssertionError("search " + h.size());
        if (Search.run(ed, "mAiN.java", false, 50).isEmpty()) throw new AssertionError("case-insensitive / file name search");
        if (!Search.run(ed, "mAiN.java", true, 50).isEmpty()) throw new AssertionError("case-sensitive");
        System.out.println("JAVA OK");
    }
}

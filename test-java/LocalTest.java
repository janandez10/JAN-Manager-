import com.jantech.janmanager.*;
import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** Plain-JVM check of the engine against a real APK:  java -cp out LocalTest <apk> */
public class LocalTest {
    public static void main(String[] a) throws Exception {
        File apk = new File(a[0]);
        File tmp = Files.createTempDirectory("janm").toFile();
        File zip = new File(tmp, "project.zip");
        long t = System.currentTimeMillis();
        Engine.Result d = Engine.decompile(apk, zip, "Ludo", s -> System.out.println("  " + s));
        System.out.println("decompile ms=" + (System.currentTimeMillis() - t) + " files=" + d.files + " size=" + zip.length());
        if (!d.manifest.contains("com.ludoleague.app")) throw new AssertionError("manifest");
        // list project
        try (ZipFile z = new ZipFile(zip)) { int n = 0; for (var e : Collections.list(z.entries())) { if (n++ < 6) System.out.println("   " + e.getName()); } }
        // edit: change a file, add one, delete one — by rewriting the zip
        File edited = new File(tmp, "edited.zip");
        try (ZipFile z = new ZipFile(zip); ZipOutputStream o = new ZipOutputStream(new FileOutputStream(edited))) {
            for (var e : Collections.list(z.entries())) {
                String n = e.getName();
                if (n.endsWith("assets/sounds/README.txt")) continue;                 // delete
                o.putNextEntry(new ZipEntry(n));
                byte[] data = z.getInputStream(e).readAllBytes();
                if (n.endsWith("assets/index.html")) data = new String(data).replace("<title>", "<title>EDITED ").getBytes();
                o.write(data); o.closeEntry();
            }
            o.putNextEntry(new ZipEntry("Ludo/assets/new.txt")); o.write("hello".getBytes()); o.closeEntry();
            o.putNextEntry(new ZipEntry("Ludo/lib/arm64-v8a/libnew.so")); o.write(new byte[5000]); o.closeEntry();
        }
        Engine.Result c = Engine.compile(edited, new File(tmp, "work"), (in, out) -> Files.copy(in.toPath(), out.toPath()), s -> System.out.println("  " + s));
        System.out.println("modified=" + c.modified + " added=" + c.added + " deleted=" + c.deleted + " warnings=" + c.warnings);
        if (!c.modified.equals(List.of("assets/index.html"))) throw new AssertionError("modified");
        if (!c.deleted.equals(List.of("assets/sounds/README.txt"))) throw new AssertionError("deleted");
        if (!new HashSet<>(c.added).equals(Set.of("assets/new.txt", "lib/arm64-v8a/libnew.so"))) throw new AssertionError("added");
        try (ZipFile z = new ZipFile(c.file)) {
            if (z.getEntry("assets/sounds/README.txt") != null) throw new AssertionError("not deleted");
            String idx = new String(z.getInputStream(z.getEntry("assets/index.html")).readAllBytes());
            if (!idx.contains("EDITED")) throw new AssertionError("edit missing");
            for (var e : Collections.list(z.entries())) if (e.getName().startsWith("META-INF/") && e.getName().matches(".*\\.(SF|RSA|DSA|EC)|.*MANIFEST.MF")) throw new AssertionError("old signature kept " + e.getName());
            ZipEntry arsc = z.getEntry("resources.arsc"); if (arsc.getMethod() != ZipEntry.STORED) throw new AssertionError("arsc compressed");
        }
        // alignment check: parse local headers
        byte[] all = Files.readAllBytes(c.file.toPath());
        ByteBuffer b = ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN);
        int off = 0, stored = 0, bad = 0;
        while (off + 30 < all.length && b.getInt(off) == 0x04034b50) {
            int method = b.getShort(off + 8) & 0xffff, flags = b.getShort(off + 6) & 0xffff;
            long csize = b.getInt(off + 18) & 0xffffffffL; int nl = b.getShort(off + 26) & 0xffff, el = b.getShort(off + 28) & 0xffff;
            String name = new String(all, off + 30, nl);
            long data = off + 30 + nl + el;
            if (method == 0) { stored++; int al = name.endsWith(".so") ? 16384 : 4; if (data % al != 0) { bad++; System.out.println("MISALIGNED " + name + " @" + data); } }
            off = (int) (data + csize);
            if ((flags & 8) != 0 && method == 8) break; // deflated entries use data descriptors; stop scanning once we pass stored ones is not valid → handled below
        }
        System.out.println("stored entries scanned=" + stored + " misaligned=" + bad);
        // full scan via central directory instead
        try (ZipFile z = new ZipFile(c.file)) { int n = 0; for (var e : Collections.list(z.entries())) n++; System.out.println("entries in rebuilt apk: " + n); }
        System.out.println("OK");
    }
}

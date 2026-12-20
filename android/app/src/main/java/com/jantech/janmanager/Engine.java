package com.jantech.janmanager;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * JAN Manager engine — pure Java (no Android, no network), so it runs on the phone and in plain JVM tests.
 *  decompile: APK → project zip  { AndroidManifest.xml (readable), original files byte-for-byte, .jan/ }
 *  compile:   project zip → APK  (applies edits to the original files, aligns, signs through a Signer)
 */
public final class Engine {
    private Engine() {}

    public interface Log { void log(String line); }
    public interface Signer { void sign(File in, File out) throws Exception; }
    /** Recompiles edited .java files into dex files that are placed in front of the original code. */
    public interface JavaCompiler {
        List<File> compile(File originalApk, File srcRoot, List<String> changedRel, File workDir, int minSdk, Log log) throws Exception;
    }

    public static final class Result {
        public File file;
        public String name;
        public String manifest;
        public int files;
        public final List<String> warnings = new ArrayList<>();
        public final List<String> modified = new ArrayList<>(), added = new ArrayList<>(), deleted = new ArrayList<>(), javaChanged = new ArrayList<>();
    }

    /** Entries that are not copied as plain files: signatures, compiled code and compiled resources. */
    static boolean isGenerated(String n) {
        return n.startsWith("META-INF/") || n.equals("AndroidManifest.xml") || n.matches("classes\\d*\\.dex") || n.equals("resources.arsc") || n.startsWith("res/");
    }
    static boolean isSignature(String n) {
        return n.equals("META-INF/MANIFEST.MF") || (n.startsWith("META-INF/") && n.matches("META-INF/[^/]+\\.(SF|RSA|DSA|EC)"));
    }

    /** Reject paths that could escape the target folder, and names that would break the meta file. */
    static void checkName(String n) throws IOException {
        if (n.isEmpty()) return;
        if (n.startsWith("/") || n.contains("\\") || n.contains("\0") || n.contains("\t") || n.contains("\n") || Arrays.asList(n.split("/")).contains(".."))
            throw new IOException("Unsafe path in archive: " + (n.length() > 60 ? n.substring(0, 60) : n));
    }

    static void deleteTree(File f) {
        File[] k = f.listFiles();
        if (k != null) for (File c : k) deleteTree(c);
        f.delete();
    }

    /** Readable manifest of an APK. */
    public static String manifestOf(File apk) throws Exception {
        try (ZipFile zf = new ZipFile(apk)) {
            ZipEntry me = zf.getEntry("AndroidManifest.xml");
            if (me == null) throw new IOException("No AndroidManifest.xml — this is not an Android app");
            return Axml.decode(readAll(zf.getInputStream(me)));
        }
    }

    static String hex(byte[] d) { StringBuilder s = new StringBuilder(); for (byte b : d) s.append(String.format("%02x", b)); return s.toString(); }

    static String sha(InputStream in) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[1 << 16]; int n;
        while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        return hex(md.digest());
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream(); byte[] b = new byte[1 << 14]; int n;
        while ((n = in.read(b)) > 0) o.write(b, 0, n);
        return o.toByteArray();
    }

    /** Copy while hashing. */
    static String copyHash(InputStream in, OutputStream out) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[1 << 16]; int n;
        while ((n = in.read(buf)) > 0) { md.update(buf, 0, n); out.write(buf, 0, n); }
        return hex(md.digest());
    }

    public static String safeName(String s) {
        String n = (s == null ? "app" : s).replaceAll("\\.[A-Za-z0-9]+$", "").replaceAll("[^\\w.-]+", "_").replaceAll("^\\.+", "");
        return n.isEmpty() ? "app" : n.substring(0, Math.min(60, n.length()));
    }

    // ───────────────────────── decompile ─────────────────────────

    public static Result decompile(File apk, File outZip, String name, Log log) throws Exception { return decompile(apk, outZip, name, log, null); }

    /** javaZip (optional): the decompiled Java, merged into the project as java/ so edits to it can be recompiled. */
    public static Result decompile(File apk, File outZip, String name, Log log, File javaZip) throws Exception {
        name = safeName(name);
        Result r = new Result(); r.name = name; r.file = outZip;
        try (ZipFile zf = new ZipFile(apk)) {
            List<ZipEntry> entries = new ArrayList<ZipEntry>(Collections.list(zf.entries()));
            for (ZipEntry e : entries) checkName(e.getName());
            ZipEntry me = zf.getEntry("AndroidManifest.xml");
            if (me == null) throw new IOException("No AndroidManifest.xml — this is not an Android app");
            log.log("Reading manifest…");
            r.manifest = Axml.decode(readAll(zf.getInputStream(me)));
            StringBuilder meta = new StringBuilder("name\t" + name + "\ntool\tJAN Manager 2.0\n");
            meta.append("G\t").append(sha(new ByteArrayInputStream(r.manifest.getBytes(StandardCharsets.UTF_8)))).append("\tAndroidManifest.xml\n");

            try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(outZip), 1 << 16))) {
                zos.setLevel(1);
                put(zos, name + "/AndroidManifest.xml", r.manifest.getBytes(StandardCharsets.UTF_8));
                int total = 0; for (ZipEntry e : entries) if (!e.isDirectory() && !isGenerated(e.getName())) total++;
                log.log("Extracting " + total + " original files…");
                int done = 0;
                for (ZipEntry e : entries) {
                    String n = e.getName();
                    if (e.isDirectory() || isGenerated(n)) continue;
                    zos.putNextEntry(new ZipEntry(name + "/" + n));
                    try (InputStream in = zf.getInputStream(e)) { meta.append("F\t").append(copyHash(in, zos)).append('\t').append(n).append('\n'); }
                    zos.closeEntry();
                    if (++done % 200 == 0) log.log("  " + done + " / " + total);
                }
                r.files = total;
                if (javaZip != null && javaZip.exists()) {
                    log.log("Adding Java source to the project…");
                    try (ZipFile jz = new ZipFile(javaZip)) {
                        for (ZipEntry e : new ArrayList<ZipEntry>(Collections.list(jz.entries()))) {
                            if (e.isDirectory()) continue;
                            String en = e.getName();
                            String rel = en.substring(en.indexOf('/') + 1);
                            if (!rel.startsWith("java/")) continue;
                            checkName(rel);
                            zos.putNextEntry(new ZipEntry(name + "/" + rel));
                            try (InputStream in = jz.getInputStream(e)) { meta.append("J\t").append(copyHash(in, zos)).append('\t').append(rel).append('\n'); }
                            zos.closeEntry();
                        }
                    }
                }
                log.log("Saving original APK for compile…");
                zos.setLevel(0);
                zos.putNextEntry(new ZipEntry(name + "/.jan/original.apk"));
                try (InputStream in = new FileInputStream(apk)) { byte[] b = new byte[1 << 16]; int n; while ((n = in.read(b)) > 0) zos.write(b, 0, n); }
                zos.closeEntry();
                zos.setLevel(1);
                put(zos, name + "/.jan/meta.txt", meta.toString().getBytes(StandardCharsets.UTF_8));
                put(zos, name + "/README.txt", ("Decompiled by JAN Manager\n\nAndroidManifest.xml  readable manifest (edits are NOT applied when compiling yet)\n" +
                        "assets/, lib/, …     original files; edit/add/delete them freely, then Compile\n.jan/                keep this folder — Compile needs it\n" +
                        "java/                decompiled Java source — edit a .java file and Compile rebuilds it into the APK\n").getBytes(StandardCharsets.UTF_8));
            }
        }
        return r;
    }

    static void put(ZipOutputStream zos, String name, byte[] data) throws IOException {
        zos.putNextEntry(new ZipEntry(name)); zos.write(data); zos.closeEntry();
    }

    // ───────────────────────── compile ─────────────────────────

    public static Result compile(File projectZip, File workDir, Signer signer, Log log) throws Exception { return compile(projectZip, workDir, signer, log, null); }

    public static Result compile(File projectZip, File workDir, Signer signer, Log log, JavaCompiler jc) throws Exception {
        workDir.mkdirs();
        Result r = new Result();
        try (ZipFile pz = new ZipFile(projectZip)) {
            List<ZipEntry> entries = new ArrayList<ZipEntry>(Collections.list(pz.entries()));
            for (ZipEntry e : entries) checkName(e.getName());
            String root = null; ZipEntry metaE = null, origE = null;
            for (ZipEntry e : entries) if (e.getName().equals(".jan/meta.txt") || e.getName().endsWith("/.jan/meta.txt")) { metaE = e; root = e.getName().substring(0, e.getName().length() - ".jan/meta.txt".length()); break; }
            if (metaE == null) throw new IOException("The .jan folder is missing. Compile needs the project exactly as JAN Manager decompiled it (keep the .jan folder).");
            origE = pz.getEntry(root + ".jan/original.apk");
            if (origE == null) throw new IOException("The .jan/original.apk file is missing.");

            Map<String, String> files = new HashMap<>(); Map<String, String> gen = new HashMap<>(); Map<String, String> jfiles = new HashMap<>();
            String name = "app";
            for (String line : new String(readAll(pz.getInputStream(metaE)), StandardCharsets.UTF_8).split("\n")) {
                String[] p = line.split("\t", 3);
                if (p.length < 2) continue;
                if (p[0].equals("name")) name = safeName(p[1]);
                else if (p.length == 3 && p[0].equals("F")) files.put(p[2], p[1]);
                else if (p.length == 3 && p[0].equals("G")) gen.put(p[2], p[1]);
                else if (p.length == 3 && p[0].equals("J")) jfiles.put(p[2], p[1]);
            }
            r.name = name;

            File original = new File(workDir, "original.apk");
            try (InputStream in = pz.getInputStream(origE); OutputStream out = new BufferedOutputStream(new FileOutputStream(original))) { byte[] b = new byte[1 << 16]; int n; while ((n = in.read(b)) > 0) out.write(b, 0, n); }

            File changes = new File(workDir, "changes"); changes.mkdirs();
            Map<String, File> replace = new LinkedHashMap<>();
            Set<String> seen = new HashSet<>();
            boolean manifestEdited = false, javaPresent = false;
            int idx = 0;
            for (ZipEntry e : entries) {
                String n = e.getName();
                if (e.isDirectory() || !n.startsWith(root)) continue;
                String rel = n.substring(root.length());
                if (rel.startsWith(".jan/") || rel.equals("README.txt")) continue;
                if (rel.equals("AndroidManifest.xml")) {
                    String h; try (InputStream in = pz.getInputStream(e)) { h = sha(in); }
                    manifestEdited = !h.equals(gen.get("AndroidManifest.xml")); continue;
                }
                if (rel.startsWith("java/")) {
                    javaPresent = true;
                    if (!rel.endsWith(".java")) continue;
                    String h; try (InputStream in = pz.getInputStream(e)) { h = sha(in); }
                    String old = jfiles.get(rel);
                    if (jfiles.isEmpty() || (old != null && old.equals(h))) continue;
                    File sf = new File(workDir, "jsrc/" + rel); sf.getParentFile().mkdirs();
                    try (InputStream in = pz.getInputStream(e); OutputStream out = new BufferedOutputStream(new FileOutputStream(sf))) { byte[] b = new byte[1 << 16]; int k; while ((k = in.read(b)) > 0) out.write(b, 0, k); }
                    r.javaChanged.add(rel);
                    continue;
                }
                String h; try (InputStream in = pz.getInputStream(e)) { h = sha(in); }
                seen.add(rel);
                String old = files.get(rel);
                if (old != null && old.equals(h)) continue;
                File tmp = new File(changes, (idx++) + ".bin");
                try (InputStream in = pz.getInputStream(e); OutputStream out = new BufferedOutputStream(new FileOutputStream(tmp))) { byte[] b = new byte[1 << 16]; int k; while ((k = in.read(b)) > 0) out.write(b, 0, k); }
                replace.put(rel, tmp);
                (old == null ? r.added : r.modified).add(rel);
            }
            for (String f : files.keySet()) if (!seen.contains(f)) r.deleted.add(f);
            if (manifestEdited) r.warnings.add("AndroidManifest.xml was edited, but manifest edits are not compiled yet — the original manifest is kept.");
            List<File> newDex = new ArrayList<>();
            if (!r.javaChanged.isEmpty()) {
                if (jc == null) r.warnings.add("Java files were edited, but this build cannot recompile Java — the original code is kept.");
                else {
                    log.log("Recompiling " + r.javaChanged.size() + " Java file(s)…");
                    int minSdk = 24;
                    try (ZipFile oz = new ZipFile(original)) {
                        ZipEntry me = oz.getEntry("AndroidManifest.xml");
                        java.util.regex.Matcher mm = java.util.regex.Pattern.compile("minSdkVersion=\"(\\d+)\"").matcher(Axml.decode(readAll(oz.getInputStream(me))));
                        if (mm.find()) minSdk = Math.max(21, Integer.parseInt(mm.group(1)));
                    } catch (Exception ignored) {}
                    newDex = jc.compile(original, new File(workDir, "jsrc"), r.javaChanged, new File(workDir, "jc"), minSdk, log);
                }
            } else if (javaPresent && jfiles.isEmpty()) r.warnings.add("This project has no Java baseline, so Java edits cannot be detected. Decompile again with the Java option ticked.");
            log.log("Changes: " + r.modified.size() + " modified, " + r.added.size() + " added, " + r.deleted.size() + " deleted");

            File aligned = new File(workDir, "aligned.apk");
            log.log("Rebuilding APK…");
            rewrite(original, aligned, new HashSet<>(r.deleted), replace, newDex);
            File out = new File(workDir, name + "-rebuilt.apk");
            log.log("Signing…");
            signer.sign(aligned, out);
            r.file = out;
            log.log("Done");
        }
        return r;
    }

    // ───────────────────────── zip rewrite + alignment ─────────────────────────

    static final class CountingOut extends FilterOutputStream {
        long count;
        CountingOut(OutputStream o) { super(o); }
        @Override public void write(int b) throws IOException { out.write(b); count++; }
        @Override public void write(byte[] b, int off, int len) throws IOException { out.write(b, off, len); count += len; }
    }

    /** Extra field that pads the local header so the entry data starts on an `align` boundary (zipalign style). */
    static byte[] padding(long offsetBeforeExtra, int align) {
        long mis = offsetBeforeExtra % align;
        if (mis == 0) return new byte[0];
        int pad = (int) (align - mis);
        if (pad < 4) pad += align;
        byte[] x = new byte[pad];
        x[0] = (byte) 0x35; x[1] = (byte) 0xD9; x[2] = (byte) ((pad - 4) & 0xff); x[3] = (byte) (((pad - 4) >> 8) & 0xff);
        return x;
    }

    static void rewrite(File original, File out, Set<String> deleted, Map<String, File> replace, List<File> newDex) throws Exception {
        try (ZipFile zf = new ZipFile(original);
             CountingOut co = new CountingOut(new BufferedOutputStream(new FileOutputStream(out), 1 << 16));
             ZipOutputStream zos = new ZipOutputStream(co)) {
            Set<String> written = new HashSet<>();
            int k = newDex.size();
            for (int i = 0; i < k; i++) addFile(zos, co, i == 0 ? "classes.dex" : "classes" + (i + 1) + ".dex", newDex.get(i));
            for (Enumeration<? extends ZipEntry> en = zf.entries(); en.hasMoreElements();) {
                ZipEntry e = en.nextElement(); String n = e.getName();
                if (e.isDirectory() || isSignature(n) || deleted.contains(n)) continue;
                File rep = replace.get(n);
                if (rep != null) addFile(zos, co, n, rep);
                else {
                    String nn = n;
                    java.util.regex.Matcher dm = java.util.regex.Pattern.compile("classes(\\d*)\\.dex").matcher(n);
                    if (k > 0 && dm.matches()) nn = "classes" + ((dm.group(1).isEmpty() ? 1 : Integer.parseInt(dm.group(1))) + k) + ".dex";
                    copyEntry(zf, e, zos, co, nn);
                }
                written.add(n);
            }
            for (Map.Entry<String, File> r : replace.entrySet()) if (!written.contains(r.getKey())) addFile(zos, co, r.getKey(), r.getValue());
        }
    }

    static int alignFor(String n) { return n.endsWith(".so") ? 16384 : 4; }

    static void copyEntry(ZipFile zf, ZipEntry e, ZipOutputStream zos, CountingOut co, String n) throws IOException {
        ZipEntry ne = new ZipEntry(n);
        if (e.getMethod() == ZipEntry.STORED) {
            ne.setMethod(ZipEntry.STORED); ne.setSize(e.getSize()); ne.setCompressedSize(e.getSize()); ne.setCrc(e.getCrc());
            ne.setExtra(padding(co.count + 30 + n.getBytes(StandardCharsets.UTF_8).length, alignFor(n)));
        } else ne.setMethod(ZipEntry.DEFLATED);
        zos.putNextEntry(ne);
        try (InputStream in = zf.getInputStream(e)) { byte[] b = new byte[1 << 16]; int k; while ((k = in.read(b)) > 0) zos.write(b, 0, k); }
        zos.closeEntry();
    }

    static void addFile(ZipOutputStream zos, CountingOut co, String n, File f) throws IOException {
        ZipEntry ne = new ZipEntry(n);
        if (n.endsWith(".so")) {          // native libraries must be stored uncompressed and page aligned
            CRC32 crc = new CRC32();
            try (InputStream in = new FileInputStream(f)) { byte[] b = new byte[1 << 16]; int k; while ((k = in.read(b)) > 0) crc.update(b, 0, k); }
            ne.setMethod(ZipEntry.STORED); ne.setSize(f.length()); ne.setCompressedSize(f.length()); ne.setCrc(crc.getValue());
            ne.setExtra(padding(co.count + 30 + n.getBytes(StandardCharsets.UTF_8).length, alignFor(n)));
        } else ne.setMethod(ZipEntry.DEFLATED);
        zos.putNextEntry(ne);
        try (InputStream in = new FileInputStream(f)) { byte[] b = new byte[1 << 16]; int k; while ((k = in.read(b)) > 0) zos.write(b, 0, k); }
        zos.closeEntry();
    }
}

package com.jantech.janmanager;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** Text search across a project (zip or folder): file names and the lines inside text files (Java, manifest, assets…). */
public final class Search {
    private Search() {}

    public static final class Hit {
        public final String file; public final int line; public final String text;
        Hit(String f, int l, String t) { file = f; line = l; text = t; }
    }

    static final Set<String> TEXT = new HashSet<>(Arrays.asList("java", "xml", "txt", "json", "html", "htm", "js", "css", "md", "properties",
            "kt", "smali", "gradle", "yml", "yaml", "cfg", "conf", "ini", "csv", "svg", "sh", "ovpn", "atnet", "pro", "version", "mf", "meta"));
    static final long MAX_FILE = 3L * 1024 * 1024;

    static boolean isText(String name) {
        int i = name.lastIndexOf('.');
        return i >= 0 ? TEXT.contains(name.substring(i + 1).toLowerCase(Locale.ROOT)) : false;
    }

    interface Visitor { void file(String name, long size, InputStreamSupplier in) throws IOException; }
    interface InputStreamSupplier { InputStream open() throws IOException; }

    public static List<Hit> run(File src, String query, boolean caseSensitive, int max) throws IOException {
        final String q = caseSensitive ? query : query.toLowerCase(Locale.ROOT);
        final List<Hit> out = new ArrayList<>();
        if (q.isEmpty()) return out;
        Visitor v = (name, size, in) -> {
            if (out.size() >= max) return;
            if (name.startsWith(".jan/") || name.contains("/.jan/")) return;
            String cmp = caseSensitive ? name : name.toLowerCase(Locale.ROOT);
            String base = cmp.substring(cmp.lastIndexOf('/') + 1);
            if (base.contains(q) && out.size() < max) out.add(new Hit(name, 0, "(file name)"));
            if (!isText(name) || size > MAX_FILE || size == 0) return;
            try (BufferedReader r = new BufferedReader(new InputStreamReader(in.open(), StandardCharsets.UTF_8))) {
                String line; int n = 0;
                while ((line = r.readLine()) != null && out.size() < max) {
                    n++;
                    String c = caseSensitive ? line : line.toLowerCase(Locale.ROOT);
                    if (c.contains(q)) { String t = line.trim(); out.add(new Hit(name, n, t.length() > 200 ? t.substring(0, 200) + "…" : t)); }
                }
            }
        };
        if (src.isDirectory()) {
            Path base = src.toPath();
            try (java.util.stream.Stream<Path> s = Files.walk(base)) {
                for (Path p : (Iterable<Path>) s::iterator) {
                    if (!Files.isRegularFile(p)) continue;
                    v.file(base.relativize(p).toString().replace('\\', '/'), Files.size(p), () -> Files.newInputStream(p));
                    if (out.size() >= max) break;
                }
            }
        } else {
            try (ZipFile zf = new ZipFile(src)) {
                for (Enumeration<? extends ZipEntry> en = zf.entries(); en.hasMoreElements();) {
                    ZipEntry e = en.nextElement();
                    if (e.isDirectory()) continue;
                    v.file(e.getName(), e.getSize(), () -> zf.getInputStream(e));
                    if (out.size() >= max) break;
                }
            }
        }
        return out;
    }
}

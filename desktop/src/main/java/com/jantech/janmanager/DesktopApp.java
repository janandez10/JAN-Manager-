package com.jantech.janmanager;

import javax.swing.*;
import java.awt.*;
import java.io.*;
import java.nio.file.*;
import java.util.Enumeration;
import java.util.zip.*;

/** JAN Manager for Windows/Linux/macOS: offline APK decompile and compile. */
public class DesktopApp extends JFrame {
    private final JTextArea log = new JTextArea();
    private final JTextField apkField = new JTextField(), projField = new JTextField();
    private final JCheckBox java = new JCheckBox("Also decompile to Java source (slower)", true);
    private final JButton goD = new JButton("Decompile"), goC = new JButton("Compile and sign APK");
    private volatile boolean busy;

    public static void main(String[] a) throws Exception {
        try { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()); } catch (Exception ignored) {}
        SwingUtilities.invokeLater(() -> new DesktopApp().setVisible(true));
    }

    DesktopApp() {
        super("JAN Manager");
        setDefaultCloseOperation(EXIT_ON_CLOSE);
        setSize(760, 640); setLocationRelativeTo(null);
        JTabbedPane tabs = new JTabbedPane();
        tabs.addTab("Decompile", decompilePanel());
        tabs.addTab("Compile", compilePanel());
        tabs.addTab("Search", searchPanel());
        log.setEditable(false); log.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        JScrollPane sp = new JScrollPane(log); sp.setPreferredSize(new Dimension(700, 220));
        setLayout(new BorderLayout(8, 8));
        add(tabs, BorderLayout.CENTER); add(sp, BorderLayout.SOUTH);
        say("Ready. Everything runs on this computer — no internet needed.");
    }

    private JPanel row(JTextField f, JButton b) { JPanel p = new JPanel(new BorderLayout(6, 0)); p.add(f, BorderLayout.CENTER); p.add(b, BorderLayout.EAST); return p; }

    private JPanel decompilePanel() {
        JPanel p = new JPanel(); p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS)); p.setBorder(BorderFactory.createEmptyBorder(14, 14, 14, 14));
        JButton pick = new JButton("Choose APK…");
        pick.addActionListener(e -> { File f = choose(false, "APK files", "apk"); if (f != null) apkField.setText(f.getAbsolutePath()); });
        p.add(new JLabel("1. APK to decompile")); p.add(row(apkField, pick)); p.add(Box.createVerticalStrut(8)); p.add(java); p.add(Box.createVerticalStrut(8));
        p.add(new JLabel("Results are saved next to the APK: folder <name>/ (original files + manifest), and <name>-project.zip. Java source (if ticked) is in the java/ folder of the project: edit a .java file and Compile rebuilds it.")); p.add(Box.createVerticalStrut(10));
        goD.addActionListener(e -> decompile()); p.add(goD);
        return p;
    }

    private JPanel compilePanel() {
        JPanel p = new JPanel(); p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS)); p.setBorder(BorderFactory.createEmptyBorder(14, 14, 14, 14));
        JButton pick = new JButton("Choose folder or .zip…");
        pick.addActionListener(e -> { File f = choose(true, "Project .zip", "zip"); if (f != null) projField.setText(f.getAbsolutePath()); });
        p.add(new JLabel("1. Your edited project (the folder JAN Manager made, or its .zip). Keep the .jan folder inside.")); p.add(row(projField, pick)); p.add(Box.createVerticalStrut(10));
        p.add(new JLabel("The rebuilt, signed APK is saved next to the project.")); p.add(Box.createVerticalStrut(10));
        goC.addActionListener(e -> compile()); p.add(goC);
        return p;
    }

    private final JTextField searchSrc = new JTextField(), searchQ = new JTextField();
    private final JCheckBox searchCase = new JCheckBox("Match case");
    private final DefaultListModel<String> hits = new DefaultListModel<>();

    private JPanel searchPanel() {
        JPanel p = new JPanel(new BorderLayout(8, 8)); p.setBorder(BorderFactory.createEmptyBorder(14, 14, 14, 14));
        JPanel top = new JPanel(); top.setLayout(new BoxLayout(top, BoxLayout.Y_AXIS));
        JButton pick = new JButton("Choose folder or .zip…");
        pick.addActionListener(e -> { File f = choose(true, "Project .zip", "zip"); if (f != null) searchSrc.setText(f.getAbsolutePath()); });
        top.add(new JLabel("Project to search (the folder JAN Manager made, or its .zip) — Java, manifest, assets and file names")); top.add(row(searchSrc, pick)); top.add(Box.createVerticalStrut(6));
        JButton go = new JButton("Search");
        go.addActionListener(e -> doSearch());
        searchQ.addActionListener(e -> doSearch());
        top.add(new JLabel("Search for")); top.add(row(searchQ, go)); top.add(searchCase);
        p.add(top, BorderLayout.NORTH);
        JList<String> list = new JList<>(hits); list.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        p.add(new JScrollPane(list), BorderLayout.CENTER);
        return p;
    }

    private void doSearch() {
        String src = searchSrc.getText().trim(), q = searchQ.getText().trim();
        if (src.isEmpty() || !new File(src).exists()) { JOptionPane.showMessageDialog(this, "Choose a project folder or .zip first."); return; }
        if (q.isEmpty()) return;
        hits.clear(); hits.addElement("Searching…");
        final boolean cs = searchCase.isSelected();
        new Thread(() -> {
            try {
                java.util.List<Search.Hit> r = Search.run(new File(src), q, cs, 500);
                SwingUtilities.invokeLater(() -> {
                    hits.clear();
                    hits.addElement(r.size() + (r.size() >= 500 ? "+" : "") + " result(s) for \"" + q + "\"");
                    for (Search.Hit h : r) hits.addElement(h.file + (h.line > 0 ? ":" + h.line : "") + "   " + h.text);
                });
            } catch (Throwable t) { SwingUtilities.invokeLater(() -> { hits.clear(); hits.addElement("Search failed: " + t); }); }
        }).start();
    }

    private File choose(boolean dirsToo, String desc, String ext) {
        JFileChooser c = new JFileChooser();
        c.setFileSelectionMode(dirsToo ? JFileChooser.FILES_AND_DIRECTORIES : JFileChooser.FILES_ONLY);
        c.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter(desc, ext));
        return c.showOpenDialog(this) == JFileChooser.APPROVE_OPTION ? c.getSelectedFile() : null;
    }

    private void say(String s) { SwingUtilities.invokeLater(() -> { log.append(s + "\n"); log.setCaretPosition(log.getDocument().getLength()); }); }
    private void setBusy(boolean b) { busy = b; SwingUtilities.invokeLater(() -> { goD.setEnabled(!b); goC.setEnabled(!b); }); }

    private void decompile() {
        if (busy) return;
        String path = apkField.getText().trim();
        if (path.isEmpty() || !new File(path).isFile()) { JOptionPane.showMessageDialog(this, "Choose an APK first."); return; }
        final File apk = new File(path); final boolean withJava = java.isSelected();
        setBusy(true); log.setText("");
        new Thread(null, () -> {
            try {
                File dir = apk.getParentFile() != null ? apk.getParentFile() : new File(".");
                String name = Engine.safeName(apk.getName());
                File zip = new File(dir, name + "-project.zip");
                long t0 = System.currentTimeMillis();
                File jz = null; int jn = 0;
                if (withJava) {
                    try {
                        jz = new File(dir, name + "-java-tmp.zip");
                        jn = JavaStage.run(apk, Engine.manifestOf(apk), jz, name, false, this::say);
                    } catch (Throwable t) { say("Java failed: " + t); if (jz != null) jz.delete(); jz = null; }
                }
                Engine.Result r = Engine.decompile(apk, zip, name, this::say, jz);
                if (jz != null) { say("Java ready: " + jn + " classes (in the java/ folder of the project)"); jz.delete(); }
                say("Extracting folders…");
                unzip(zip, dir);
                say("Original files ready in " + new File(dir, r.name).getAbsolutePath() + " (" + (System.currentTimeMillis() - t0) / 1000.0 + "s)");
                say("Done.");
                SwingUtilities.invokeLater(() -> { try { Desktop.getDesktop().open(dir); } catch (Throwable ignored) {} });
            } catch (Throwable t) { say("ERROR: " + t); }
            finally { setBusy(false); }
        }, "decompile", 256L * 1024 * 1024).start();
    }

    private void compile() {
        if (busy) return;
        String path = projField.getText().trim();
        if (path.isEmpty() || !new File(path).exists()) { JOptionPane.showMessageDialog(this, "Choose your project first."); return; }
        final File proj = new File(path);
        setBusy(true); log.setText("");
        new Thread(null, () -> {
            File tmpZip = null;
            try {
                File zip = proj;
                if (proj.isDirectory()) {
                    say("Packing folder…");
                    tmpZip = File.createTempFile("janproj", ".zip"); zip = tmpZip;
                    zipFolder(proj, tmpZip);
                }
                File work = Files.createTempDirectory("janwork").toFile();
                Engine.Result r = Engine.compile(zip, work, new DesktopSign(), this::say, javaCompiler());
                File outDir = (proj.isDirectory() ? proj.getParentFile() : proj.getParentFile());
                File dest = new File(outDir != null ? outDir : new File("."), r.name + "-rebuilt.apk");
                Files.copy(r.file.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING);
                Engine.deleteTree(work);
                say(r.modified.size() + " modified, " + r.added.size() + " added, " + r.deleted.size() + " deleted");
                for (String w : r.warnings) say("WARNING: " + w);
                say("Saved: " + dest.getAbsolutePath());
                say("Signed with JAN Manager's key — uninstall the original app first if Android refuses to update it.");
            } catch (Throwable t) { say("ERROR: " + t); }
            finally { if (tmpZip != null) tmpZip.delete(); setBusy(false); }
        }, "compile", 64L * 1024 * 1024).start();
    }

    private static Engine.JavaCompiler javaCompiler() {
        try {
            File jar = new File(System.getProperty("java.io.tmpdir"), "janmanager-android.jar");
            if (!jar.exists() || jar.length() < 1000000) {
                try (InputStream in = DesktopApp.class.getResourceAsStream("/android.jar")) { if (in == null) return null; Files.copy(in, jar.toPath(), StandardCopyOption.REPLACE_EXISTING); }
            }
            return new JavaPatch(jar);
        } catch (Throwable t) { return null; }
    }

    static void unzip(File zip, File dest) throws IOException {
        Path root = dest.toPath().toAbsolutePath().normalize();
        try (ZipFile zf = new ZipFile(zip)) {
            for (Enumeration<? extends ZipEntry> en = zf.entries(); en.hasMoreElements();) {
                ZipEntry e = en.nextElement();
                Path t = root.resolve(e.getName()).normalize();
                if (!t.startsWith(root)) throw new IOException("Unsafe path " + e.getName());
                if (e.isDirectory()) { Files.createDirectories(t); continue; }
                Files.createDirectories(t.getParent());
                try (InputStream in = zf.getInputStream(e)) { Files.copy(in, t, StandardCopyOption.REPLACE_EXISTING); }
            }
        }
    }

    static void zipFolder(File dir, File out) throws IOException {
        Path base = dir.toPath().getParent();
        try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(out)))) {
            zos.setLevel(1);
            try (java.util.stream.Stream<Path> s = Files.walk(dir.toPath())) {
                for (Path p : (Iterable<Path>) s::iterator) {
                    if (Files.isDirectory(p)) continue;
                    String n = base.relativize(p).toString().replace('\\', '/');
                    zos.putNextEntry(new ZipEntry(n));
                    Files.copy(p, zos); zos.closeEntry();
                }
            }
        }
    }
}

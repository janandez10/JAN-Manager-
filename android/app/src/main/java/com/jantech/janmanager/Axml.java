package com.jantech.janmanager;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Android binary XML (AndroidManifest.xml inside an APK) → readable XML text. Resource references are shown as @0x7f…. */
public final class Axml {
    private Axml() {}

    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static List<String> pool(ByteBuffer b, int off) {
        int count = b.getInt(off + 8), flags = b.getInt(off + 16), start = b.getInt(off + 20);
        boolean utf8 = (flags & 0x100) != 0;
        List<String> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int p = off + start + b.getInt(off + 28 + i * 4);
            if (utf8) {
                int u = b.get(p) & 0xff; p += (u & 0x80) != 0 ? 2 : 1;           // utf16 length (skipped)
                int n = b.get(p) & 0xff;
                if ((n & 0x80) != 0) { n = ((n & 0x7f) << 8) | (b.get(p + 1) & 0xff); p += 2; } else p += 1;
                byte[] bytes = new byte[n];
                for (int k = 0; k < n; k++) bytes[k] = b.get(p + k);
                out.add(new String(bytes, StandardCharsets.UTF_8));
            } else {
                int n = b.getShort(p) & 0xffff; p += 2;
                if ((n & 0x8000) != 0) { n = ((n & 0x7fff) << 16) | (b.getShort(p) & 0xffff); p += 2; }
                char[] chars = new char[n];
                for (int k = 0; k < n; k++) chars[k] = (char) (b.getShort(p + k * 2) & 0xffff);
                out.add(new String(chars));
            }
        }
        return out;
    }

    private static String value(int type, int data, int raw, List<String> s) {
        switch (type) {
            case 0x03: return raw >= 0 && raw < s.size() ? s.get(raw) : "";
            case 0x01: return data == 0 ? "@null" : "@0x" + Integer.toHexString(data);
            case 0x02: return "?0x" + Integer.toHexString(data);
            case 0x04: return String.valueOf(Float.intBitsToFloat(data));
            case 0x10: return String.valueOf(data);
            case 0x11: return "0x" + Integer.toHexString(data);
            case 0x12: return data != 0 ? "true" : "false";
            case 0x1c: case 0x1d: case 0x1e: case 0x1f: return String.format("#%08x", data);
            default: return "0x" + Integer.toHexString(data);
        }
    }

    public static String decode(byte[] data) {
        ByteBuffer b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        if (data.length < 8 || (b.getShort(0) & 0xffff) != 0x0003) throw new IllegalArgumentException("Not an Android binary XML file");
        List<String> strings = new ArrayList<>();
        Map<String, String> ns = new HashMap<>();
        List<String[]> pending = new ArrayList<>();
        List<String> out = new ArrayList<>();
        out.add("<?xml version=\"1.0\" encoding=\"utf-8\"?>");
        int depth = 0;
        int off = b.getShort(2) & 0xffff;
        while (off + 8 <= data.length) {
            int type = b.getShort(off) & 0xffff, size = b.getInt(off + 4);
            if (size < 8) break;
            if (type == 0x0001) strings = pool(b, off);
            else if (type == 0x0100) {
                String prefix = strings.get(b.getInt(off + 16)), uri = strings.get(b.getInt(off + 20));
                ns.put(uri, prefix); pending.add(new String[]{prefix, uri});
            } else if (type == 0x0102) {
                int nsIdx = b.getInt(off + 16), nameIdx = b.getInt(off + 20);
                int attrStart = b.getShort(off + 24) & 0xffff, attrSize = b.getShort(off + 26) & 0xffff, attrCount = b.getShort(off + 28) & 0xffff;
                List<String> attrs = new ArrayList<>();
                for (String[] p : pending) attrs.add("xmlns:" + p[0] + "=\"" + esc(p[1]) + "\"");
                pending.clear();
                for (int i = 0; i < attrCount; i++) {
                    int a = off + 16 + attrStart + i * attrSize;
                    int ans = b.getInt(a), an = b.getInt(a + 4), raw = b.getInt(a + 8), vtype = b.get(a + 15) & 0xff, dat = b.getInt(a + 16);
                    String prefix = ans >= 0 ? ns.getOrDefault(strings.get(ans), "android") : "";
                    attrs.add((prefix.isEmpty() ? "" : prefix + ":") + strings.get(an) + "=\"" + esc(value(vtype, dat, raw, strings)) + "\"");
                }
                String tag = (nsIdx >= 0 ? ns.getOrDefault(strings.get(nsIdx), "") + ":" : "") + strings.get(nameIdx);
                StringBuilder ind = new StringBuilder(); for (int i = 0; i < depth; i++) ind.append("    ");
                if (attrs.size() > 3) {
                    StringBuilder sb = new StringBuilder(ind + "<" + tag + "\n");
                    for (int i = 0; i < attrs.size(); i++) sb.append(ind).append("    ").append(attrs.get(i)).append(i == attrs.size() - 1 ? ">" : "\n");
                    out.add(sb.toString());
                } else out.add(ind + "<" + tag + (attrs.isEmpty() ? "" : " " + String.join(" ", attrs)) + ">");
                depth++;
            } else if (type == 0x0103) {
                depth--;
                int nsIdx = b.getInt(off + 16), nameIdx = b.getInt(off + 20);
                String tag = (nsIdx >= 0 ? ns.getOrDefault(strings.get(nsIdx), "") + ":" : "") + strings.get(nameIdx);
                String last = out.get(out.size() - 1);
                if (last.trim().startsWith("<" + tag) && !last.contains("</") && !last.endsWith("/>") && !last.contains("\n") && last.endsWith(">"))
                    out.set(out.size() - 1, last.substring(0, last.length() - 1) + " />");
                else { StringBuilder ind = new StringBuilder(); for (int i = 0; i < depth; i++) ind.append("    "); out.add(ind + "</" + tag + ">"); }
            }
            off += size;
        }
        return String.join("\n", out) + "\n";
    }
}

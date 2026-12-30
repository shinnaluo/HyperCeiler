/*
 * This file is part of HyperCeiler.

 * HyperCeiler is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License.

 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.

 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.

 * Copyright (C) 2023-2026 HyperCeiler Contributions
 */
package com.sevtinge.hyperceiler.utils;

import android.content.Context;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * On-device storage for imported OPPO/ColorOS icon packs.
 *
 * <p>A pack lands in {@code files/iconpacks/<id>/} as a flat, process-independent layout so that a
 * hook process can read it through {@code hyperceiler.provider.iconpack} without sharing the module
 * app's private storage APIs.</p>
 */
public final class IconPackStore {

    public static final String ROOT_DIR = "iconpacks";
    public static final String MAPPING_FILE = "mapping.tsv";
    public static final String META_FILE = "meta.txt";
    public static final String DRAWABLE_DIR = "drawables";

    private static final int MAX_ICON_BYTES = 4 << 20;
    private static final long MAX_PACK_BYTES = 96L << 20;

    private IconPackStore() {}

    public static final class Pack {
        public String id = "";
        public String source = "";
        public int apps;
        public int icons;
        public int missing;
        public long imported;
        public File dir;

        public String describe() {
            return id + " · " + apps + " 应用 / " + icons + " 图标";
        }
    }

    public static final class Entry {
        public String packageName = "";
        public String drawable = "";
        public File file;
    }

    public static File root(Context context) {
        File root = new File(context.getFilesDir(), ROOT_DIR);
        if (!root.exists() && !root.mkdirs() && !root.exists()) {
            return null;
        }
        return root;
    }

    public static List<Pack> list(Context context) {
        List<Pack> packs = new ArrayList<>();
        File root = root(context);
        if (root == null) return packs;
        File[] children = root.listFiles();
        if (children == null) return packs;
        for (File child : children) {
            if (!child.isDirectory()) continue;
            Pack pack = readMeta(child);
            if (pack != null) packs.add(pack);
        }
        packs.sort((left, right) -> Long.compare(right.imported, left.imported));
        return packs;
    }

    public static Pack newest(Context context) {
        List<Pack> packs = list(context);
        return packs.isEmpty() ? null : packs.get(0);
    }

    public static boolean delete(Context context, String id) {
        if (id == null || id.isEmpty() || id.contains("/") || id.contains("..")) return false;
        File root = root(context);
        if (root == null) return false;
        return deleteTree(new File(root, id));
    }

    /**
     * Reads the pack twice: once for the mapping, once to copy only the referenced drawables.
     *
     * @return the stored pack, never null when the pack was importable
     */
    public static Pack importPack(Context context, File apk, String label) throws IOException {
        File root = root(context);
        if (root == null) throw new IOException("无法创建图标包目录");
        return importPack(root, apk, label);
    }

    /** Root-based variant so the importer stays testable outside Android. */
    public static Pack importPack(File root, File apk, String label) throws IOException {
        IconPackInspector.Report report = IconPackInspector.inspect(apk);
        if (!report.succeeded()) {
            throw new IOException(report.error.isEmpty() ? "无法读取图标包" : report.error);
        }
        if (root == null) throw new IOException("无法创建图标包目录");
        if (!root.exists() && !root.mkdirs() && !root.exists()) {
            throw new IOException("无法创建 " + root);
        }
        File dir = new File(root, "pack-" + System.currentTimeMillis());
        File drawableDir = new File(dir, DRAWABLE_DIR);
        if (!drawableDir.exists() && !drawableDir.mkdirs() && !drawableDir.exists()) {
            throw new IOException("无法创建 " + drawableDir);
        }
        Set<String> wanted = new HashSet<>(report.mapping.values());
        Map<String, File> written = new LinkedHashMap<>();
        try (InputStream source = new FileInputStream(apk)) {
            extractDrawables(source, wanted, drawableDir, written);
        }
        writeMapping(new File(dir, MAPPING_FILE), report, written);
        Pack pack = new Pack();
        pack.id = dir.getName();
        pack.source = label == null ? "" : label;
        pack.apps = report.mapping.size();
        pack.icons = written.size();
        pack.missing = report.missingCount;
        pack.imported = System.currentTimeMillis();
        pack.dir = dir;
        writeMeta(new File(dir, META_FILE), pack);
        return pack;
    }

    public static Entry lookup(Context context, String packageName) {
        File root = root(context);
        return root == null ? null : lookupInRoot(root, packageName);
    }

    /** Root-based variant so lookups are testable outside Android. */
    public static Entry lookupInRoot(File root, String packageName) {
        if (root == null || packageName == null || packageName.isEmpty()) return null;
        File[] children = root.listFiles();
        if (children == null) return null;
        List<File> dirs = new ArrayList<>();
        for (File child : children) {
            if (child.isDirectory() && new File(child, MAPPING_FILE).isFile()) dirs.add(child);
        }
        // Newest pack first: pack ids carry the import timestamp.
        dirs.sort((left, right) -> right.getName().compareTo(left.getName()));
        for (File dir : dirs) {
            Entry entry = scanMapping(new File(dir, MAPPING_FILE), packageName, dir);
            if (entry != null) return entry;
        }
        return null;
    }

    public static List<Entry> entries(Context context, String id) {
        File root = root(context);
        if (root == null) return new ArrayList<>();
        File dir = id == null || id.isEmpty() ? newestDir(context) : new File(root, id);
        return dir == null ? new ArrayList<>() : entriesInDir(dir);
    }

    /** Directory-based variant so mappings are readable outside Android. */
    public static List<Entry> entriesInDir(File dir) {
        List<Entry> result = new ArrayList<>();
        if (dir == null) return result;
        File mapping = new File(dir, MAPPING_FILE);
        if (!mapping.isFile()) return result;
        try (InputStream in = new FileInputStream(mapping)) {
            String text = readText(in);
            for (String line : text.split("\n")) {
                Entry entry = parseLine(line, dir);
                if (entry != null) result.add(entry);
            }
        } catch (IOException ignored) {
            // A broken mapping simply yields an empty list; the pack stays removable in the UI.
        }
        return result;
    }

    private static File newestDir(Context context) {
        Pack pack = newest(context);
        return pack == null ? null : pack.dir;
    }

    private static Entry parseLine(String line, File packDir) {
        if (line == null || line.isEmpty()) return null;
        String[] parts = line.split("\t", -1);
        if (parts.length < 3) return null;
        Entry entry = new Entry();
        entry.packageName = parts[0];
        entry.drawable = parts[1];
        if (!parts[2].isEmpty()) {
            File file = new File(new File(packDir, DRAWABLE_DIR), parts[2]);
            if (file.isFile()) entry.file = file;
        }
        if (entry.packageName.isEmpty()) return null;
        return entry;
    }

    private static Entry scanMapping(File mapping, String packageName, File packDir) {
        try (InputStream in = new FileInputStream(mapping)) {
            String text = readText(in);
            for (String line : text.split("\n")) {
                if (!line.startsWith(packageName)) continue;
                Entry entry = parseLine(line, packDir);
                if (entry != null && entry.packageName.equals(packageName)) return entry;
            }
        } catch (IOException ignored) {
            // fall through to the next pack
        }
        return null;
    }

    private static void extractDrawables(InputStream source, Set<String> wanted, File outDir,
                                        Map<String, File> written) throws IOException {
        long total = 0;
        byte[] buffer = new byte[16 * 1024];
        try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(source))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                if (name == null) continue;
                String lower = name.toLowerCase(Locale.ROOT);
                if (!lower.startsWith("res/drawable") && !lower.startsWith("res/mipmap")) continue;
                int slash = lower.lastIndexOf('/');
                int dot = lower.lastIndexOf('.');
                if (slash < 0 || dot <= slash + 1) continue;
                String base = lower.substring(slash + 1, dot);
                if (!wanted.contains(base) || written.containsKey(base)) continue;
                String extension = lower.substring(dot);
                if (!extension.equals(".png") && !extension.equals(".webp")
                    && !extension.equals(".jpg") && !extension.equals(".jpeg")) {
                    continue;
                }
                long declared = entry.getSize();
                if (declared > MAX_ICON_BYTES) continue;
                File target = new File(outDir, base + extension);
                long size = copyLimited(zip, target, buffer, MAX_ICON_BYTES, MAX_PACK_BYTES - total);
                if (size < 0) {
                    // Oversized entry: drop the partial file so the mapping stays honest.
                    if (target.exists() && !target.delete()) target.deleteOnExit();
                    continue;
                }
                total += size;
                written.put(base, target);
            }
        }
    }

    private static long copyLimited(InputStream in, File target, byte[] buffer, long max,
                                    long budget) throws IOException {
        if (budget <= 0) return -1;
        long limit = Math.min(max, budget);
        long size = 0;
        try (OutputStream out = new FileOutputStream(target)) {
            int read;
            while ((read = in.read(buffer)) > 0) {
                size += read;
                if (size > limit) {
                    out.flush();
                    return -1;
                }
                out.write(buffer, 0, read);
            }
        }
        return size;
    }

    private static void writeMapping(File target, IconPackInspector.Report report,
                                     Map<String, File> written) throws IOException {
        try (Writer writer = new OutputStreamWriter(new FileOutputStream(target),
            StandardCharsets.UTF_8)) {
            Set<String> seen = new HashSet<>();
            for (Map.Entry<String, String> item : report.mapping.entrySet()) {
                if (!seen.add(item.getKey())) continue;
                File file = written.get(item.getValue());
                writer.write(item.getKey());
                writer.write('\t');
                writer.write(item.getValue());
                writer.write('\t');
                writer.write(file == null ? "" : file.getName());
                writer.write('\n');
            }
        }
    }

    private static void writeMeta(File target, Pack pack) throws IOException {
        try (Writer writer = new OutputStreamWriter(new FileOutputStream(target),
            StandardCharsets.UTF_8)) {
            writer.write("id=" + pack.id + "\n");
            writer.write("source=" + pack.source + "\n");
            writer.write("apps=" + pack.apps + "\n");
            writer.write("icons=" + pack.icons + "\n");
            writer.write("missing=" + pack.missing + "\n");
            writer.write("imported=" + pack.imported + "\n");
        }
    }

    private static Pack readMeta(File dir) {
        File meta = new File(dir, META_FILE);
        if (!meta.isFile()) return null;
        Pack pack = new Pack();
        pack.dir = dir;
        pack.id = dir.getName();
        try (InputStream in = new FileInputStream(meta)) {
            for (String line : readText(in).split("\n")) {
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                String key = line.substring(0, eq);
                String value = line.substring(eq + 1);
                switch (key) {
                    case "id" -> pack.id = value;
                    case "source" -> pack.source = value;
                    case "apps" -> pack.apps = parseInt(value);
                    case "icons" -> pack.icons = parseInt(value);
                    case "missing" -> pack.missing = parseInt(value);
                    case "imported" -> pack.imported = parseLong(value);
                    default -> { }
                }
            }
        } catch (IOException error) {
            return null;
        }
        return pack;
    }

    private static int parseInt(String value) {
        try {
            return Integer.parseInt(value.trim());
        } catch (RuntimeException ignored) {
            return 0;
        }
    }

    private static long parseLong(String value) {
        try {
            return Long.parseLong(value.trim());
        } catch (RuntimeException ignored) {
            return 0L;
        }
    }

    private static String readText(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
        return out.toString(StandardCharsets.UTF_8.name());
    }

    private static boolean deleteTree(File file) {
        if (file == null || !file.exists()) return false;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) deleteTree(child);
            }
        }
        return file.delete();
    }

    /** Drawables of the newest pack, for callers that only need a name list. */
    public static List<String> names(Context context) {
        List<Entry> entries = entries(context, "");
        if (entries.isEmpty()) return Collections.emptyList();
        List<String> names = new ArrayList<>(entries.size());
        for (Entry entry : entries) names.add(entry.drawable);
        return names;
    }
}

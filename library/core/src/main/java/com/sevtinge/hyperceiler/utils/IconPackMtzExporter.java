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

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Exports an imported pack as a HyperOS icons-only {@code .mtz} so the user can try the stock
 * Themes import path instead of any hook.
 *
 * <p>Layout follows what the platform ThemeResources reader expects: an outer zip carrying
 * {@code description.xml}, an inner {@code icons} archive whose entries are named by package
 * ({@code res/drawable-xxhdpi/<package>.png}), and a {@code preview/preview_icons_0.png} cover.</p>
 */
public final class IconPackMtzExporter {

    private static final String OUTER_DESCRIPTION = "description.xml";
    private static final String OUTER_ICONS = "icons";
    private static final String OUTER_PREVIEW = "preview/preview_icons_0.png";
    private static final String INNER_DIR = "res/drawable-xxhdpi/";

    private IconPackMtzExporter() {}

    public static final class Result {
        public Uri uri;
        public String displayName = "";
        public int icons;
    }

    /**
     * Archive-only entry point, kept free of Android APIs so the envelope can be checked offline.
     *
     * @return number of icons written, 0 when the entries carry no icon files
     */
    public static int writeArchive(File outer, File workDir, List<IconPackStore.Entry> entries,
                                   String title, int apps) throws IOException {
        if (!workDir.exists() && !workDir.mkdirs() && !workDir.exists()) {
            throw new IOException("无法创建导出缓存目录");
        }
        File inner = new File(workDir, "icons");
        int written = writeInnerArchive(inner, entries);
        if (written == 0) return 0;
        byte[] preview = firstIconBytes(entries);
        writeOuterArchive(outer, title, apps, inner, preview);
        if (inner.exists() && !inner.delete()) inner.deleteOnExit();
        return written;
    }

    /**
     * Writes the newest imported pack into the public Download collection.
     *
     * @return export result, or null when no pack or no icon files are available
     */
    public static Result exportNewest(Context context) throws IOException {
        IconPackStore.Pack pack = IconPackStore.newest(context);
        if (pack == null || pack.dir == null) return null;
        List<IconPackStore.Entry> entries = IconPackStore.entriesInDir(pack.dir);
        if (entries.isEmpty()) return null;
        File cache = new File(context.getCacheDir(), "iconpack_export");
        File outer = new File(cache, "export.mtz");
        int written = writeArchive(outer, cache, entries, "HyperCeiler 图标包", pack.apps);
        if (written == 0) return null;
        String name = "HyperCeilerIconPack-" + pack.id.replace("pack-", "") + ".mtz";
        Result result = new Result();
        result.icons = written;
        result.displayName = name;
        result.uri = publish(context, outer, name);
        if (outer.exists() && !outer.delete()) outer.deleteOnExit();
        return result;
    }

    private static int writeInnerArchive(File target, List<IconPackStore.Entry> entries)
        throws IOException {
        int count = 0;
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(target))) {
            zip.setLevel(0);
            for (IconPackStore.Entry entry : entries) {
                if (entry.file == null || !entry.file.isFile()) continue;
                if (entry.packageName.isEmpty() || entry.packageName.contains("/")) continue;
                byte[] bytes = readAll(entry.file);
                if (bytes.length == 0) continue;
                ZipEntry zipEntry = new ZipEntry(INNER_DIR + entry.packageName + ".png");
                zipEntry.setMethod(ZipEntry.STORED);
                zipEntry.setSize(bytes.length);
                zipEntry.setCompressedSize(bytes.length);
                CRC32 crc = new CRC32();
                crc.update(bytes);
                zipEntry.setCrc(crc.getValue());
                zip.putNextEntry(zipEntry);
                zip.write(bytes);
                zip.closeEntry();
                count++;
            }
        }
        return count;
    }

    private static void writeOuterArchive(File target, String title, int apps, File inner,
                                          byte[] preview) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(target))) {
            byte[] description = descriptionXml(title, apps).getBytes(StandardCharsets.UTF_8);
            zip.putNextEntry(new ZipEntry(OUTER_DESCRIPTION));
            zip.write(description);
            zip.closeEntry();

            zip.putNextEntry(storedEntry(OUTER_ICONS, inner.length(), crcOf(inner)));
            try (InputStream in = new BufferedInputStream(new FileInputStream(inner))) {
                copy(in, zip);
            }
            zip.closeEntry();

            if (preview != null && preview.length > 0) {
                zip.putNextEntry(storedEntry(OUTER_PREVIEW, preview.length, crcOf(preview)));
                zip.write(preview);
                zip.closeEntry();
            }
        }
    }

    private static ZipEntry storedEntry(String name, long size, long crc) {
        ZipEntry entry = new ZipEntry(name);
        entry.setMethod(ZipEntry.STORED);
        entry.setSize(size);
        entry.setCompressedSize(size);
        entry.setCrc(crc);
        return entry;
    }

    private static String descriptionXml(String title, int apps) {
        String safeTitle = title == null || title.isEmpty() ? "HyperCeiler 图标包" : title;
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<MIUI-Theme>\n"
            + "  <title>" + escape(safeTitle) + "</title>\n"
            + "  <author>HyperCeiler</author>\n"
            + "  <designer>HyperCeiler</designer>\n"
            + "  <version>1.0</version>\n"
            + "  <uiVersion>4</uiVersion>\n"
            + "  <description>" + apps + " apps</description>\n"
            + "</MIUI-Theme>\n";
    }

    private static String escape(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static Uri publish(Context context, File source, String name) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH,
            Environment.DIRECTORY_DOWNLOADS + "/HyperCeiler");
        Uri collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
        Uri target = resolver.insert(collection, values);
        if (target == null) throw new IOException("无法写入下载目录");
        try (InputStream in = new FileInputStream(source);
             OutputStream out = resolver.openOutputStream(target)) {
            if (out == null) throw new IOException("无法打开导出文件");
            copy(in, out);
        } catch (IOException error) {
            resolver.delete(target, null, null);
            throw error;
        }
        return target;
    }

    private static byte[] firstIconBytes(List<IconPackStore.Entry> entries) {
        for (IconPackStore.Entry entry : entries) {
            if (entry.file == null || !entry.file.isFile()) continue;
            try {
                byte[] bytes = readAll(entry.file);
                if (bytes.length > 0) return bytes;
            } catch (IOException ignored) {
                // keep looking
            }
        }
        return null;
    }

    private static byte[] readAll(File file) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        try (InputStream in = new FileInputStream(file)) {
            copy(in, out);
        }
        return out.toByteArray();
    }

    private static long crcOf(File file) throws IOException {
        CRC32 crc = new CRC32();
        byte[] buffer = new byte[32 * 1024];
        try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
            int read;
            while ((read = in.read(buffer)) > 0) crc.update(buffer, 0, read);
        }
        return crc.getValue();
    }

    private static long crcOf(byte[] bytes) {
        CRC32 crc = new CRC32();
        crc.update(bytes);
        return crc.getValue();
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[32 * 1024];
        int read;
        while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
    }
}

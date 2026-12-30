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

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Offline reader for OPPO/ColorOS style icon pack APKs.
 *
 * <p>Such a pack is a plain APK carrying {@code assets/appfilter.xml} (component -&gt; drawable
 * name) plus drawable resources. Only the mapping is required to serve icons later on, so the
 * reader deliberately avoids aapt: it indexes drawable entry names while streaming the zip and
 * keeps the small appfilter in memory.</p>
 *
 * <p>No Android API is touched, so the same code runs in the module app process and in the
 * SystemUI/ThemeManager hook process.</p>
 */
public final class IconPackInspector {

    /** appfilter files are small; anything bigger is treated as a damaged pack. */
    private static final int MAX_APPFILTER_BYTES = 8 << 20;
    private static final int MAX_SAMPLES = 10;
    private static final int MAX_DRAWABLE_NAME = 256;

    private IconPackInspector() {}

    public static final class Report {
        public String format = "";
        public String error = "";
        public int itemCount;
        public int invalidCount;
        public int drawableCount;
        public int matchedCount;
        public int missingCount;
        /** package -> drawable name, first mapping wins. */
        public final Map<String, String> mapping = new LinkedHashMap<>();
        public final List<String> matchedSamples = new ArrayList<>();
        public final List<String> missingSamples = new ArrayList<>();

        public boolean succeeded() {
            return error.isEmpty() && itemCount > 0;
        }

        public String describe() {
            if (!error.isEmpty()) return error;
            StringBuilder builder = new StringBuilder();
            builder.append("格式: ").append(format.isEmpty() ? "未识别" : format).append('\n');
            builder.append("条目: ").append(itemCount)
                .append("，应用: ").append(mapping.size())
                .append("，包内图标: ").append(drawableCount).append('\n');
            builder.append("有图: ").append(matchedCount)
                .append("，缺图: ").append(missingCount);
            if (invalidCount > 0) builder.append("，无效条目: ").append(invalidCount);
            if (!matchedSamples.isEmpty()) {
                builder.append("\n\n可识别示例:");
                for (String sample : matchedSamples) builder.append('\n').append(sample);
            }
            if (!missingSamples.isEmpty()) {
                builder.append("\n\n缺图示例:");
                for (String sample : missingSamples) builder.append('\n').append(sample);
            }
            return builder.toString();
        }
    }

    public static Report inspect(File apk) {
        try (InputStream in = new FileInputStream(apk)) {
            return inspect(in);
        } catch (IOException | RuntimeException error) {
            return failure(String.valueOf(error));
        }
    }

    public static Report inspect(InputStream source) {
        Report report = new Report();
        Map<String, String> appfilter = new LinkedHashMap<>();
        Set<String> drawables = new LinkedHashSet<>();
        try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(source))) {
            ZipEntry entry;
            byte[] buffer = new byte[8 * 1024];
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName();
                if (name == null) continue;
                String lower = name.toLowerCase(Locale.ROOT);
                if (lower.endsWith("appfilter.xml") && !entry.isDirectory()) {
                    collectAppfilter(readLimited(zip, buffer), appfilter, report);
                    continue;
                }
                if (entry.isDirectory()) continue;
                String drawable = drawableNameOf(lower);
                if (drawable != null) drawables.add(drawable);
            }
        } catch (IOException | RuntimeException error) {
            if (report.itemCount == 0) return failure(String.valueOf(error));
        }
        report.drawableCount = drawables.size();
        if (appfilter.isEmpty()) {
            report.format = "";
            report.missingCount = 0;
            report.error = "包里没有 appfilter.xml，可能不是 OPPO/ColorOS 格式的图标包";
            return report;
        }
        if (report.format.isEmpty()) report.format = "OPPO/ColorOS appfilter";
        evaluate(appfilter, drawables, report);
        return report;
    }

    public static Report failure(String message) {
        Report report = new Report();
        report.error = message == null ? "未知错误" : message;
        return report;
    }

    private static void evaluate(Map<String, String> appfilter, Set<String> drawables, Report report) {
        for (Map.Entry<String, String> item : appfilter.entrySet()) {
            String pkg = item.getKey();
            String drawable = item.getValue();
            String plain = stripState(drawable);
            boolean present = drawables.contains(plain) || drawables.contains(drawable);
            if (present) {
                report.matchedCount++;
                if (report.matchedSamples.size() < MAX_SAMPLES) {
                    report.matchedSamples.add(pkg + " → " + drawable);
                }
            } else {
                report.missingCount++;
                if (report.missingSamples.size() < MAX_SAMPLES) {
                    report.missingSamples.add(pkg + " → " + drawable);
                }
            }
            report.mapping.put(pkg, drawable);
        }
        report.itemCount = report.mapping.size() + report.invalidCount;
    }

    /** Drawable references may carry a state suffix such as {@code ic_phone_off}. */
    private static String stripState(String drawable) {
        return drawable;
    }

    private static String drawableNameOf(String lowerName) {
        if (!lowerName.startsWith("res/drawable") && !lowerName.startsWith("res/mipmap")) return null;
        int slash = lowerName.lastIndexOf('/');
        if (slash < 0 || slash + 1 >= lowerName.length()) return null;
        String file = lowerName.substring(slash + 1);
        int dot = file.lastIndexOf('.');
        if (dot <= 0) return null;
        String base = file.substring(0, dot);
        if (base.length() > MAX_DRAWABLE_NAME) return null;
        return base;
    }

    private static void collectAppfilter(byte[] data, Map<String, String> out, Report report) {
        if (data == null || data.length == 0) return;
        String text = new String(data, StandardCharsets.UTF_8);
        int index = 0;
        while ((index = text.indexOf("<item", index)) >= 0) {
            int end = text.indexOf('>', index);
            if (end < 0) break;
            String tag = text.substring(index, end);
            index = end + 1;
            String component = attr(tag, "component");
            String drawable = attr(tag, "drawable");
            if (component == null || drawable == null || drawable.isEmpty()) {
                report.invalidCount++;
                continue;
            }
            String pkg = packageOf(component);
            if (pkg == null || pkg.isEmpty()) {
                report.invalidCount++;
                continue;
            }
            if (!out.containsKey(pkg)) out.put(pkg, drawable);
        }
        if (!out.isEmpty() && report.format.isEmpty()) report.format = "OPPO/ColorOS appfilter";
    }

    private static String attr(String tag, String name) {
        String needle = name + "=";
        int from = 0;
        while (true) {
            int at = tag.indexOf(needle, from);
            if (at < 0) return null;
            // Reject partial matches such as "drawableName=".
            if (at > 0) {
                char previous = tag.charAt(at - 1);
                if (Character.isLetterOrDigit(previous) || previous == '_' || previous == ':') {
                    from = at + needle.length();
                    continue;
                }
            }
            int cursor = at + needle.length();
            if (cursor >= tag.length()) return null;
            char quote = tag.charAt(cursor);
            if (quote != '"' && quote != '\'') {
                from = cursor;
                continue;
            }
            int close = tag.indexOf(quote, cursor + 1);
            if (close < 0) return null;
            return tag.substring(cursor + 1, close).trim();
        }
    }

    private static String packageOf(String component) {
        String value = component.trim();
        int brace = value.indexOf('{');
        if (brace >= 0) {
            int close = value.lastIndexOf('}');
            value = close > brace ? value.substring(brace + 1, close) : value.substring(brace + 1);
        } else if (value.startsWith("ComponentInfo")) {
            value = value.substring("ComponentInfo".length());
        }
        value = value.trim();
        int slash = value.indexOf('/');
        if (slash < 0) return null;
        String pkg = value.substring(0, slash).trim();
        return pkg.isEmpty() ? null : pkg;
    }

    private static byte[] readLimited(InputStream in, byte[] buffer) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int read;
        while ((read = in.read(buffer)) > 0) {
            if (out.size() + read > MAX_APPFILTER_BYTES) {
                throw new IOException("appfilter.xml too large");
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    /** Writes the full mapping next to the report so a device round trip has something to attach. */
    public static void writeReport(File target, Report report, String sourceLabel) throws IOException {
        if (target == null) return;
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.exists()) {
            throw new IOException("cannot create " + parent);
        }
        try (Writer writer = new OutputStreamWriter(new java.io.FileOutputStream(target),
            StandardCharsets.UTF_8)) {
            writer.write("# HyperCeiler icon pack report\n");
            writer.write("source: " + sourceLabel + "\n");
            writer.write(report.describe().replace("\n\n", "\n"));
            writer.write("\n\n# mapping\n");
            for (Map.Entry<String, String> item : report.mapping.entrySet()) {
                writer.write(item.getKey());
                writer.write('\t');
                writer.write(item.getValue());
                writer.write('\n');
            }
        }
    }
}

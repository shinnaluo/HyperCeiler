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
package com.sevtinge.hyperceiler.provider;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import com.sevtinge.hyperceiler.utils.IconPackStore;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.List;

/**
 * Read-only bridge that lets a hook process (launcher, theme manager) read imported icon packs.
 *
 * <p>Writes are refused outright instead of being partially honoured: the module app owns the
 * import path, so any write arriving here means a caller bug or an unexpected client.</p>
 */
public final class IconPackProvider extends ContentProvider {

    public static final String AUTHORITY = "hyperceiler.provider.iconpack";
    public static final Uri BASE = Uri.parse("content://" + AUTHORITY);

    private static final String[] PACK_COLUMNS = {"id", "apps", "icons", "missing", "imported",
        "source"};
    private static final String[] ENTRY_COLUMNS = {"package", "drawable", "file"};

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs,
                        String sortOrder) {
        if (getContext() == null) return null;
        List<String> segments = uri.getPathSegments();
        if (segments.isEmpty()) return null;
        String head = segments.get(0);
        if ("packs".equals(head)) {
            MatrixCursor cursor = new MatrixCursor(PACK_COLUMNS);
            for (IconPackStore.Pack pack : IconPackStore.list(getContext())) {
                cursor.addRow(new Object[] {pack.id, pack.apps, pack.icons, pack.missing,
                    pack.imported, pack.source});
            }
            return cursor;
        }
        if ("entries".equals(head)) {
            String id = segments.size() > 1 ? segments.get(1) : "";
            MatrixCursor cursor = new MatrixCursor(ENTRY_COLUMNS);
            for (IconPackStore.Entry entry : IconPackStore.entries(getContext(), id)) {
                cursor.addRow(new Object[] {entry.packageName, entry.drawable,
                    entry.file == null ? "" : entry.file.getAbsolutePath()});
            }
            return cursor;
        }
        if ("lookup".equals(head)) {
            String pkg = segments.size() > 1 ? segments.get(1) : null;
            if (pkg == null && selectionArgs != null && selectionArgs.length > 0) {
                pkg = selectionArgs[0];
            }
            MatrixCursor cursor = new MatrixCursor(ENTRY_COLUMNS);
            IconPackStore.Entry entry = IconPackStore.lookup(getContext(), pkg);
            if (entry != null) {
                cursor.addRow(new Object[] {entry.packageName, entry.drawable,
                    entry.file == null ? "" : entry.file.getAbsolutePath()});
            }
            return cursor;
        }
        return null;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (mode != null && mode.contains("w")) {
            throw new FileNotFoundException("icon pack provider is read-only");
        }
        if (getContext() == null) throw new FileNotFoundException("no context");
        List<String> segments = uri.getPathSegments();
        if (segments.size() < 2 || !"icon".equals(segments.get(0))) {
            throw new FileNotFoundException("unsupported path " + uri);
        }
        IconPackStore.Entry entry = IconPackStore.lookup(getContext(), segments.get(1));
        if (entry == null || entry.file == null) {
            throw new FileNotFoundException("no icon for " + segments.get(1));
        }
        File file = entry.file;
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        List<String> segments = uri.getPathSegments();
        if (!segments.isEmpty() && "icon".equals(segments.get(0))) return "image/*";
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("read-only provider");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("read-only provider");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("read-only provider");
    }
}

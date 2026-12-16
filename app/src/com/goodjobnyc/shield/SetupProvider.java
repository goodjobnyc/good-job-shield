package com.goodjobnyc.shield;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

public class SetupProvider extends ContentProvider {
    @Override
    public boolean onCreate() { return true; }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        // Only our own cache copies: setup.apk (default-handler setup) and
        // install.apk (verdict-screen Install button). Nothing else.
        String name = uri.getLastPathSegment();
        if (!"setup.apk".equals(name) && !"install.apk".equals(name)) {
            throw new FileNotFoundException("unknown file");
        }
        File f = new File(getContext().getCacheDir(), name);
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        return "application/vnd.android.package-archive";
    }

    @Override
    public Cursor query(Uri uri, String[] p, String s, String[] a, String o) { return null; }
    @Override
    public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override
    public int delete(Uri uri, String s, String[] a) { return 0; }
    @Override
    public int update(Uri uri, ContentValues v, String s, String[] a) { return 0; }
}

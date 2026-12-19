package com.minimundo.next.host;

import android.content.ContentProvider;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * 宿主 cacheDir 只读文件桥（file:// 安装 intent 的 content:// 替代）。
 *
 * <p>AddAppActivity 之前用 {@code file://} URI 拉安装器：宿主 targetSdk
 * 28（&ge; 24）触发 FileUriExposedException，且
 * FLAG_GRANT_READ_URI_PERMISSION 对 file:// 无效，安装器拉不起。本
 * provider 把 cacheDir 下的文件以
 * {@code content://&lt;pkg&gt;.apkfile/&lt;name&gt;} 暴露，openFile 只读、
 * 只接受单段文件名（拒 ../ 与路径分隔符），配合
 * FLAG_GRANT_READ_URI_PERMISSION 完成跨应用授权。</p>
 */
public final class ApkUriProvider extends ContentProvider {

    private static final String AUTHORITY_SUFFIX = ".apkfile";

    /** 构造 content:// URI（仅限 getCacheDir() 下的单段文件名）。 */
    public static Uri uriFor(Context ctx, String fileName) {
        return new Uri.Builder()
                .scheme(ContentResolver.SCHEME_CONTENT)
                .authority(ctx.getPackageName() + AUTHORITY_SUFFIX)
                .appendPath(fileName)
                .build();
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public String getType(Uri uri) {
        return "application/vnd.android.package-archive";
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode)
            throws FileNotFoundException {
        if (!"r".equals(mode)) {
            throw new FileNotFoundException("read-only provider: " + mode);
        }
        String name = uri.getLastPathSegment();
        if (name == null || name.contains("/") || name.contains("\\")
                || name.contains("..")) {
            throw new FileNotFoundException("bad name: " + name);
        }
        File file = new File(getContext().getCacheDir(), name);
        if (!file.isFile()) {
            throw new FileNotFoundException(name);
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
            String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("read-only provider");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("read-only provider");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection,
            String[] selectionArgs) {
        throw new UnsupportedOperationException("read-only provider");
    }
}

package com.minimundo.next.clone;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Transactional APK/APKS/XAPK importer. No system PackageInstaller is involved. */
public final class VirtualApkImporter {
    static final long MAX_ENTRY_SIZE = 512L * 1024L * 1024L;
    static final long MAX_TOTAL_SIZE = 1024L * 1024L * 1024L;
    static final int MAX_APKS = 128;
    /** 压缩包条目总数上限：防止"海量空条目"拖死枚举（不占空间但耗 CPU）。 */
    static final int MAX_ENTRIES = 4096;

    private VirtualApkImporter() { }

    public static VirtualPackageStore.Record importUri(Context host, Uri uri) throws IOException {
        if (host == null || uri == null) throw new IOException("missing APK URI");
        String name = uri.getLastPathSegment();
        VirtualPackageStore store = new VirtualPackageStore(host);
        File staging = store.newStagingDirectory();
        try {
            File input = new File(staging, "input.bin");
            copy(host.getContentResolver().openInputStream(uri), input, MAX_TOTAL_SIZE);
            return importFile(host, staging, input, name);
        } finally {
            // 覆盖 SecurityException / 打开流失败等非 IOException 分支：
            // 失败的导入不能在私有目录留下 input.bin。
            VirtualPackageStore.deleteTree(staging);
        }
    }

    public static VirtualPackageStore.Record importFile(Context host, File source)
            throws IOException {
        VirtualPackageStore store = new VirtualPackageStore(host);
        File staging = store.newStagingDirectory();
        try {
            File input = new File(staging, "input.bin");
            copy(new FileInputStream(source), input, MAX_TOTAL_SIZE);
            return importFile(host, staging, input, source.getName());
        } finally {
            // importFile(...) 成功时已提交并删除 staging；复制阶段失败时这里
            // 兜底清理，避免每次失败的导入都在私有目录留下一个 input.bin。
            VirtualPackageStore.deleteTree(staging);
        }
    }

    private static VirtualPackageStore.Record importFile(Context host, File staging,
            File input, String name) throws IOException {
        try {
            if (isArchive(name)) {
                extractApks(input, staging);
                if (!input.delete()) {
                    throw new IOException("cannot remove staged APK bundle");
                }
            } else {
                rename(input, new File(staging, "base.apk"));
            }
            File base = new File(staging, "base.apk");
            PackageInfo info = host.getPackageManager().getPackageArchiveInfo(
                    base.getAbsolutePath(), 0);
            if (info == null || info.packageName == null || info.applicationInfo == null) {
                throw new IOException("cannot parse base APK");
            }
            long version = info.versionCode;
            if (android.os.Build.VERSION.SDK_INT >= 28) version = info.getLongVersionCode();
            CharSequence label = info.applicationInfo.loadLabel(host.getPackageManager());
            VirtualPackageStore.Metadata metadata = new VirtualPackageStore.Metadata(
                    info.packageName, version, info.versionName,
                    label != null ? label.toString() : info.packageName);
            // Parsing all files before commit prevents incomplete or mixed bundles.
            for (File apk : VirtualPackageStore.stagedApks(staging)) {
                if (host.getPackageManager().getPackageArchiveInfo(apk.getAbsolutePath(), 0) == null) {
                    throw new IOException("invalid split APK: " + apk.getName());
                }
            }
            VirtualPackageStore.Record result =
                    new VirtualPackageStore(host).commit(staging, metadata, 0);
            VirtualComponentResolver.clear();
            TargetActivities.reset();
            return result;
        } finally {
            VirtualPackageStore.deleteTree(staging);
        }
    }

    static boolean isArchive(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".apks") || lower.endsWith(".xapk")
                || lower.endsWith(".zip");
    }

    static void extractApks(File archive, File output) throws IOException {
        int apkCount = 0;
        int entryCount = 0;
        long total = 0;
        ZipFile zip = new ZipFile(archive);
        try {
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (++entryCount > MAX_ENTRIES) {
                    throw new IOException("too many ZIP entries");
                }
                if (entry.isDirectory()) continue;
                String path = entry.getName().replace('\\', '/');
                if (path.startsWith("/") || path.contains("../") || path.equals("..")
                        || path.contains("/../")) throw new IOException("unsafe ZIP entry");
                String leaf = path.substring(path.lastIndexOf('/') + 1);
                if (!leaf.toLowerCase(Locale.ROOT).endsWith(".apk")) continue;
                if (++apkCount > MAX_APKS) throw new IOException("too many APK entries");
                long size = entry.getSize();
                // 中央目录里的 size 不可信（可伪造成 -1 或与实际解压长度不符），
                // 这里只做快速拒绝；真正的上限由 copy() 按实际读到的字节数执行。
                if (size > MAX_ENTRY_SIZE) {
                    throw new IOException("invalid APK entry size");
                }
                File destination = new File(output, leaf.equals("base.apk")
                        ? "base.apk" : "split_" + apkCount + ".apk");
                if (destination.exists()) throw new IOException("duplicate APK entry");
                total += copy(zip.getInputStream(entry), destination, MAX_ENTRY_SIZE);
                if (total > MAX_TOTAL_SIZE) throw new IOException("APK bundle too large");
            }
        } finally {
            zip.close();
        }
        if (apkCount == 0 || !new File(output, "base.apk").isFile()) {
            throw new IOException("bundle must contain base.apk");
        }
    }

    static long copy(InputStream input, File destination, long maximum) throws IOException {
        if (input == null) throw new IOException("cannot read selected file");
        long total = 0;
        FileOutputStream output = new FileOutputStream(destination);
        try {
            byte[] buffer = new byte[16384];
            int n;
            while ((n = input.read(buffer)) >= 0) {
                total += n;
                if (total > maximum) throw new IOException("file exceeds size limit");
                output.write(buffer, 0, n);
            }
            output.getFD().sync();
        } finally {
            try { input.close(); } finally { output.close(); }
        }
        return total;
    }

    private static void rename(File from, File to) throws IOException {
        if (!from.renameTo(to)) throw new IOException("cannot stage APK");
    }
}

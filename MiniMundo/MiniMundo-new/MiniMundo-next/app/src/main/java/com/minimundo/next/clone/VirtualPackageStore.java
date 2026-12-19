package com.minimundo.next.clone;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ApplicationInfo;
import android.content.res.AssetManager;
import android.content.res.Resources;
import android.os.Build;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import dalvik.system.PathClassLoader;

/**
 * Persistent storage for APKs loaded by the clone engine, not by PackageInstaller.
 * Each committed package directory is renamed into place as one filesystem operation.
 */
public final class VirtualPackageStore {
    public static final String DIRECTORY = "virtual_packages";
    static final String RECORD_FILE = "record.properties";
    static final String DATA_DIRECTORY = "data";

    private final File root;
    private final Object lock = new Object();

    public VirtualPackageStore(Context context) {
        this(new File(context.getFilesDir(), DIRECTORY));
    }

    /** File-based entry point also keeps record and query operations JVM-testable. */
    public VirtualPackageStore(File filesDir) {
        this.root = new File(filesDir, DIRECTORY);
    }

    /** Immutable persistent package metadata. versionCode is a long on API 28+. */
    public static final class Record {
        public final String packageName;
        public final long versionCode;
        public final String versionName;
        public final String label;
        public final int processSlot;
        public final File directory;
        public final File baseApk;
        public final List<File> splitApks;

        Record(String packageName, long versionCode, String versionName, String label,
                int processSlot, File directory, List<File> splitApks) {
            this.packageName = packageName;
            this.versionCode = versionCode;
            this.versionName = versionName;
            this.label = label;
            this.processSlot = processSlot;
            this.directory = directory;
            this.baseApk = new File(directory, "base.apk");
            this.splitApks = Collections.unmodifiableList(new ArrayList<>(splitApks));
        }

        public File dataDir() {
            return new File(directory, DATA_DIRECTORY);
        }

        public List<File> allApks() {
            ArrayList<File> result = new ArrayList<>();
            result.add(baseApk);
            result.addAll(splitApks);
            return result;
        }

        Record withProcessSlot(int slot) {
            return new Record(packageName, versionCode, versionName, label, slot,
                    directory, splitApks);
        }
    }

    /** Immutable metadata supplied by the importer after PackageManager probing. */
    public static final class Metadata {
        public final String packageName;
        public final long versionCode;
        public final String versionName;
        public final String label;

        public Metadata(String packageName, long versionCode, String versionName, String label) {
            this.packageName = packageName;
            this.versionCode = versionCode;
            this.versionName = versionName;
            this.label = label;
        }
    }

    public File rootDir() {
        return root;
    }

    public List<Record> list() {
        synchronized (lock) {
            ArrayList<Record> records = new ArrayList<>();
            File[] dirs = root.listFiles();
            if (dirs != null) {
                for (File dir : dirs) {
                    if (!dir.isDirectory()) continue;
                    try {
                        Record record = readRecord(dir);
                        if (record.baseApk.isFile()) records.add(record);
                    } catch (IOException ignored) {
                        // A damaged record must not hide other installed packages.
                    }
                }
            }
            Collections.sort(records, new Comparator<Record>() {
                @Override public int compare(Record a, Record b) {
                    return a.packageName.compareTo(b.packageName);
                }
            });
            return Collections.unmodifiableList(records);
        }
    }

    /** Returns null when no valid committed record exists. */
    public Record get(String packageName) {
        if (!validPackageName(packageName)) return null;
        synchronized (lock) {
            try {
                Record record = readRecord(packageDir(packageName));
                return packageName.equals(record.packageName) && record.baseApk.isFile()
                        ? record : null;
            } catch (IOException e) {
                return null;
            }
        }
    }

    public boolean isVirtual(String packageName) {
        return get(packageName) != null;
    }

    /** Deletes APKs, record and private data. Returns whether anything was removed. */
    public boolean remove(String packageName) {
        if (!validPackageName(packageName)) return false;
        synchronized (lock) {
            File dir = packageDir(packageName);
            if (!dir.exists()) return false;
            deleteTree(dir);
            return !dir.exists();
        }
    }

    /** Clears only application data; APK files and the persistent record remain. */
    public boolean clearData(String packageName) {
        if (!validPackageName(packageName) || !isVirtual(packageName)) return false;
        synchronized (lock) {
            File data = new File(packageDir(packageName), DATA_DIRECTORY);
            deleteTree(data);
            return ensureDirectory(data);
        }
    }

    public Record setProcessSlot(String packageName, int processSlot) throws IOException {
        if (processSlot < 0) throw new IllegalArgumentException("negative processSlot");
        synchronized (lock) {
            Record old = get(packageName);
            if (old == null) throw new IOException("virtual package not found: " + packageName);
            Record updated = old.withProcessSlot(processSlot);
            writeRecord(updated);
            return updated;
        }
    }

    /**
     * Creates a package-like Context backed by the stored APK resources/code.
     * It does not query or invoke the system installer and works for uninstalled APKs.
     */
    public Context packageContext(Context host, String packageName) throws IOException {
        Record record = get(packageName);
        if (record == null) throw new IOException("virtual package not found: " + packageName);
        return packageContext(host, record);
    }

    public Context packageContext(Context host, Record record) throws IOException {
        return new VirtualContext(host, record);
    }

    /** Alias for callers using Android's createPackageContext terminology. */
    public Context createPackageContext(Context host, String packageName) throws IOException {
        return packageContext(host, packageName);
    }

    /** Called by VirtualApkImporter after all staging files have been validated. */
    Record commit(File staging, Metadata metadata, int processSlot) throws IOException {
        if (metadata == null || !validPackageName(metadata.packageName)) {
            throw new IOException("invalid package metadata");
        }
        File base = new File(staging, "base.apk");
        if (!base.isFile()) throw new IOException("missing staged base.apk");
        synchronized (lock) {
            if (!ensureDirectory(root)) throw new IOException("cannot create " + root);
            File destination = packageDir(metadata.packageName);
            Record previous = get(metadata.packageName);
            int slot = previous != null ? previous.processSlot : processSlot;
            List<File> splits = stagedSplits(staging);
            Record record = new Record(metadata.packageName, metadata.versionCode,
                    metadata.versionName, metadata.label, slot, destination, splits);
            // Paths in Record must point at the final directory, while the file is staged.
            writeRecord(new File(staging, RECORD_FILE), record);
            File backup = new File(root, ".backup-" + UUID.randomUUID());
            boolean backedUp = false;
            try {
                if (destination.exists()) {
                    rename(destination, backup);
                    backedUp = true;
                }
                rename(staging, destination);
                if (backedUp) deleteTree(backup);
                return record;
            } catch (IOException failure) {
                if (destination.exists()) deleteTree(destination);
                if (backedUp && backup.exists()) rename(backup, destination);
                throw failure;
            } finally {
                deleteTree(staging);
                deleteTree(backup);
            }
        }
    }

    File newStagingDirectory() throws IOException {
        if (!ensureDirectory(root)) throw new IOException("cannot create " + root);
        File staging = new File(root, ".import-" + UUID.randomUUID());
        if (!staging.mkdir()) throw new IOException("cannot create " + staging);
        return staging;
    }

    static List<File> stagedApks(File staging) throws IOException {
        ArrayList<File> result = new ArrayList<>();
        File base = new File(staging, "base.apk");
        if (base.isFile()) result.add(base);
        result.addAll(stagedSplits(staging));
        return result;
    }

    private static List<File> stagedSplits(File staging) throws IOException {
        ArrayList<File> result = new ArrayList<>();
        File[] files = staging.listFiles();
        if (files != null) {
            for (File file : files) {
                if (file.isFile() && file.getName().startsWith("split_")
                        && file.getName().endsWith(".apk")) result.add(file);
            }
        }
        Collections.sort(result, new Comparator<File>() {
            @Override public int compare(File a, File b) {
                return a.getName().compareTo(b.getName());
            }
        });
        return result;
    }

    private Record readRecord(File dir) throws IOException {
        Properties properties = new Properties();
        File file = new File(dir, RECORD_FILE);
        InputStream in = new FileInputStream(file);
        try {
            properties.load(in);
        } finally {
            in.close();
        }
        String pkg = properties.getProperty("packageName");
        if (!validPackageName(pkg)) throw new IOException("invalid record packageName");
        long versionCode = parseLong(properties.getProperty("versionCode"), "versionCode");
        int slot = parseInt(properties.getProperty("processSlot", "0"), "processSlot");
        if (slot < 0) throw new IOException("negative processSlot");
        return new Record(pkg, versionCode, properties.getProperty("versionName", ""),
                properties.getProperty("label", ""), slot, dir, diskSplits(dir));
    }

    private static long parseLong(String value, String name) throws IOException {
        try { return Long.parseLong(value); }
        catch (Exception e) { throw new IOException("invalid " + name, e); }
    }

    private static int parseInt(String value, String name) throws IOException {
        try { return Integer.parseInt(value); }
        catch (Exception e) { throw new IOException("invalid " + name, e); }
    }

    private static List<File> diskSplits(File dir) {
        ArrayList<File> result = new ArrayList<>();
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                if (file.isFile() && file.getName().startsWith("split_")
                        && file.getName().endsWith(".apk")) result.add(file);
            }
        }
        Collections.sort(result, new Comparator<File>() {
            @Override public int compare(File a, File b) {
                return a.getName().compareTo(b.getName());
            }
        });
        return result;
    }

    private static void writeRecord(Record record) throws IOException {
        writeRecord(new File(record.directory, RECORD_FILE), record);
    }

    private static void writeRecord(File destination, Record record) throws IOException {
        Properties p = new Properties();
        p.setProperty("packageName", record.packageName);
        p.setProperty("versionCode", Long.toString(record.versionCode));
        p.setProperty("versionName", nullToEmpty(record.versionName));
        p.setProperty("label", nullToEmpty(record.label));
        p.setProperty("processSlot", Integer.toString(record.processSlot));
        File temporary = new File(destination.getParentFile(), RECORD_FILE + ".tmp");
        FileOutputStream out = new FileOutputStream(temporary);
        try {
            p.store(out, "MiniMundo virtual package");
            out.getFD().sync();
        } finally {
            out.close();
        }
        rename(temporary, destination);
    }

    private File packageDir(String packageName) {
        return new File(root, encodePackage(packageName));
    }

    static String encodePackage(String packageName) {
        try { return URLEncoder.encode(packageName, "UTF-8"); }
        catch (UnsupportedEncodingException impossible) { throw new AssertionError(impossible); }
    }

    static String decodePackage(String encoded) {
        try { return URLDecoder.decode(encoded, "UTF-8"); }
        catch (UnsupportedEncodingException impossible) { throw new AssertionError(impossible); }
    }

    static boolean validPackageName(String value) {
        if (value == null || value.length() == 0 || value.length() > 255) return false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!(c == '.' || c == '_' || c == '-' || c >= 'a' && c <= 'z'
                    || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9')) return false;
        }
        return true;
    }

    private static String nullToEmpty(String value) {
        return value != null ? value : "";
    }

    static void rename(File from, File to) throws IOException {
        if (to.exists()) deleteTree(to);
        if (!from.renameTo(to)) throw new IOException("cannot rename " + from + " to " + to);
    }

    static boolean ensureDirectory(File dir) {
        return dir.isDirectory() || dir.mkdirs();
    }

    static void deleteTree(File file) {
        if (file == null) return;
        // 目标 app 与宿主同 uid，可以在自己的沙箱里创建指向任意路径的符号
        // 链接（例如 /sdcard/DCIM）。File.listFiles() 会跟随目录链接，直接
        // 递归删除会把链接目标的内容一起删掉——清理克隆不应成为数据删除器。
        // 先 lstat 判断链接本身，只删除链接文件，不进入其目标。
        boolean link = isSymlink(file);
        if (!link) {
            if (!file.exists()) return;
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) deleteTree(child);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }

    private static boolean isSymlink(File file) {
        try {
            android.system.StructStat stat =
                    android.system.Os.lstat(file.getAbsolutePath());
            return stat != null && android.system.OsConstants.S_ISLNK(stat.st_mode);
        } catch (Throwable ignored) {
            // 老 ROM / 无 lstat 时退回普通删除语义。
            return false;
        }
    }

    private static final class VirtualContext extends ContextWrapper {
        private final Record record;
        private final File dataDir;
        private final Resources resources;
        private final ClassLoader classLoader;
        private final ApplicationInfo applicationInfo;

        VirtualContext(Context host, Record record) throws IOException {
            super(host);
            this.record = record;
            this.dataDir = record.dataDir();
            if (!ensureDirectory(dataDir)) throw new IOException("cannot create " + dataDir);
            ArrayList<String> paths = new ArrayList<>();
            paths.add(record.baseApk.getAbsolutePath());
            for (File split : record.splitApks) paths.add(split.getAbsolutePath());
            try {
                AssetManager assets = AssetManager.class.newInstance();
                java.lang.reflect.Method add = AssetManager.class.getMethod("addAssetPath", String.class);
                for (String path : paths) {
                    Object cookie = add.invoke(assets, path);
                    if (cookie instanceof Integer && (Integer) cookie == 0) {
                        throw new IOException("cannot add APK asset path: " + path);
                    }
                }
                resources = new Resources(assets, host.getResources().getDisplayMetrics(),
                        host.getResources().getConfiguration());
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException("cannot create virtual package resources", e);
            }
            StringBuilder dexPath = new StringBuilder(record.baseApk.getAbsolutePath());
            for (File split : record.splitApks) dexPath.append(File.pathSeparator)
                    .append(split.getAbsolutePath());
            classLoader = new PathClassLoader(dexPath.toString(), host.getClassLoader());
            applicationInfo = new ApplicationInfo();
            applicationInfo.packageName = record.packageName;
            applicationInfo.sourceDir = record.baseApk.getAbsolutePath();
            applicationInfo.publicSourceDir = applicationInfo.sourceDir;
            applicationInfo.dataDir = dataDir.getAbsolutePath();
            if (Build.VERSION.SDK_INT >= 21) {
                String[] splitPaths = new String[record.splitApks.size()];
                for (int i = 0; i < splitPaths.length; i++) {
                    splitPaths[i] = record.splitApks.get(i).getAbsolutePath();
                }
                applicationInfo.splitSourceDirs = splitPaths;
                applicationInfo.splitPublicSourceDirs = splitPaths;
            }
            if (Build.VERSION.SDK_INT >= 24) {
                applicationInfo.deviceProtectedDataDir = dataDir.getAbsolutePath();
                // credentialProtectedDataDir 在部分 SDK 上不是公开字段。
                Reflect.set(applicationInfo, "credentialProtectedDataDir",
                        dataDir.getAbsolutePath());
            }
        }

        @Override public String getPackageName() { return record.packageName; }
        @Override public String getOpPackageName() { return getBaseContext().getOpPackageName(); }
        @Override public Resources getResources() { return resources; }
        @Override public AssetManager getAssets() { return resources.getAssets(); }
        @Override public ClassLoader getClassLoader() { return classLoader; }
        @Override public ApplicationInfo getApplicationInfo() { return applicationInfo; }
        @Override public File getFilesDir() { return dir("files"); }
        @Override public File getCacheDir() { return dir("cache"); }
        @Override public File getCodeCacheDir() { return dir("code_cache"); }
        @Override public File getNoBackupFilesDir() { return dir("no_backup"); }
        @Override public File getDatabasePath(String name) {
            File parent = dir("databases");
            return name == null ? null : new File(parent, name).getAbsoluteFile();
        }
        @Override public File getDir(String name, int mode) { return dir(name); }

        private File dir(String name) {
            File file = new File(dataDir, name);
            //noinspection ResultOfMethodCallIgnored
            file.mkdirs();
            return file;
        }
    }
}

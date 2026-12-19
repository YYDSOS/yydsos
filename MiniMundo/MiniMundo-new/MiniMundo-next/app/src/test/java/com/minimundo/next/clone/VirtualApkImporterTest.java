package com.minimundo.next.clone;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public class VirtualApkImporterTest {

    private static File apk(String name) throws Exception {
        File file = File.createTempFile("vps-", ".apk");
        try (ZipOutputStream zos = new ZipOutputStream(new java.io.FileOutputStream(file))) {
            ZipEntry e = new ZipEntry("classes.dex");
            zos.putNextEntry(e);
            zos.write(new byte[]{1, 2, 3});
            zos.closeEntry();
            ZipEntry m = new ZipEntry("AndroidManifest.xml");
            zos.putNextEntry(m);
            zos.write(new byte[]{4});
            zos.closeEntry();
        }
        return file;
    }

    @Test
    public void baseApkExtractionRenamesToBase() throws Exception {
        File archive = File.createTempFile("vps-a", ".apks");
        try (ZipOutputStream zos = new ZipOutputStream(new java.io.FileOutputStream(archive))) {
            File base = apk("base.apk");
            add(zos, "base.apk", base);
            File split = apk("config.xhdpi.apk");
            add(zos, "config.xhdpi.apk", split);
        }
        File out = new File(System.getProperty("java.io.tmpdir"), "vps-extract-" + System.nanoTime());
        assertTrue(out.mkdir());
        try {
            VirtualApkImporter.extractApks(archive, out);
            assertTrue(new File(out, "base.apk").isFile());
            assertTrue(new File(out, "split_2.apk").isFile());
        } finally {
            VirtualPackageStore.deleteTree(out);
        }
    }

    @Test
    public void pathTraversalIsRejected() throws Exception {
        File archive = File.createTempFile("vps-t", ".xapk");
        try (ZipOutputStream zos = new ZipOutputStream(new java.io.FileOutputStream(archive))) {
            zos.putNextEntry(new ZipEntry("../evil.apk"));
            zos.write(1);
            zos.closeEntry();
        }
        File out = new File(System.getProperty("java.io.tmpdir"), "vps-trav-" + System.nanoTime());
        assertTrue(out.mkdir());
        try {
            boolean thrown = false;
            try {
                VirtualApkImporter.extractApks(archive, out);
            } catch (java.io.IOException expected) {
                thrown = true;
            }
            assertTrue("path traversal must be rejected", thrown);
        } finally {
            VirtualPackageStore.deleteTree(out);
        }
    }

    @Test
    public void nonApkBundleIsRejected() throws Exception {
        File archive = File.createTempFile("vps-n", ".xapk");
        try (ZipOutputStream zos = new ZipOutputStream(new java.io.FileOutputStream(archive))) {
            zos.putNextEntry(new ZipEntry("readme.txt"));
            zos.write(1);
            zos.closeEntry();
        }
        File out = new File(System.getProperty("java.io.tmpdir"), "vps-no-" + System.nanoTime());
        assertTrue(out.mkdir());
        try {
            boolean thrown = false;
            try {
                VirtualApkImporter.extractApks(archive, out);
            } catch (java.io.IOException expected) {
                thrown = true;
            }
            assertTrue(thrown);
        } finally {
            VirtualPackageStore.deleteTree(out);
        }
    }

    @Test
    public void isValidPackageRejectsMaliciousNames() {
        assertFalse(VirtualPackageStore.validPackageName("../com.example"));
        assertFalse(VirtualPackageStore.validPackageName(""));
        assertTrue(VirtualPackageStore.validPackageName("com.example.app"));
    }

    private static void add(ZipOutputStream zos, String name, File file) throws Exception {
        zos.putNextEntry(new ZipEntry(name));
        try (java.io.InputStream in = new java.io.FileInputStream(file)) {
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) >= 0) zos.write(buffer, 0, n);
        }
        zos.closeEntry();
    }
}
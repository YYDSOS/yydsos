package com.minimundo.next.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.system.ErrnoException;

import org.junit.BeforeClass;
import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

public class IoRedirectTest {

    private static final String SANDBOX =
            "/storage/emulated/0/Android/obb/com.minimundo.next/scopedStorage/";
    private static final String INNER =
            "/data/user/0/com.minimundo.next/app_data_anon/target/0/";
    private static final String TARGET = "target";

    private static Method writeMethod;
    private static Method readMethod;
    private static Method openMethod;
    private static Method openatMethod;
    private static Method symlinkMethod;
    private static Method symlinkatMethod;
    private static Method linkMethod;
    private static Method linkatMethod;
    private static Method renameMethod;
    private static Method renameatMethod;
    private static Method renameat2Method;
    private static Method sanitizeMethod;
    private static Method guardMethod;
    private static String deny;

    @BeforeClass
    public static void setUp() throws Exception {
        setStatic("sSandboxRoot", SANDBOX);
        setStatic("sInnerDataDir", INNER);
        setStatic("sTargetPkg", TARGET);
        setStatic("sUserId", 0);
        Field logged = IoRedirect.class.getDeclaredField("sHitLogged");
        logged.setAccessible(true);
        ((AtomicBoolean) logged.get(null)).set(true);

        Field denyField = IoRedirect.class.getDeclaredField("DENY");
        denyField.setAccessible(true);
        deny = (String) denyField.get(null);

        writeMethod = IoRedirectTest.class.getDeclaredMethod(
                "mkdir", String.class, int.class);
        readMethod = IoRedirectTest.class.getDeclaredMethod("stat", String.class);
        openMethod = IoRedirectTest.class.getDeclaredMethod(
                "open", String.class, int.class);
        openatMethod = IoRedirectTest.class.getDeclaredMethod(
                "openat", int.class, String.class, int.class);
        symlinkMethod = IoRedirectTest.class.getDeclaredMethod(
                "symlink", Object.class, String.class);
        symlinkatMethod = IoRedirectTest.class.getDeclaredMethod(
                "symlinkat", Object.class, int.class, String.class);
        linkMethod = IoRedirectTest.class.getDeclaredMethod(
                "link", String.class, String.class);
        linkatMethod = IoRedirectTest.class.getDeclaredMethod(
                "linkat", int.class, String.class, int.class, String.class, int.class);
        renameMethod = IoRedirectTest.class.getDeclaredMethod(
                "rename", String.class, String.class);
        renameatMethod = IoRedirectTest.class.getDeclaredMethod(
                "renameat", int.class, String.class, int.class, String.class);
        renameat2Method = IoRedirectTest.class.getDeclaredMethod(
                "renameat2", int.class, String.class, int.class, String.class, int.class);
        sanitizeMethod = IoRedirect.class.getDeclaredMethod(
                "sanitizeSymlinkTarget", String.class, String.class, Method.class, Object[].class);
        sanitizeMethod.setAccessible(true);
        guardMethod = IoRedirect.class.getDeclaredMethod(
                "guardLink", Method.class, Object[].class);
        guardMethod.setAccessible(true);
    }

    @Test
    public void rewritesExternalStorageWrites() {
        expect("external write", "/storage/emulated/0/DCIM/a.jpg",
                SANDBOX + "DCIM/a.jpg", true);
        expect("sdcard", "/sdcard/Download/a", SANDBOX + "Download/a", true);
        expect("sdcard root", "/sdcard", SANDBOX.substring(0, SANDBOX.length() - 1), true);
        expect("mnt sdcard", "/mnt/sdcard/a", SANDBOX + "a", true);
        expect("self primary", "/storage/self/primary/Download/a",
                SANDBOX + "Download/a", true);
        expect("mnt user primary", "/mnt/user/0/primary/Download/a",
                SANDBOX + "Download/a", true);
        expect("mnt runtime", "/mnt/runtime/default/emulated/0/Download/a",
                SANDBOX + "Download/a", true);
        expect("media_rw", "/mnt/media_rw/vol/DCIM/a", SANDBOX + "vol/DCIM/a", true);
        expect("expand", "/mnt/expand/uuid/DCIM/a", SANDBOX + "DCIM/a", true);
    }

    @Test
    public void passesReadOnlyPublicMediaButNotPrivateExternalDirs() {
        expect("external read pass", "/storage/emulated/0/DCIM/a.jpg", null, false);
        expect("android data write", "/sdcard/Android/data/x/a",
                SANDBOX + "Android/data/x/a", true);
        expect("android data read", "/sdcard/Android/data/x/a",
                SANDBOX + "Android/data/x/a", false);
    }

    @Test
    public void distinguishesOpenReadAndWriteFlags() {
        expectOpen("open write", "/sdcard/a", 0x241, SANDBOX + "a");
        expectOpen("open read", "/sdcard/a", 0, null);
        expectOpenat("openat write", "/sdcard/a", 0x241, SANDBOX + "a");
        expectOpenat("openat read", "/sdcard/a", 0, null);
    }

    @Test
    public void normalizesTraversalBeforeMatching() {
        expect("dotdot external", "/sdcard/../storage/emulated/0/foo",
                SANDBOX + "foo", true);
        expect("dotdot prefix", "/foo/../storage/emulated/0/foo",
                SANDBOX + "foo", true);
        expect("double slash", "//storage/emulated/0/foo", SANDBOX + "foo", true);
        expect("dot segment", "/storage/./emulated/0/foo", SANDBOX + "foo", true);
        expect("trailing slash", "/sdcard/", SANDBOX.substring(0, SANDBOX.length() - 1), true);
        expect("external escapes to target", "/storage/emulated/0/../../../data/data/"
                + TARGET + "/x", INNER + "x", true);
    }

    @Test
    public void mapsTargetPrivateDirsAndRejectsEscapes() {
        expect("target data", "/data/data/" + TARGET + "/files/x",
                INNER + "files/x", true);
        expect("target user data", "/data/user/0/" + TARGET + "/files/x",
                INNER + "files/x", true);
        expect("target data root", "/data/data/" + TARGET,
                INNER.substring(0, INNER.length() - 1), true);
        expect("target data trailing", "/data/data/" + TARGET + "/",
                INNER.substring(0, INNER.length() - 1), true);
        expect("target data double slash", "/data/data//" + TARGET + "/x",
                INNER + "x", true);
        expect("target escape", "/data/data/" + TARGET + "/../other/x", deny, true);
        expect("target deep escape", "/data/data/" + TARGET + "/../../other/x",
                deny, true);
    }

    @Test
    public void failsClosedOutsideMappedNamespaces() {
        expect("mnt asec", "/mnt/asec/x", deny, true);
        expect("sandbox pass", SANDBOX + "DCIM/a", null, true);
    }

    @Test
    public void sanitizesSymlinkTargets() throws Exception {
        expectSymlink("symlink absolute external", "/sdcard/DCIM/a",
                SANDBOX + "link", SANDBOX + "DCIM/a");
        expectSymlink("symlink absolute system", "/system/bin/sh",
                SANDBOX + "link", null);
        expectSymlink("symlink relative inside", "DCIM/a",
                SANDBOX + "link", null);
        expectSymlink("symlink relative escape", "../../../../data/data/other/x",
                SANDBOX + "link", deny);
    }

    @Test
    public void sanitizesSymlinkatTargets() throws Exception {
        expectSymlinkat("symlinkat absolute external", "/sdcard/DCIM/a",
                SANDBOX + "link", SANDBOX + "DCIM/a");
        expectSymlinkat("symlinkat absolute system", "/system/bin/sh",
                SANDBOX + "link", null);
        expectSymlinkat("symlinkat relative escape", "../../../../data/data/other/x",
                SANDBOX + "link", deny);
    }

    @Test
    public void guardsCrossSandboxLinkAndRename() throws Exception {
        expectGuard("link host -> sandbox", linkMethod,
                "/data/data/host/x", SANDBOX + "x", true);
        expectGuard("link sandbox -> sandbox", linkMethod,
                SANDBOX + "x", SANDBOX + "y", false);
        expectGuard("rename sandbox -> host", renameMethod,
                SANDBOX + "x", "/data/data/host/y", true);
        expectGuard("rename host -> host", renameMethod,
                "/data/data/host/x", "/data/data/host/y", false);

        expectGuardArgs("linkat host -> sandbox", linkatMethod,
                new Object[]{0, "/data/data/host/x", 0, SANDBOX + "y", 0}, true);
        expectGuardArgs("renameat sandbox -> host", renameatMethod,
                new Object[]{0, SANDBOX + "x", 0, "/data/data/host/y"}, true);
        expectGuardArgs("renameat2 sandbox -> sandbox", renameat2Method,
                new Object[]{0, SANDBOX + "x", 0, SANDBOX + "y", 0}, false);
    }

    private static void expect(String name, String path, String want, boolean write) {
        Method method = write ? writeMethod : readMethod;
        Object[] args = write
                ? new Object[]{null, 0x241, 0}
                : new Object[]{null};
        String got = IoRedirect.rewrite(path, method, args, 0);
        assertEquals(name, want, got);
    }

    private static void expectSymlink(String name, String target, String link, String want)
            throws Exception {
        Object[] args = new Object[]{target, link};
        Object got = sanitizeMethod.invoke(null, target, link, symlinkMethod, args);
        assertEquals(name, want, got);
    }

    private static void expectSymlinkat(String name, String target, String link, String want)
            throws Exception {
        Object[] args = new Object[]{target, 0, link};
        Object got = sanitizeMethod.invoke(null, target, link, symlinkatMethod, args);
        assertEquals(name, want, got);
    }

    private static void expectOpen(String name, String path, int flags, String want) {
        String got = IoRedirect.rewrite(path, openMethod, new Object[]{path, flags}, 0);
        assertEquals(name, want, got);
    }

    private static void expectOpenat(String name, String path, int flags, String want) {
        String got = IoRedirect.rewrite(path, openatMethod, new Object[]{0, path, flags}, 1);
        assertEquals(name, want, got);
    }

    private static void expectGuard(String name, Method method, String oldPath,
                                    String newPath, boolean wantDeny) throws Exception {
        expectGuardArgs(name, method, new Object[]{oldPath, newPath}, wantDeny);
    }

    private static void expectGuardArgs(String name, Method method, Object[] args,
                                        boolean wantDeny) throws Exception {
        try {
            guardMethod.invoke(null, method, args);
            assertFalse(name, wantDeny);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (!(cause instanceof ErrnoException)) {
                fail(name + " unexpected " + cause);
            }
            assertTrue(name, wantDeny);
        }
    }

    private static void setStatic(String name, Object value) throws Exception {
        Field field = IoRedirect.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
    }

    static void mkdir(String path, int mode) {
    }

    static void stat(String path) {
    }

    static void open(String path, int flags) {
    }

    static void openat(int dirFd, String path, int flags) {
    }

    static void symlink(Object target, String link) {
    }

    static void symlinkat(Object target, int dirFd, String link) {
    }

    static void link(String oldPath, String newPath) {
    }

    static void linkat(int oldDirFd, String oldPath, int newDirFd, String newPath, int flags) {
    }

    static void rename(String oldPath, String newPath) {
    }

    static void renameat(int oldDirFd, String oldPath, int newDirFd, String newPath) {
    }

    static void renameat2(int oldDirFd, String oldPath, int newDirFd, String newPath, int flags) {
    }
}

package com.minimundo.next.clone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.lang.reflect.Constructor;

public class SandboxTest {

    @Rule
    public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void createsStandardDirectoryTree() throws Exception {
        File root = new File(temporary.getRoot(), "app_data_anon/target/0");
        Sandbox sandbox = newSandbox(root);

        assertEquals(root, sandbox.root());
        assertEquals(root, sandbox.dataDir());
        for (String name : new String[]{
                "files", "cache", "code_cache", "no_backup", "shared_prefs", "databases"}) {
            assertTrue(name, new File(root, name).isDirectory());
        }
    }

    @Test
    public void exposesStableAccessors() throws Exception {
        File root = new File(temporary.getRoot(), "sandbox");
        Sandbox sandbox = newSandbox(root);

        assertEquals(new File(root, "files"), sandbox.filesDir());
        assertEquals(new File(root, "cache"), sandbox.cacheDir());
        assertEquals(new File(root, "cache-ext"), sandbox.externalCacheDir());
        assertEquals(new File(root, "databases"), sandbox.databasesDir());
        assertEquals(new File(root, "shared_prefs"), sandbox.sharedPrefsDir());
        assertEquals(new File(root, "code_cache"), sandbox.codeCacheDir());
        assertEquals(new File(root, "no_backup"), sandbox.noBackupDir());
    }

    private static Sandbox newSandbox(File root) throws Exception {
        Constructor<Sandbox> constructor = Sandbox.class.getDeclaredConstructor(File.class);
        constructor.setAccessible(true);
        return constructor.newInstance(root);
    }
}

package com.minimundo.next.clone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Virtual package record and process-slot persistence (task 4.4). */
public class VirtualPackageStoreSlotTest {

    private File filesDir;
    private VirtualPackageStore store;

    @Before
    public void setUp() {
        filesDir = new File(System.getProperty("java.io.tmpdir"),
                "vps-slot-" + System.nanoTime());
        assertTrue(filesDir.mkdirs());
        store = new VirtualPackageStore(filesDir);
    }

    @Test
    public void setProcessSlotPersistsAcrossInstances() throws Exception {
        commit("com.example.slot", 2);
        VirtualPackageStore.Record updated = store.setProcessSlot("com.example.slot", 7);
        assertEquals(7, updated.processSlot);
        VirtualPackageStore fresh = new VirtualPackageStore(filesDir);
        VirtualPackageStore.Record reloaded = fresh.get("com.example.slot");
        assertNotNull(reloaded);
        assertEquals(7, reloaded.processSlot);
    }

    @Test
    public void damagedRecordDoesNotHideOthers() throws Exception {
        commit("com.example.a", 0);
        commit("com.example.b", 0);
        File dir = new File(store.rootDir(), VirtualPackageStore.encodePackage("com.example.a"));
        assertTrue(new File(dir, "base.apk").delete());
        List<VirtualPackageStore.Record> records = store.list();
        assertEquals(1, records.size());
        assertEquals("com.example.b", records.get(0).packageName);
    }

    @Test
    public void clearDataKeepsRecordRemoveDeletesIt() throws Exception {
        commit("com.example.rem", 0);
        VirtualPackageStore.Record record = store.get("com.example.rem");
        assertNotNull(record);
        assertTrue(store.clearData("com.example.rem"));
        assertTrue(store.isVirtual("com.example.rem"));
        assertTrue(store.remove("com.example.rem"));
        assertFalse(store.isVirtual("com.example.rem"));
    }

    private VirtualPackageStore.Record commit(String pkg, int slot) throws Exception {
        File staging = store.newStagingDirectory();
        File base = new File(staging, "base.apk");
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(base))) {
            zos.putNextEntry(new ZipEntry("classes.dex"));
            zos.write(new byte[]{1, 2, 3});
            zos.closeEntry();
        }
        return store.commit(staging,
                new VirtualPackageStore.Metadata(pkg, 1, "1.0", pkg), slot);
    }
}

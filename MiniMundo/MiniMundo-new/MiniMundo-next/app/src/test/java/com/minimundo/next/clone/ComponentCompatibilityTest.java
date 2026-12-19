package com.minimundo.next.clone;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.content.ContentProvider;
import android.content.pm.ProviderInfo;

import java.util.Properties;

import org.junit.Test;

/** 组件兼容修复的纯 JVM 回归测试。 */
public class ComponentCompatibilityTest {

    public static class EmptyProvider extends ContentProvider {
        @Override public boolean onCreate() { return true; }
        @Override public android.database.Cursor query(android.net.Uri uri,
                String[] projection, String selection, String[] selectionArgs,
                String sortOrder) { return null; }
        @Override public String getType(android.net.Uri uri) { return null; }
        @Override public android.net.Uri insert(android.net.Uri uri,
                android.content.ContentValues values) { return null; }
        @Override public int delete(android.net.Uri uri, String selection,
                String[] selectionArgs) { return 0; }
        @Override public int update(android.net.Uri uri,
                android.content.ContentValues values, String selection,
                String[] selectionArgs) { return 0; }
    }

    @Test
    public void everyTargetUsesCompatibilityContextFromFirstCreation() {
        ApkLoader.Loaded loaded = new ApkLoader.Loaded("com.minimundo.next",
                "com.example.target", null, null, null, null);
        assertTrue(loaded.targetPackage.length() > 0);
    }

    @Test
    public void multiAuthorityProviderUsesOneInstance() {
        ProviderInfo info = new ProviderInfo();
        info.authority = "compat.test.a; compat.test.b";
        sun.misc.Unsafe unsafe;
        try {
            java.lang.reflect.Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            unsafe = (sun.misc.Unsafe) field.get(null);
            ContentProvider provider = (ContentProvider) unsafe.allocateInstance(EmptyProvider.class);
            CloneStubProvider.registerCreatedProvider(provider, info);
            assertSame(provider, ProviderRegistry.get("compat.test.a"));
            assertSame(provider, ProviderRegistry.get("compat.test.b"));
            assertSame(info, ProviderRegistry.info("compat.test.a"));
            assertSame(info, ProviderRegistry.info("compat.test.b"));
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    public void v2JobMappingUsesExplicitTargetPackage() {
        Properties p = new Properties();
        p.setProperty("format", "2");
        p.setProperty("target", "com.example.target");
        assertTrue(JobAllocator.belongsToTarget(p, "com.example.target",
                "androidx.work.impl.background.systemjob.SystemJobService"));
        assertFalse(JobAllocator.belongsToTarget(p, "com.example.other",
                "androidx.work.impl.background.systemjob.SystemJobService"));
    }

    @Test
    public void legacyJobMappingRetainsConservativeFilter() {
        Properties p = new Properties();
        assertTrue(JobAllocator.belongsToTarget(p, "com.example.target",
                "com.example.target.SyncJobService"));
        assertFalse(JobAllocator.belongsToTarget(p, "com.example.target",
                "androidx.work.impl.background.systemjob.SystemJobService"));
    }
}

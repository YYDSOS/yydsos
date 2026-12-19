package com.minimundo.next.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/**
 * {@link PathRules#reverse} 结果侧映射：沙箱路径 -> 真实路径。
 * 仅在路径进/路径出的调用中、且入参为真实形态时启用。
 */
public class PathRulesReverseTest {

    private static final String INNER =
            "/data/user/0/com.minimundo.next/app_data_anon/target/0";
    private static final String EXTERNAL =
            "/storage/emulated/0/Android/obb/com.minimundo.next/scopedStorage/target";
    private static final String TARGET = "target";

    @Test
    public void innerSandboxMapsToRealDataDir() {
        assertEquals("/data/data/target/files/x.db",
                PathRules.reverse(INNER + "/files/x.db", INNER, EXTERNAL, TARGET));
        assertEquals("/data/data/target",
                PathRules.reverse(INNER, INNER, EXTERNAL, TARGET));
    }

    @Test
    public void externalSandboxMapsToRealExternalRoot() {
        assertEquals("/storage/emulated/0/DCIM/a.jpg",
                PathRules.reverse(EXTERNAL + "/DCIM/a.jpg", INNER, EXTERNAL, TARGET));
        assertEquals("/storage/emulated/0",
                PathRules.reverse(EXTERNAL, INNER, EXTERNAL, TARGET));
    }

    @Test
    public void trailingSlashRootsAreTolerated() {
        assertEquals("/data/data/target/files/x.db",
                PathRules.reverse(INNER + "/files/x.db", INNER + "/", EXTERNAL + "/", TARGET));
        assertEquals("/storage/emulated/0/DCIM/a.jpg",
                PathRules.reverse(EXTERNAL + "/DCIM/a.jpg", INNER + "/", EXTERNAL + "/", TARGET));
    }

    @Test
    public void unrelatedOrInvalidPathsPassThrough() {
        assertEquals("/system/lib64/libc.so",
                PathRules.reverse("/system/lib64/libc.so", INNER, EXTERNAL, TARGET));
        assertEquals("/data/data/targetish/files/x",
                PathRules.reverse("/data/data/targetish/files/x", INNER, EXTERNAL, TARGET));
        assertEquals("relative/path",
                PathRules.reverse("relative/path", INNER, EXTERNAL, TARGET));
        assertNull(PathRules.reverse(null, INNER, EXTERNAL, TARGET));
    }

    @Test
    public void nullRootsDisableMapping() {
        assertEquals(INNER + "/files/x.db",
                PathRules.reverse(INNER + "/files/x.db", null, null, TARGET));
    }
}

package com.minimundo.next.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 路径规则回归：归一化必须保持"绝对路径 + 语义等价"，否则 IO 重定向会把
 * 沙箱外的路径映射进沙箱，或把本应重定向的路径放行到真实外存。
 */
public class PathRulesTest {

    @Test
    public void collapsesDotAndDuplicateSlashes() {
        assertEquals("/a/b", PathRules.normalize("//a//./b/"));
        assertEquals("/a/b", PathRules.normalize("/a/./b"));
        assertEquals("/", PathRules.normalize("/./"));
    }

    @Test
    public void resolvesParentSegmentsWithoutTruncatingTail() {
        assertEquals("/a/c", PathRules.normalize("/a/b/../c"));
        assertEquals("/b", PathRules.normalize("/a/../../b"));
        assertEquals("/a/c/d", PathRules.normalize("/a/b/../c/./d/"));
    }

    @Test
    public void parentAtRootStaysAbsolute() {
        assertEquals("/b", PathRules.normalize("/../b"));
        assertEquals("/", PathRules.normalize("/.."));
        assertEquals("/", PathRules.normalize("/../../"));
    }

    @Test
    public void rejectsRelativeAndEmptyPaths() {
        assertNull(PathRules.normalize(null));
        assertNull(PathRules.normalize(""));
        assertNull(PathRules.normalize("a/b"));
        assertNull(PathRules.normalize("../a"));
    }

    @Test
    public void underMatchesOnlyPathBoundaries() {
        assertTrue(PathRules.isUnder("/data/data/pkg/files", "/data/data/pkg"));
        assertTrue(PathRules.isUnder("/data/data/pkg", "/data/data/pkg/"));
        assertFalse(PathRules.isUnder("/data/data/pkg2", "/data/data/pkg"));
        assertFalse(PathRules.isUnder("/data/data/pkg-evil", "/data/data/pkg"));
    }

    @Test
    public void stripsExternalAliasesToRelativePath() {
        assertEquals("Android/data/pkg",
                PathRules.externalRest("/storage/emulated/0/Android/data/pkg"));
        assertEquals("Android/data/pkg",
                PathRules.externalRest("/sdcard/Android/data/pkg"));
        assertEquals("", PathRules.externalRest("/storage/self/primary"));
        assertEquals("Download/a.txt",
                PathRules.externalRest("/mnt/user/0/primary/Download/a.txt"));
    }

    @Test
    public void reverseMapsSandboxBackToVisiblePath() {
        assertEquals("/data/data/pkg/files/a",
                PathRules.reverse("/data/data/pkg/files/a", "/data/data/pkg", null, "pkg"));
        assertEquals("/storage/emulated/0/DCIM/a.jpg",
                PathRules.reverse("/sandbox/DCIM/a.jpg", "/data/data/pkg", "/sandbox", "pkg"));
    }
}

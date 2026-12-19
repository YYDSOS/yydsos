package com.minimundo.next.core;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.pm.ProviderInfo;

import org.junit.Test;

/**
 * {@link AmIntentPolicy#systemServable(ProviderInfo)}：real-paths 模式下判断
 * 真实 provider 能否交给系统响应。带自定义权限或未导出的 provider 必然被 AMS
 * 拒绝（克隆进程用宿主 uid，拿不到目标 signature 权限），先撞一次异常就会把
 * SecurityException 抛给目标。
 */
public class ProviderVisibilityTest {

    private static ProviderInfo info(boolean exported, String read) {
        ProviderInfo pi = new ProviderInfo();
        pi.exported = exported;
        pi.readPermission = read;
        return pi;
    }

    @Test
    public void exportedWithoutPermissionIsSystemServable() {
        assertTrue(AmIntentPolicy.systemServable(info(true, null)));
    }

    @Test
    public void customPermissionMeansStub() {
        assertFalse(AmIntentPolicy.systemServable(
                info(true, "com.excelliance.multiaccount.assist")));
    }

    @Test
    public void unexportedMeansStub() {
        assertFalse(AmIntentPolicy.systemServable(info(false, null)));
    }

    @Test
    public void unknownAuthorityMeansStub() {
        assertFalse(AmIntentPolicy.systemServable((ProviderInfo) null));
    }
}

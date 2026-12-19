package com.minimundo.next.core;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** {@link AmIntentPolicy#checkPermissionGranted} 的白名单匹配。 */
public class PermissionGrantTest {

    @Test
    public void grantsWhitelistedSmsPermission() {
        assertTrue(AmIntentPolicy.checkPermissionGranted(
                new Object[]{"android.permission.READ_SMS", 1234, 10086}));
    }

    @Test
    public void grantsMediaPermission() {
        assertTrue(AmIntentPolicy.checkPermissionGranted(
                new Object[]{"android.permission.READ_MEDIA_IMAGES", 1234, 10086}));
    }

    @Test
    public void grantsGoogleDefinedPermission() {
        assertTrue(AmIntentPolicy.checkPermissionGranted(
                new Object[]{"com.google.android.c2dm.permission.SEND", 1234, 10086}));
    }

    @Test
    public void passesThroughUnknownPermission() {
        assertFalse(AmIntentPolicy.checkPermissionGranted(
                new Object[]{"android.permission.CAMERA", 1234, 10086}));
    }

    @Test
    public void judgesOnlyTheFirstStringArgument() {
        // 各 ROM 的 checkPermission 变体后面可能再带一个 String（token 等），
        // 判定只看第一个，避免把非权限参数当权限名放行。
        assertFalse(AmIntentPolicy.checkPermissionGranted(
                new Object[]{"android.permission.CAMERA", "android.permission.READ_SMS"}));
    }

    @Test
    public void toleratesNullAndEmptyArgs() {
        assertFalse(AmIntentPolicy.checkPermissionGranted(null));
        assertFalse(AmIntentPolicy.checkPermissionGranted(new Object[0]));
    }
}

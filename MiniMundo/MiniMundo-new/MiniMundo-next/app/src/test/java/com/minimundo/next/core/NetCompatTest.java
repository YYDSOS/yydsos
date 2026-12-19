package com.minimundo.next.core;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** NetCompat cleartext 策略判定。 */
public class NetCompatTest {

    @Test
    public void legacyTargetSdkPermitsCleartext() {
        assertTrue(NetCompat.shouldPermit(21, false, false));
        assertTrue(NetCompat.shouldPermit(27, false, false));
    }

    @Test
    public void modernTargetSdkFollowsManifestFlag() {
        assertFalse(NetCompat.shouldPermit(28, false, false));
        assertFalse(NetCompat.shouldPermit(33, false, false));
        assertTrue(NetCompat.shouldPermit(33, true, false));
    }

    @Test
    public void ownNscFallsBackToPermissive() {
        assertTrue(NetCompat.shouldPermit(33, false, true));
        assertTrue(NetCompat.shouldPermit(34, false, true));
    }
}

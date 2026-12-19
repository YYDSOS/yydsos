package com.minimundo.next.clone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * {@link LifecycleGuard}：只有"目标 Activity 未调 super 的已知生命周期阶段"
 * 才补 {@code mCalled}，宿主 Activity 与未知阶段保持框架原语义。
 */
public class LifecycleGuardTest {

    @Test
    public void forcesWhenTargetSkippedSuper() {
        assertTrue(LifecycleGuard.shouldForce(true, false, "onCreate"));
        assertTrue(LifecycleGuard.shouldForce(true, false, "onResume"));
    }

    @Test
    public void keepsHostActivityUntouched() {
        assertFalse(LifecycleGuard.shouldForce(false, false, "onCreate"));
    }

    @Test
    public void noopWhenFrameworkCalledSuper() {
        assertFalse(LifecycleGuard.shouldForce(true, true, "onCreate"));
    }

    @Test
    public void ignoresUnknownStage() {
        assertFalse(LifecycleGuard.shouldForce(true, false, "onSaveInstanceState"));
        assertFalse(LifecycleGuard.shouldForce(true, false, null));
        assertFalse(LifecycleGuard.isLifecycleStage("onTrimMemory"));
    }

    @Test
    public void coversEveryCheckedStage() {
        String[] stages = {"onCreate", "onStart", "onRestart", "onResume", "onPause",
                "onStop", "onDestroy", "onPostCreate", "onNewIntent",
                "onRestoreInstanceState"};
        for (String stage : stages) {
            assertTrue(stage, LifecycleGuard.isLifecycleStage(stage));
        }
    }

    @Test
    public void recognizesOnlySuperNotCalled() {
        assertTrue(LifecycleGuard.isSuperNotCalled(
                new android.util.SuperNotCalledException("boom")));
        assertFalse(LifecycleGuard.isSuperNotCalled(new IllegalStateException("boom")));
        assertFalse(LifecycleGuard.isSuperNotCalled(null));
    }

    @Test
    public void skipMessageIsGreppable() {
        assertEquals("lifecycle bypass: com.a.StartPageActivity.onCreate mCalled forced",
                LifecycleGuard.skipMessage("com.a.StartPageActivity", "onCreate",
                        "mCalled forced"));
    }
}

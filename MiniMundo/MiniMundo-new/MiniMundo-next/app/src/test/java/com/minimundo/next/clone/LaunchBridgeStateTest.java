package com.minimundo.next.clone;

import static org.junit.Assert.assertNull;

import org.junit.Test;

/**
 * 壳接管时的 launch state 清理：AMS 重投的 savedInstanceState 属于目标 app，
 * 壳页面必须丢掉它（Fragment 类名按壳的类加载器还原会直接崩）。
 */
public class LaunchBridgeStateTest {

    /** 模拟 LaunchActivityItem 的字段布局（A14：mState/mPersistentState）。 */
    static class ModernItem {
        Object mState = "target-state";
        Object mPersistentState = "target-persistent";
    }

    /** 旧版字段名（个别 ROM/低版本保留 mSavedInstanceState）。 */
    static class LegacyItem {
        Object mSavedInstanceState = "target-state";
    }

    /** 没有 state 字段的实现：静默跳过，不能抛。 */
    static class BareItem {
        Object mIntent = "intent";
    }

    @Test
    public void clearsModernStateFields() {
        ModernItem item = new ModernItem();
        LaunchActivityBridge.dropLaunchState(item);
        assertNull(item.mState);
        assertNull(item.mPersistentState);
    }

    @Test
    public void clearsLegacyFieldName() {
        LegacyItem item = new LegacyItem();
        LaunchActivityBridge.dropLaunchState(item);
        assertNull(item.mSavedInstanceState);
    }

    @Test
    public void toleratesMissingFieldsAndNullItem() {
        BareItem item = new BareItem();
        LaunchActivityBridge.dropLaunchState(item);
        LaunchActivityBridge.dropLaunchState(null);
    }
}

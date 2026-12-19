package com.minimundo.next.host;

/**
 * 「分身」快捷入口：与管理入口共用同一套界面与逻辑，只有这里允许
 * 「启动时自动进入目标」直接 handoff。
 *
 * <p>单独做成真实 Activity 是因为 activity-alias 的 {@code getComponentName()}
 * 在不同 ROM 上返回 alias 名还是 target 名不一致，靠它判断"从哪个图标进来"
 * 会随机失效；独立类名则是确定的。</p>
 */
public class CloneEntryActivity extends LauncherActivity {
}

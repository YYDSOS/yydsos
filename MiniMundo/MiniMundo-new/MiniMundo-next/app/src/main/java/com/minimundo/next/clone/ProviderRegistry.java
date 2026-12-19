package com.minimundo.next.clone;

import android.content.ContentProvider;
import android.content.pm.ProviderInfo;

import com.minimundo.next.core.Engine;

import java.util.concurrent.ConcurrentHashMap;

/**
 * 目标 ContentProvider 注册表（对齐 Mundo {@code p30.f2550z} 本地 provider 表）。
 *
 * <p>装载目标时把它声明的 provider 装进宿主进程（{@code ActivityThread.mProviderMap}），
 * 这里同步记一份"真实 authority -> 本地 ContentProvider 实例"的映射。占坑壳
 * {@link CloneStubProvider} 收到请求后按此表把真实 provider 找出来转发；反过来，
 * {@code AmHook} 也能据此判断某个 authority 是否属于本克隆，需把请求引到宿主占坑壳。</p>
 */
public final class ProviderRegistry {

    /** 占坑 provider authority 前缀（后接坑位序号）。 */
    public static final String STUB_SUFFIX = ".provider.stub";

    private static final int POOL_SIZE = 8;

    /** 真实 authority -> 占坑槽位（增量分配，已分配的槽位永不重排）。 */
    private static volatile java.util.Map<String, Integer> sSlots;

    private static final ConcurrentHashMap<String, ContentProvider> PROVIDERS =
            new ConcurrentHashMap<>();

    private static final ConcurrentHashMap<String, ProviderInfo> INFOS =
            new ConcurrentHashMap<>();

    /** 占坑 authority -> 绑定的真实 provider（供无 URI 入参的 call 路由）。 */
    private static final ConcurrentHashMap<String, ContentProvider> STUB_BIND =
            new ConcurrentHashMap<>();

    /** 同一个占坑 authority 被多个真实 provider 绑定的冲突集合。 */
    private static final java.util.Set<String> AMBIGUOUS =
            ConcurrentHashMap.newKeySet();

    /**
     * 占坑 authority -> 被改写过来的真实 authority。
     *
     * <p>无 URI 入参的 {@code ContentProvider.call(method, arg, extras)} 只能靠
     * 占坑 authority 反查真实 provider；实例表（{@link #STUB_BIND}）只有在本地
     * provider 已实例化时才可用，而"声明在其它进程"的 provider 我们不会预先
     * 实例化。这条映射在 authority 改写当刻就记下来，供按需实例化兜底。</p>
     */
    private static final ConcurrentHashMap<String, String> STUB_REAL =
            new ConcurrentHashMap<>();

    /** 同一占坑 authority 被多个真实 authority 改写过的冲突集合。 */
    private static final java.util.Set<String> STUB_REAL_AMBIGUOUS =
            ConcurrentHashMap.newKeySet();

    private ProviderRegistry() {
    }

    /**
     * 注册一个 provider（authorities 可能分号分隔多个）。装载早期只有清单声明
     * {@code info}（cp 实例未创建），允许 provider 为 null 的预注册，占坑 authority
     * 改写先依赖 {@link #contains}；实例回填后覆盖。
     */
    public static void register(String authorities, ContentProvider provider, ProviderInfo info) {
        if (authorities == null || (provider == null && info == null)) {
            return;
        }
        for (String a : authorities.split(";")) {
            String key = a != null ? a.trim() : null;
            if (key == null || key.isEmpty()) {
                continue;
            }
            if (provider != null) {
                PROVIDERS.put(key, provider);
            }
            if (info != null) {
                INFOS.put(key, info);
            }
        }
    }

    public static ContentProvider get(String authority) {
        return authority != null ? PROVIDERS.get(authority) : null;
    }

    public static ProviderInfo info(String authority) {
        return authority != null ? INFOS.get(authority) : null;
    }

    /** 全部已登记的 ProviderInfo（含装载前预注册的声明）。 */
    public static java.util.Collection<ProviderInfo> infos() {
        return java.util.Collections.unmodifiableCollection(INFOS.values());
    }

    /** 全部已登记的真实 authority（声明与实例两支合并，去重）。 */
    public static java.util.Set<String> authorities() {
        java.util.Set<String> all = new java.util.LinkedHashSet<>(INFOS.keySet());
        all.addAll(PROVIDERS.keySet());
        return all;
    }

    public static boolean contains(String authority) {
        if (authority == null) {
            return false;
        }
        return PROVIDERS.containsKey(authority) || INFOS.containsKey(authority);
    }

    /** 真实 authority -> 稳定的占坑 authority（同 authority 恒定同坑），并绑定槽位。 */
    public static String stubAuthority(String realAuthority) {
        String host = Engine.context() != null ? Engine.context().getPackageName() : "com.minimundo.next";
        int slot = slotOf(realAuthority);
        String stub = host + STUB_SUFFIX + slot;
        String prevReal = STUB_REAL.putIfAbsent(stub, realAuthority);
        if (prevReal != null && !prevReal.equals(realAuthority)) {
            STUB_REAL_AMBIGUOUS.add(stub);
        }
        ContentProvider p = PROVIDERS.get(realAuthority);
        if (p != null) {
            ContentProvider prev = STUB_BIND.putIfAbsent(stub, p);
            if (prev != null && prev != p) {
                AMBIGUOUS.add(stub);
            }
        }
        return stub;
    }

    /**
     * 占坑 authority -> 被改写过来的真实 authority（无实例绑定时的兜底）。
     * 同一槽位被多条 authority 改写过的返回 null，避免把 call 投给错的 provider。
     */
    public static String realAuthorityForStub(String stubAuthority) {
        if (stubAuthority == null || STUB_REAL_AMBIGUOUS.contains(stubAuthority)) {
            return null;
        }
        return STUB_REAL.get(stubAuthority);
    }

    /**
     * 真实 authority -> 槽位。增量分配：已分配的 authority 永远保留原槽位，
     * 新 authority 取当前空闲槽。
     *
     * <p>早前按"全部已登记 authority 排序后顺序编号"实现，每新增一条登记
     * 都会重建整张表——装载期 provider 是分批登记的（预注册 → 实例回填），
     * 一个排在前面新 authority 会把所有旧 authority 挤到下一个槽位，已经
     * 下发给客户端的占坑 authority 随即失效（uri 落到别的 provider 槽）。</p>
     */
    private static synchronized int slotOf(String realAuthority) {
        java.util.Map<String, Integer> slots = sSlots;
        if (slots == null) {
            slots = new java.util.HashMap<>();
            sSlots = slots;
        }
        Integer existing = slots.get(realAuthority);
        if (existing != null) {
            return existing;
        }
        boolean[] used = new boolean[POOL_SIZE + 1];
        for (Integer s : slots.values()) {
            if (s != null && s >= 1 && s <= POOL_SIZE) {
                used[s] = true;
            }
        }
        int slot = 0;
        for (int i = 1; i <= POOL_SIZE; i++) {
            if (!used[i]) {
                slot = i;
                break;
            }
        }
        if (slot == 0) {
            // 池满：退回稳定哈希槽位（同 authority 恒定同槽）。撞槽的两条
            // authority 由 getByStub 的 AMBIGUOUS 标记为"无绑定"，call 路由
            // 降级为 null，uri 路由不受影响（真实 authority 在 path 里）。
            slot = ((realAuthority.hashCode() & 0x7fffffff) % POOL_SIZE) + 1;
        }
        slots.put(realAuthority, slot);
        return slot;
    }

    /** 按占坑 authority 取绑定的真实 provider；冲突或无绑定时返回 null。 */
    public static ContentProvider getByStub(String stubAuthority) {
        if (stubAuthority == null || AMBIGUOUS.contains(stubAuthority)) {
            return null;
        }
        return STUB_BIND.get(stubAuthority);
    }
}

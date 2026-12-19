package com.minimundo.next.clone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.pm.ProviderInfo;

import org.junit.Test;

public class ProviderRegistrySlotTest {

    private static void register(String authority) {
        ProviderInfo info = new ProviderInfo();
        info.authority = authority;
        ProviderRegistry.register(authority, null, info);
    }

    @Test
    public void assignedSlotNeverShiftsWhenNewAuthorityRegistered() {
        register("slot.test.zzz");
        String first = ProviderRegistry.stubAuthority("slot.test.zzz");
        assertNotNull(first);

        // 新登记一条排序在前面的 authority：旧实现会整表重排编号，把 zzz
        // 挤到下一个槽位，已经发给客户端的占坑 authority 直接失效。
        register("slot.test.aaa");
        assertEquals(first, ProviderRegistry.stubAuthority("slot.test.zzz"));
    }

    @Test
    public void distinctAuthoritiesWithinPoolGetDistinctSlots() {
        String[] auths = {
                "slot.pool.a", "slot.pool.b", "slot.pool.c", "slot.pool.d",
                "slot.pool.e", "slot.pool.f", "slot.pool.g", "slot.pool.h",
        };
        java.util.Set<String> stubs = new java.util.HashSet<>();
        for (String a : auths) {
            register(a);
            stubs.add(ProviderRegistry.stubAuthority(a));
        }
        assertEquals(auths.length, stubs.size());
    }

    @Test
    public void stubAuthorityIsStableAcrossRepeatedCalls() {
        register("slot.repeat.target");
        String once = ProviderRegistry.stubAuthority("slot.repeat.target");
        for (int i = 0; i < 5; i++) {
            assertEquals(once, ProviderRegistry.stubAuthority("slot.repeat.target"));
        }
        assertTrue(once.startsWith("com.minimundo.next.provider.stub"));
    }

    /**
     * 无 URI 的 {@code call()} 靠「占坑 authority -> 真实 authority」反查路由。
     * 不变量：槽位唯一归属时必须解析到那一条；槽位被多条 authority 共享时
     * 必须返回 null（宁可不投，也不能把 call 投给错的目标 provider）。
     *
     * <p>断言写成不变量而非固定期望值：槽位分配依赖进程内已登记的全量
     * authority（前序用例会占坑），固定期望值会随执行顺序变化。</p>
     */
    @Test
    public void realAuthorityForStubIsUniqueOrNull() {
        register("slot.inv.a");
        register("slot.inv.b");
        java.util.Map<String, java.util.Set<String>> byStub = new java.util.HashMap<>();
        for (String auth : ProviderRegistry.authorities()) {
            String stub = ProviderRegistry.stubAuthority(auth);
            java.util.Set<String> set = byStub.get(stub);
            if (set == null) {
                set = new java.util.HashSet<>();
                byStub.put(stub, set);
            }
            set.add(auth);
        }
        for (java.util.Map.Entry<String, java.util.Set<String>> e : byStub.entrySet()) {
            String resolved = ProviderRegistry.realAuthorityForStub(e.getKey());
            if (e.getValue().size() == 1) {
                assertEquals(e.getValue().iterator().next(), resolved);
            } else {
                assertNull(resolved);
            }
        }
    }
}

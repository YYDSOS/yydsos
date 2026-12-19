package com.minimundo.next.clone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * {@link ServiceAllocator} 的双向映射：目标类 <-> 占坑壳类。
 * getRunningServices 还原与 getRunningServiceControlPanel 入参改写依赖反查。
 */
public class ServiceAllocatorTest {

    @Test
    public void allocationIsReversible() {
        String target = "com.example.app.SyncService";
        String stub = ServiceAllocator.allocate(target);

        assertTrue(ServiceAllocator.isStubClass(stub));
        assertEquals(stub, ServiceAllocator.stubFor(target));
        assertEquals(target, ServiceAllocator.targetForStub(stub));
    }

    @Test
    public void allocationIsStablePerTarget() {
        String target = "com.example.app.StableService";
        String first = ServiceAllocator.allocate(target);
        String second = ServiceAllocator.allocate(target);
        assertEquals(first, second);
    }

    @Test
    public void unknownLookupsReturnNull() {
        assertNull(ServiceAllocator.stubFor("com.example.app.NeverAllocated"));
        assertNull(ServiceAllocator.targetForStub(
                "com.minimundo.next.clone.NotARealStub"));
    }
}

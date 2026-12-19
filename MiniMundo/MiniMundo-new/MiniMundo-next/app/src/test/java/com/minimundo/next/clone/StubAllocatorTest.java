package com.minimundo.next.clone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.pm.ActivityInfo;

import org.junit.Test;

public class StubAllocatorTest {

    private static boolean inPool(String stub, String... names) {
        for (String name : names) {
            if (name.equals(stub)) {
                return true;
            }
        }
        return false;
    }

    @Test
    public void standardTargetUsesStandardPool() {
        String stub = StubAllocator.allocate("test.StandardActivity", ActivityInfo.LAUNCH_MULTIPLE);
        assertTrue(stub, inPool(stub,
                "com.minimundo.next.clone.CloneStubActivity",
                "com.minimundo.next.clone.CloneStubActivity$Stub1",
                "com.minimundo.next.clone.CloneStubActivity$Stub2",
                "com.minimundo.next.clone.CloneStubActivity$Stub3"));
    }

    @Test
    public void singleTopSharesStandardPool() {
        String stub = StubAllocator.allocate("test.SingleTopActivity", ActivityInfo.LAUNCH_SINGLE_TOP);
        assertTrue(stub, inPool(stub,
                "com.minimundo.next.clone.CloneStubActivity",
                "com.minimundo.next.clone.CloneStubActivity$Stub1",
                "com.minimundo.next.clone.CloneStubActivity$Stub2",
                "com.minimundo.next.clone.CloneStubActivity$Stub3"));
    }

    @Test
    public void singleTaskUsesSingleTaskPool() {
        String stub = StubAllocator.allocate("test.SingleTaskActivity", ActivityInfo.LAUNCH_SINGLE_TASK);
        assertTrue(stub, inPool(stub,
                "com.minimundo.next.clone.CloneStubActivity$Stub4",
                "com.minimundo.next.clone.CloneStubActivity$Stub5"));
    }

    @Test
    public void singleInstanceUsesSingleInstancePool() {
        String stub = StubAllocator.allocate("test.SingleInstanceActivity",
                ActivityInfo.LAUNCH_SINGLE_INSTANCE);
        assertTrue(stub, inPool(stub,
                "com.minimundo.next.clone.CloneStubActivity$Stub6",
                "com.minimundo.next.clone.CloneStubActivity$Stub7"));
    }

    @Test
    public void allocationIsStablePerTarget() {
        String first = StubAllocator.allocate("test.StableActivity", ActivityInfo.LAUNCH_SINGLE_TASK);
        String second = StubAllocator.allocate("test.StableActivity", ActivityInfo.LAUNCH_SINGLE_TASK);
        assertEquals(first, second);
        assertTrue(StubAllocator.isStubClass(first));
    }

    @Test
    public void pickSkipsStubReservedByRunningTask() {
        String[] pool = {"res.a", "res.b"};
        StubAllocator.markReserved("res.a");
        assertEquals("res.b", StubAllocator.pick(pool));
    }

    @Test
    public void pickRecyclesWhenWholePoolReserved() {
        String[] pool = {"res.c"};
        StubAllocator.markReserved("res.c");
        assertEquals("res.c", StubAllocator.pick(pool));
        // 回收后解除占用，再次分配仍可用。
        assertEquals("res.c", StubAllocator.pick(pool));
    }
}

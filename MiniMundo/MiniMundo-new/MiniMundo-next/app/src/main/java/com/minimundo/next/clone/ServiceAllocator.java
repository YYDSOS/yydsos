package com.minimundo.next.clone;

import java.util.LinkedHashMap;

/** Service 占坑分配器。 */
public final class ServiceAllocator {

    private static final String[] POOL = {
            "com.minimundo.next.clone.CloneStubService",
            "com.minimundo.next.clone.CloneStubService$Stub1",
            "com.minimundo.next.clone.CloneStubService$Stub2",
            "com.minimundo.next.clone.CloneStubService$Stub3",
    };

    private static final LinkedHashMap<String, String> TARGET_TO_STUB =
            new LinkedHashMap<>(16, 0.75f, true);

    private ServiceAllocator() {
    }

    public static synchronized String allocate(String targetServiceClass) {
        String existing = TARGET_TO_STUB.get(targetServiceClass);
        if (existing != null) {
            return existing;
        }
        String chosen = freeStub();
        TARGET_TO_STUB.put(targetServiceClass, chosen);
        return chosen;
    }

    private static String freeStub() {
        for (String stub : POOL) {
            if (!TARGET_TO_STUB.containsValue(stub)) {
                return stub;
            }
        }
        String victim = TARGET_TO_STUB.keySet().iterator().next();
        return TARGET_TO_STUB.remove(victim);
    }

    /** 目标 Service 类名当前占用的 stub 类名；未分配返回 null。 */
    public static synchronized String stubFor(String targetServiceClass) {
        return TARGET_TO_STUB.get(targetServiceClass);
    }

    /** stub 类名 -> 目标 Service 类名；未分配返回 null。 */
    public static synchronized String targetForStub(String stubClass) {
        for (java.util.Map.Entry<String, String> e : TARGET_TO_STUB.entrySet()) {
            if (e.getValue().equals(stubClass)) {
                return e.getKey();
            }
        }
        return null;
    }

    public static boolean isStubClass(String className) {
        for (String stub : POOL) {
            if (stub.equals(className)) {
                return true;
            }
        }
        return false;
    }
}

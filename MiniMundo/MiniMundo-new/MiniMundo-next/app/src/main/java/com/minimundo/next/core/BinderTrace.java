package com.minimundo.next.core;

import android.os.Looper;
import android.os.SystemClock;

/**
 * 空心查询取证：主线程上"桥接调用返回空集合/空数组"的最近若干条。
 *
 * <p>目标 app 常对系统查询结果直接 {@code first()}：克隆里某次查询返回空表，
 * 崩在 app 自己的代码里（栈全是混淆帧），从异常本身看不出是哪次查询。这里
 * 只记录"空结果"这一种可疑形态，成本可以忽略（非主线程直接返回），崩溃时由
 * {@link CrashGuard} 一并写进 mm_crash.log。</p>
 */
public final class BinderTrace {

    private static final int CAP = 32;
    private static final String[] RING = new String[CAP];
    private static int sPos;
    private static int sCount;

    private BinderTrace() {
    }

    /** 记录一条空结果（仅主线程）。 */
    public static void empty(String service, String method, Object[] args) {
        try {
            if (Looper.myLooper() != Looper.getMainLooper()) {
                return;
            }
            String line = (SystemClock.uptimeMillis() % 100000) + " " + service + "."
                    + method + hint(args) + " -> empty";
            synchronized (RING) {
                RING[sPos] = line;
                sPos = (sPos + 1) % CAP;
                if (sCount < CAP) {
                    sCount++;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** 首个字符串参数（包名/authority 等），超过 40 字符截断。 */
    private static String hint(Object[] args) {
        if (args == null) {
            return "";
        }
        for (Object a : args) {
            if (a instanceof String) {
                String s = (String) a;
                if (s.length() > 40) {
                    s = s.substring(0, 40) + "...";
                }
                return "(" + s + ")";
            }
        }
        return "";
    }

    /** 按时间顺序导出（最多 CAP 条）。 */
    public static String dump() {
        synchronized (RING) {
            if (sCount == 0) {
                return "(no empty binder results recorded)";
            }
            StringBuilder sb = new StringBuilder(sCount * 56);
            for (int i = 0; i < sCount; i++) {
                int idx = (sPos - sCount + i + CAP) % CAP;
                sb.append("  ").append(RING[idx]).append('\n');
            }
            return sb.toString();
        }
    }
}

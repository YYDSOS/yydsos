package com.minimundo.next.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;

/** {@link CrashGuard} 的致命性判定与 cause 链解析（纯逻辑，不依赖 Android 运行时）。 */
public class CrashGuardTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void captureAndCrashAppendFollowRotationWithoutWritingOldInode() throws Exception {
        java.io.File current = tmp.newFile("mm_crash.log");
        LogCapture.append(current, "capture-before\n");
        try (java.io.RandomAccessFile file = new java.io.RandomAccessFile(current, "rw")) {
            file.setLength(1024 * 1024);
        }
        CrashGuard.append(current, "crash-report\n  at example.App.run(App.java:12)\n");
        java.io.File history = new java.io.File(tmp.getRoot(), "mm_crash.log1");
        assertEquals(1024 * 1024, history.length());
        LogCapture.append(current, "capture-after\n");
        assertEquals("crash-report\n  at example.App.run(App.java:12)\ncapture-after\n",
                LogCapture.tail(current, 4096));
        assertEquals(1024 * 1024, history.length());
    }

    @Test
    public void concurrentCrashAndCaptureWritesKeepEveryRecord() throws Exception {
        java.io.File current = tmp.newFile("mm_crash.log");
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Future<?> capture = pool.submit(() -> {
                for (int i = 0; i < 100; i++) {
                    try { LogCapture.append(current, "capture-" + i + "\n"); }
                    catch (java.io.IOException e) { throw new RuntimeException(e); }
                }
            });
            java.util.concurrent.Future<?> crash = pool.submit(() -> {
                for (int i = 0; i < 100; i++) {
                    try { CrashGuard.append(current, "crash-" + i + "\n  frame-" + i + "\n"); }
                    catch (java.io.IOException e) { throw new RuntimeException(e); }
                }
            });
            capture.get(10, java.util.concurrent.TimeUnit.SECONDS);
            crash.get(10, java.util.concurrent.TimeUnit.SECONDS);
            String result = LogCapture.tail(current, 32768);
            for (int i = 0; i < 100; i++) {
                assertTrue(result.contains("capture-" + i + "\n"));
                assertTrue(result.contains("crash-" + i + "\n  frame-" + i + "\n"));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void rootOfUnwrapsDeepCauseChain() {
        Throwable root = new IllegalStateException("real cause");
        Throwable mid = new RuntimeException("wrapper", root);
        Throwable top = new RuntimeException("top", mid);
        assertSame(root, CrashGuard.rootOf(top));
    }

    @Test
    public void rootOfHandlesNullAndSelfCause() {
        Throwable solo = new RuntimeException("solo");
        assertSame(solo, CrashGuard.rootOf(solo));

        // 自引用 cause 会让朴素 while 循环死转，这里必须能停下来。
        Throwable cyclic = new RuntimeException("cyclic") {
            @Override
            public synchronized Throwable getCause() {
                return this;
            }
        };
        assertSame(cyclic, CrashGuard.rootOf(cyclic));
    }

    @Test
    public void anyMainThreadExceptionIsFatal() {
        // Looper.loop() 不捕获 dispatchMessage 抛出的异常，异常逃出即主线程终止。
        // 不 kill 进程只会留下不再处理消息的空壳（界面冻结），比干净退出更难诊断。
        assertTrue(CrashGuard.isFatalForProcess(true, new android.util.AndroidRuntimeException("boom")));
        assertTrue(CrashGuard.isFatalForProcess(true, new SecurityException("not exported")));
        assertTrue(CrashGuard.isFatalForProcess(
                true, new android.app.RemoteServiceException("Bad notification for startForeground")));
        assertTrue(CrashGuard.isFatalForProcess(true, new RuntimeException("boom")));
    }

    @Test
    public void backgroundThreadExceptionIsNeverFatal() {
        // 后台线程一死不影响进程其余部分（Binder 线程池、主线程消息循环都还在）。
        assertFalse(CrashGuard.isFatalForProcess(false, new RuntimeException("bg")));
        assertFalse(CrashGuard.isFatalForProcess(false, new SecurityException("bg")));
        assertFalse(CrashGuard.isFatalForProcess(false, new android.util.AndroidRuntimeException("bg")));
        assertFalse(CrashGuard.isFatalForProcess(
                false, new android.app.RemoteServiceException("Bad notification")));
    }

    @Test
    public void memoryExhaustionIsAlwaysFatal() {
        // 进程状态已不可信，任何线程上的 OOM/StackOverflow 都必须结束进程。
        assertTrue(CrashGuard.isFatalForProcess(true, new OutOfMemoryError("oom")));
        assertTrue(CrashGuard.isFatalForProcess(false, new OutOfMemoryError("oom")));
        assertTrue(CrashGuard.isFatalForProcess(false, new StackOverflowError()));
    }

    @Test
    public void fatalVerdictLooksThroughCauseChain() {
        // 包装层是普通 RuntimeException，真实致命原因在 cause 里，也要判出致命。
        Throwable wrapped = new RuntimeException("wrapper", new OutOfMemoryError("oom"));
        assertTrue(CrashGuard.isFatalForProcess(false, wrapped));
    }

    @Test
    public void crashFileRoutingByTargetProcess() {
        // :target 的崩溃报告必须落 mm_crash_target.log。此前按
        // ctx.getApplicationInfo().processName 推后缀，身份改写后它等于目标包名，
        // suffixFor 误判成主进程，目标崩溃现场混进 mm_crash.log。
        assertEquals("mm_crash.log", CrashGuard.crashFileName(false));
        assertEquals("mm_crash_target.log", CrashGuard.crashFileName(true));
    }
}

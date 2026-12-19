package com.minimundo.next.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

/** LogCapture 进程后缀与文件尾部读取。 */
public class LogCaptureTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void mainProcessHasEmptySuffix() {
        assertEquals("", LogCapture.suffixFor("com.minimundo.next", "com.minimundo.next"));
        assertEquals("", LogCapture.suffixFor(null, "com.minimundo.next"));
    }

    @Test
    public void colonProcessUsesTailSegment() {
        assertEquals("_target", LogCapture.suffixFor("com.minimundo.next:target",
                "com.minimundo.next"));
    }

    @Test
    public void unsafeCharsSanitized() {
        assertEquals("_a_b", LogCapture.suffixFor("com.minimundo.next:a/b", "x"));
    }

    @Test
    public void tailReturnsWholeFileWhenSmall() throws IOException {
        File f = tmp.newFile("mm_runtime.log");
        write(f, "line1\nline2\nline3\n");
        assertEquals("line1\nline2\nline3\n", LogCapture.tail(f, 1024));
    }

    @Test
    public void tailTrimsHeadAndDropsPartialLine() throws IOException {
        File f = tmp.newFile("mm_runtime.log");
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 50; i++) {
            b.append("line-").append(i).append('\n');
        }
        write(f, b.toString());
        String tail = LogCapture.tail(f, 30);
        assertTrue(tail.startsWith("line-4"));
        assertTrue(tail.endsWith("line-49\n"));
    }

    @Test
    public void tailOfMissingFileIsEmpty() {
        assertEquals("", LogCapture.tail(new File(tmp.getRoot(), "nope.log"), 100));
    }

    @Test
    public void captureReadsMainAndSystemBuffersForOwnPid() {
        String command = String.join(" ", LogCapture.captureCommand(1234));
        assertTrue(command.contains("-b main -b system"));
        assertTrue(command.contains("--pid=1234"));
    }

    @Test
    public void virtualTargetCannotCollideWithHostLog() {
        assertEquals("mm_crash_target.log", LogCapture.logFileName(
                "com.example.target", "com.minimundo.next", true));
        assertEquals("mm_crash.log", LogCapture.logFileName(
                "com.minimundo.next", "com.minimundo.next", false));
    }

    @Test
    public void rotationKeepsConsecutivelyNumberedHistory() throws IOException {
        File current = tmp.newFile("mm_crash.log");
        write(current, "generation-0\n");
        for (int i = 1; i <= 3; i++) {
            File backup = LogCapture.rotate(current);
            assertEquals("mm_crash.log" + i, backup.getName());
            assertFalse(current.exists());
            write(current, "generation-" + i + "\n");
            assertEquals("generation-" + (i - 1) + "\n", LogCapture.tail(backup, 100));
        }
        assertTrue(new File(tmp.getRoot(), "mm_crash.log1").isFile());
        assertTrue(new File(tmp.getRoot(), "mm_crash.log2").isFile());
        assertTrue(new File(tmp.getRoot(), "mm_crash.log3").isFile());
    }

    @Test
    public void collectIncludesSourcesAndNumericHistoryBeforeCurrent() throws IOException {
        for (String name : new String[]{"mm_crash.log10", "mm_crash.log2", "mm_crash.log",
                "mm_runtime.log", "mm_last_crash.log", "mm_last_crash_target_123.log"}) {
            write(tmp.newFile(name), "context\n");
        }
        String result = LogCapture.collectTail(tmp.getRoot(), 1024);
        assertTrue(result.indexOf("==== mm_crash.log2 ====")
                < result.indexOf("==== mm_crash.log10 ===="));
        assertTrue(result.indexOf("==== mm_crash.log10 ====")
                < result.indexOf("==== mm_crash.log ===="));
        assertTrue(result.contains("==== mm_runtime.log ===="));
        assertTrue(result.contains("==== mm_last_crash.log ===="));
        assertTrue(result.contains("==== mm_last_crash_target_123.log ===="));
    }

    @Test
    public void collectBoundsTotalBytesAndFileCountWithoutDeletingHistory() throws IOException {
        StringBuilder content = new StringBuilder();
        for (int i = 0; i < 20000; i++) content.append("日志 context\n");
        for (int i = 1; i <= 40; i++) write(tmp.newFile("mm_crash.log" + i), content.toString());
        String result = LogCapture.collectTail(tmp.getRoot(), Integer.MAX_VALUE);
        assertTrue(result.getBytes("UTF-8").length <= LogCapture.MAX_COLLECT_BYTES);
        assertTrue(result.split("==== mm_crash", -1).length - 1 <= 32);
        assertEquals(40, tmp.getRoot().listFiles().length);
        assertEquals("", LogCapture.collectTail(tmp.getRoot(), 0));
    }

    @Test
    public void tailHandlesLineBoundaryAndOversizedLine() throws IOException {
        File file = tmp.newFile("mm_crash.log");
        write(file, "first\nsecond\n");
        assertEquals("second\n", LogCapture.tail(file, 7));
        write(file, "abcdefghijklmnop");
        assertEquals("", LogCapture.tail(file, 4));
    }

    @Test
    public void recoveryPreservesAllFramesAndPublishesOnlyAfterSuccess() throws IOException {
        File destination = new File(tmp.getRoot(), "mm_last_crash_target_123.log");
        String report = "FATAL EXCEPTION\njava.lang.RuntimeException: boom\n"
                + "    at example.App.run(App.java:12)\nCaused by: root\n"
                + "    #00 pc 123 /data/app/example/lib.so\n";
        LogCapture.writeRecovered(new java.io.ByteArrayInputStream(report.getBytes("UTF-8")),
                destination);
        assertEquals(report, LogCapture.tail(destination, 4096));
        assertFalse(new File(destination.getPath() + ".tmp").exists());
        try {
            LogCapture.writeRecovered(new java.io.InputStream() {
                @Override public int read() throws IOException { throw new IOException("failed"); }
            }, destination);
            org.junit.Assert.fail("Expected read failure");
        } catch (IOException expected) {
            assertEquals(report, LogCapture.tail(destination, 4096));
        }
    }

    @Test
    public void recoveredSnapshotIsBoundedEvenIfKernelBufferIsHuge() throws IOException {
        File destination = new File(tmp.getRoot(), "mm_last_crash_target_big.log");
        byte[] payload = new byte[(int) LogCapture.MAX_RECOVERED_BYTES + 4096];
        LogCapture.writeRecovered(new java.io.ByteArrayInputStream(payload), destination);
        assertEquals(LogCapture.MAX_RECOVERED_BYTES, destination.length());
    }

    @Test
    public void pruneKeepsOnlyNewestRecoveredSnapshots() throws IOException {
        long base = System.currentTimeMillis() - 100000L;
        for (int i = 0; i < 6; i++) {
            File file = tmp.newFile("mm_last_crash_" + i + ".log");
            write(file, "snapshot " + i + "\n");
            assertTrue(file.setLastModified(base + i * 1000L));
        }
        LogCapture.pruneRecovered(tmp.getRoot());
        assertEquals(4, tmp.getRoot().listFiles().length);
        assertFalse(new File(tmp.getRoot(), "mm_last_crash_0.log").exists());
        assertFalse(new File(tmp.getRoot(), "mm_last_crash_1.log").exists());
        assertTrue(new File(tmp.getRoot(), "mm_last_crash_5.log").exists());
    }

    @Test
    public void launchFailureAndEofReleaseStartedStateForRetry() throws Exception {
        java.lang.reflect.Field started = LogCapture.class.getDeclaredField("sStarted");
        started.setAccessible(true);
        Object previous = started.get(null);
        File file = tmp.newFile("mm_crash.log");
        try {
            started.setBoolean(null, true);
            new LogCapture.CaptureRunnable(file, () -> { throw new IOException("launch failed"); },
                    "header\n").run();
            assertFalse(started.getBoolean(null));
            for (int i = 0; i < 2; i++) {
                final boolean[] destroyed = {false};
                Process process = new Process() {
                    public java.io.OutputStream getOutputStream() { return new java.io.ByteArrayOutputStream(); }
                    public java.io.InputStream getInputStream() {
                        return new java.io.ByteArrayInputStream("captured\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    }
                    public java.io.InputStream getErrorStream() { return new java.io.ByteArrayInputStream(new byte[0]); }
                    public int waitFor() { return 0; }
                    public int exitValue() { return 0; }
                    public void destroy() { destroyed[0] = true; }
                };
                started.setBoolean(null, true);
                new LogCapture.CaptureRunnable(file, () -> process, "header\n").run();
                assertFalse(started.getBoolean(null));
                assertTrue(destroyed[0]);
            }
            assertEquals("header\ncaptured\nheader\ncaptured\n", LogCapture.tail(file, 1024));
        } finally {
            started.set(null, previous);
        }
    }

    @Test
    public void missingContextDoesNotCacheLogFlagDefault() throws Exception {
        CompatFlags.invalidate();
        assertTrue(CompatFlags.logCapture(null));
        java.lang.reflect.Field cache = CompatFlags.class.getDeclaredField("CACHE");
        cache.setAccessible(true);
        assertFalse(((java.util.Map<?, ?>) cache.get(null)).containsKey(CompatFlags.KEY_LOGCAT));
    }

    private void write(File f, String s) throws IOException {
        FileOutputStream out = new FileOutputStream(f);
        try {
            out.write(s.getBytes("UTF-8"));
        } finally {
            out.close();
        }
    }
}

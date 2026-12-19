package com.minimundo.next.core;

import android.content.Context;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 进程内运行日志自动落盘。
 *
 * <p>后台 daemon 线程常驻读取 {@code logcat -v threadtime --pid=&lt;本进程&gt;}
 * （应用自 JB 起可读自身进程日志，无需 READ_LOGS），追加写
 * {@code filesDir/mm_crash&lt;suffix&gt;.log}：主进程
 * {@code mm_crash.log}，{@code :target} 进程
 * {@code mm_crash_target.log}（同 uid，filesDir 互通，诊断页可合并读取）。
 * 当前文件达到 {@link #MAX_BYTES} 后依次改名为 {@code .log1}、{@code .log2}……，
 * 不覆盖历史日志；每次启动写一行分隔头。所有失败静默——日志通道绝不能反噬主流程。</p>
 */
public final class LogCapture {

    private static final String TAG = "MiniMundo";
    private static final String PREFIX = "mm_crash";
    private static final long MAX_BYTES = 1024 * 1024;
    static final int MAX_COLLECT_BYTES = 256 * 1024;
    private static final int MAX_COLLECT_FILES = 32;

    /**
     * 单次回捞的 crash 缓冲区上限。crash 缓冲区由 logd 持有，可能积累大量
     * 历史条目；不设上限时每次启动都会把整段缓冲区复制进私有目录，长期
     * 使用会持续占用磁盘。保留头部（build fingerprint + 首个崩溃现场）。
     */
    static final long MAX_RECOVERED_BYTES = 4L * 1024 * 1024;

    /** 回捞快照最多保留几份（按修改时间淘汰最旧）。 */
    private static final int MAX_RECOVERED_FILES = 4;

    private static volatile boolean sStarted;
    private static boolean sRecoveryStarted;

    private LogCapture() {
    }

    private static volatile File sPlain;

    static File processLogFile(Context ctx) {
        File plain = sPlain;
        if (plain != null) return plain;
        return new File(ctx.getFilesDir(), logFileName(
                ctx.getApplicationInfo().processName, ctx.getPackageName(),
                com.minimundo.next.clone.TargetProcess.isTarget()));
    }

    // All writers close the stream while still holding the rotation lock.
    static synchronized void append(File plain, String text) throws IOException {
        if (plain.length() >= MAX_BYTES && rotate(plain) == null) {
            throw new IOException("Cannot rotate " + plain.getName());
        }
        try (FileOutputStream out = new FileOutputStream(plain, true)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * 引擎自身事件直接落盘：部分 ROM 的应用 logcat --pid 通道会返回空流，
     * 不能让目标初始化取证也依赖该通道。目标自身日志仍由 CaptureRunnable 收集。
     */
    public static void event(String message) {
        try {
            File plain = sPlain;
            if (plain == null) {
                return;
            }
            String line = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
                    .format(new Date()) + " MiniMundo/event " + message + "\n";
            append(plain, line);
        } catch (Throwable ignored) {
        }
    }

    /** 统一命令参数，便于 ROM 差异的离线回归检查。 */
    static String[] captureCommand(int pid) {
        return new String[]{"logcat", "-b", "main", "-b", "system",
                "-v", "threadtime", "--pid=" + pid, "*:V"};
    }

    /** 启动本进程的日志捕获（幂等；重复调用直接返回）。 */
    public static synchronized void start(Context ctx) {
        if (ctx == null) {
            return;
        }
        if (sStarted) return;
        try {
            final File plain = processLogFile(ctx);
            sPlain = plain;
            event("capture-start process=" + com.minimundo.next.clone.TargetProcess.detail());
            Thread t = new Thread(new CaptureRunnable(plain), "mm-logcat");
            t.setDaemon(true);
            sStarted = true;
            t.start();
        } catch (Throwable t) {
            sStarted = false;
            return;
        }
        // 与捕获并行、互不阻塞：把上一次进程的 native 崩溃现场捞回来。
        if (sRecoveryStarted) return;
        try {
            Thread recover = new Thread(() -> recoverLastCrash(sPlain), "mm-crash-recover");
            recover.setDaemon(true);
            recover.start();
            sRecoveryStarted = true;
        } catch (Throwable ignored) {
        }
    }

    /**
     * 从 logcat 的 crash 缓冲区恢复上一个进程的崩溃现场。
     *
     * <p>{@code logcat --pid=<自己>} 这条通道在 native 崩溃时必然断在半句：SIGSEGV
     * 当场杀进程，捕获线程和它的 logcat 子进程一起没了，debuggerd 写的
     * tombstone / "Fatal signal" 是<b>进程死后</b>才进 crash 缓冲区的，我们根本
     * 读不到。加固包（libjiagu/libZhidun 这类）崩在自身 native 层时现场就全丢。</p>
     *
     * <p>所以改成"下次启动时回捞"：crash 缓冲区由 logd 持有、跨进程存活，新进程
     * 一启动就能读上一次的崩溃条目。写入进程独立的恢复快照，由
     * {@link #collectTail} 一并带出。</p>
     */
    private static void recoverLastCrash(File plain) {
        if (plain == null) {
            return;
        }
        Process p = null;
        try {
            // -b crash 只取崩溃缓冲区；-d 读完即退，不阻塞。
            p = new ProcessBuilder("logcat", "-b", "crash", "-d",
                    "-v", "threadtime")
                    .start();
            // Keep the entire readable buffer, including untagged continuation frames.
            try (java.io.InputStream input = p.getInputStream()) {
                File out = new File(plain.getParentFile(), "mm_last_crash_"
                        + plain.getName().replace(".log", "") + "_"
                        + android.os.Process.myPid() + "_" + java.util.UUID.randomUUID()
                        + ".log");
                writeRecovered(input, out);
                pruneRecovered(plain.getParentFile());
            }
        } catch (Throwable t) {
            // 回捞是尽力而为：logcat 不可用或 crash 缓冲为空都不该影响启动。
            synchronized (LogCapture.class) {
                sRecoveryStarted = false;
            }
        } finally {
            if (p != null) {
                p.destroy();
            }
        }
    }

    static void writeRecovered(java.io.InputStream input, File destination) throws IOException {
        File temporary = new File(destination.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(temporary)) {
            byte[] buffer = new byte[8192];
            long total = 0;
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (total >= MAX_RECOVERED_BYTES) {
                    // 超限后丢弃剩余流：保留开头（设备/版本/first crash），
                    // 不在 tail 处截断，避免留下半条堆栈。
                    break;
                }
                int writable = (int) Math.min(count, MAX_RECOVERED_BYTES - total);
                out.write(buffer, 0, writable);
                total += writable;
            }
            out.getFD().sync();
        }
        // Android's same-directory rename publishes atomically, replacing an existing file.
        // Keep both paths intact on failure so recovery can be retried.
        if (!temporary.renameTo(destination)) {
            throw new IOException("Cannot publish recovered log " + destination);
        }
    }

    /**
     * 淘汰过期的回捞快照。每次启动都会生成一份新文件（进程号/UUID 不同），
     * 只保留最近 {@link #MAX_RECOVERED_FILES} 份，避免长期使用后目录无限增长。
     */
    static void pruneRecovered(File dir) {
        if (dir == null) {
            return;
        }
        File[] files = dir.listFiles(file -> file.isFile()
                && file.getName().startsWith("mm_last_crash_")
                && file.getName().endsWith(".log"));
        if (files == null || files.length <= MAX_RECOVERED_FILES) {
            return;
        }
        java.util.Arrays.sort(files, (a, b) ->
                Long.compare(b.lastModified(), a.lastModified()));
        for (int i = MAX_RECOVERED_FILES; i < files.length; i++) {
            //noinspection ResultOfMethodCallIgnored
            files[i].delete();
        }
    }

    /** 进程后缀：主进程空串，其余取冒尾段并消毒（mm 文件名只留安全字符）。 */
    static String suffixFor(String processName, String packageName) {
        if (processName == null || processName.equals(packageName)) {
            return "";
        }
        int colon = processName.lastIndexOf(':');
        String tail = colon >= 0 ? processName.substring(colon + 1) : processName;
        return "_" + tail.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    /** 每文件最多 maxBytes，总输出最多 256 KiB、32 个文件，含来源。 */
    public static String collectTail(Context ctx, int maxBytes) {
        if (ctx == null) {
            return "";
        }
        return collectTail(ctx.getFilesDir(), maxBytes);
    }

    static String collectTail(File dir, int maxBytes) {
        if (dir == null || maxBytes <= 0) return "";
        // listFiles materializes directory entries; enumeration memory grows with the directory.
        // Only the newest 32 matching files are retained in the selection below.
        List<File> sorted = new ArrayList<>();
        File[] entries = dir.listFiles(file -> isLogFile(file.getName()) && file.isFile());
        if (entries != null) {
            for (File file : entries) {
                sorted.add(file);
                Collections.sort(sorted, (a, b) -> {
                    int time = Long.compare(b.lastModified(), a.lastModified());
                    return time != 0 ? time : compareLogNames(b.getName(), a.getName());
                });
                if (sorted.size() > MAX_COLLECT_FILES) sorted.remove(sorted.size() - 1);
            }
        }
        Collections.sort(sorted, (a, b) -> compareLogNames(a.getName(), b.getName()));
        StringBuilder b = new StringBuilder();
        int remaining = MAX_COLLECT_BYTES;
        int filesLeft = sorted.size();
        for (File f : sorted) {
            String heading = "\n==== " + f.getName() + " ====\n";
            int overhead = heading.getBytes(StandardCharsets.UTF_8).length;
            if (remaining <= overhead) break;
            int allowance = Math.max(0, remaining / filesLeft-- - overhead);
            String tail = tail(f, Math.min(maxBytes, allowance));
            if (tail.isEmpty()) {
                continue;
            }
            int size = tail.getBytes(StandardCharsets.UTF_8).length;
            if (size > remaining - overhead) continue;
            b.append(heading).append(tail);
            remaining -= overhead + size;
        }
        return b.toString();
    }

    static int compareLogNames(String a, String b) {
        int ai = a.lastIndexOf(".log") + 4;
        int bi = b.lastIndexOf(".log") + 4;
        int base = a.substring(0, ai).compareTo(b.substring(0, bi));
        if (base != 0) return base;
        String an = a.substring(ai), bn = b.substring(bi);
        // Current file follows all numbered generations; numeric comparison cannot overflow.
        if (an.isEmpty() || bn.isEmpty()) return an.isEmpty() ? (bn.isEmpty() ? 0 : 1) : -1;
        an = an.replaceFirst("^0+(?!$)", "");
        bn = bn.replaceFirst("^0+(?!$)", "");
        int length = Integer.compare(an.length(), bn.length());
        return length != 0 ? length : an.compareTo(bn);
    }

    /** 进程身份被改成目标包名后，仍按真实启动进程区分日志文件。 */
    static String logFileName(String processName, String packageName, boolean targetProcess) {
        return PREFIX + suffixFor(targetProcess ? packageName + ":target" : processName,
                packageName) + ".log";
    }

    /** 当前日志、连续编号历史日志，以及升级前遗留的运行日志。 */
    private static boolean isLogFile(String name) {
        if (name.startsWith(PREFIX) || name.startsWith("mm_runtime")
                || name.startsWith("mm_last_crash")) {
            return name.endsWith(".log") || name.matches(".*\\.log[0-9]+");
        }
        return false;
    }

    /** 取文件尾部 maxBytes 字节，起始截断处丢掉首行（避免半行）。 */
    static String tail(File f, int maxBytes) {
        if (f == null || !f.isFile() || maxBytes <= 0) {
            return "";
        }
        try {
            long len = f.length();
            long start = Math.max(0, len - maxBytes);
            RandomAccessFile raf = new RandomAccessFile(f, "r");
            try {
                boolean partial = false;
                if (start > 0) {
                    raf.seek(start - 1);
                    partial = raf.read() != '\n';
                }
                raf.seek(start);
                int want = (int) Math.min(maxBytes, len);
                byte[] buf = new byte[want];
                int n = 0;
                int read;
                while (n < want && (read = raf.read(buf, n, want - n)) > 0) n += read;
                if (n <= 0) {
                    return "";
                }
                String s = new String(buf, 0, n, StandardCharsets.UTF_8);
                if (partial) {
                    int nl = s.indexOf('\n');
                    s = nl >= 0 ? s.substring(nl + 1) : "";
                }
                return s;
            } finally {
                raf.close();
            }
        } catch (Throwable t) {
            return "";
        }
    }

    /** 当前文件达到上限后改名；历史编号单调递增，不删除旧日志。 */
    static synchronized File rotate(File plain) {
        if (plain == null || plain.getParentFile() == null) {
            return null;
        }
        long index = 1;
        File backup;
        do {
            backup = new File(plain.getParentFile(), plain.getName() + index++);
        } while (backup.exists());
        if (!plain.renameTo(backup)) {
            Log.w(TAG, "log rotate failed");
            return null;
        }
        return backup;
    }

    static final class CaptureRunnable implements Runnable {

        private final File mPlain;
        private final java.util.concurrent.Callable<Process> mLaunch;
        private final String mHeader;

        CaptureRunnable(File plain) {
            this(plain, () -> new ProcessBuilder(captureCommand(android.os.Process.myPid()))
                    .redirectErrorStream(true).start(), null);
        }

        CaptureRunnable(File plain, java.util.concurrent.Callable<Process> launch, String header) {
            mPlain = plain;
            mLaunch = launch;
            mHeader = header;
        }

        @Override
        public void run() {
            java.lang.Process proc = null;
            Thread hook = null;
            try {
                // 显式指定缓冲区，避免部分 ROM 在 --pid 模式下只输出头部。
                // crash 缓冲区中的 debuggerd 记录不属于本进程，因此单独回捞。
                proc = mLaunch.call();
                final java.lang.Process finalProc = proc;
                hook = new Thread(finalProc::destroy);
                Runtime.getRuntime().addShutdownHook(hook);
                append(mPlain, mHeader != null ? mHeader : header());
                try (BufferedReader r = new BufferedReader(
                        new InputStreamReader(proc.getInputStream(), "UTF-8"))) {
                    StringBuilder batch = new StringBuilder(8192);
                    boolean skipLf = false;
                    boolean unterminated = false;
                    boolean eof = false;
                    char pendingHighSurrogate = 0;
                    while (!eof) {
                        batch.setLength(0);
                        // ready() guarantees a character, not a complete line. Flush before
                        // blocking, even if the next line is only partially available.
                        while (batch.length() < 8191 && (batch.length() == 0 || r.ready())) {
                            int ch = r.read();
                            // Keep a UTF-16 pair together across independently encoded appends.
                            if (pendingHighSurrogate != 0) {
                                batch.append(pendingHighSurrogate);
                                pendingHighSurrogate = 0;
                            }
                            if (ch == -1) {
                                eof = true;
                                if (unterminated) batch.append('\n');
                                break;
                            }
                            if (skipLf && ch == '\n') {
                                skipLf = false;
                                continue;
                            }
                            skipLf = ch == '\r';
                            if (ch == '\r' || ch == '\n') {
                                batch.append('\n');
                                unterminated = false;
                            } else {
                                if (Character.isHighSurrogate((char) ch)) {
                                    pendingHighSurrogate = (char) ch;
                                } else {
                                    batch.append((char) ch);
                                }
                                unterminated = true;
                            }
                        }
                        if (batch.length() > 0) append(mPlain, batch.toString());
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "logcat capture ended", t);
            } finally {
                try {
                    if (proc != null) proc.destroy();
                } catch (Throwable ignored) {
                } finally {
                    try {
                        if (hook != null) Runtime.getRuntime().removeShutdownHook(hook);
                    } catch (Throwable ignored) {
                    }
                    synchronized (LogCapture.class) {
                        sStarted = false;
                    }
                }
            }
        }

        private String header() {
            // 头部带上可判定进程身份与引擎版本的字段：现场只剩一个 log 文件时，
            // "这是谁、哪个进程、哪个 apk 版本"决定后续所有推理方向。
            return "\n==== mm-logcat pid=" + android.os.Process.myPid() + " thread="
                    + Thread.currentThread().getId() + " ts="
                    + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                            .format(new Date())
                    + " proc=" + VIdentity.processName()
                    + " target=" + safeTarget()
                    + " sdk=" + android.os.Build.VERSION.SDK_INT
                    + " ====\n";
        }

        private static String safeTarget() {
            try {
                return com.minimundo.next.clone.CloneConfig.target();
            } catch (Throwable t) {
                return "?";
            }
        }
    }
}

package com.minimundo.next.clone;

import android.content.Context;

import java.io.File;

/**
 * 装载状态跨进程文件（:target 写、主进程读）。
 *
 * <p>{@code CloneRuntime.sLoaded/sLoadFailed/sFailure} 是进程级静态字段：
 * 诊断在主进程渲染，读到的是主进程自己的初始值（"已装载"恒 false、
 * "上次失败"恒空）。:target 与主进程同 uid，filesDir 互通（CloneConfig
 * 的 SharedPreferences 已走同一可见性），落一个小文件即可同步。</p>
 *
 * <p>:target 进程里 IoRedirect 改写的是外部存储路径；宿主
 * filesDir（/data/user/0/&lt;宿主&gt;/files）在改写规则之外，写入落在真实
 * 目录，与主进程读到的是同一份。</p>
 *
 * <p>格式三行：{@code target} / {@code 0|1} / {@code message}。message 内
 * 换行折叠为空格，读侧按行切。</p>
 */
public final class LoadState {

    private static final String FILE = "mm_load_state";

    private LoadState() {
    }

    /** 装载出结果后落盘（覆盖写，tmp+rename 原子替换）；异常静默。 */
    public static void write(Context ctx, String target, boolean failed,
            String message) {
        if (ctx == null) {
            return;
        }
        try {
            File dir = ctx.getFilesDir();
            File f = new File(dir, FILE);
            File tmp = new File(dir, FILE + ".tmp");
            java.io.FileOutputStream out = new java.io.FileOutputStream(tmp);
            try {
                out.write(encode(target, failed, message).getBytes("UTF-8"));
                out.flush();
                out.getFD().sync();
            } finally {
                out.close();
            }
            if (!tmp.renameTo(f)) {
                throw new IllegalStateException("rename failed");
            }
        } catch (Throwable t) {
            android.util.Log.w("MiniMundo", "load state write failed", t);
        }
    }

    /** 读取：{target, "0"|"1", message}；文件缺失/损坏返回 {null, "0", null}。 */
    public static String[] read(Context ctx) {
        String[] out = {null, "0", null};
        try {
            File f = new File(ctx.getFilesDir(), FILE);
            if (!f.isFile()) {
                return out;
            }
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            byte[] buf = new byte[2048];
            int n;
            try {
                n = in.read(buf);
            } finally {
                in.close();
            }
            if (n <= 0) {
                return out;
            }
            return decode(new String(buf, 0, n, "UTF-8"));
        } catch (Throwable t) {
            return out;
        }
    }

    /** 序列化：target / flag / msg 三行；换行折叠为单个空格（读侧按行切）。 */
    static String encode(String target, boolean failed, String message) {
        String msg = message == null ? ""
                : message.replace("\r\n", " ")
                        .replace('\n', ' ').replace('\r', ' ');
        return (target == null ? "" : target) + "\n" + (failed ? "1" : "0")
                + "\n" + msg + "\n";
    }

    /** 反序列化：按行切三段，缺段/脏数据逐字段容错。 */
    static String[] decode(String raw) {
        String[] out = {null, "0", null};
        if (raw == null) {
            return out;
        }
        String[] lines = raw.split("\n", -1);
        if (lines.length > 0 && !lines[0].isEmpty()) {
            out[0] = lines[0];
        }
        if (lines.length > 1) {
            out[1] = "1".equals(lines[1].trim()) ? "1" : "0";
        }
        if (lines.length > 2 && !lines[2].isEmpty()) {
            out[2] = lines[2];
        }
        return out;
    }
}

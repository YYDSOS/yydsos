package com.minimundo.next.clone;

import java.io.FileInputStream;

/**
 * 目标进程判定。
 *
 * <p>新架构把目标组件全部放进清单声明的 {@code :target} 进程：宿主主进程只负责
 * 解析入口和发占坑 Intent，目标 Application、Provider、Activity、Service 都在
 * 目标进程里创建。这样目标的进程名、ApplicationInfo、ProviderInfo 和
 * onBind 调用方都来自同一进程，避免单进程模型里“目标组件跑在宿主进程”导致的
 * 身份自检失败。</p>
 *
 * <p>目标组件还可能自己声明 {@code android:process}：AMS 用目标组件的
 * processName 加宿主包前缀建进程，得到 {@code <宿主包>:<后缀>}，例如 360 加固的
 * {@code :c10086.activity}。宿主清单里只有 {@code :target}，所以这类进程必然
 * 来自目标，也必须按目标进程处理——漏判会让目标代码在没有沙箱、没有身份改写、
 * 没有 hook 的宿主环境里执行，加固壳的 native 段一进来就 SIGSEGV（现场表现为
 * comm 只剩 {@code c10086.activity}、fault addr 是奇数地址的 SEGV_ACCERR）。</p>
 *
 * <p>判定必须在进程名被 {@link CloneRuntime#prepareProcessIdentity} 改写之前完成，
 * 因此这里缓存首次结果。进程启动早期（Application.attachBaseContext /
 * BootstrapProvider）拿到的名字仍是 {@code <host>:<后缀>}，并且
 * {@code /proc/self/cmdline} 还是原值。</p>
 */
public final class TargetProcess {

    public static final String SUFFIX = ":target";

    private static volatile int sState;
    private static volatile String sDetail;

    private TargetProcess() {
    }

    /** 目标进程内挂上"切换目标"清理通道；宿主进程直接返回。 */
    public static void registerResetReceiver(android.content.Context ctx) {
        if (!isTarget()) {
            return;
        }
        TargetResetReceiver.registerIfTargetProcess(ctx);
    }

    public static boolean isTarget() {
        if (sState == 0) {
            String cmdline = rawCmdline();
            String name = resolve();
            boolean target = decide(name, cmdline, hostPackage(name, cmdline));
            sDetail = "name=" + name + " cmdline=" + cmdline
                    + (target ? " -> clone" : " -> host");
            sState = target ? 1 : 2;
        }
        return sState == 1;
    }

    /** 判定依据（日志用，便于对比进程名与 cmdline 是否已被改写）。 */
    public static String detail() {
        isTarget();
        return sDetail;
    }

    /**
     * 纯判定逻辑，便于离线单测。
     *
     * @param name        进程名（{@link Application#getProcessName()} 等来源）
     * @param cmdline     {@code /proc/self/cmdline} 的 argv[0]
     * @param hostPackage 宿主包名，可为 null
     */
    static boolean decide(String name, String cmdline, String hostPackage) {
        // cfg 里带冒号只可能是 <宿主包>:<后缀>，宿主主进程不带冒号。
        if (cmdline != null && cmdline.indexOf(':') > 0) {
            return true;
        }
        if (name != null && name.endsWith(SUFFIX)) {
            return true;
        }
        // cmdline 已被 setArgV0 改写成目标包时靠名字 + 宿主包兜底。
        return name != null && name.length() > 0 && hostPackage != null
                && hostPackage.length() > 0
                && !name.equals(hostPackage)
                && name.startsWith(hostPackage + ":");
    }

    private static String hostPackage(String name, String cmdline) {
        if (cmdline != null) {
            int c = cmdline.indexOf(':');
            if (c > 0) {
                return cmdline.substring(0, c);
            }
        }
        if (name != null) {
            int c = name.indexOf(':');
            if (c > 0) {
                return name.substring(0, c);
            }
        }
        try {
            String pkg = ActivityThreadCompat.currentPackageName();
            if (pkg != null && !pkg.isEmpty()) {
                return pkg;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String resolve() {
        String name = ActivityThreadCompat.processName();
        return name != null ? name : "";
    }

    private static String rawCmdline() {
        FileInputStream in = null;
        try {
            in = new FileInputStream("/proc/self/cmdline");
            byte[] buf = new byte[256];
            int n = in.read(buf);
            if (n > 0) {
                int end = 0;
                while (end < n && buf[end] != 0) {
                    end++;
                }
                return new String(buf, 0, end, "UTF-8");
            }
        } catch (Throwable ignored) {
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }
}

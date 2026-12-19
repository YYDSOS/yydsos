package com.minimundo.next.core;

import android.system.OsConstants;

/**
 * IO 重定向的纯路径规则（从 {@link IoRedirect} 拆出）。
 *
 * <p>两张参数位表（{@code Os} 方法里"路径参数/目录 fd 参数"的下标）加上一套
 * 无状态的路径函数：归一化、前后缀判断、外存别名解析、只读语义判定。
 * {@link IoRedirect} 保留有状态的 rewrite 主链与 Libcore 换装逻辑，本类只做
 * 纯计算，便于单测覆盖。</p>
 */
final class PathRules {

    private PathRules() {
    }

    /** 未登记的方法返回 null（不重写任何参数）。 */
    static int[] pathArgIndices(java.lang.reflect.Method method) {
        return PATH_ARG_INDICES.get(method.getName());
    }

    static int dirFdIndex(String name, int pathIndex) {
        int[] paths = PATH_ARG_INDICES.get(name);
        int[] fds = DIR_FD_INDICES.get(name);
        if (paths == null || fds == null) {
            return -1;
        }
        for (int i = 0; i < paths.length && i < fds.length; i++) {
            if (paths[i] == pathIndex) {
                return fds[i];
            }
        }
        return -1;
    }

    /**
     * 各 {@code Os} 方法里"路径参数"的下标表。未登记的方法一律不重写——
     * 这些方法没有路径语义，盲目改写首参 String/byte[] 会破坏数据块
     * （{@code write}/{@code pwrite}/{@code sendto} 等）。
     */
    private static final java.util.Map<String, int[]> PATH_ARG_INDICES = buildPathArgIndices();

    private static java.util.Map<String, int[]> buildPathArgIndices() {
        java.util.Map<String, int[]> m = new java.util.HashMap<>();
        m.put("open", new int[]{0});
        m.put("openat", new int[]{1});
        m.put("stat", new int[]{0});
        m.put("lstat", new int[]{0});
        m.put("fstatat", new int[]{1});
        m.put("statvfs", new int[]{0});
        m.put("access", new int[]{0});
        m.put("faccessat", new int[]{1});
        m.put("faccessat2", new int[]{1});
        m.put("readlink", new int[]{0});
        m.put("readlinkat", new int[]{1});
        m.put("realpath", new int[]{0});
        m.put("mkdir", new int[]{0});
        m.put("mkdirat", new int[]{1});
        m.put("mkfifo", new int[]{0});
        m.put("rmdir", new int[]{0});
        m.put("unlink", new int[]{0});
        m.put("unlinkat", new int[]{1});
        m.put("rename", new int[]{0, 1});
        // renameat(int oldDirFd, String oldPath, int newDirFd, String newPath)
        m.put("renameat", new int[]{1, 3});
        m.put("renameat2", new int[]{1, 3});
        m.put("link", new int[]{0, 1});
        m.put("linkat", new int[]{1, 3});
        // symlink(String target, String linkPath)：target 是链接内容，不能重写，
        // 只重定向链接文件本身的位置。
        m.put("symlink", new int[]{1});
        m.put("symlinkat", new int[]{2});
        m.put("remove", new int[]{0});
        m.put("chmod", new int[]{0});
        m.put("chown", new int[]{0});
        m.put("lchown", new int[]{0});
        m.put("utimes", new int[]{0});
        m.put("opendir", new int[]{0});
        m.put("getxattr", new int[]{0});
        m.put("setxattr", new int[]{0});
        m.put("listxattr", new int[]{0});
        m.put("removexattr", new int[]{0});
        return m;
    }

    private static final java.util.Map<String, int[]> DIR_FD_INDICES = buildDirFdIndices();

    private static java.util.Map<String, int[]> buildDirFdIndices() {
        java.util.Map<String, int[]> m = new java.util.HashMap<>();
        m.put("openat", new int[]{0});
        m.put("fstatat", new int[]{0});
        m.put("faccessat", new int[]{0});
        m.put("faccessat2", new int[]{0});
        m.put("readlinkat", new int[]{0});
        m.put("mkdirat", new int[]{0});
        m.put("unlinkat", new int[]{0});
        m.put("renameat", new int[]{0, 2});
        m.put("renameat2", new int[]{0, 2});
        m.put("linkat", new int[]{0, 2});
        m.put("symlinkat", new int[]{1});
        return m;
    }

    /** AT_FDCWD：*at 调用里"相对当前工作目录"的特殊 fd 值。 */
    static final int AT_FDCWD = -100;

    static boolean needsNormalize(String path) {
        if (path.length() > 1 && path.endsWith("/")) {
            return true;
        }
        if (path.startsWith("//") || path.startsWith("/.")) {
            return true;
        }
        return path.contains("//") || path.contains("/./") || path.contains("/../")
                || path.endsWith("/.") || path.endsWith("/..");
    }

    /** 折叠 {@code .}/{@code ..}/重复斜杠；非法（非绝对）路径返回 null。 */
    static String normalize(String path) {
        if (path == null || path.length() == 0 || path.charAt(0) != '/') {
            return null;
        }
        // 单遍解析 + 段栈：每读到一个段就决定入栈或回溯，避免"先数段数再
        // 按段数截断输出"的两遍实现——两遍实现在 `a/../b` 这类路径上会
        // 提前停在中途段（曾把 /a/b/../c 归一成 /a/b，既截断后半段又把
        // 路径变成另一个合法位置，外存重定向因此可能映射到错误沙箱路径）。
        int len = path.length();
        // 段数上限 = 字符数；每个段至少 1 字符 + 1 分隔符，数组不会越界。
        String[] segments = new String[len];
        int depth = 0;
        int i = 0;
        while (i < len) {
            while (i < len && path.charAt(i) == '/') {
                i++;
            }
            if (i >= len) {
                break;
            }
            int start = i;
            while (i < len && path.charAt(i) != '/') {
                i++;
            }
            int segLen = i - start;
            if (segLen == 1 && path.charAt(start) == '.') {
                continue;
            }
            if (segLen == 2 && path.charAt(start) == '.'
                    && path.charAt(start + 1) == '.') {
                // 根之上的 .. 无效果（Linux 语义），栈空时忽略。
                if (depth > 0) {
                    depth--;
                }
                continue;
            }
            segments[depth++] = path.substring(start, i);
        }
        if (depth == 0) {
            return "/";
        }
        StringBuilder sb = new StringBuilder(len);
        for (int k = 0; k < depth; k++) {
            sb.append('/').append(segments[k]);
        }
        return sb.toString();
    }

    static boolean isUnder(String path, String root) {
        if (path == null || root == null) {
            return false;
        }
        String r = root;
        while (r.length() > 1 && r.endsWith("/")) {
            r = r.substring(0, r.length() - 1);
        }
        if ("/".equals(r)) {
            return path.startsWith("/");
        }
        return path.equals(r) || path.startsWith(r + "/");
    }

    static boolean isPathOrUnder(String path, String root) {
        return isUnder(path, root);
    }

    static String restUnder(String path, String root) {
        if (path.equals(root)) {
            return "";
        }
        if (path.startsWith(root + "/")) {
            return path.substring(root.length() + 1);
        }
        return null;
    }

    /**
     * 结果侧反向映射：沙箱路径 -> 应用可见的真实形态。
     *
     * <p>只用于 {@code readlink/readlinkat/realpath} 这类"路径进、路径出"的
     * 调用，且仅当入参本身是真实形态（被正向重写）时启用——输入沙箱路径的
     * 调用原样返回沙箱路径。这样"输出形态与输入形态一致"：用字段（沙箱）
     * 拼路径的代码拿到沙箱结果，用真实路径常量（/sdcard、/data/data/&lt;目标&gt;）
     * 的代码拿到真实结果，两条链路各自自洽。</p>
     */
    static String reverse(String result, String innerRoot, String externalRoot,
                          String targetPkg) {
        if (result == null || result.length() < 2 || result.charAt(0) != '/') {
            return result;
        }
        String inner = trimSlash(innerRoot);
        if (inner != null && isUnder(result, inner)) {
            return joinReal("/data/data/" + targetPkg, restUnder(result, inner));
        }
        String external = trimSlash(externalRoot);
        if (external != null && isUnder(result, external)) {
            return joinReal("/storage/emulated/0", restUnder(result, external));
        }
        return result;
    }

    private static String trimSlash(String path) {
        if (path == null || path.length() == 0) {
            return null;
        }
        String p = path;
        while (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        return p;
    }

    private static String joinReal(String root, String rest) {
        return rest == null || rest.length() == 0 ? root : root + "/" + rest;
    }

    static boolean isExternalPath(String path) {
        if (path == null || path.length() == 0) {
            return false;
        }
        return path.startsWith("/storage/") || isPathOrUnder(path, "/sdcard")
                || path.startsWith("/mnt/");
    }

    /** 外部存储路径去掉卷/用户前缀后的相对部分；未识别的外存返回 null。 */
    static String externalRest(String path) {
        if (path == null || path.length() == 0) {
            return null;
        }
        if (path.equals("/sdcard")) {
            return "";
        }
        if (path.startsWith("/sdcard/")) {
            return path.substring(8);
        }
        if (path.equals("/mnt/sdcard")) {
            return "";
        }
        if (path.startsWith("/mnt/sdcard/")) {
            return path.substring(12);
        }
        if (path.startsWith("/storage/emulated/")) {
            int i = path.indexOf('/', 18);
            return i > 0 ? path.substring(i + 1) : "";
        }
        if (path.equals("/storage/self/primary")) {
            return "";
        }
        if (path.startsWith("/storage/self/primary/")) {
            return path.substring(22);
        }
        if (path.startsWith("/storage/sdcard")) {
            int i = path.indexOf('/', 15);
            return i > 0 ? path.substring(i + 1) : "";
        }
        if (path.startsWith("/storage/")) {
            int i = path.indexOf('/', 9);
            return i > 0 ? path.substring(i + 1) : "";
        }
        if (path.startsWith("/mnt/media_rw/")) {
            return path.substring(14);
        }
        if (path.startsWith("/mnt/user/")) {
            int i = path.indexOf('/', 10);
            if (i < 0) {
                return "";
            }
            String after = path.substring(i + 1);
            if ("primary".equals(after)) {
                return "";
            }
            if (after.startsWith("primary/")) {
                return after.substring(8);
            }
            if (after.startsWith("emulated/")) {
                String tail = after.substring(9);
                int j = tail.indexOf('/');
                return j >= 0 ? tail.substring(j + 1) : "";
            }
            return after;
        }
        if (path.startsWith("/mnt/runtime/")) {
            int emulated = path.indexOf("/emulated/", 13);
            if (emulated > 0) {
                int user = emulated + 10;
                int i = path.indexOf('/', user);
                return i > 0 ? path.substring(i + 1) : "";
            }
            return null;
        }
        if (path.startsWith("/mnt/expand/")) {
            int i = path.indexOf('/', 12);
            return i > 0 ? path.substring(i + 1) : "";
        }
        return null;
    }

    /**
     * 只读放行面为当前用户的外部存储（/sdcard、/storage/emulated/0 及
     * /storage/self/primary 等别名）：文件浏览类应用需要读取这些路径；
     * MediaStore 语义本就是共享媒体库，读放行没有额外泄露面。
     * 隐私底线收在黑名单：Android/data、
     * Android/obb、Android/media（应用私有目录）读仍走重定向/沙箱链，
     * 写操作照旧全部重定向沙箱。
     *
     * <p>开关：{@code mm.clone.public_media_read}（prefs/meta-data，默认开）。
     * 关闭后外存读也走重定向/沙箱链——对外部存储敏感的场景收紧默认面。</p>
     */
    static boolean isPublicMedia(String path) {
        if (!com.minimundo.next.clone.CloneConfig.isPublicMediaRead()) {
            return false;
        }
        if (!isUserZeroExternal(path)) {
            return false;
        }
        String rest = externalRest(path);
        if (rest == null) {
            return false;
        }
        return !(isPathOrUnder(rest, "Android/data")
                || isPathOrUnder(rest, "Android/obb")
                || isPathOrUnder(rest, "Android/media"));
    }

    /**
     * 外部存储的 {@code Android/media} 子树（含自身）。
     *
     * <p>该目录在多数 ROM 上没有独立 bind mount，落在 {@code /storage/emulated/0}
     * 的 FUSE 挂载下；stat 的 st_dev 必须与父挂载点一致，否则会被分区一致性
     * 检查判为 stat 伪造。</p>
     */
    static boolean isAndroidMediaDir(String path) {
        if (!isUserZeroExternal(path)) {
            return false;
        }
        String rest = externalRest(path);
        return rest != null && isPathOrUnder(rest, "Android/media");
    }

    /** 纯元数据查询：只读 inode 属性，不产生文件内容 IO。 */
    static boolean isMetaOnlyOp(String name) {
        return "stat".equals(name) || "lstat".equals(name) || "fstatat".equals(name)
                || "statvfs".equals(name) || "access".equals(name)
                || "faccessat".equals(name) || "faccessat2".equals(name)
                || "readlink".equals(name) || "readlinkat".equals(name)
                || "realpath".equals(name);
    }

    static boolean isUserZeroExternal(String path) {
        if (path == null || path.length() == 0) {
            return false;
        }
        if (isPathOrUnder(path, "/sdcard")
                || isPathOrUnder(path, "/mnt/sdcard")
                || isPathOrUnder(path, "/storage/emulated/0")
                || isPathOrUnder(path, "/storage/sdcard0")
                || isPathOrUnder(path, "/storage/self/primary")
                || isPathOrUnder(path, "/mnt/user/0/primary")) {
            return true;
        }
        if (path.startsWith("/mnt/runtime/")) {
            int emulated = path.indexOf("/emulated/0", 13);
            if (emulated > 0) {
                int after = emulated + "/emulated/0".length();
                return after == path.length() || path.charAt(after) == '/';
            }
        }
        return false;
    }

    /** 判定当前调用是否为只读语义。 */
    static boolean readOnlyOp(java.lang.reflect.Method method, Object[] args) {
        String name = method.getName();
        // 纯只读路径操作：放行当前用户外存（Android/data|obb|media 黑名单除外）。
        if ("stat".equals(name) || "lstat".equals(name) || "fstatat".equals(name)
                || "statvfs".equals(name) || "access".equals(name)
                || "faccessat".equals(name) || "faccessat2".equals(name)
                || "readlink".equals(name) || "readlinkat".equals(name)
                || "realpath".equals(name) || "opendir".equals(name)
                || "listxattr".equals(name) || "getxattr".equals(name)) {
            return true;
        }
        if ("open".equals(name) || "openat".equals(name)) {
            int fi = "open".equals(name) ? 1 : 2;
            if (args != null && args.length > fi && args[fi] instanceof Integer) {
                int flags = (Integer) args[fi];
                return (flags & (OsConstants.O_WRONLY | OsConstants.O_RDWR
                        | OsConstants.O_CREAT | OsConstants.O_TRUNC)) == 0;
            }
        }
        return false;
    }

    /** 可写命名空间（沙箱外仍允许真实写入的路径域），供 symlink/link 守卫判定。 */
    static boolean isWritableNamespace(String path) {
        return isPathOrUnder(path, "/data/data")
                || isPathOrUnder(path, "/data/user")
                || isPathOrUnder(path, "/data/user_de")
                || isExternalPath(path);
    }
}

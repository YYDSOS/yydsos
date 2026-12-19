package com.minimundo.next.clone;

import android.content.Context;
import android.content.ContextWrapper;
import android.util.Log;

import java.io.File;

/**
 * 外部存储沙箱上下文。
 *
 * <p>把 {@code getExternal*Dir(s)} 转发到宿主 Context 会导致目标包名路径
 * 过不了 {@code StorageManagerService} 的 mkdirs 归属校验；转发宿主目录
 * （包名与 opPackageName 一致）虽然可写，但目标外部数据会落进
 * /Android/data/&lt;宿主&gt;。</p>
 *
 * <p>转发目标定为沙箱路径
 * {@code <壳obbDir>/scopedStorage/Android/{data,media,obb}/<目标包>}：
 * obb 目录归宿主包名所有（scoped storage FUSE 授权），mkdirs 无越权；
 * 卸载壳时系统自动清理 obb，即沙箱语义。内部存储沙箱由
 * {@link ApkLoader#injectDataDir}（LoadedApk 字段层）负责，本类只盖外部。</p>
 */
public final class CloneContext extends ContextWrapper {

    private static final String TAG = "MiniMundo";

    private final Context host;
    private final String targetPkg;
    private final File sandboxRoot;
    /**
     * 目标资源（可选）：来自目标 LoadedApk 的 Resources（资源表 = 目标 apk）。
     * 提供时本类按 ContextThemeWrapper 语义把主题与属性查询路由到目标资源——
     * 兜底路径（事务桥未完成换绑）里 Activity 的 base context 仍挂在宿主
     * LoadedApk 上，目标 attr id 在宿主资源表里查不到，AppCompat 系目标在
     * onCreate 的主题校验直接抛 IllegalStateException。
     */
    private final android.content.res.Resources pluginResources;
    /** 惰性构建的目标主题；themeResolved 保证失败只试一次。 */
    private android.content.res.Resources.Theme targetTheme;
    private boolean themeResolved;
    /**
     * 目标主题是否已成功应用到底层 Activity：为 true 时 {@link #getTheme()} 直接
     * 委托底层。Inflater 装配视图时 view context 就是本对象，原生 Android 下
     * 该 context 就是 Activity 本身——Material/AppCompat 组件在构造时校验"必须
     * 是 Theme.MaterialComponents 后代"，只有拿到 Activity 自己的目标主题才过得
     * 去；自建主题（系统+Application 级）缺 Activity 主题声明的 attr。
     */
    private boolean preferBaseTheme;
    /**
     * 占位字段：Tinker / RFix 等热修复框架在 Application.onCreate 里反射
     * base context 的 {@code mPackageInfo}
     * （真实 ContextImpl 的字段，值是 LoadedApk）以改写 Application / 资源链。
     * 本类是 ContextWrapper 且被设为 Application 的 mBase，框架在它身上找不到
     * 字段即抛 NoSuchFieldException（如 RFixProxyApplication.replaceApplication
     * 经 ShareReflectUtil.findField 查找），热修路径整体失败。占位值承载插件的
     * LoadedApk，语义恰好正确：框架改它本就是为了换插件的资源/类链。
     */
    @SuppressWarnings("unused")
    private final Object mPackageInfo;
    /**
     * 第二占位字段：RFixProxyApplication
     * .replaceApplication 先反射 mPackageInfo再反射
     * {@code mOuterContext}（真实 ContextImpl 的"首个外层 Context"字段，
     * 指向 Application 实例）。本类无此字段时整体 NoSuchFieldException →
     * BaseApplication/ApplicationDelegate 未建立 → MSF 静态块 NPE 崩溃链。
     * 占位值 = 被 wrap 的外层上下文（Application/Activity/Service 本身），
     * 与系统语义一致。
     */
    @SuppressWarnings("unused")
    private final Context mOuterContext;

    public CloneContext(Context base, Context host) {
        this(base, host, null, null);
    }

    public CloneContext(Context base, Context host, Object pluginLoadedApk) {
        this(base, host, pluginLoadedApk, null);
    }

    public CloneContext(Context base, Context host, Object pluginLoadedApk,
            Context outerContext) {
        this(base, host, pluginLoadedApk, outerContext, null);
    }

    public CloneContext(Context base, Context host, Object pluginLoadedApk,
            Context outerContext, android.content.res.Resources pluginResources) {
        super(base);
        this.host = host;
        this.mPackageInfo = pluginLoadedApk;
        this.mOuterContext = outerContext;
        this.pluginResources = pluginResources;
        String target = CloneConfig.target();
        this.targetPkg = target != null ? target : host.getPackageName();
        // app 视角外部根必须与 StorageEnv.externalRoot 完全一致：Environment
        // 卷改写（StorageVolumeHandler）、EXTERNAL_STORAGE 环境变量与
        // IoRedirect 的正反向映射都基于那条路径。这里若自己按 getObbDir
        // 拼根，obb 不可写的 ROM 上两个根会分叉，同一目标出现两套外部目录。
        this.sandboxRoot = StorageEnv.externalRoot(host);
        // 底层 ContextImpl 在进程启动时就缓存了真实外部目录；其中一份可能被
        // 目标代码绕过本包装直接用（armultra CloudApp 的 attachBaseContext）。
        // 这里把它的缓存数组映射进沙箱，保证"包装/裸 ContextImpl"两条链路同根。
        StorageEnv.applyToContext(base, sandboxRoot);
    }

    /** 沙箱 data 根（<沙箱>/Android/data/<目标包>），确保存在。 */
    private File sandboxDataDir() {
        File dir = new File(sandboxRoot, "Android/data/" + targetPkg);
        dir.mkdirs();
        return dir;
    }

    /** 目录 + type 子路径（type 为空返回目录本身）。 */
    private static File withType(File dir, String type) {
        return type == null ? dir : new File(dir, type);
    }

    @Override
    public File getExternalFilesDir(String type) {
        return mkdirs(withType(new File(sandboxDataDir(), "files"), type));
    }

    @Override
    public File[] getExternalFilesDirs(String type) {
        return new File[]{mkdirs(withType(new File(sandboxDataDir(), "files"), type))};
    }

    @Override
    public File getExternalCacheDir() {
        return mkdirs(new File(sandboxDataDir(), "cache"));
    }

    @Override
    public File[] getExternalCacheDirs() {
        return new File[]{mkdirs(new File(sandboxDataDir(), "cache"))};
    }

    @Override
    public File[] getExternalMediaDirs() {
        return new File[]{mkdirs(new File(sandboxRoot, "Android/media/" + targetPkg))};
    }

    /**
     * 目标 app 自建 Context 的落点修正。
     *
     * <p>{@code ContextWrapper} 只转发 {@code createPackageContext} 等派生方法，
     * 派生结果是原始 {@code ContextImpl}：它的 {@code getExternalFilesDir()}
     * 直接现算目标包的真路径，跳过本类的外部目录覆盖。宿主 uid 无权在该路径
     * mkdirs（StorageManagerService 校验 "does not contain calling package"），
     * 失败后返回 null，调用方 {@code Objects.requireNonNull} 直接 NPE
     * （如 armultra.studio 的 CloudApp.attachBaseContext）。派生 Context
     * 继续包一层，外部目录回到沙箱。</p>
     *
     * <p>只在自己的包上派生才包：其它包的 Context 有自己的外部目录语义。</p>
     */
    @Override
    public Context createPackageContext(String packageName, int flags)
            throws android.content.pm.PackageManager.NameNotFoundException {
        Context derived = super.createPackageContext(packageName, flags);
        return targetPkg.equals(packageName) ? wrapDerived(derived) : derived;
    }

    @Override
    public Context createDeviceProtectedStorageContext() {
        return wrapDerived(super.createDeviceProtectedStorageContext());
    }

    /**
     * credential-protected 派生上下文同样要包回沙箱。
     *
     * <p>{@code Context.createCredentialProtectedStorageContext()} 是隐藏 API，
     * 公开 SDK 无法声明 {@code @Override}。这里声明同签名方法：运行期只要
     * 父类存在该方法就自然构成覆写（JVM 按描述符分派）；编译期不绑定具体
     * SDK。真正创建派生上下文仍委托 base context 的同名隐藏方法。</p>
     */
    public Context createCredentialProtectedStorageContext() {
        try {
            Context base = getBaseContext();
            java.lang.reflect.Method m = Context.class
                    .getDeclaredMethod("createCredentialProtectedStorageContext");
            m.setAccessible(true);
            Object derived = m.invoke(base);
            return derived instanceof Context ? wrapDerived((Context) derived) : this;
        } catch (Throwable t) {
            Log.w(TAG, "credential protected context unavailable", t);
            return this;
        }
    }

    /** 把派生出的原始 Context 再包成沙箱上下文；失败保留原值。 */
    private Context wrapDerived(Context derived) {
        if (derived == null || derived instanceof CloneContext || host == null) {
            return derived;
        }
        try {
            Log.i(TAG, "derived context wrapped: " + derived.getClass().getName());
            return new CloneContext(derived, host, mPackageInfo, mOuterContext, pluginResources);
        } catch (Throwable t) {
            Log.w(TAG, "wrap derived context failed", t);
            return derived;
        }
    }

    @Override
    public File getObbDir() {
        return mkdirs(new File(sandboxRoot, "Android/obb/" + targetPkg));
    }

    @Override
    public File[] getObbDirs() {
        return new File[]{mkdirs(new File(sandboxRoot, "Android/obb/" + targetPkg))};
    }

    private static File mkdirs(File dir) {
        try {
            dir.mkdirs();
        } catch (Throwable t) {
            Log.w(TAG, "sandbox mkdirs failed: " + dir, t);
        }
        return dir;
    }

    /**
     * 主题落点：建在目标 Resources 上并先叠目标 Application 声明的主题
     * （与原生 bind 时序一致）；Activity（ContextThemeWrapper）首取主题时
     * 再叠加 mThemeResource（目标 Activity 自己的 theme id）。
     */
    private android.content.res.Resources.Theme targetTheme() {
        if (!themeResolved) {
            themeResolved = true;
            try {
                if (pluginResources != null) {
                    android.content.res.Resources.Theme t = pluginResources.newTheme();
                    // 先垫系统主题再叠目标主题：newTheme() 得到的是空主题
                    // （InheritanceMap=[]），目标 Application 未声明 theme 时
                    // 整个主题保持为空。DecorView 装配
                    // android:layout/screen_simple_overlay_action_mode 时会
                    // 解析 ?android:attr/windowContentOverlay，空主题解析失败
                    // 抛 UnsupportedOperationException: Failed to resolve
                    // attribute at index 35，目标进程直接 FATAL。系统主题提供
                    // 框架属性的默认值，目标主题随后按需覆盖。
                    t.applyStyle(android.R.style.Theme_DeviceDefault_Light_DarkActionBar, true);
                    int appTheme = applicationThemeId();
                    if (appTheme != 0) {
                        t.applyStyle(appTheme, true);
                    }
                    // Activity 自身声明的 theme 最后叠（原生 Activity 的主题 =
                    // Application 主题 + Activity theme 覆盖）。不叠这一层时
                    // 只拿到 app 级主题，Material/AppCompat 组件构造期的属性
                    // 校验会失败。
                    int activityTheme = activityThemeId(t);
                    if (activityTheme != 0) {
                        t.applyStyle(activityTheme, true);
                    }
                    targetTheme = t;
                }
            } catch (Throwable t) {
                Log.w(TAG, "target theme build failed", t);
            }
        }
        return targetTheme;
    }

    /** 目标 Application 级主题（LoadedApk.mApplicationInfo.theme，读不到按 0）。 */
    private int applicationThemeId() {
        try {
            Object info = Reflect.get(mPackageInfo, "mApplicationInfo");
            if (info instanceof android.content.pm.ApplicationInfo) {
                return ((android.content.pm.ApplicationInfo) info).theme;
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    /**
     * 底层 Context 声明的 theme id（ContextThemeWrapper.mThemeResource）；只在
     * 目标资源表里确认为 style 时采用，避免把宿主 id 叠进目标主题。
     */
    private int activityThemeId(android.content.res.Resources.Theme theme) {
        Context base = getBaseContext();
        if (base == null) {
            return 0;
        }
        Object id = Reflect.get(base, "mThemeResource");
        if (!(id instanceof Integer) || (Integer) id == 0) {
            return 0;
        }
        int resId = (Integer) id;
        try {
            // 通过目标主题的 Resources 校验，而不是 base 的：这里要的正是
            // "这条 id 在目标资源表里指不指得着"。
            android.content.res.Resources res = pluginResources != null
                    ? pluginResources : theme.getResources();
            if (res != null && "style".equals(res.getResourceTypeName(resId))) {
                return resId;
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    @Override
    public android.content.res.Resources.Theme getTheme() {
        if (preferBaseTheme) {
            // 底层是 Activity 且目标主题已在它的资源表生效：与原生一致，直接
            // 用它自己的主题实例（ContextThemeWrapper 的复制路径会再叠默认
            // 主题，覆盖掉目标 Activity 声明的属性）。
            Context base = getBaseContext();
            android.content.res.Resources.Theme baseTheme =
                    base != null ? base.getTheme() : null;
            if (baseTheme != null) {
                return baseTheme;
            }
        }
        if (pluginResources != null) {
            android.content.res.Resources.Theme t = targetTheme();
            if (t != null) {
                return t;
            }
        }
        return super.getTheme();
    }

    /**
     * 目标主题已应用到外层 Activity 时置 true，让 inflater 视图装配
     * 与原生一样取 Activity 自己的主题（见 {@link #preferBaseTheme}）。
     */
    public void preferBaseTheme(boolean prefer) {
        this.preferBaseTheme = prefer;
    }

    @Override
    public android.content.res.Resources getResources() {
        if (pluginResources != null) {
            return pluginResources;
        }
        return super.getResources();
    }

    @Override
    public android.content.res.AssetManager getAssets() {
        if (pluginResources != null) {
            return pluginResources.getAssets();
        }
        return super.getAssets();
    }

    // 属性查询无需重写：Context.obtainStyledAttributes 系列为 final，
    // 内部一律经 getTheme().obtainStyledAttributes 路由，上面的 getTheme
    // 重写已把属性解析带到目标主题（LayoutInflater 装配属性同样受益）。
}

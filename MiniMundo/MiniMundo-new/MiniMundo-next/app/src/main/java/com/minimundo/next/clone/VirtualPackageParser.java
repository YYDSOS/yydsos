package com.minimundo.next.clone;

import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.ComponentInfo;
import android.content.pm.PackageInfo;
import android.content.pm.ProviderInfo;
import android.content.pm.ServiceInfo;
import android.os.Bundle;
import android.util.Log;

import java.io.File;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 虚拟包组件解析器（任务 2.3）。
 *
 * <p>对未安装 APK 用系统 {@code PackageParser.parsePackage(File, int)} 解析清单，
 * 产出四大组件（Activity/Service/Provider/Receiver）、权限、签名信息和启动入口。
 * 解析结果以纯 Java 结构（{@link VirtualManifest}）保存，供运行时组件查询与
 * 分配器使用，不依赖系统 PMS 安装记录。逻辑与参考版
 * {@code PluginInstaller.collectComponents} 同构，但改为读取虚拟包记录。</p>
 *
 * <p>纯 Java 部分（去重、规范化、launcher 判定）与 Android 解析分离，便于 JVM
 * 单元测试；{@link #parse(File)} 需要在 Android 运行时调用。</p>
 */
public final class VirtualPackageParser {

    private static final String TAG = "MiniMundo";

    private VirtualPackageParser() {
    }

    /** 组件元数据模型（纯 Java，可跨层传递与测试）。 */
    public static final class VirtualManifest {
        public final String packageName;
        public final String versionName;
        public final long versionCode;
        public final String label;
        public ApplicationInfo applicationInfo;
        public final List<ActivityInfo> activities = new ArrayList<>();
        public final List<ServiceInfo> services = new ArrayList<>();
        public final List<ProviderInfo> providers = new ArrayList<>();
        public final List<ActivityInfo> receivers = new ArrayList<>();
        public final List<String> requestedPermissions = new ArrayList<>();
        public final Map<String, ActivityInfo> activityMap = new HashMap<>();
        public final Map<String, ServiceInfo> serviceMap = new HashMap<>();
        public final Map<String, ProviderInfo> providerMap = new HashMap<>();
        public final Map<String, ActivityInfo> receiverMap = new HashMap<>();
        /** 保留 PackageParser 的 IntentFilter；动态代理注册与 PMS 查询共用。 */
        public final Map<String, List<IntentFilter>> receiverFilters = new HashMap<>();
        public final Map<String, List<IntentFilter>> activityFilters = new HashMap<>();
        public Object signingDetails;
        public android.content.pm.Signature[] signatures;
        public String launcherClass;

        VirtualManifest(String packageName, String versionName, long versionCode, String label) {
            this.packageName = packageName;
            this.versionName = versionName;
            this.versionCode = versionCode;
            this.label = label;
        }

        public List<String> componentNames() {
            ArrayList<String> names = new ArrayList<>();
            for (ActivityInfo a : activities) {
                names.add(a.name);
            }
            for (ServiceInfo s : services) {
                names.add(s.name);
            }
            for (ProviderInfo p : providers) {
                names.add(p.name);
            }
            for (ActivityInfo r : receivers) {
                names.add(r.name);
            }
            Collections.sort(names);
            return Collections.unmodifiableList(names);
        }
    }

    /**
     * 解析已提交的单个 base APK；split 需由装载器完整支持后才能导入。
     *
     * @throws Exception 解析失败（PackageParserException / 缺清单）
     */
    public static VirtualManifest parse(VirtualPackageStore.Record record) throws Exception {
        if (record == null || !record.baseApk.isFile()) {
            throw new IllegalArgumentException("virtual record has no base apk");
        }
        // 与 PMS 一样从完整包集合生成组件信息。split 的 manifest 可能补充
        // Activity/Service/Receiver，不能只把路径塞给 ClassLoader 就宣称支持。
        Object pkg = parsePackage(record.baseApk);
        for (File split : record.splitApks) {
            if (!split.isFile()) {
                throw new IllegalStateException("virtual split missing: " + split);
            }
            mergeSplitPackage(pkg, parsePackage(split));
        }
        String packageName = (String) Reflect.get(pkg, "packageName");
        if (packageName == null || packageName.isEmpty()) {
            throw new IllegalStateException("virtual apk produced no packageName");
        }
        ApplicationInfo ai = (ApplicationInfo) Reflect.get(pkg, "applicationInfo");
        if (ai == null) {
            throw new IllegalStateException("virtual apk produced no applicationInfo");
        }
        // versionCode/longVersionCode 是 ApplicationInfo 的隐藏字段，不同 SDK
        // 级别字段形态不同：优先 longVersionCode，回退 32 位 versionCode。
        long versionCode = 0L;
        Object longVersion = Reflect.get(ai, "longVersionCode");
        if (longVersion instanceof Long) {
            versionCode = (Long) longVersion;
        } else {
            Object legacy = Reflect.get(ai, "versionCode");
            if (legacy instanceof Integer) {
                versionCode = ((Integer) legacy) & 0xffffffffL;
            }
        }
        Object versionName = Reflect.get(pkg, "mVersionName");
        if (!(versionName instanceof String)) {
            versionName = Reflect.get(pkg, "versionName");
        }
        VirtualManifest manifest = new VirtualManifest(packageName,
                versionName instanceof String ? (String) versionName : "",
                versionCode, packageName);
        manifest.applicationInfo = ai;
        manifest.signingDetails = Reflect.get(pkg, "mSigningDetails");
        Object signing = manifest.signingDetails != null
                ? Reflect.get(manifest.signingDetails, "signatures") : null;
        if (signing instanceof android.content.pm.Signature[]) {
            manifest.signatures = (android.content.pm.Signature[]) signing;
        }
        collectComponents(pkg, new Parsed(manifest, ai));
        return manifest;
    }

    /** 解析中间态：清单 + 归属 ApplicationInfo。 */
    private static final class Parsed {
        final VirtualManifest manifest;
        final ApplicationInfo appInfo;

        Parsed(VirtualManifest manifest, ApplicationInfo appInfo) {
            this.manifest = manifest;
            this.appInfo = appInfo;
        }
    }

    /** 合并 split 的声明；base 中同名组件优先，避免被重复定义覆盖。 */
    @SuppressWarnings("unchecked")
    private static void mergeSplitPackage(Object base, Object split) {
        if (split == null) {
            return;
        }
        for (String field : new String[]{"activities", "providers", "services", "receivers"}) {
            Object values = field(split, field, "m" + Character.toUpperCase(field.charAt(0))
                    + field.substring(1));
            if (!(values instanceof List)) {
                continue;
            }
            Object destination = field(base, field, "m" + Character.toUpperCase(field.charAt(0))
                    + field.substring(1));
            if (destination instanceof List) {
                ((List<Object>) destination).addAll((List<Object>) values);
            }
        }
    }

    /** 步骤 1：系统 PackageParser（与参考版 PluginInstaller 同款调用，flags=0）。 */
    private static Object parsePackage(File apk) throws Exception {
        Class<?> parserClass = Class.forName("android.content.pm.PackageParser");
        Object parser = parserClass.newInstance();
        Method parse = Reflect.findMethod(parserClass, "parsePackage", File.class, int.class);
        if (parse == null) {
            throw new IllegalStateException("PackageParser.parsePackage(File,int) unavailable");
        }
        Object pkg = parse.invoke(parser, apk, 0);
        if (pkg == null) {
            throw new IllegalStateException("parsePackage returned null");
        }
        return pkg;
    }

    /** 步骤 2：从 Package 收集四大组件（对齐参考版 yy0.g/e：规范化 + 去重）。 */
    private static void collectComponents(Object pkg, Parsed parsed) {
        VirtualManifest manifest = parsed.manifest;
        ApplicationInfo ai = parsed.appInfo;
        Object appMeta = Reflect.get(pkg, "mAppMetaData");
        if (appMeta instanceof Bundle) {
            ai.metaData = (Bundle) appMeta;
        }
        Set<String> seenAuthorities = new HashSet<>();
        Object activities = field(pkg, "activities", "mActivities");
        if (activities instanceof List) {
            for (Object a : (List<?>) activities) {
                Object raw = Reflect.get(a, "info");
                if (raw instanceof ActivityInfo) {
                    ActivityInfo info = copyInfo((ActivityInfo) raw, ai);
                    canonicalize(info, ai);
                    copyMetaData(a, info);
                    if (manifest.activityMap.put(info.name, info) != null) {
                        continue;
                    }
                    manifest.activities.add(info);
                    ArrayList<IntentFilter> filters = new ArrayList<>();
                    Object activityIntents = Reflect.get(a, "intents");
                    if (activityIntents instanceof List) {
                        for (Object filter : (List<?>) activityIntents) {
                            if (filter instanceof IntentFilter) {
                                filters.add((IntentFilter) filter);
                            }
                        }
                    }
                    manifest.activityFilters.put(info.name, filters);
                    if (manifest.launcherClass == null && isLauncherActivity(a)) {
                        manifest.launcherClass = info.name;
                    }
                }
            }
        }
        Object providers = field(pkg, "providers", "mProviders");
        if (providers instanceof List) {
            for (Object p : (List<?>) providers) {
                Object raw = Reflect.get(p, "info");
                if (raw instanceof ProviderInfo) {
                    ProviderInfo info = copyInfo((ProviderInfo) raw, ai);
                    canonicalize(info, ai);
                    copyMetaData(p, info);
                    if (!retainUnseenAuthorities(info, seenAuthorities)) {
                        continue;
                    }
                    if (manifest.providerMap.put(info.name, info) != null) {
                        continue;
                    }
                    manifest.providers.add(info);
                }
            }
        }
        Object services = field(pkg, "services", "mServices");
        if (services instanceof List) {
            for (Object s : (List<?>) services) {
                Object raw = Reflect.get(s, "info");
                if (raw instanceof ServiceInfo) {
                    ServiceInfo info = copyInfo((ServiceInfo) raw, ai);
                    canonicalize(info, ai);
                    copyMetaData(s, info);
                    if (manifest.serviceMap.put(info.name, info) != null) {
                        continue;
                    }
                    manifest.services.add(info);
                }
            }
        }
        Object receivers = field(pkg, "receivers", "mReceivers");
        if (receivers instanceof List) {
            for (Object r : (List<?>) receivers) {
                Object raw = Reflect.get(r, "info");
                if (raw instanceof ActivityInfo) {
                    ActivityInfo info = copyInfo((ActivityInfo) raw, ai);
                    canonicalize(info, ai);
                    copyMetaData(r, info);
                    if (manifest.receiverMap.put(info.name, info) != null) {
                        continue;
                    }
                    manifest.receivers.add(info);
                    ArrayList<IntentFilter> filters = new ArrayList<>();
                    Object receiverIntents = Reflect.get(r, "intents");
                    if (receiverIntents instanceof List) {
                        for (Object filter : (List<?>) receiverIntents) {
                            if (filter instanceof IntentFilter) {
                                filters.add((IntentFilter) filter);
                            }
                        }
                    }
                    manifest.receiverFilters.put(info.name, filters);
                }
            }
        }
        Object requested = Reflect.get(pkg, "requestedPermissions");
        if (requested instanceof List) {
            for (Object perm : (List<?>) requested) {
                String name = perm instanceof String ? (String) perm
                        : String.valueOf(Reflect.get(perm, "name"));
                if (name != null && !name.isEmpty()) {
                    manifest.requestedPermissions.add(name);
                }
            }
        }
    }

    /** Android 14 使用无 m 前缀字段；旧 Android 保留 mActivities 等名称。 */
    private static Object field(Object object, String current, String legacy) {
        Object value = Reflect.get(object, current);
        return value != null ? value : Reflect.get(object, legacy);
    }

    /** ComponentInfo 规范化：processName 兜底、相对类名补包前缀。 */
    private static void canonicalize(ComponentInfo info, ApplicationInfo ai) {
        if (info.packageName == null) {
            info.packageName = ai.packageName;
        }
        if (info.processName == null || info.processName.isEmpty()) {
            info.processName = (ai.processName != null && !ai.processName.isEmpty())
                    ? ai.processName : ai.packageName;
        }
        if (info.name != null && !info.name.isEmpty() && info.name.charAt(0) == '.') {
            info.name = ai.packageName + info.name;
        }
    }

    /** provider authority 去重：全部重复返回 false（调用方丢弃）。 */
    private static boolean retainUnseenAuthorities(ProviderInfo info, Set<String> seen) {
        if (info.authority == null) {
            return false;
        }
        StringBuilder kept = new StringBuilder();
        for (String a : info.authority.split(";")) {
            String one = a.trim();
            if (one.isEmpty() || !seen.add(one)) {
                continue;
            }
            if (kept.length() > 0) {
                kept.append(';');
            }
            kept.append(one);
        }
        if (kept.length() == 0) {
            info.authority = null;
            return false;
        }
        info.authority = kept.toString();
        return true;
    }

    private static boolean isLauncherActivity(Object component) {
        Object intents = Reflect.get(component, "intents");
        if (!(intents instanceof List)) {
            return false;
        }
        for (Object filter : (List<?>) intents) {
            if (filter instanceof IntentFilter) {
                IntentFilter f = (IntentFilter) filter;
                if (f.hasAction(Intent.ACTION_MAIN) && f.hasCategory(Intent.CATEGORY_LAUNCHER)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** ActivityInfo/ProviderInfo/ServiceInfo 均有 public 拷贝构造。 */
    private static <T> T copyInfo(T raw, ApplicationInfo ai) {
        try {
            @SuppressWarnings("unchecked")
            Class<T> clazz = (Class<T>) raw.getClass();
            java.lang.reflect.Constructor<T> ctor =
                    clazz.getDeclaredConstructor(clazz);
            ctor.setAccessible(true);
            T copy = ctor.newInstance(raw);
            Reflect.set(copy, "applicationInfo", ai);
            return copy;
        } catch (Throwable t) {
            Log.w(TAG, "component copy failed, use raw info", t);
            Reflect.set(raw, "applicationInfo", ai);
            @SuppressWarnings("unchecked")
            T cast = (T) raw;
            return cast;
        }
    }

    private static void copyMetaData(Object component, ComponentInfo info) {
        Object meta = Reflect.get(component, "metaData");
        if (meta instanceof Bundle) {
            info.metaData = (Bundle) meta;
        }
    }
}
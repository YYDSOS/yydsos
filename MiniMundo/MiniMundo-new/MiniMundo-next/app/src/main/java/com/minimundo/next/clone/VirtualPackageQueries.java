package com.minimundo.next.clone;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Local PMS implementation for the current uninstalled target, without app-specific rules. */
public final class VirtualPackageQueries {
    public static final class Result {
        public final boolean handled;
        public final Object value;
        Result(boolean handled, Object value) {
            this.handled = handled;
            this.value = value;
        }
    }

    private static final Result UNHANDLED = new Result(false, null);

    private VirtualPackageQueries() {
    }

    public static Result query(Method method, Object[] args) throws Exception {
        Context host = com.minimundo.next.core.Engine.context();
        String target = CloneConfig.target();
        String name = method.getName();
        if (host == null || target == null || !CloneConfig.enabled()
                || !new VirtualPackageStore(host).isVirtual(target)
                || !isTargetMethod(host, name, args, target)) return UNHANDLED;
        VirtualPackageParser.VirtualManifest manifest =
                VirtualComponentResolver.load(new VirtualPackageStore(host), target);
        if (manifest == null) return UNHANDLED;
        Object value = invoke(name, args, manifest);
        if (value instanceof List && !List.class.isAssignableFrom(method.getReturnType())) {
            value = method.getReturnType().getConstructor(List.class).newInstance(value);
        }
        return new Result(true, value);
    }

    private static Object invoke(String method, Object[] args,
            VirtualPackageParser.VirtualManifest manifest) {
        int flags = intArgument(args, 1, 0);
        if (method.startsWith("getApplicationInfo")) return manifest.applicationInfo;
        if (method.startsWith("getPackageInfo")) return packageInfo(manifest, flags);
        ComponentName component = component(args);
        String name = component != null ? component.getClassName() : null;
        if (method.startsWith("getActivityInfo")) return manifest.activityMap.get(name);
        if (method.startsWith("getServiceInfo")) return manifest.serviceMap.get(name);
        if (method.startsWith("getReceiverInfo")) return manifest.receiverMap.get(name);
        if (method.startsWith("getProviderInfo")) return manifest.providerMap.get(name);
        Intent intent = intent(args);
        if (method.startsWith("queryIntentActivities")) return queryActivities(manifest, intent);
        if (method.startsWith("resolveActivity")) return preferredActivity(intent, queryActivities(manifest, intent));
        if (method.startsWith("queryIntentServices")) return queryServices(manifest, intent);
        if (method.startsWith("queryBroadcastReceivers")) {
            return queryComponents(manifest.receiverMap, manifest.receiverFilters, intent);
        }
        if (method.startsWith("queryContentProviders")) {
            String process = args != null && args.length > 0 && args[0] instanceof String
                    ? (String) args[0] : null;
            ArrayList<ProviderInfo> result = new ArrayList<>();
            for (ProviderInfo info : manifest.providers) {
                if (process == null || process.equals(info.processName)) result.add(info);
            }
            return result;
        }
        if (method.startsWith("resolveContentProvider")) {
            String authority = args != null && args.length > 0 && args[0] instanceof String
                    ? (String) args[0] : null;
            for (ProviderInfo info : manifest.providers) if (hasAuthority(info, authority)) return info;
            return null;
        }
        if (method.startsWith("checkPermission")) {
            String permission = args != null && args.length > 0 && args[0] instanceof String
                    ? (String) args[0] : null;
            return permission != null && manifest.requestedPermissions.contains(permission)
                    ? PackageManager.PERMISSION_GRANTED : PackageManager.PERMISSION_DENIED;
        }
        return null;
    }

    private static boolean isTargetMethod(Context host, String method, Object[] args, String target) {
        if (method.startsWith("getPackageInfo") || method.startsWith("getApplicationInfo")) {
            return args != null && args.length > 0 && target.equals(args[0]);
        }
        if (method.startsWith("getActivityInfo") || method.startsWith("getServiceInfo")
                || method.startsWith("getReceiverInfo") || method.startsWith("getProviderInfo")) {
            ComponentName component = component(args);
            return component != null && target.equals(component.getPackageName());
        }
        if (method.startsWith("queryIntentActivities") || method.startsWith("resolveActivity")
                || method.startsWith("queryIntentServices") || method.startsWith("queryBroadcastReceivers")) {
            Intent intent = intent(args);
            return intent != null && (intent.getComponent() != null
                    ? target.equals(intent.getComponent().getPackageName()) : target.equals(intent.getPackage()));
        }
        if (method.startsWith("queryContentProviders")) {
            String process = args != null && args.length > 0 && args[0] instanceof String
                    ? (String) args[0] : null;
            return process == null || process.equals(target);
        }
        if (method.startsWith("resolveContentProvider")) {
            VirtualPackageParser.VirtualManifest manifest =
                    VirtualComponentResolver.load(new VirtualPackageStore(host), target);
            String authority = args != null && args.length > 0 && args[0] instanceof String
                    ? (String) args[0] : null;
            if (manifest != null) {
                for (ProviderInfo info : manifest.providers) if (hasAuthority(info, authority)) return true;
            }
            return false;
        }
        return method.startsWith("checkPermission") && args != null && args.length > 1
                && target.equals(args[1]);
    }

    private static PackageInfo packageInfo(VirtualPackageParser.VirtualManifest manifest, int flags) {
        PackageInfo info = new PackageInfo();
        info.packageName = manifest.packageName;
        info.versionName = manifest.versionName;
        info.versionCode = (int) manifest.versionCode;
        if (android.os.Build.VERSION.SDK_INT >= 28) info.setLongVersionCode(manifest.versionCode);
        info.applicationInfo = manifest.applicationInfo;
        info.activities = array(manifest.activities, ActivityInfo.class, flags, PackageManager.GET_ACTIVITIES);
        info.services = array(manifest.services, ServiceInfo.class, flags, PackageManager.GET_SERVICES);
        info.providers = array(manifest.providers, ProviderInfo.class, flags, PackageManager.GET_PROVIDERS);
        info.receivers = array(manifest.receivers, ActivityInfo.class, flags, PackageManager.GET_RECEIVERS);
        if ((flags & PackageManager.GET_PERMISSIONS) != 0) {
            info.requestedPermissions = manifest.requestedPermissions.toArray(new String[0]);
        }
        if ((flags & PackageManager.GET_SIGNATURES) != 0) info.signatures = manifest.signatures;
        if (android.os.Build.VERSION.SDK_INT >= 28 && manifest.signingDetails != null) {
            try {
                Class<?> details = Class.forName("android.content.pm.SigningDetails");
                Object signing = android.content.pm.SigningInfo.class
                        .getConstructor(details).newInstance(manifest.signingDetails);
                Reflect.set(info, "signingInfo", signing);
            } catch (Throwable t) {
                android.util.Log.w("MiniMundo", "virtual signingInfo unavailable", t);
            }
        }
        return info;
    }

    @SuppressWarnings("unchecked")
    private static <T> T[] array(List<T> source, Class<?> type, int flags, int wanted) {
        if ((flags & wanted) == 0) return null;
        return source.toArray((T[]) java.lang.reflect.Array.newInstance(type, source.size()));
    }

    private static List<ResolveInfo> queryActivities(VirtualPackageParser.VirtualManifest manifest,
            Intent intent) {
        return queryComponents(manifest.activityMap, manifest.activityFilters, intent);
    }

    private static List<ResolveInfo> queryComponents(Map<String, ActivityInfo> components,
            Map<String, List<IntentFilter>> filters, Intent intent) {
        ArrayList<ResolveInfo> result = new ArrayList<>();
        if (intent == null) return result;
        for (ActivityInfo info : components.values()) {
            if (intent.getComponent() != null && !intent.getComponent().getClassName().equals(info.name)) continue;
            if (intent.getAction() != null || intent.getData() != null || intent.getType() != null
                    || intent.getCategories() != null) {
                List<IntentFilter> declared = filters.get(info.name);
                if (declared == null) continue;
                for (IntentFilter filter : declared) {
                    if (matches(filter, intent)) {
                        ResolveInfo match = resolve(info, filter);
                        if (!contains(result, match)) result.add(match);
                    }
                }
            } else {
                ResolveInfo match = resolve(info, null);
                if (!contains(result, match)) result.add(match);
            }
        }
        return result;
    }

    private static List<ResolveInfo> queryServices(VirtualPackageParser.VirtualManifest manifest,
            Intent intent) {
        ArrayList<ResolveInfo> result = new ArrayList<>();
        if (intent == null) return result;
        for (ServiceInfo info : manifest.services) {
            if (intent.getComponent() == null
                    || intent.getComponent().getClassName().equals(info.name)) {
                ResolveInfo match = new ResolveInfo();
                match.serviceInfo = info;
                result.add(match);
            }
        }
        return result;
    }

    private static ResolveInfo resolve(ActivityInfo info, IntentFilter filter) {
        ResolveInfo result = new ResolveInfo();
        result.activityInfo = info;
        result.filter = filter;
        result.priority = filter != null ? filter.getPriority() : 0;
        return result;
    }

    private static ResolveInfo preferredActivity(Intent intent, List<ResolveInfo> matches) {
        if (matches.isEmpty()) return null;
        if (intent != null && intent.getComponent() != null) return matches.get(0);
        for (ResolveInfo match : matches) {
            if (match.filter != null && match.filter.hasCategory(Intent.CATEGORY_DEFAULT)) return match;
        }
        return matches.size() == 1 ? matches.get(0) : null;
    }

    private static boolean matches(IntentFilter filter, Intent intent) {
        String type = intent.resolveTypeIfNeeded(com.minimundo.next.core.Engine.context().getContentResolver());
        return filter.match(intent.getAction(), type, intent.getScheme(), intent.getData(),
                intent.getCategories(), "MiniMundo") >= 0;
    }

    private static boolean hasAuthority(ProviderInfo info, String authority) {
        if (info.authority == null || authority == null) return false;
        for (String value : info.authority.split(";")) if (authority.equals(value.trim())) return true;
        return false;
    }

    private static boolean contains(List<ResolveInfo> values, ResolveInfo candidate) {
        String name = candidate.activityInfo.name;
        for (ResolveInfo value : values) if (name.equals(value.activityInfo.name)) return true;
        return false;
    }

    private static Intent intent(Object[] args) {
        if (args == null) return null;
        for (Object arg : args) if (arg instanceof Intent) return (Intent) arg;
        return null;
    }

    private static ComponentName component(Object[] args) {
        return args != null && args.length > 0 && args[0] instanceof ComponentName
                ? (ComponentName) args[0] : null;
    }

    private static int intArgument(Object[] args, int index, int fallback) {
        return args != null && args.length > index && args[index] instanceof Number
                ? ((Number) args[index]).intValue() : fallback;
    }
}

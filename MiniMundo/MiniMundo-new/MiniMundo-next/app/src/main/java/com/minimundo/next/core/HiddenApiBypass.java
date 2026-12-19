package com.minimundo.next.core;

import android.os.Build;
import android.util.Log;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import sun.misc.Unsafe;

/**
 * Hidden API 全量豁免 + 隐藏成员访问工具（LSP AndroidHiddenApiBypass 移植版）。
 *
 * <p>与旧的 {@link HiddenApiGate}（指针漫步直读 {@code Method.artMethod}）相比，
 * 本版改用 LSP 方案：经 {@link MethodHandle} 的 {@code artFieldOrMethod} 偏移
 * 读取真实 ArtMethod/ArtField 指针，再用 {@code NeverCall.a/b} 相邻方法指针差
 * 测 ArtMethod 步长，用 {@code NeverCall.i/j} 相邻字段指针差测 ArtField 步长，
 * 从而把 {@link HiddenApiBypassHelper.InvokeStub} 桩方法的 artMethod 指针改写到
 * 目标类的任意隐藏方法上发起调用。{@code MethodHandle.artFieldOrMethod} 与
 * {@code VMRuntime} 在 Android 10+ 是稳定 API，不依赖 ART 内部结构解析，
 * 跨版本比"指针漫步"更稳，这也是 LSP 选此方案的原因。</p>
 *
 * <p>移植取舍：去掉 gradle 依赖注入（无 {@code BuildConfig}、
 * 无 {@code androidx.annotation}、无 {@code stub.*} 包），字段布局镜像
 * 复用 {@link HiddenApiBypassHelper}，{@code dalvik.system.VMRuntime} 与
 * {@link Unsafe} 走 android-all.jar / unsafe-stub.jar 真实符号。
 * 字段 handle 在 Android 10+ 不被 {@code MethodHandle} 支持时（SDK>=37
 * 或检测失败），退化为"安全降级"——不做 clone-class 字段读取，
 * 与既有 blockade 兜底哲学一致。</p>
 */
public final class HiddenApiBypass {

    private static final String TAG = "HiddenApiBypass";
    private static Unsafe unsafe;
    private static long methodOffset;
    private static long classOffset;
    private static long artOffset;
    private static long methodsOffset;
    private static long iFieldOffset;
    private static long sFieldOffset;
    private static long artMethodSize;
    private static long artMethodBias;
    private static long artFieldSize;
    private static long artFieldBias;
    private static boolean instanceFieldHandleSupported;
    private static boolean staticFieldHandleSupported;
    /**
     * 静态块初始化失败标记。步长校验抛的是 IllegalStateException
     * （RuntimeException），原先直接炸穿类加载、EngineApp 无兜底；改为
     * 吞掉并置位，{@link #setHiddenApiExemptions} 据此返回 false，引导层
     * 落到 HiddenApiGate。
     */
    private static volatile boolean initFailed;
    private static final Map<String, ClassLoader> fieldClassLoaders = new HashMap<>();
    private static volatile long fieldDeclaringClassOffset = -1;
    private static volatile long fieldTypeOffset = -1;

    private HiddenApiBypass() {
    }

    static {
        try {
            //noinspection JavaReflectionMemberAccess DiscouragedPrivateApi
            unsafe = (Unsafe) Unsafe.class.getDeclaredMethod("getUnsafe").invoke(null);
            assert unsafe != null;
            long[] data = HiddenApiBypassHelper.getCachedOffsetData();
            if (data == null) {
                data = readOffsetData(
                        HiddenApiBypassHelper.Executable.class,
                        HiddenApiBypassHelper.MethodHandle.class,
                        HiddenApiBypassHelper.Class.class);
                HiddenApiBypassHelper.setCachedOffsetData(data);
            }
            methodOffset = data[0];
            classOffset = data[1];
            artOffset = data[2];
            methodsOffset = data[3];
            iFieldOffset = data[4];
            sFieldOffset = data[5];
            long[] rtData = readOffsetDataRT(artOffset, methodsOffset, iFieldOffset);
            artMethodSize = rtData[0];
            artMethodBias = rtData[1];
            artFieldSize = rtData[2];
            artFieldBias = rtData[3];
            instanceFieldHandleSupported = Build.VERSION.SDK_INT < 37
                    && isFieldHandleSupported("i", "j");
            staticFieldHandleSupported = Build.VERSION.SDK_INT < 37
                    && isFieldHandleSupported("s", "t");
            Log.i(TAG, "init ok: stride=" + artMethodSize + " methodBias="
                    + artMethodBias + " fieldStride=" + artFieldSize + " fieldBias="
                    + artFieldBias + " iFieldHandle=" + instanceFieldHandleSupported
                    + " sFieldHandle=" + staticFieldHandleSupported);
        } catch (Throwable e) {
            // 吞掉所有初始化异常（含 readOffsetDataRT 的 IllegalStateException）：
            // 异常外抛会让 EngineApp.attachBaseContext 直接中断，HiddenApiGate
            // 兜底永远走不到。置 initFailed 让 setFullExemptions 返回 false。
            Log.e(TAG, "Initialize error", e);
            initFailed = true;
        }
    }

    private static long[] readOffsetData(Class<?> executableClass,
                                         Class<?> methodHandleClass,
                                         Class<?> classClass)
            throws ReflectiveOperationException {
        long methodOffset = unsafe.objectFieldOffset(
                executableClass.getDeclaredField("artMethod"));
        long classOffset = unsafe.objectFieldOffset(
                executableClass.getDeclaredField("declaringClass"));
        long artOffset = unsafe.objectFieldOffset(
                methodHandleClass.getDeclaredField("artFieldOrMethod"));
        long methodsOffset = unsafe.objectFieldOffset(
                classClass.getDeclaredField("methods"));
        long iFieldOffset;
        long sFieldOffset;
        try {
            iFieldOffset = unsafe.objectFieldOffset(
                    classClass.getDeclaredField("fields"));
            sFieldOffset = iFieldOffset;
        } catch (NoSuchFieldException e) {
            iFieldOffset = unsafe.objectFieldOffset(
                    classClass.getDeclaredField("iFields"));
            sFieldOffset = unsafe.objectFieldOffset(
                    classClass.getDeclaredField("sFields"));
            if (isMergedFields(iFieldOffset)) {
                sFieldOffset = iFieldOffset;
            }
        }
        return new long[]{
                methodOffset,
                classOffset,
                artOffset,
                methodsOffset,
                iFieldOffset,
                sFieldOffset,
        };
    }

    private static long[] readOffsetDataRT(long artOffset, long methodsOffset,
                                           long iFieldOffset)
            throws ReflectiveOperationException {
        // ArtMethod 步长取自相邻空方法的指针差。dex 重排/布局异常会让单一
        // a/b 对不相邻（差值离谱），按 a:b、b:c、c:d 逐对尝试，只采信落在
        // 典型跨度的结果（各家 ART 上 ArtMethod 为 24~72 字节）。
        String[] names = {"a", "b", "c", "d"};
        long methodSize = 0;
        long methodAddrA = 0;
        for (int i = 0; i + 1 < names.length; i++) {
            Method mA = HiddenApiBypassHelper.NeverCall.class.getDeclaredMethod(names[i]);
            Method mB = HiddenApiBypassHelper.NeverCall.class.getDeclaredMethod(names[i + 1]);
            mA.setAccessible(true);
            mB.setAccessible(true);
            MethodHandle mhA = MethodHandles.lookup().unreflect(mA);
            MethodHandle mhB = MethodHandles.lookup().unreflect(mB);
            long aAddr = unsafe.getLong(mhA, artOffset);
            long bAddr = unsafe.getLong(mhB, artOffset);
            long diff = bAddr - aAddr;
            Log.i(TAG, "stride pair " + names[i] + ":" + names[i + 1] + " -> " + diff);
            if (diff > 16 && diff < 128) {
                methodSize = diff;
                methodAddrA = aAddr;
                break;
            }
        }
        if (methodSize <= 0) {
            throw new IllegalStateException("all ArtMethod pairs failed");
        }
        long aMethods = unsafe.getLong(HiddenApiBypassHelper.NeverCall.class,
                methodsOffset);
        long methodBias = methodAddrA - aMethods - methodSize;

        Field fI = HiddenApiBypassHelper.NeverCall.class.getDeclaredField("i");
        Field fJ = HiddenApiBypassHelper.NeverCall.class.getDeclaredField("j");
        fI.setAccessible(true);
        fJ.setAccessible(true);
        MethodHandle mhI = MethodHandles.lookup().unreflectGetter(fI);
        MethodHandle mhJ = MethodHandles.lookup().unreflectGetter(fJ);
        long iAddr = unsafe.getLong(mhI, artOffset);
        long jAddr = unsafe.getLong(mhJ, artOffset);
        long iFields = unsafe.getLong(HiddenApiBypassHelper.NeverCall.class,
                iFieldOffset);
        long fieldSize = jAddr - iAddr;
        if (fieldSize <= 0) {
            throw new IllegalStateException("bad ArtField stride: " + fieldSize);
        }
        long fieldBias = iAddr - iFields;

        return new long[]{
                methodSize,
                methodBias,
                fieldSize,
                fieldBias,
        };
    }

    private static boolean isFieldHandleSupported(String sourceName, String targetName) {
        try {
            Field source = HiddenApiBypassHelper.NeverCall.class
                    .getDeclaredField(sourceName);
            Field target = HiddenApiBypassHelper.NeverCall.class
                    .getDeclaredField(targetName);
            source.setAccessible(true);
            target.setAccessible(true);
            MethodHandle handle = MethodHandles.lookup().unreflectGetter(source);
            MethodHandle targetHandle = MethodHandles.lookup().unreflectGetter(target);
            long sourceArtField = unsafe.getLong(handle, artOffset);
            long targetArtField = unsafe.getLong(targetHandle, artOffset);
            try {
                unsafe.putLong(handle, artOffset, targetArtField);
                Field reflected = MethodHandles.reflectAs(Field.class, handle);
                return reflected.getDeclaringClass()
                        == HiddenApiBypassHelper.NeverCall.class
                        && targetName.equals(reflected.getName());
            } finally {
                unsafe.putLong(handle, artOffset, sourceArtField);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, "MethodHandle field check failed", e);
            return false;
        }
    }

    private static ClassLoader getFieldClassLoader(String path) {
        synchronized (fieldClassLoaders) {
            ClassLoader classLoader = fieldClassLoaders.get(path);
            if (classLoader == null) {
                classLoader = new CoreOjClassLoader(path,
                        HiddenApiBypass.class.getClassLoader());
                fieldClassLoaders.put(path, classLoader);
            }
            return classLoader;
        }
    }

    private static void ensureFieldOffsets() throws ReflectiveOperationException {
        if (fieldDeclaringClassOffset >= 0) {
            return;
        }
        synchronized (HiddenApiBypass.class) {
            if (fieldDeclaringClassOffset >= 0) {
                return;
            }
            ClassLoader bootClassloader = new CoreOjClassLoader();
            Class<?> fieldClass = bootClassloader.loadClass(Field.class.getName());
            long declaringClassOffset = unsafe.objectFieldOffset(
                    fieldClass.getDeclaredField("declaringClass"));
            long typeOffset = unsafe.objectFieldOffset(fieldClass.getDeclaredField("type"));
            fieldTypeOffset = typeOffset;
            fieldDeclaringClassOffset = declaringClassOffset;
        }
    }

    private static boolean isMergedFields(long fieldOffset) {
        long fields = unsafe.getLong(HiddenApiBypassHelper.NeverCall.class, fieldOffset);
        return fields != 0 && unsafe.getInt(fields) == 4;
    }

    /**
     * 用 {@link HiddenApiBypassHelper.InvokeStub} 桩方法改 artMethod 指针，
     * 等价调用目标类的受限构造器。
     */
    public static Object newInstance(Class<?> clazz, Object... initargs)
            throws NoSuchMethodException, IllegalAccessException,
            java.lang.reflect.InvocationTargetException, InstantiationException {
        Method stub = HiddenApiBypassHelper.InvokeStub.class
                .getDeclaredMethod("invoke", Object[].class);
        Constructor<?> ctor = HiddenApiBypassHelper.InvokeStub.class
                .getDeclaredConstructor(Object[].class);
        ctor.setAccessible(true);
        long methods = unsafe.getLong(clazz, methodsOffset);
        if (methods == 0) {
            throw new NoSuchMethodException("Cannot find matching constructor");
        }
        int numMethods = unsafe.getInt(methods);
        for (int i = 0; i < numMethods; i++) {
            long m = methods + i * artMethodSize + artMethodBias;
            unsafe.putLong(stub, methodOffset, m);
            if ("<init>".equals(stub.getName())) {
                unsafe.putLong(ctor, methodOffset, m);
                unsafe.putObject(ctor, classOffset, clazz);
                Class<?>[] params = ctor.getParameterTypes();
                if (HiddenApiBypassHelper.checkArgsForInvokeMethod(params, initargs)) {
                    return ctor.newInstance(initargs);
                }
            }
        }
        throw new NoSuchMethodException("Cannot find matching constructor");
    }

    /**
     * 调目标类的受限方法（{@code thiz} 静态方法传 null）。
     */
    public static Object invoke(Class<?> clazz, Object thiz, String methodName,
                                Object... args)
            throws NoSuchMethodException,
            java.lang.reflect.InvocationTargetException,
            IllegalAccessException {
        if (thiz != null && !clazz.isInstance(thiz)) {
            throw new IllegalArgumentException(
                    "this object is not an instance of the given class");
        }
        Method stub = HiddenApiBypassHelper.InvokeStub.class
                .getDeclaredMethod("invoke", Object[].class);
        stub.setAccessible(true);
        long methods = unsafe.getLong(clazz, methodsOffset);
        if (methods == 0) {
            throw new NoSuchMethodException("Cannot find matching method");
        }
        int numMethods = unsafe.getInt(methods);
        for (int i = 0; i < numMethods; i++) {
            long m = methods + i * artMethodSize + artMethodBias;
            unsafe.putLong(stub, methodOffset, m);
            if (methodName.equals(stub.getName())) {
                Class<?>[] params = stub.getParameterTypes();
                if (HiddenApiBypassHelper.checkArgsForInvokeMethod(params, args)) {
                    return stub.invoke(thiz, args);
                }
            }
        }
        throw new NoSuchMethodException("Cannot find matching method");
    }

    /** 取目标类全部已声明方法（含受限），返回可迭代列表。 */
    public static List<Executable> getDeclaredMethods(Class<?> clazz) {
        if (clazz.isPrimitive() || clazz.isArray()) {
            return new ArrayList<>(0);
        }
        MethodHandle mh;
        try {
            Method mA = HiddenApiBypassHelper.NeverCall.class.getDeclaredMethod("a");
            mA.setAccessible(true);
            mh = MethodHandles.lookup().unreflect(mA);
        } catch (NoSuchMethodException | IllegalAccessException e) {
            return new ArrayList<>(0);
        }
        long methods = unsafe.getLong(clazz, methodsOffset);
        if (methods == 0) {
            return new ArrayList<>(0);
        }
        int numMethods = unsafe.getInt(methods);
        List<Executable> list = new ArrayList<>(numMethods);
        for (int i = 0; i < numMethods; i++) {
            long m = methods + i * artMethodSize + artMethodBias;
            unsafe.putLong(mh, artOffset, m);
            Executable member;
            try {
                member = MethodHandles.reflectAs(Executable.class, mh);
            } catch (RuntimeException e) {
                continue;
            }
            if (member == null) {
                continue;
            }
            list.add(member);
        }
        return list;
    }

    public static Method getDeclaredMethod(Class<?> clazz, String methodName,
                                           Class<?>... parameterTypes)
            throws NoSuchMethodException {
        List<Executable> methods = getDeclaredMethods(clazz);
        allMethods:
        for (Executable method : methods) {
            if (!method.getName().equals(methodName)) {
                continue;
            }
            if (!(method instanceof Method)) {
                continue;
            }
            Class<?>[] expectedTypes = method.getParameterTypes();
            if (expectedTypes.length != parameterTypes.length) {
                continue;
            }
            for (int i = 0; i < parameterTypes.length; ++i) {
                if (parameterTypes[i] != expectedTypes[i]) {
                    continue allMethods;
                }
            }
            return (Method) method;
        }
        throw new NoSuchMethodException("Cannot find matching method");
    }

    public static Constructor<?> getDeclaredConstructor(Class<?> clazz,
                                                         Class<?>... parameterTypes)
            throws NoSuchMethodException {
        List<Executable> methods = getDeclaredMethods(clazz);
        allMethods:
        for (Executable method : methods) {
            if (!(method instanceof Constructor)) {
                continue;
            }
            Class<?>[] expectedTypes = method.getParameterTypes();
            if (expectedTypes.length != parameterTypes.length) {
                continue;
            }
            for (int i = 0; i < parameterTypes.length; ++i) {
                if (parameterTypes[i] != expectedTypes[i]) {
                    continue allMethods;
                }
            }
            return (Constructor<?>) method;
        }
        throw new NoSuchMethodException("Cannot find matching constructor");
    }

    public static List<Field> getInstanceFields(Class<?> clazz) {
        if (clazz.isPrimitive() || clazz.isArray()) {
            return new ArrayList<>(0);
        }
        if (instanceFieldHandleSupported) {
            return getFieldsFromMethodHandle(clazz, false);
        }
        return getFieldsFromClassLoader(clazz, false);
    }

    public static List<Field> getStaticFields(Class<?> clazz) {
        if (clazz.isPrimitive() || clazz.isArray()) {
            return new ArrayList<>(0);
        }
        if (staticFieldHandleSupported) {
            return getFieldsFromMethodHandle(clazz, true);
        }
        return getFieldsFromClassLoader(clazz, true);
    }

    private static List<Field> getFieldsFromMethodHandle(Class<?> clazz,
                                                         boolean wantStatic) {
        MethodHandle mh;
        try {
            Field stub = HiddenApiBypassHelper.NeverCall.class
                    .getDeclaredField(wantStatic ? "s" : "i");
            stub.setAccessible(true);
            mh = MethodHandles.lookup().unreflectGetter(stub);
        } catch (IllegalAccessException | NoSuchFieldException e) {
            return new ArrayList<>(0);
        }
        long fields = unsafe.getLong(clazz,
                wantStatic ? sFieldOffset : iFieldOffset);
        if (fields == 0) {
            return new ArrayList<>(0);
        }
        int numFields = unsafe.getInt(fields);
        List<Field> list = new ArrayList<>(numFields);
        for (int i = 0; i < numFields; i++) {
            long field = fields + i * artFieldSize + artFieldBias;
            unsafe.putLong(mh, artOffset, field);
            Field member;
            try {
                member = MethodHandles.reflectAs(Field.class, mh);
            } catch (RuntimeException e) {
                continue;
            }
            if (member == null) {
                continue;
            }
            if (Modifier.isStatic(member.getModifiers()) == wantStatic) {
                list.add(member);
            }
        }
        return list;
    }

    private static List<Field> getFieldsFromClassLoader(Class<?> clazz,
                                                        boolean wantStatic) {
        try {
            ensureFieldOffsets();
            Class<?> clonedClass = loadCloneClass(clazz);
            Field[] fields = clonedClass.getDeclaredFields();
            List<Field> list = new ArrayList<>(fields.length);
            for (Field field : fields) {
                unsafe.putObject(field, fieldDeclaringClassOffset, clazz);
                if (unsafe.getObject(field, fieldTypeOffset) == clonedClass) {
                    unsafe.putObject(field, fieldTypeOffset, clazz);
                }
                if (Modifier.isStatic(field.getModifiers()) == wantStatic) {
                    list.add(field);
                }
            }
            return list;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, "Failed to materialize fields with classloader", e);
            return new ArrayList<>(0);
        }
    }

    private static Class<?> loadCloneClass(Class<?> clazz)
            throws ClassNotFoundException {
        String className = clazz.getName();
        for (String path : getFieldClassLoaderPaths()) {
            try {
                Class<?> clonedClass = getFieldClassLoader(path).loadClass(className);
                if (clonedClass != clazz) {
                    return clonedClass;
                }
            } catch (ClassNotFoundException ignored) {
            }
        }
        throw new ClassNotFoundException(className);
    }

    private static List<String> getFieldClassLoaderPaths() {
        String bootClassPath = CoreOjClassLoader.getBootClassPath();
        ArrayList<String> paths = new ArrayList<>();
        addFieldClassLoaderPath(paths, bootClassPath,
                "/system/framework/framework.jar");
        for (String path : bootClassPath.split(":")) {
            addFieldClassLoaderPath(paths, bootClassPath, path);
        }
        return paths;
    }

    private static void addFieldClassLoaderPath(ArrayList<String> paths,
                                                String bootClassPath, String path) {
        if (path.isEmpty() || paths.contains(path)) {
            return;
        }
        if (bootClassPath.equals(path)
                || bootClassPath.startsWith(path + ":")
                || bootClassPath.endsWith(":" + path)
                || bootClassPath.contains(":" + path + ":")) {
            paths.add(path);
        }
    }

    /** 全量豁免：等价 LSP 的 {@code setHiddenApiExemptions("")}。 */
    public static boolean setFullExemptions() {
        return setHiddenApiExemptions("L");
    }

    /** 设置豁免前缀列表（替换式）。 */
    public static boolean setHiddenApiExemptions(String... signaturePrefixes) {
        if (initFailed) {
            Log.w(TAG, "init failed, exemptions unavailable");
            return false;
        }
        try {
            Class<?> vmRuntime = Class.forName("dalvik.system.VMRuntime");
            Object runtime = invoke(vmRuntime, null, "getRuntime");
            invoke(vmRuntime, runtime, "setHiddenApiExemptions",
                    (Object) signaturePrefixes);
            return true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "setHiddenApiExemptions", e);
            return false;
        }
    }

    /** 追加豁免前缀（基于既有累加集合）。 */
    public static boolean addHiddenApiExemptions(String... signaturePrefixes) {
        HiddenApiBypassHelper.addExemptions(signaturePrefixes);
        String[] strings = HiddenApiBypassHelper.exemptionsArray();
        return setHiddenApiExemptions(strings);
    }

    /** 清空豁免前缀（注：已被豁免的 API 运行时缓存不会恢复限制）。 */
    public static boolean clearHiddenApiExemptions() {
        HiddenApiBypassHelper.clearExemptions();
        return setHiddenApiExemptions();
    }
}

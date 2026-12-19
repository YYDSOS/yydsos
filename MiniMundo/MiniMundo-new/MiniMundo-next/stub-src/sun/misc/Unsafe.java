package sun.misc;

import java.lang.reflect.Field;

/**
 * 编译期桩：Android SDK 的 android.jar 不含 sun.misc.Unsafe（隐藏 API），
 * 但它在设备 boot classpath 上真实存在。本桩仅用于通过 javac 编译，
 * 经 compileOnly 引入、不打包进 APK；运行期解析到框架的真身。
 * 方法签名必须与 ART 真实 Unsafe 完全一致。
 */
public final class Unsafe {

    private Unsafe() {
    }

    public static Unsafe getUnsafe() {
        return null;
    }

    public long objectFieldOffset(Field f) {
        return 0L;
    }

    public long getLong(Object o, long offset) {
        return 0L;
    }

    public int getInt(Object o, long offset) {
        return 0;
    }

    public int getInt(long address) {
        return 0;
    }

    public void putLong(Object o, long offset, long x) {
    }

    public Object getObject(Object o, long offset) {
        return null;
    }

    public void putObject(Object o, long offset, Object x) {
    }

    public Object allocateInstance(Class<?> cls) throws InstantiationException {
        throw new InstantiationException("stub");
    }
}

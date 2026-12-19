package android.util;

/**
 * 单测桩：{@code SuperNotCalledException} 是框架隐藏异常。LifecycleGuard
 * 按类名判断，因此这里提供同名类即可覆盖判断逻辑。
 */
public class SuperNotCalledException extends RuntimeException {
    public SuperNotCalledException(String message) {
        super(message);
    }
}

package android.app;

/**
 * 单测桩：{@code RemoteServiceException} 是框架隐藏异常，公开 android.jar 里
 * 不存在。测试只需要一个同名的 RuntimeException 实例来模拟 startForeground
 * 失败，因此用本地同名类替代，不依赖隐藏 API。
 */
public class RemoteServiceException extends RuntimeException {
    public RemoteServiceException(String message) {
        super(message);
    }

    public RemoteServiceException(String message, Throwable cause) {
        super(message, cause);
    }
}

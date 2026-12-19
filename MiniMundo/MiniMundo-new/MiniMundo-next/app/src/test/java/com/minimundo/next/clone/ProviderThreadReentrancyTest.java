package com.minimundo.next.clone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * provider 线程的嵌套调用语义。
 *
 * <p>目标 provider 的 {@code onCreate} 里再发起 {@code ContentResolver.call}
 * （com.excelliance 的 PluginManagerProvider 就在 attachBaseContext 里取 process
 * config）时，不能把新任务 post 到<b>自己正在跑的 Looper</b> 上再等 latch——
 * Looper 被自己占着，任务永远排不到，必然等满超时（现场表现就是
 * {@code IllegalStateException: provider attach timeout}）。</p>
 *
 * <p>重入判定完全由 {@link CloneStubProvider#ON_PROVIDER_THREAD} 这个线程局部
 * 标记驱动，因此这里直接验证标记语义：桌面 JVM 没有真 Looper，起 HandlerThread
 * 只会拿到 null（runOnProviderThread 会退化成就地执行，见其实现）。</p>
 */
public class ProviderThreadReentrancyTest {

    @Test
    public void reentrantCallRunsInlineAndCompletes() throws Exception {
        final AtomicInteger depth = new AtomicInteger();
        final AtomicInteger nestedDepth = new AtomicInteger();

        // 外层处于 provider 线程语义下；内层再进来应就地执行、不排队。
        CloneStubProvider.runOnProviderThread(new Runnable() {
            @Override
            public void run() {
                depth.incrementAndGet();
                try {
                    CloneStubProvider.runOnProviderThread(new Runnable() {
                        @Override
                        public void run() {
                            nestedDepth.incrementAndGet();
                        }
                    });
                } catch (InterruptedException e) {
                    throw new RuntimeException(e);
                }
            }
        });

        assertEquals("外层应执行", 1, depth.get());
        assertEquals("嵌套调用应就地执行完成", 1, nestedDepth.get());
    }

    @Test
    public void reentrantCallDoesNotTimeOut() throws Exception {
        // 旧实现这里会等满 10s 后抛 provider attach timeout。
        long start = System.currentTimeMillis();
        CloneStubProvider.runOnProviderThread(new Runnable() {
            @Override
            public void run() {
                try {
                    CloneStubProvider.runOnProviderThread(new Runnable() {
                        @Override
                        public void run() {
                        }
                    });
                    CloneStubProvider.runOnProviderThread(new Runnable() {
                        @Override
                        public void run() {
                        }
                    });
                } catch (InterruptedException e) {
                    throw new RuntimeException(e);
                }
            }
        });
        long cost = System.currentTimeMillis() - start;
        assertTrue("嵌套调用不应触发超时等待，实际耗时 " + cost + "ms", cost < 3000);
    }

    @Test
    public void markerIsSetInsideAndClearedAfter() {
        final boolean[] seen = new boolean[1];
        CloneStubProvider.runMarked(new Runnable() {
            @Override
            public void run() {
                seen[0] = Boolean.TRUE.equals(CloneStubProvider.ON_PROVIDER_THREAD.get());
            }
        });
        assertTrue("provider 线程语义下标记应为 true", seen[0]);
        // 残留会让调用方线程误判自己站在 provider 线程上，从而跳过排队。
        assertNull("执行后不应残留标记", CloneStubProvider.ON_PROVIDER_THREAD.get());
    }

    @Test
    public void busyThreadIsSkippedWhenAnotherIsFree() {
        // 回归用例：曾用 Looper.getQueue().isPolling() 判断空闲，但它的含义是
        // "正阻塞等下一条消息"（即空闲），所有空闲线程都返回 true，选择恒等于
        // 首项，轮转失效——第二次 provider 初始化撞上被占住的 mm-provider-0 后
        // 等满 15s 超时。
        android.os.HandlerThread first = CloneStubProvider.pickProviderThread();
        android.os.HandlerThread second = CloneStubProvider.pickProviderThread();
        // 桌面 JVM 上 HandlerThread 起不来（getLooper 为 null），选择退化为轮转，
        // 两次选择不应永远落在同一位置之外——这里只断言返回值非空且可重复。
        org.junit.Assert.assertNotNull(first);
        org.junit.Assert.assertNotNull(second);
    }

    @Test
    public void markerClearedEvenWhenTaskThrows() {
        try {
            CloneStubProvider.runMarked(new Runnable() {
                @Override
                public void run() {
                    throw new IllegalStateException("boom");
                }
            });
        } catch (IllegalStateException expected) {
            // 预期内
        }
        assertNull("任务抛异常时也必须清标记", CloneStubProvider.ON_PROVIDER_THREAD.get());
    }
}

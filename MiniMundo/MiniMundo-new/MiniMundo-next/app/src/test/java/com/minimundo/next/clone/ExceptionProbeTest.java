package com.minimundo.next.clone;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Method;
import org.junit.Test;

/** ExceptionProbe：重放候选过滤与 ViewBinding 工厂识别。 */
public class ExceptionProbeTest {

    @SuppressWarnings("unused")
    static class Sample {
        private void c3() { }
        void s3() { }
        public void pub() { }
        private static void stat() { }
        private void withArg(int a) { }
        private int returnsInt() { return 0; }
        private void onCreate() { }
        private void access$100() { }
        private void lambda$onCreate$0() { }
        public void onFinishInflate() { }
    }

    @SuppressWarnings("unused")
    static class FakeBinding {
        FakeBinding() { }
        public static FakeBinding inflate(android.view.LayoutInflater inflater) {
            return new FakeBinding();
        }
        public static FakeBinding other(int x) {
            return new FakeBinding();
        }
        public static String notFactory() {
            return "";
        }
    }

    @Test
    public void picksPrivateNoArgVoidOnly() throws Exception {
        assertTrue(ExceptionProbe.probeCandidate(Sample.class.getDeclaredMethod("c3")));
        assertTrue(ExceptionProbe.probeCandidate(Sample.class.getDeclaredMethod("s3")));
    }

    @Test
    public void rejectsStaticPublicLifecycleSynthetic() throws Exception {
        assertFalse(ExceptionProbe.probeCandidate(Sample.class.getDeclaredMethod("pub")));
        assertFalse(ExceptionProbe.probeCandidate(Sample.class.getDeclaredMethod("stat")));
        assertFalse(ExceptionProbe.probeCandidate(
                Sample.class.getDeclaredMethod("withArg", int.class)));
        assertFalse(ExceptionProbe.probeCandidate(
                Sample.class.getDeclaredMethod("returnsInt")));
        assertFalse(ExceptionProbe.probeCandidate(
                Sample.class.getDeclaredMethod("onCreate")));
        assertFalse(ExceptionProbe.probeCandidate(
                Sample.class.getDeclaredMethod("access$100")));
        assertFalse(ExceptionProbe.probeCandidate(
                Sample.class.getDeclaredMethod("lambda$onCreate$0")));
        assertFalse(ExceptionProbe.probeCandidate(
                Sample.class.getDeclaredMethod("onFinishInflate")));
    }

    @Test
    public void findsBindingInflaterFactory() {
        Method m = ExceptionProbe.findInflaterFactory(FakeBinding.class);
        assertNotNull(m);
        assertTrue(m.getName().equals("inflate")
                || m.getName().equals("other"));
        assertNull(ExceptionProbe.findInflaterFactory(String.class));
        assertNull(ExceptionProbe.findInflaterFactory(Sample.class));
    }
}

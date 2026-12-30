package com.termux.shared.reflection;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.util.ReflectionHelpers;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, manifest = Config.NONE)
public class ReflectionUtilsTest {
    @Test public void fieldAndMethodResultsDistinguishSuccessNullAndFailure() throws Exception {
        Fixture target = new Fixture();
        var field = ReflectionUtils.invokeField(Fixture.class, "text", target);
        assertTrue(field.success);
        assertEquals("value", field.value);
        assertFalse(ReflectionUtils.invokeField(Fixture.class, "missing", target).success);
        assertTrue(ReflectionUtils.invokeField(Fixture.class, "empty", target).success);

        var method = ReflectionUtils.invokeMethod(Fixture.class.getDeclaredMethod("getText"), target);
        assertTrue(method.success);
        assertEquals("value", method.value);
        var empty = ReflectionUtils.invokeMethod(Fixture.class.getDeclaredMethod("getEmpty"), target);
        assertTrue(empty.success);
        assertNull(empty.value);
        assertFalse(ReflectionUtils.invokeMethod(Fixture.class.getDeclaredMethod("fail"), target).success);
    }

    @Test
    @Config(instrumentedPackages = "org.lsposed.hiddenapibypass", shadows = FailingOnceBypass.class)
    public void rejectedExemptionsRetryAndConcurrentCallersReuseSuccess() throws Exception {
        assertTrue(Modifier.isSynchronized(ReflectionUtils.class
            .getDeclaredMethod("bypassHiddenAPIReflectionRestrictions").getModifiers()));
        assertTrue(Modifier.isVolatile(ReflectionUtils.class
            .getDeclaredField("HIDDEN_API_REFLECTION_RESTRICTIONS_BYPASSED").getModifiers()));
        ReflectionHelpers.setStaticField(ReflectionUtils.class, "HIDDEN_API_REFLECTION_RESTRICTIONS_BYPASSED", false);
        FailingOnceBypass.attempts.set(0);
        try {
            ReflectionUtils.bypassHiddenAPIReflectionRestrictions();
            assertEquals(1, FailingOnceBypass.attempts.get());

            CountDownLatch start = new CountDownLatch(1);
            try (var pool = Executors.newFixedThreadPool(6)) {
                List<Future<?>> callers = new ArrayList<>();
                for (int i = 0; i < 6; i++) {
                    callers.add(pool.submit(() -> {
                        start.await();
                        ReflectionUtils.bypassHiddenAPIReflectionRestrictions();
                        return null;
                    }));
                }
                start.countDown();
                for (Future<?> caller : callers) caller.get(5, TimeUnit.SECONDS);
            }

            ReflectionUtils.bypassHiddenAPIReflectionRestrictions();
            assertEquals(2, FailingOnceBypass.attempts.get());
        } finally {
            ReflectionHelpers.setStaticField(ReflectionUtils.class, "HIDDEN_API_REFLECTION_RESTRICTIONS_BYPASSED", false);
        }
    }

    @Implements(className = "org.lsposed.hiddenapibypass.HiddenApiBypass", isInAndroidSdk = false)
    public static class FailingOnceBypass {
        static final AtomicInteger attempts = new AtomicInteger();

        @Implementation protected static void __staticInitializer__() {}

        @Implementation protected static boolean addHiddenApiExemptions(String... prefixes) {
            return attempts.incrementAndGet() > 1;
        }
    }

    private static class Fixture {
        private final String text = "value";
        private final String empty = null;

        private String getText() { return text; }
        private String getEmpty() { return empty; }
        private String fail() { throw new IllegalStateException("failed lookup"); }
    }
}

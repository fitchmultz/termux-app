package com.termux.shared.errors;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class ErrorTest {
    @Test public void unsetAndNullCausesProduceAnImmutableSnapshot() {
        Error error = new Error("No cause", (Throwable) null);
        assertTrue(error.getThrowablesList().isEmpty());
        Throwable cause = new IllegalArgumentException("Invalid data");
        List<Throwable> input = new ArrayList<>();
        input.add(null);
        input.add(cause);
        error.setStateFailed(104, "Invalid parameter", input);
        List<Throwable> snapshot = error.getThrowablesList();
        input.clear();
        assertEquals(List.of(cause), snapshot);
        assertThrows(UnsupportedOperationException.class, () -> snapshot.add(cause));
        assertTrue(error.getErrorLogString().contains("IllegalArgumentException: Invalid data"));
        error.setStateFailed(105, "Missing type");
        assertTrue(error.getThrowablesList().isEmpty());
        assertFalse(error.getErrorLogString().contains("StackTraces:"));
        assertEquals(List.of(cause), snapshot);

        input.add(cause);
        input.add(null);
        Error constructed = new Error("With cause", input);
        input.clear();
        assertEquals(List.of(cause), constructed.getThrowablesList());
    }

    @Test public void concurrentFailureUpdatesNeverMixTheCodeMessageAndCause() throws Exception {
        Error error = new Error("Alpha", 104, "left-message");
        Throwable rightCause = new IllegalStateException("right-cause");
        rightCause.setStackTrace(new StackTraceElement[0]);
        CyclicBarrier start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var writes = pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                for (int i = 0; i < 3_000; i++) {
                    error.setStateFailed("Beta", 105, "right-message", List.of(rightCause));
                    error.setStateFailed("Alpha", 104, "left-message", null);
                }
                return null;
            });
            var reads = pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                for (int i = 0; i < 3_000; i++) {
                    assertCoherent(error.getErrorLogString(), true);
                    assertCoherent(error.getMinimalErrorLogString(), false);
                    assertCoherent(error.getErrorMarkdownString(), true);
                    assertNotNull(error.getThrowablesList());
                }
                return null;
            });
            writes.get(10, TimeUnit.SECONDS);
            reads.get(10, TimeUnit.SECONDS);
        }
    }

    @Test public void concurrentMessageEditsKeepEveryPrefixAndSuffix() throws Exception {
        Error error = new Error(104, "message");
        try (var pool = Executors.newFixedThreadPool(2)) {
            var prepend = pool.submit(() -> {
                for (int i = 0; i < 300; i++) error.prependMessage("<");
            });
            var append = pool.submit(() -> {
                for (int i = 0; i < 300; i++) error.appendMessage(">");
            });
            prepend.get(10, TimeUnit.SECONDS);
            append.get(10, TimeUnit.SECONDS);
        }
        assertEquals("<".repeat(300) + "message" + ">".repeat(300), error.getMessage());
    }

    @Test public void errnoAssignmentsAreDistinctAndRegistrationsSurviveConcurrentGrowth() throws Exception {
        assertSame(FunctionErrno.ERRNO_INVALID_PARAMETER, Errno.valueOf(FunctionErrno.TYPE, 104));
        assertSame(FunctionErrno.ERRNO_PARAMETER_NOT_INSTANCE_OF, Errno.valueOf(FunctionErrno.TYPE, 105));

        int workers = 4;
        int registrations = 500;
        String type = "Parallel error";
        CyclicBarrier start = new CyclicBarrier(workers);
        List<Future<?>> jobs = new ArrayList<>();
        Errno[][] registered = new Errno[workers][registrations];
        try (var pool = Executors.newFixedThreadPool(workers)) {
            for (int i = 0; i < workers; i++) {
                int worker = i;
                jobs.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    for (int j = 0; j < registrations; j++) {
                        int code = worker * registrations + j;
                        Errno errno = new Errno(type, code, "Error " + code);
                        registered[worker][j] = errno;
                        assertSame(errno, Errno.valueOf(type, code));
                    }
                    return null;
                }));
            }
            for (var job : jobs) job.get(10, TimeUnit.SECONDS);
        }
        for (Errno[] registrationsByWorker : registered) {
            for (Errno errno : registrationsByWorker)
                assertSame(errno, Errno.valueOf(errno.getType(), errno.getCode()));
        }
    }

    private static void assertCoherent(String formatted, boolean includesCauses) {
        boolean left = formatted.contains("left-message");
        assertTrue(formatted.contains(left ? "Alpha" : "Beta"));
        assertTrue(formatted.contains(left ? "`104`" : "`105`"));
        if (includesCauses) assertEquals(!left, formatted.contains("right-cause"));
    }
}

package com.termux.api.apis;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.termux.api.util.ResultReturner;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;

/**
 * Synchronous {@link ResultReturner} shadow capturing text, binary output, stdin, and optional
 * transport exceptions for Termux:API handler tests.
 */
@Implements(value = ResultReturner.class, isInAndroidSdk = false)
public class CapturingResultReturner {
    static final List<String> outputs = Collections.synchronizedList(new ArrayList<>());
    static volatile String stdin = "";
    static volatile Runnable beforeWrite;
    static volatile boolean captureExceptions;
    static volatile Throwable lastException;
    static volatile Object lastOwner;

    static void reset() {
        outputs.clear();
        stdin = "";
        beforeWrite = null;
        captureExceptions = false;
        lastException = null;
        lastOwner = null;
    }

    static String singleOutput() {
        synchronized (outputs) {
            assertEquals("Expected one ResultReturner output, got: " + outputs, 1, outputs.size());
            return outputs.getFirst();
        }
    }

    @Implementation
    protected static void returnData(BroadcastReceiver receiver, Context context, Intent intent,
                                     ResultReturner.ResultWriter writer, Runnable onFinished) {
        lastOwner = receiver != null ? receiver : context;
        try {
            if (writer instanceof ResultReturner.WithInput input) {
                input.setInput(new ByteArrayInputStream(stdin.getBytes(StandardCharsets.UTF_8)));
            }
            if (beforeWrite != null && writer != null) {
                beforeWrite.run();
            }
            if (writer instanceof ResultReturner.BinaryOutput binaryOutput) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                binaryOutput.setOutput(baos);
                binaryOutput.writeResult(new PrintWriter(new StringWriter()));
                outputs.add(baos.toString(StandardCharsets.UTF_8));
            } else {
                StringWriter output = new StringWriter();
                if (writer != null) {
                    writer.writeResult(new PrintWriter(output));
                }
                outputs.add(output.toString());
            }
        } catch (Throwable t) {
            lastException = t;
            if (!captureExceptions) {
                if (t instanceof Error error) {
                    throw error;
                }
                if (t instanceof RuntimeException runtime) {
                    throw runtime;
                }
                throw new AssertionError("Unexpected ResultWriter failure", t);
            }
        } finally {
            if (onFinished != null) {
                onFinished.run();
            }
        }
    }
}

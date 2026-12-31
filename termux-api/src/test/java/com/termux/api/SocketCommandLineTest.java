package com.termux.api;

import android.app.Application;
import android.content.Intent;

import com.termux.api.util.ResultReturner;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.BufferedWriter;
import java.io.StringWriter;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class)
public class SocketCommandLineTest {

    @Test
    public void scannerHandlesEscapesArraysUnterminatedQuotesAndStripsInternalExtra() throws Exception {
        Intent intent = new Intent();
        StringWriter errOut = new StringWriter();
        String cmdline =
            "-a com.termux.TEST "
            + "--es trailing_bs \"path\\\\\" "
            + "--es mixed \"say \\\"hi\\\" and \\\\\\\"ok\\\\\\\"\" "
            + "--es multiline \"line1\n--ei fake 99\nline2\" "
            + "--esa list \"a\\,b\\,c,d\\\\,e\\\\\\,f,g\\\"h\" "
            + "--ei -e 42 "
            + "--ez " + ResultReturner.__RETURN_DATA_CALLED_EXTRA + " true";

        boolean ok = SocketListener.parseCommandLine(cmdline, intent, new BufferedWriter(errOut));
        assertTrue("Expected valid parse, got error: " + errOut, ok);
        assertEquals("com.termux.TEST", intent.getAction());
        assertEquals("path\\", intent.getStringExtra("trailing_bs"));
        assertEquals("say \"hi\" and \\\"ok\\\"", intent.getStringExtra("mixed"));
        assertEquals("line1\n--ei fake 99\nline2", intent.getStringExtra("multiline"));
        assertFalse("Embedded --ei inside string must not be parsed", intent.hasExtra("fake"));
        assertArrayEquals(new String[]{"a,b,c", "d\\", "e\\,f", "g\"h"}, intent.getStringArrayExtra("list"));
        assertEquals(42, intent.getIntExtra("-e", -1));
        assertFalse("Untrusted __return_data_called must be stripped at ingress",
            intent.hasExtra(ResultReturner.__RETURN_DATA_CALLED_EXTRA));

        // Unterminated quotes and trailing garbage must be rejected.
        for (String malformed : new String[]{
            "--es k \"unterminated",
            "--es k \"unterminated\\\"",
            "--es k \"unterminated\\",
            "--esa arr \"a,b",
            "--es k \"ok\"garbage"
        }) {
            Intent badIntent = new Intent();
            StringWriter badErr = new StringWriter();
            BufferedWriter badWriter = new BufferedWriter(badErr);
            assertFalse("Must reject malformed cmdline: " + malformed,
                SocketListener.parseCommandLine(malformed, badIntent, badWriter));
            badWriter.flush();
            assertFalse("Error response must be written for: " + malformed, badErr.toString().isEmpty());
        }
    }
}

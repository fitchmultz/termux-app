package com.termux.shared.android;

import android.system.ErrnoException;
import android.system.Os;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.logger.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public final class SELinuxUtils {

    private static final String LOG_TAG = "SELinuxUtils";

    private SELinuxUtils() {}

    @Nullable
    public static String getContext() {
        try {
            return decodeContext(Files.readAllBytes(Path.of("/proc/self/attr/current")));
        } catch (IOException | SecurityException e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to read process security context", e);
            return null;
        }
    }

    @Nullable
    public static String getFileContext(@NonNull String path) {
        try {
            return decodeContext(Os.getxattr(path, "security.selinux"));
        } catch (ErrnoException | SecurityException e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to read file security context", e);
            return null;
        }
    }

    // Both kernel interfaces can include a trailing NUL, which cannot enter a shell environment.
    @Nullable
    private static String decodeContext(@Nullable byte[] bytes) {
        if (bytes == null || bytes.length == 0) return null;
        int length = bytes.length;
        if (bytes[length - 1] == 0) length--;
        return new String(bytes, 0, length, StandardCharsets.UTF_8);
    }
}

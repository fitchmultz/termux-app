package com.termux.shared.termux.shell;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.file.FileUtils;
import com.termux.shared.logger.Logger;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.BooleanSupplier;

public class TermuxShellUtils {

    private static final String LOG_TAG = "TermuxShellUtils";

    /**
     * Setup shell command arguments for the execute. The file interpreter may be prefixed to
     * command arguments if needed.
     */
    @NonNull
    public static String[] setupShellCommandArguments(@NonNull String executable, @Nullable String[] arguments) {
        // The file to execute may either be:
        // - An elf file, in which we execute it directly.
        // - A script file without shebang, which we execute with our standard shell $PREFIX/bin/sh instead of the
        //   system /system/bin/sh. The system shell may vary and may not work at all due to LD_LIBRARY_PATH.
        // - A file with shebang, which we try to handle with e.g. /bin/foo -> $PREFIX/bin/foo.
        String interpreter = null;
        List<String> interpreterArguments = null;
        try {
            File file = new File(executable);
            try (FileInputStream in = new FileInputStream(file)) {
                byte[] buffer = new byte[256];
                int bytesRead = in.read(buffer);
                if (bytesRead > 4) {
                    if (buffer[0] == 0x7F && buffer[1] == 'E' && buffer[2] == 'L' && buffer[3] == 'F') {
                        // Elf file, do nothing.
                    } else if (buffer[0] == '#' && buffer[1] == '!') {
                        StringBuilder builder = new StringBuilder();
                        for (int i = 2; i < bytesRead; i++) {
                            char c = (char) buffer[i];
                            if (c == '\n' || c == '\r') break;
                            builder.append(c);
                        }

                        List<String> shebangTokens = new ArrayList<>();
                        StringBuilder tokenBuilder = new StringBuilder();
                        for (int i = 0; i < builder.length(); i++) {
                            char c = builder.charAt(i);
                            if (Character.isWhitespace(c)) {
                                if (tokenBuilder.length() > 0) {
                                    shebangTokens.add(tokenBuilder.toString());
                                    tokenBuilder.setLength(0);
                                }
                            } else {
                                tokenBuilder.append(c);
                            }
                        }
                        if (tokenBuilder.length() > 0)
                            shebangTokens.add(tokenBuilder.toString());

                        if (!shebangTokens.isEmpty()) {
                            String shebangExecutable = shebangTokens.get(0);
                            if (shebangExecutable.startsWith("/usr") || shebangExecutable.startsWith("/bin")) {
                                String[] parts = shebangExecutable.split("/");
                                String binary = parts[parts.length - 1];
                                interpreter = TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/" + binary;
                                if (shebangTokens.size() > 1) {
                                    interpreterArguments = new ArrayList<>(shebangTokens.subList(1, shebangTokens.size()));
                                }
                            }
                        }
                    } else {
                        // No shebang and no ELF, use standard shell.
                        interpreter = TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/sh";
                    }
                }
            }
        } catch (IOException e) {
            // Ignore.
        }

        List<String> result = new ArrayList<>();
        if (interpreter != null) result.add(interpreter);
        if (interpreterArguments != null) result.addAll(interpreterArguments);
        result.add(executable);
        if (arguments != null) Collections.addAll(result, arguments);
        return result.toArray(new String[0]);
    }

    /** The exit time, not the eventual worker start time, bounds the sweep even for zero days. */
    public static void clearTermuxTMPDIR(int days, Instant exit) {
        clearTermuxTMPDIR(TermuxConstants.TERMUX_TMP_PREFIX_DIR.toPath(), days, exit, () -> false);
    }

    public static void clearTermuxTMPDIR(int days, Instant exit, BooleanSupplier cancelled) {
        clearTermuxTMPDIR(TermuxConstants.TERMUX_TMP_PREFIX_DIR.toPath(), days, exit, cancelled);
    }

    static void clearTermuxTMPDIR(Path root, int days, Instant exit) {
        clearTermuxTMPDIR(root, days, exit, () -> false);
    }

    static void clearTermuxTMPDIR(Path root, int days, Instant exit, BooleanSupplier cancelled) {
        if (days < 0 || cancelled.getAsBoolean()) return;
        try {
            FileUtils.deleteDirectoryContentsBefore(root, exit.minus(Duration.ofDays(days)), cancelled);
        } catch (IOException e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to clean termux $TMPDIR", e);
        }
    }
}

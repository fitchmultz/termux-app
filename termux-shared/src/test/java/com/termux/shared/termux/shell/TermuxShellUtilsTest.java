package com.termux.shared.termux.shell;

import com.termux.shared.termux.TermuxConstants;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;

public class TermuxShellUtilsTest {

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void shortScriptsFallbackToTermuxShWhileElfExecutesDirectly() throws IOException {
        String sh = TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/sh";

        File empty = tempFolder.newFile("empty.sh");
        assertArrayEquals(new String[]{sh, empty.getAbsolutePath()},
            TermuxShellUtils.setupShellCommandArguments(empty.getAbsolutePath(), null));

        File idScript = tempFolder.newFile("id.sh");
        Files.writeString(idScript.toPath(), "id\n", StandardCharsets.UTF_8);
        assertArrayEquals(new String[]{sh, idScript.getAbsolutePath(), "-a"},
            TermuxShellUtils.setupShellCommandArguments(idScript.getAbsolutePath(), new String[]{"-a"}));

        File pwdScript = tempFolder.newFile("pwd.sh");
        Files.writeString(pwdScript.toPath(), "pwd\n", StandardCharsets.UTF_8);
        assertArrayEquals(new String[]{sh, pwdScript.getAbsolutePath()},
            TermuxShellUtils.setupShellCommandArguments(pwdScript.getAbsolutePath(), null));

        File elf = tempFolder.newFile("tiny.elf");
        Files.write(elf.toPath(), new byte[]{0x7F, 'E', 'L', 'F'});
        assertArrayEquals(new String[]{elf.getAbsolutePath()},
            TermuxShellUtils.setupShellCommandArguments(elf.getAbsolutePath(), null));
    }

    @Test
    public void validShebangsRewriteToTermuxPrefixPreserveFlagsAndDecodeLongUtf8Headers() throws IOException {
        String bin = TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH;

        File envScript = tempFolder.newFile("env_script.py");
        Files.writeString(envScript.toPath(), "#!/usr/bin/env python3 -u\nprint(1)\n", StandardCharsets.UTF_8);
        assertArrayEquals(
            new String[]{bin + "/env", "python3", "-u", envScript.getAbsolutePath(), "--arg"},
            TermuxShellUtils.setupShellCommandArguments(envScript.getAbsolutePath(), new String[]{"--arg"}));

        File bashScript = tempFolder.newFile("strict.sh");
        Files.writeString(bashScript.toPath(), "#!/bin/bash -eu\necho ok\n", StandardCharsets.UTF_8);
        assertArrayEquals(
            new String[]{bin + "/bash", "-eu", bashScript.getAbsolutePath()},
            TermuxShellUtils.setupShellCommandArguments(bashScript.getAbsolutePath(), null));

        File longShebang = tempFolder.newFile("long.sh");
        String padding = "--flag=" + "x".repeat(320);
        String utf8Arg = "--label=café-日本語";
        Files.writeString(longShebang.toPath(),
            "#!/usr/bin/env -S " + padding + " " + utf8Arg + " python3\nprint('hi')\n",
            StandardCharsets.UTF_8);
        assertArrayEquals(
            new String[]{bin + "/env", "-S", padding, utf8Arg, "python3", longShebang.getAbsolutePath(), "arg1"},
            TermuxShellUtils.setupShellCommandArguments(longShebang.getAbsolutePath(), new String[]{"arg1"}));
    }

    @Test
    public void shebangRewriteRejectsInvalidPathBoundariesTrailingSlashesAndDotBasenames() throws IOException {
        List<String> invalidShebangs = List.of(
            "#!/usr2/bin/python\n",
            "#!/binary/tool\n",
            "#!/bin/\n",
            "#!/usr/bin/\n",
            "#!/bin/.\n",
            "#!/usr/bin/..\n",
            "#!/bin\n",
            "#!/usr\n"
        );
        for (int i = 0; i < invalidShebangs.size(); i++) {
            String shebang = invalidShebangs.get(i);
            File file = tempFolder.newFile("invalid_" + i + ".sh");
            Files.writeString(file.toPath(), shebang, StandardCharsets.UTF_8);
            assertArrayEquals("Shebang should not be rewritten: " + shebang.trim(),
                new String[]{file.getAbsolutePath()},
                TermuxShellUtils.setupShellCommandArguments(file.getAbsolutePath(), null));
        }
    }
}

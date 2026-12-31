package com.termux.shared.file;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;

// Robolectric's ShadowLinux.lstat delegates to stat and does not throw ENOENT.
@Implements(Os.class)
public class HostFileStat {
    @FunctionalInterface
    interface StatAction {
        void run(Path path) throws IOException;
    }

    private record StatOverride(Path path, int errno, StatAction afterLstat) {}

    private static final ThreadLocal<StatOverride> override = new ThreadLocal<>();

    static void failStat(Path path, int errno) {
        override.set(new StatOverride(path, errno, null));
    }

    static void afterLstat(Path path, StatAction action) {
        override.set(new StatOverride(path, 0, action));
    }

    static void clear() {
        override.remove();
    }

    @Implementation protected static StructStat stat(String path) throws ErrnoException {
        return read(Path.of(path));
    }

    @Implementation protected static StructStat lstat(String path) throws ErrnoException {
        return read(Path.of(path), LinkOption.NOFOLLOW_LINKS);
    }

    @Implementation protected static void chmod(String path, int mode) throws ErrnoException {
        try {
            Files.setAttribute(Path.of(path), "unix:mode", mode);
        } catch (IOException e) {
            throw new ErrnoException("chmod", OsConstants.EIO, e);
        }
    }

    private static StructStat read(Path path, LinkOption... options) throws ErrnoException {
        StatOverride fault = override.get();
        boolean matches = fault != null && path.equals(fault.path());
        if (matches && fault.errno() != 0) throw new ErrnoException("stat", fault.errno());
        try {
            int mode = (int) Files.getAttribute(path, "unix:mode", options);
            if (matches && options.length > 0 && fault.afterLstat() != null) {
                clear();
                fault.afterLstat().run(path);
            }
            return new StructStat(0, 0, mode, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
        } catch (NoSuchFileException e) {
            throw new ErrnoException("stat", OsConstants.ENOENT, e);
        } catch (NotDirectoryException e) {
            throw new ErrnoException("stat", OsConstants.ENOTDIR, e);
        } catch (IOException e) {
            throw new ErrnoException("stat", OsConstants.EIO, e);
        }
    }
}

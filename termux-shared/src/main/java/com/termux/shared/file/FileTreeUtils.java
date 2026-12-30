package com.termux.shared.file;

import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import androidx.annotation.NonNull;

import com.termux.shared.errors.Error;
import com.termux.shared.errors.FunctionErrno;
import com.termux.shared.file.filesystem.FileType;
import com.termux.shared.logger.Logger;

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Directory traversal, descriptor-relative deletion, and stale entry cleanup. */
final class FileTreeUtils {

    private FileTreeUtils() {}

    private static final String LOG_TAG = "FileUtils";

    /**
     * Validate that directory is empty or contains only files in {@code ignoredSubFilePaths}.
     *
     * If parent path of an ignored file exists, but ignored file itself does not exist, then directory
     * is not considered empty.
     *
     * @param label The optional label for directory to check. This can optionally be {@code null}.
     * @param filePath The {@code path} for directory to check.
     * @param ignoredSubFilePaths The list of absolute file paths under {@code filePath} dir.
     *                            Validation is done for the paths.
     * @param ignoreNonExistentFile The {@code boolean} that decides if it should be considered an
     *                              error if file to be checked doesn't exist.
     * @return Returns {@code null} if directory is empty or contains only files in {@code ignoredSubFilePaths}.
     * Returns {@code FileUtilsErrno#ERRNO_NON_EMPTY_DIRECTORY_FILE} if a file was found that did not
     * exist in the {@code ignoredSubFilePaths}, otherwise returns an appropriate {@code error} if
     * checking was not successful.
     */
    static Error validateDirectoryFileEmptyOrOnlyContainsSpecificFiles(String label, String filePath,
                                                                              final List<String> ignoredSubFilePaths,
                                                                              final boolean ignoreNonExistentFile) {
        label = (label == null || label.isEmpty() ? "" : label + " ");
        if (filePath == null || filePath.isEmpty()) return FunctionErrno.ERRNO_NULL_OR_EMPTY_PARAMETER.getError(label + "file path", "isDirectoryFileEmptyOrOnlyContainsSpecificFiles");

        try {
            File file = new File(filePath);
            FileType fileType = FileUtils.getFileType(filePath, false);

            // If file exists but not a directory file
            if (fileType != FileType.NO_EXIST && fileType != FileType.DIRECTORY) {
                return FileUtilsErrno.ERRNO_NON_DIRECTORY_FILE_FOUND.getError(label + "directory", filePath).setLabel(label + "directory");
            }

            // If file does not exist
            if (fileType == FileType.NO_EXIST) {
                // If checking is to be ignored if file does not exist
                if (ignoreNonExistentFile)
                    return null;
                else {
                    label += "directory to check if is empty or only contains specific files";
                    return FileUtilsErrno.ERRNO_FILE_NOT_FOUND_AT_PATH.getError(label, filePath).setLabel(label);
                }
            }

            File[] subFiles = file.listFiles();
            if (subFiles == null)
                throw new IOException("Could not list directory entries");
            if (subFiles.length == 0)
                return null;

            // If sub files exists but no file should be ignored
            if (ignoredSubFilePaths == null || ignoredSubFilePaths.size() == 0)
                return FileUtilsErrno.ERRNO_NON_EMPTY_DIRECTORY_FILE.getError(label, filePath);

            // If a sub file does not exist in ignored file path
            if (nonIgnoredSubFileExists(subFiles, ignoredSubFilePaths)) {
                return FileUtilsErrno.ERRNO_NON_EMPTY_DIRECTORY_FILE.getError(label, filePath);
            }

        } catch (Exception e) {
            return FileUtilsErrno.ERRNO_VALIDATE_DIRECTORY_EMPTY_OR_ONLY_CONTAINS_SPECIFIC_FILES_FAILED_WITH_EXCEPTION.getError(e, label + "directory", filePath, e.getMessage());
        }

        return null;
    }

    /**
     * Check if {@code subFiles} contains a file not in {@code ignoredSubFilePaths}.
     *
     * If parent path of an ignored file exists, but ignored file itself does not exist, then directory
     * is not considered empty.
     *
     * This function should ideally not be called by itself but through
     * {@link #validateDirectoryFileEmptyOrOnlyContainsSpecificFiles(String, String, List, boolean)}.
     *
     * @param subFiles The list of files of a directory to check.
     * @param ignoredSubFilePaths The list of absolute file paths under {@code filePath} dir.
     *                            Validation is done for the paths.
     * @return Returns {@code true} if a file was not in {@code ignoredSubFilePaths} or the contents
     * could not be listed, otherwise {@code false}.
     */
    static boolean nonIgnoredSubFileExists(File[] subFiles, @NonNull List<String> ignoredSubFilePaths) {
        if (subFiles == null) return true;

        String subFilePath;
        for (File subFile : subFiles) {
            subFilePath = subFile.getAbsolutePath();
            // If sub file does not exist in ignored sub file paths
            if (!ignoredSubFilePaths.contains(subFilePath)) {
                boolean isParentPath = false;
                for (String ignoredSubFilePath : ignoredSubFilePaths) {
                    if (ignoredSubFilePath.startsWith(subFilePath + "/") && FileUtils.fileExists(ignoredSubFilePath, false)) {
                        isParentPath = true;
                        break;
                    }
                }
                // If sub file is not a parent of any existing ignored sub file paths
                if (!isParentPath) {
                    return true;
                }
            }

            FileType fileType = FileUtils.getFileType(subFilePath, false);
            if (fileType == FileType.UNKNOWN) return true;
            if (fileType == FileType.DIRECTORY) {
                // If non ignored sub file found, then early exit, otherwise continue looking
                if (nonIgnoredSubFileExists(subFile.listFiles(), ignoredSubFilePaths))
                     return true;
            }
        }

        return false;
    }

    /**
     * Clear contents of directory at path without deleting the directory. If directory does not exist
     * it will be created automatically.
     *
     * This function is a wrapper for
     * {@link #clearDirectory(String, String)}.
     *
     * @param filePath The {@code path} for directory to clear.
     * @return Returns the {@code error} if clearing was not successful, otherwise {@code null}.
     */
    static Error clearDirectory(String filePath) {
        return clearDirectory(null, filePath);
    }

    /**
     * Clear contents of directory at path without deleting the directory. If directory does not exist
     * it will be created automatically.
     *
     * Symlinked roots and ancestors are rejected. Symlink entries are deleted without following their targets.
     *
     * @param label The optional label for directory to clear. This can optionally be {@code null}.
     * @param filePath The {@code path} for directory to clear.
     * @return Returns the {@code error} if clearing was not successful, otherwise {@code null}.
     */
    static Error clearDirectory(String label, final String filePath) {
        label = (label == null || label.isEmpty() ? "" : label + " ");
        if (filePath == null || filePath.isEmpty()) return FunctionErrno.ERRNO_NULL_OR_EMPTY_PARAMETER.getError(label + "file path", "clearDirectory");

        try {
            Logger.logVerbose(LOG_TAG, "Clearing " + label + "directory at path \"" + filePath + "\"");

            FileType fileType = FileUtils.getFileType(filePath, false);

            // If file exists but not a directory file
            if (fileType != FileType.NO_EXIST && fileType != FileType.DIRECTORY) {
                return FileUtilsErrno.ERRNO_NON_DIRECTORY_FILE_FOUND.getError(label + "directory", filePath).setLabel(label + "directory");
            }

            Path path = Path.of(filePath).toAbsolutePath();
            if (fileType == FileType.DIRECTORY) {
                withSecureDirectory(path, FileTreeUtils::deleteSecureDirectoryContents);
            } else if (isAndroidRuntime()) {
                withAndroidDirectory(path.getRoot(), path.iterator(), true, directory -> {});
            } else {
                // Java has no descriptor-relative mkdir. This branch only creates, never clears.
                Path directory = path.getRoot();
                for (Path name : path) {
                    directory = directory.resolve(name);
                    try {
                        Files.createDirectory(directory);
                    } catch (FileAlreadyExistsException e) {
                        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw e;
                    }
                }
            }
        } catch (Exception e) {
            return FileUtilsErrno.ERRNO_CLEARING_DIRECTORY_FAILED_WITH_EXCEPTION.getError(e, label + "directory", filePath, e.getMessage());
        }

        return null;
    }

    @FunctionalInterface
    private interface SecureDirectoryOperation {
        void run(SecureDirectoryStream<Path> directory) throws IOException;
    }

    private static void withSecureDirectory(Path path, SecureDirectoryOperation operation) throws IOException, ErrnoException {
        if (isAndroidRuntime()) {
            withAndroidDirectory(path.getRoot(), path.iterator(), false, anchor -> {
                try (var directory = openSecureDirectoryStream(anchor)) {
                    operation.run(directory);
                }
            });
        } else {
            try (var root = openSecureDirectoryStream(path.getRoot())) {
                withSecureChildDirectory(root, path.iterator(), operation);
            }
        }
    }

    private static SecureDirectoryStream<Path> openSecureDirectoryStream(Path path) throws IOException {
        DirectoryStream<Path> directory = Files.newDirectoryStream(path);
        if (directory instanceof SecureDirectoryStream<Path> secure) return secure;
        directory.close();
        throw new IOException("Filesystem provider does not support secure directory operations");
    }

    private static void withSecureChildDirectory(SecureDirectoryStream<Path> parent, Iterator<Path> remaining,
                                                 SecureDirectoryOperation operation) throws IOException {
        if (!remaining.hasNext()) {
            operation.run(parent);
        } else {
            try (var child = parent.newDirectoryStream(remaining.next(), LinkOption.NOFOLLOW_LINKS)) {
                withSecureChildDirectory(child, remaining, operation);
            }
        }
    }

    @FunctionalInterface
    private interface AndroidDirectoryOperation {
        void run(Path descriptorPath) throws IOException, ErrnoException;
    }

    private static boolean isAndroidRuntime() {
        return "Dalvik".equals(System.getProperty("java.vm.name"));
    }

    private static void withAndroidDirectory(Path path, Iterator<Path> remaining, boolean create,
                                             AndroidDirectoryOperation operation) throws IOException, ErrnoException {
        // Linux arm64 O_PATH requires only search permission on ancestors such as /data/data.
        // Os does not expose openat or O_PATH. An owned fd's procfs entry anchors each lookup.
        final int linuxOPath = 0x200000;
        int flags = linuxOPath | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC;
        FileDescriptor fd;
        try {
            fd = Os.open(path.toString(), flags, 0);
        } catch (ErrnoException e) {
            if (!create || e.errno != OsConstants.ENOENT) throw e;
            try {
                Os.mkdir(path.toString(), 0777);
            } catch (ErrnoException mkdirError) {
                if (mkdirError.errno != OsConstants.EEXIST) throw mkdirError;
            }
            fd = Os.open(path.toString(), flags, 0);
        }
        try {
            if (!OsConstants.S_ISDIR(Os.fstat(fd).st_mode)) throw new NotDirectoryException(path.toString());
            try (ParcelFileDescriptor directory = ParcelFileDescriptor.dup(fd)) {
                Path anchor = Path.of("/proc/self/fd", Integer.toString(directory.getFd()));
                if (remaining.hasNext())
                    withAndroidDirectory(anchor.resolve(remaining.next()), remaining, create, operation);
                else
                    operation.run(anchor);
            }
        } finally {
            Os.close(fd);
        }
    }

    private static void deleteSecureDirectory(SecureDirectoryStream<Path> parent, Path name) throws IOException {
        try (var directory = parent.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS)) {
            deleteSecureDirectoryContents(directory);
        }
        parent.deleteDirectory(name);
    }

    private static void deleteSecureDirectoryContents(SecureDirectoryStream<Path> directory) throws IOException {
        IOException failure = null;
        for (Path entry : directory) {
            Path name = entry.getFileName();
            try {
                BasicFileAttributes attributes = directory.getFileAttributeView(name, BasicFileAttributeView.class,
                    LinkOption.NOFOLLOW_LINKS).readAttributes();
                if (attributes.isDirectory())
                    deleteSecureDirectory(directory, name);
                else
                    directory.deleteFile(name);
            } catch (IOException e) {
                if (failure == null) failure = e;
                else failure.addSuppressed(e);
            }
        }
        if (failure != null) throw failure;
    }

    /** Delete stale entries, including links themselves, but never the root or a link target. */
    static void deleteDirectoryContentsBefore(Path root, Instant cutoff) throws IOException {
        deleteDirectoryContentsBefore(root, cutoff, () -> false);
    }

    /** Delete stale entries until {@code cancelled} returns true; skip unreadable or vanished entries. */
    static void deleteDirectoryContentsBefore(Path root, Instant cutoff, BooleanSupplier cancelled) throws IOException {
        Files.walkFileTree(root, EnumSet.noneOf(FileVisitOption.class), Integer.MAX_VALUE,
            new SimpleFileVisitor<Path>() {
                // Only prune stale directories or ones emptied by this walk. A restarted
                // service may already be creating new, still-empty working directories.
                private final Set<Path> prune = new HashSet<>();

                @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (cancelled.getAsBoolean()) return FileVisitResult.TERMINATE;
                    if (attrs.lastModifiedTime().toInstant().isBefore(cutoff)) prune.add(dir);
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    if (cancelled.getAsBoolean()) return FileVisitResult.TERMINATE;
                    if (!file.equals(root) && attrs.lastModifiedTime().toInstant().isBefore(cutoff)) {
                        try {
                            if (Files.deleteIfExists(file)) prune.add(file.getParent());
                        } catch (AccessDeniedException ignored) {
                            // Leave unreadable/unwritable entry rather than aborting unrelated siblings.
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException {
                    if (cancelled.getAsBoolean()) return FileVisitResult.TERMINATE;
                    if (error != null && !(error instanceof NoSuchFileException) && !(error instanceof AccessDeniedException))
                        throw error;
                    if (!dir.equals(root) && prune.remove(dir)) {
                        try {
                            if (Files.deleteIfExists(dir)) prune.add(dir.getParent());
                        } catch (DirectoryNotEmptyException | AccessDeniedException ignored) {
                            // A fresh or restricted entry remains.
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult visitFileFailed(Path file, IOException error) throws IOException {
                    if (cancelled.getAsBoolean()) return FileVisitResult.TERMINATE;
                    if (error instanceof NoSuchFileException || error instanceof AccessDeniedException)
                        return FileVisitResult.CONTINUE;
                    throw error;
                }
            });
    }

    static void deleteEntry(Path path, FileType fileType) throws IOException, ErrnoException {
        Path name = path.getFileName();
        if (name == null || name.toString().equals(".") || name.toString().equals(".."))
            throw new IOException("Cannot delete a filesystem root or dot entry");

        withSecureDirectory(path.getParent(), parent -> {
            if (fileType == FileType.DIRECTORY)
                deleteSecureDirectory(parent, name);
            else
                parent.deleteFile(name); // unlinkat without AT_REMOVEDIR
        });
    }
}

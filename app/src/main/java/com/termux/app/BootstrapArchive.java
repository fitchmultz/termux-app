package com.termux.app;

import com.google.common.io.ByteStreams;
import com.termux.shared.data.DataUtils;
import com.termux.shared.termux.TermuxConstants;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Verifies recovery bytes before staging and publishes only complete prefixes. */
final class BootstrapArchive {
    private static final int MAX_RECOVERY_MIB = 256;
    private static final int MAX_SYMLINK_DEPTH = 40;

    @FunctionalInterface
    interface BeforeMove {
        void run() throws IOException;
    }

    /** A picker URI may be a single-use pipe and external files may change. Extract only this private copy. */
    static InputStream verifiedRecovery(InputStream source, File cache, String expected)
        throws IOException, NoSuchAlgorithmException {
        cleanupStaleRecoveryFiles(cache.toPath());
        Path copy = Files.createTempFile(cache.toPath(), "bootstrap-", ".zip");
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long limit = MAX_RECOVERY_MIB * 1024L * 1024;
            InputStream bounded = ByteStreams.limit(source, limit);
            long copied = Files.copy(new DigestInputStream(bounded, digest), copy, StandardCopyOption.REPLACE_EXISTING);
            if (copied == limit && source.read() != -1)
                throw new IOException("Bootstrap ZIP exceeds " + MAX_RECOVERY_MIB + " MiB.");
            String actual = DataUtils.bytesToHex(digest.digest()).toLowerCase(java.util.Locale.ROOT);
            if (!expected.isEmpty() && !expected.equals(actual))
                throw new IOException("Bootstrap SHA-256 mismatch.\nExpected: " + expected.substring(0, 16)
                    + "…\nActual: " + actual.substring(0, 16) + "…");
            return Files.newInputStream(copy);
        } finally {
            // The open descriptor keeps the verified bytes alive until extraction closes it.
            Files.deleteIfExists(copy);
        }
    }

    static void install(InputStream input, File staging, File prefix) throws IOException {
        install(input, staging, prefix, null);
    }

    static void install(InputStream input, File staging, File prefix, BeforeMove beforeMove) throws IOException {
        boolean moved = false;
        try {
            Map<File, String> symlinks = extract(input, staging);
            for (Map.Entry<File, String> link : symlinks.entrySet())
                Files.createSymbolicLink(link.getKey().toPath(), Paths.get(link.getValue()));
            if (beforeMove != null) {
                beforeMove.run();
            } else if (Files.exists(prefix.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                deleteRecursively(prefix.toPath());
            }
            Files.move(staging.toPath(), prefix.toPath(), StandardCopyOption.ATOMIC_MOVE);
            moved = true;
        } finally {
            if (!moved) {
                deleteQuietly(staging.toPath());
            }
        }
    }

    static Map<File, String> extract(InputStream input, File destination) throws IOException {
        File root = destination.getCanonicalFile();
        Map<File, String> symlinks = new LinkedHashMap<>();
        Set<File> files = new LinkedHashSet<>();
        Set<File> directories = new LinkedHashSet<>();
        Set<String> entries = new HashSet<>();
        List<String> executables = null;
        byte[] buffer = new byte[8096];
        try (ZipInputStream zip = new ZipInputStream(input)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (!entries.add(entry.getName())) throw new IOException("Duplicate bootstrap entry: " + entry.getName());
                if (entry.getName().equals("EXECUTABLES.txt")) {
                    executables = lines(zip);
                } else if (entry.getName().equals("SYMLINKS.txt")) {
                    for (String line : lines(zip)) {
                        String[] parts = line.split("←", -1);
                        if (parts.length != 2 || parts[0].isEmpty()) throw new IOException("Malformed symlink: " + line);
                        File path = child(root, parts[1]);
                        validateSymlinkTarget(root, path, parts[0]);
                        if (symlinks.put(path, parts[0]) != null) throw new IOException("Duplicate symlink: " + path);
                        recordDirectories(root, path.getParentFile(), directories, files);
                        directory(path.getParentFile());
                    }
                } else {
                    File path = child(root, entry.getName());
                    if (entry.isDirectory()) {
                        recordDirectories(root, path, directories, files);
                        directory(path);
                    } else {
                        if (directories.contains(path)) throw new IOException("Bootstrap file collides with directory: " + path);
                        recordDirectories(root, path.getParentFile(), directories, files);
                        directory(path.getParentFile());
                        if (!files.add(path)) throw new IOException("Duplicate bootstrap file: " + path);
                        try (FileOutputStream output = new FileOutputStream(path)) {
                            int count;
                            while ((count = zip.read(buffer)) != -1) output.write(buffer, 0, count);
                        }
                    }
                }
            }
        }
        if (symlinks.isEmpty()) throw new IOException("No SYMLINKS.txt encountered");
        if (executables == null) throw new IOException("No EXECUTABLES.txt encountered");
        Set<File> marked = new HashSet<>();
        for (String name : executables) {
            File path = child(root, name);
            if (!files.contains(path) || !marked.add(path)) throw new IOException("Invalid executable file: " + name);
            // New files have no execute bits. Restore only the package's owner-execute bit,
            // not broad directory-based heuristics or group/other execute permissions.
            if (!path.setExecutable(true, true)) throw new IOException("Cannot make executable: " + path);
        }
        for (File dir : directories) {
            if (files.contains(dir)) throw new IOException("Bootstrap directory collides with regular file: " + dir);
            if (symlinks.containsKey(dir)) throw new IOException("Symlink collides with directory: " + dir);
        }
        for (File dir : directories) {
            rejectSymlinkAncestor(root, dir, symlinks);
        }
        for (File path : files) {
            if (directories.contains(path)) throw new IOException("Bootstrap file collides with directory: " + path);
            rejectSymlinkAncestor(root, path, symlinks);
        }
        for (File path : symlinks.keySet()) {
            if (files.contains(path)) throw new IOException("Symlink replaces regular file: " + path);
            if (directories.contains(path)) throw new IOException("Symlink collides with directory: " + path);
            rejectSymlinkAncestor(root, path, symlinks);
        }
        validateResolvedSymlinkTargets(root, symlinks);
        return symlinks;
    }

    private static void cleanupStaleRecoveryFiles(Path cacheDir) {
        if (!Files.isDirectory(cacheDir)) return;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(cacheDir, "bootstrap-*.zip")) {
            for (Path entry : stream) {
                if (Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                    try {
                        Files.deleteIfExists(entry);
                    } catch (IOException ignored) {
                        // Best-effort cleanup of stale recovery temp files from prior crashed runs.
                    }
                }
            }
        } catch (IOException ignored) {
            // Best-effort directory scan; recovery proceeds with creating its own temp file.
        }
    }

    private static void validateSymlinkTarget(File root, File linkPath, String target) throws IOException {
        Path targetPath;
        try {
            targetPath = Paths.get(target);
        } catch (InvalidPathException e) {
            throw new IOException("Invalid symlink target: " + target, e);
        }
        if (target.startsWith("/") || targetPath.isAbsolute()) {
            Path prefixRoot = Paths.get(TermuxConstants.TERMUX_PREFIX_DIR_PATH).normalize();
            if (!targetPath.normalize().startsWith(prefixRoot))
                throw new IOException("Symlink target escapes prefix: " + target);
            return;
        }
        Path rootPath = root.toPath().normalize();
        Path parent = linkPath.toPath().getParent();
        if (parent == null || !parent.resolve(targetPath).normalize().startsWith(rootPath))
            throw new IOException("Symlink target escapes prefix: " + target);
    }

    private static void validateResolvedSymlinkTargets(File root, Map<File, String> symlinks) throws IOException {
        Path rootPath = root.toPath().normalize();
        Path prefixPath = Paths.get(TermuxConstants.TERMUX_PREFIX_DIR_PATH).normalize();
        List<String> prefixParts = pathSegments(prefixPath);

        Map<String, String> linksByRelPath = new LinkedHashMap<>();
        for (Map.Entry<File, String> entry : symlinks.entrySet()) {
            Path rel = rootPath.relativize(entry.getKey().toPath().normalize());
            linksByRelPath.put(joinSegments(pathSegments(rel)), entry.getValue());
        }

        for (Map.Entry<String, String> entry : linksByRelPath.entrySet()) {
            resolveAndValidateSymlinkChain(entry.getKey(), entry.getValue(), prefixParts, linksByRelPath);
        }
    }

    private static void resolveAndValidateSymlinkChain(
        String linkRelPath,
        String target,
        List<String> prefixParts,
        Map<String, String> linksByRelPath
    ) throws IOException {
        List<String> current = new ArrayList<>();
        if (!target.startsWith("/")) {
            current.addAll(prefixParts);
            int lastSlash = linkRelPath.lastIndexOf('/');
            if (lastSlash > 0) {
                for (String seg : linkRelPath.substring(0, lastSlash).split("/")) {
                    if (!seg.isEmpty()) current.add(seg);
                }
            }
        }

        Deque<String> pending = new ArrayDeque<>();
        pushTargetSegments(target, pending);

        int hops = 0;
        while (!pending.isEmpty()) {
            String seg = pending.removeFirst();
            if (seg.isEmpty() || ".".equals(seg)) continue;
            if ("..".equals(seg)) {
                if (current.size() <= prefixParts.size() && startsWithPrefix(current, prefixParts)) {
                    throw new IOException("Symlink target escapes prefix: " + target);
                }
                if (!current.isEmpty()) {
                    current.remove(current.size() - 1);
                }
                continue;
            }

            current.add(seg);
            if (current.size() > prefixParts.size() && startsWithPrefix(current, prefixParts)) {
                String relKey = joinSegments(current.subList(prefixParts.size(), current.size()));
                String nextTarget = linksByRelPath.get(relKey);
                if (nextTarget != null) {
                    if (++hops > MAX_SYMLINK_DEPTH) {
                        throw new IOException("Symlink target exceeds maximum symlink depth: " + target);
                    }
                    // Replace the symlink component with its target before continuing left-to-right.
                    current.remove(current.size() - 1);
                    if (nextTarget.startsWith("/")) {
                        current.clear();
                    }
                    pushTargetSegments(nextTarget, pending);
                }
            }
        }

        if (!startsWithPrefix(current, prefixParts)) {
            throw new IOException("Symlink target escapes prefix: " + target);
        }
    }

    private static void pushTargetSegments(String target, Deque<String> pending) {
        String[] parts = target.split("/");
        for (int i = parts.length - 1; i >= 0; i--) {
            if (!parts[i].isEmpty()) {
                pending.addFirst(parts[i]);
            }
        }
    }

    private static List<String> pathSegments(Path path) {
        List<String> segments = new ArrayList<>();
        for (Path part : path) {
            segments.add(part.toString());
        }
        return segments;
    }

    private static boolean startsWithPrefix(List<String> current, List<String> prefixParts) {
        if (current.size() < prefixParts.size()) return false;
        for (int i = 0; i < prefixParts.size(); i++) {
            if (!current.get(i).equals(prefixParts.get(i))) return false;
        }
        return true;
    }

    private static String joinSegments(List<String> segments) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < segments.size(); i++) {
            if (i > 0) sb.append('/');
            sb.append(segments.get(i));
        }
        return sb.toString();
    }

    private static void recordDirectories(File root, File dir, Set<File> directories, Set<File> files) throws IOException {
        for (File current = dir; current != null && !current.equals(root); current = current.getParentFile()) {
            if (files.contains(current)) throw new IOException("Bootstrap directory collides with regular file: " + current);
            directories.add(current);
        }
    }

    static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return;
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(root);
            return;
        }
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                if (exc != null) throw exc;
                Files.deleteIfExists(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    static void deleteQuietly(Path root) {
        try {
            deleteRecursively(root);
        } catch (IOException ignored) {
            // Avoid masking the original error during finally cleanup.
        }
    }

    private static List<String> lines(InputStream input) throws IOException {
        List<String> result = new ArrayList<>();
        BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
        String line;
        while ((line = reader.readLine()) != null) result.add(line);
        return result;
    }

    private static File child(File root, String name) throws IOException {
        File file = new File(root, name).getCanonicalFile();
        if (name.isEmpty() || name.startsWith("/") || !file.getPath().startsWith(root.getPath() + File.separator))
            throw new IOException("Bootstrap path escapes staging: " + name);
        return file;
    }

    private static void directory(File path) throws IOException {
        if (!path.isDirectory() && !path.mkdirs()) throw new IOException("Cannot create directory: " + path);
    }

    private static void rejectSymlinkAncestor(File root, File path, Map<File, String> symlinks) throws IOException {
        for (File parent = path.getParentFile(); !parent.equals(root); parent = parent.getParentFile()) {
            if (symlinks.containsKey(parent)) throw new IOException("Bootstrap path traverses symlink: " + path);
        }
    }
}

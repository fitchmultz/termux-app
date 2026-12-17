package com.termux.app.terminal;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public final class EvidenceFiles {
    public static final long MAX_FILE_BYTES = 32L * 1024 * 1024;

    private EvidenceFiles() {}

    /** The pending preference owns both names until draft and marker commit together. */
    record Batch(File directory, UUID id) {
        private File staging() { return new File(directory, ".pending-" + id); }
        private File published() { return new File(directory, "batch-" + id); }

        List<String> copy(ContentResolver resolver, List<Uri> files) throws IOException {
            ArrayList<String> paths = new ArrayList<>();
            if (files.isEmpty()) return paths;
            File staging = staging(), published = published();
            for (Uri uri : files) {
                File file = importFile(resolver, uri, staging);
                paths.add(new File(published, file.getName()).getAbsolutePath());
            }
            Files.move(staging.toPath(), published.toPath(), StandardCopyOption.ATOMIC_MOVE);
            return paths;
        }

        boolean discard() {
            try {
                for (File batch : List.of(staging(), published())) {
                    if (Files.isDirectory(batch.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        try (var files = Files.newDirectoryStream(batch.toPath())) {
                            for (var file : files) Files.deleteIfExists(file);
                        }
                    }
                    Files.deleteIfExists(batch.toPath());
                }
                return true;
            } catch (IOException e) {
                return false;
            }
        }
    }

    public static File importFile(ContentResolver resolver, Uri uri, File directory) throws IOException {
        if (!"content".equals(uri.getScheme())) throw new IOException("Only granted content URIs can be imported");
        String name = "attachment";
        try (Cursor cursor = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (column >= 0 && cursor.getString(column) != null) name = cursor.getString(column);
            }
        }
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Cannot create evidence directory");
        try (InputStream input = resolver.openInputStream(uri)) {
            if (input == null) throw new IOException("Cannot open attachment");
            return copy(input, name, directory);
        }
    }

    static File copy(InputStream input, String name, File directory) throws IOException {
        name = name.replaceAll("[^A-Za-z0-9._-]", "_");
        if (name.length() > 80) name = name.substring(name.length() - 80);
        File file = new File(directory, "evidence-" + UUID.randomUUID() + "-" + name);
        File staging = File.createTempFile("import-", ".partial", directory);
        boolean complete = false;
        try {
            try (FileOutputStream output = new FileOutputStream(staging)) {
                byte[] buffer = new byte[8192];
                long total = 0;
                int read;
                while ((read = input.read(buffer)) != -1) {
                    total += read;
                    if (total > MAX_FILE_BYTES || Thread.currentThread().isInterrupted()) throw new IOException("Attachment exceeds limit or import cancelled");
                    output.write(buffer, 0, read);
                }
            }
            if (!staging.renameTo(file)) throw new IOException("Cannot publish imported file");
            complete = true;
            return file;
        } finally {
            if (!complete) staging.delete();
        }
    }
}

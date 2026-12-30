package com.termux.filepicker;

import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Point;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import android.webkit.MimeTypeMap;

import com.termux.R;
import com.termux.shared.termux.TermuxConstants;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Locale;

/**
 * A document provider for the Storage Access Framework which exposes the files in the
 * $HOME/ directory to other apps.
 * <p/>
 * Note that this replaces providing an activity matching the ACTION_GET_CONTENT intent:
 * <p/>
 * "A document provider and ACTION_GET_CONTENT should be considered mutually exclusive. If you
 * support both of them simultaneously, your app will appear twice in the system picker UI,
 * offering two different ways of accessing your stored data. This would be confusing for users."
 * - http://developer.android.com/guide/topics/providers/document-provider.html#43
 */
public class TermuxDocumentsProvider extends DocumentsProvider {

    private static final String ALL_MIME_TYPES = "*/*";
    private static final int MAX_SEARCH_RESULTS = 50;
    private static final int MAX_SEARCH_ENTRIES = 4096;

    private final File baseDir;

    public TermuxDocumentsProvider() {
        this(TermuxConstants.TERMUX_HOME_DIR);
    }

    TermuxDocumentsProvider(File baseDir) {
        this.baseDir = baseDir;
    }

    // The default columns to return information about a root if no specific
    // columns are requested in a query.
    private static final String[] DEFAULT_ROOT_PROJECTION = new String[]{
        Root.COLUMN_ROOT_ID,
        Root.COLUMN_MIME_TYPES,
        Root.COLUMN_FLAGS,
        Root.COLUMN_ICON,
        Root.COLUMN_TITLE,
        Root.COLUMN_SUMMARY,
        Root.COLUMN_DOCUMENT_ID,
        Root.COLUMN_AVAILABLE_BYTES
    };

    // The default columns to return information about a document if no specific
    // columns are requested in a query.
    private static final String[] DEFAULT_DOCUMENT_PROJECTION = new String[]{
        Document.COLUMN_DOCUMENT_ID,
        Document.COLUMN_MIME_TYPE,
        Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_LAST_MODIFIED,
        Document.COLUMN_FLAGS,
        Document.COLUMN_SIZE
    };

    @Override
    public Cursor queryRoots(String[] projection) {
        final MatrixCursor result = new MatrixCursor(projection != null ? projection : DEFAULT_ROOT_PROJECTION);
        final String applicationName = getContext().getString(R.string.application_name);
        // Keep the advertised root ID stable even when Android exposes the app directory via an alias.
        final String rootId = baseDir.getAbsolutePath();

        final MatrixCursor.RowBuilder row = result.newRow();
        row.add(Root.COLUMN_ROOT_ID, rootId);
        row.add(Root.COLUMN_DOCUMENT_ID, rootId);
        row.add(Root.COLUMN_SUMMARY, null);
        row.add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE | Root.FLAG_SUPPORTS_SEARCH | Root.FLAG_SUPPORTS_IS_CHILD);
        row.add(Root.COLUMN_TITLE, applicationName);
        row.add(Root.COLUMN_MIME_TYPES, ALL_MIME_TYPES);
        row.add(Root.COLUMN_AVAILABLE_BYTES, baseDir.getFreeSpace());
        row.add(Root.COLUMN_ICON, R.mipmap.ic_launcher);
        return result;
    }

    @Override
    public Cursor queryDocument(String documentId, String[] projection) throws FileNotFoundException {
        final Path root = realPath(baseDir.toPath());
        final Path file = getFileForDocId(root, documentId);
        final MatrixCursor result = new MatrixCursor(projection != null ? projection : DEFAULT_DOCUMENT_PROJECTION);
        includeFile(result, root, documentId, file);
        return result;
    }

    @Override
    public Cursor queryChildDocuments(String parentDocumentId, String[] projection, String sortOrder) throws FileNotFoundException {
        final Path root = realPath(baseDir.toPath());
        final Path parent = getDirectoryForDocId(root, parentDocumentId);
        final MatrixCursor result = new MatrixCursor(projection != null ? projection : DEFAULT_DOCUMENT_PROJECTION);
        final String[] children = parent.toFile().list();
        if (children == null) return result;
        for (String name : children) {
            final String id = new File(parentDocumentId, name).getAbsolutePath();
            try {
                final Path child = getFileForDocId(root, id);
                if (isDescendant(parent, child)) includeFile(result, root, id, child);
            } catch (FileNotFoundException ignored) {
                // The entry disappeared or does not resolve to a document we can expose.
            }
        }
        return result;
    }

    @Override
    public ParcelFileDescriptor openDocument(final String documentId, String mode, CancellationSignal signal) throws FileNotFoundException {
        if (signal != null) signal.throwIfCanceled();
        final File file = getRegularFileForDocId(documentId).toFile();
        final int accessMode = ParcelFileDescriptor.parseMode(mode);
        return ParcelFileDescriptor.open(file, accessMode);
    }

    @Override
    public AssetFileDescriptor openDocumentThumbnail(String documentId, Point sizeHint, CancellationSignal signal) throws FileNotFoundException {
        if (signal != null) signal.throwIfCanceled();
        File file = getRegularFileForDocId(documentId).toFile();
        if (sizeHint == null || sizeHint.x <= 0 || sizeHint.y <= 0 ||
            !supportsThumbnail(getMimeType(file, new File(documentId).getName()))) {
            throw new FileNotFoundException("Thumbnail not supported: " + documentId);
        }

        BitmapFactory.Options options = new BitmapFactory.Options();
        int width;
        int height;
        Bitmap image;
        try (ParcelFileDescriptor source = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)) {
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeFileDescriptor(source.getFileDescriptor(), null, options);
            if (options.outWidth <= 0 || options.outHeight <= 0 || !supportsThumbnail(options.outMimeType))
                throw new FileNotFoundException("Cannot decode image: " + documentId);

            final int maxTargetWidth = Math.min(sizeHint.x, 1024);
            final int maxTargetHeight = Math.min(sizeHint.y, 1024);
            double scale = Math.min(1.0, Math.min((double) maxTargetWidth / options.outWidth, (double) maxTargetHeight / options.outHeight));
            width = Math.max(1, (int) Math.round(options.outWidth * scale));
            height = Math.max(1, (int) Math.round(options.outHeight * scale));
            int sampleSize = Math.max(1, Integer.highestOneBit((int) (1.0 / scale)));
            while (((long) (options.outWidth / sampleSize) * (options.outHeight / sampleSize)) > 4_000_000L
                    && sampleSize < (1 << 20)) {
                sampleSize <<= 1;
            }
            options.inJustDecodeBounds = false;
            options.inSampleSize = sampleSize;
            if (signal != null) signal.throwIfCanceled();
            image = BitmapFactory.decodeFileDescriptor(source.getFileDescriptor(), null, options);
        } catch (IOException e) {
            throw documentError("Cannot open image: " + documentId, e);
        }
        if (image == null) throw new FileNotFoundException("Cannot decode image: " + documentId);

        Path thumbnail = null;
        try {
            if (image.getWidth() > width || image.getHeight() > height) {
                Bitmap scaled = Bitmap.createScaledBitmap(image, width, height, true);
                if (scaled != image) image.recycle();
                image = scaled;
            }
            thumbnail = Files.createTempFile(getContext().getCacheDir().toPath(), "thumbnail-", ".png");
            try (var output = Files.newOutputStream(thumbnail)) {
                if (!image.compress(Bitmap.CompressFormat.PNG, 100, output))
                    throw new IOException("Cannot encode thumbnail");
            }
            if (signal != null) signal.throwIfCanceled();
            long length = Files.size(thumbnail);
            ParcelFileDescriptor pfd = ParcelFileDescriptor.open(thumbnail.toFile(), ParcelFileDescriptor.MODE_READ_ONLY);
            return new AssetFileDescriptor(pfd, 0, length);
        } catch (IOException e) {
            throw documentError("Cannot open thumbnail: " + documentId, e);
        } finally {
            image.recycle();
            // The open descriptor, not the cache entry, owns the returned data.
            if (thumbnail != null) thumbnail.toFile().delete();
        }
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public String createDocument(String parentDocumentId, String mimeType, String displayName) throws FileNotFoundException {
        if (displayName == null || displayName.isEmpty() || ".".equals(displayName) || "..".equals(displayName)
                || displayName.indexOf('/') >= 0 || displayName.indexOf('\\') >= 0 || displayName.indexOf('\0') >= 0) {
            throw new FileNotFoundException("Invalid document name: " + displayName);
        }
        final Path parent = getDirectoryForDocId(realPath(baseDir.toPath()), parentDocumentId);
        final boolean directory = Document.MIME_TYPE_DIR.equals(mimeType);
        final int dot = directory ? -1 : displayName.lastIndexOf('.');
        final int suffixPosition = dot > 0 ? dot : displayName.length();
        for (int suffix = 1; ; suffix++) {
            final Path file = parent.resolve(suffix == 1 ? displayName :
                displayName.substring(0, suffixPosition) + " (" + suffix + ")" + displayName.substring(suffixPosition));
            try {
                // Neither creation operation follows an existing link at file.
                if (directory) Files.createDirectory(file);
                else Files.createFile(file);
                return file.toString();
            } catch (FileAlreadyExistsException ignored) {
                // Reserve a numbered name atomically, including when the original is a dangling link.
            } catch (IOException e) {
                throw documentError("Failed to create document " + file, e);
            }
        }
    }

    @Override
    public void deleteDocument(String documentId) throws FileNotFoundException {
        final Path root = realPath(baseDir.toPath());
        if (getFileForDocId(root, documentId).equals(root)) {
            throw new FileNotFoundException("Cannot delete the document root");
        }
        final Path path = Paths.get(documentId);
        final Path parent = getDirectoryForDocId(root, path.getParent().toString());
        try {
            // The default walk does not follow links, including links to other directories.
            Files.walkFileTree(parent.resolve(path.getFileName()), new SimpleFileVisitor<>() {
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException {
                    if (error != null) throw error;
                    Files.delete(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            throw documentError("Failed to delete document " + documentId, e);
        }
    }

    @Override
    public String getDocumentType(String documentId) throws FileNotFoundException {
        final File file = getFileForDocId(realPath(baseDir.toPath()), documentId).toFile();
        return getMimeType(file, new File(documentId).getName());
    }

    @Override
    public Cursor querySearchDocuments(String rootId, String query, String[] projection) throws FileNotFoundException {
        final Path root = realPath(baseDir.toPath());
        final Path parent = getDirectoryForDocId(root, rootId);
        final MatrixCursor result = new MatrixCursor(projection != null ? projection : DEFAULT_DOCUMENT_PROJECTION);
        final ArrayDeque<File> pending = new ArrayDeque<>();
        final HashSet<Path> visited = new HashSet<>();
        pending.add(new File(rootId));

        final String normalizedQuery = query == null ? "" : query.toLowerCase(Locale.ROOT);
        int remaining = MAX_SEARCH_ENTRIES - 1; // The root is already queued.
        while (!pending.isEmpty() && result.getCount() < MAX_SEARCH_RESULTS) {
            final File entry = pending.removeFirst();
            final String id = entry.getAbsolutePath();
            final Path path;
            try {
                path = getFileForDocId(root, id);
            } catch (FileNotFoundException ignored) {
                continue;
            }
            if (!path.startsWith(parent)) continue;
            if (Files.isDirectory(path)) {
                if (remaining > 0 && visited.add(path)) {
                    try (var children = Files.newDirectoryStream(path)) {
                        var iterator = children.iterator();
                        while (remaining > 0 && iterator.hasNext()) {
                            pending.add(new File(entry, iterator.next().getFileName().toString()));
                            remaining--;
                        }
                    } catch (IOException | DirectoryIteratorException ignored) {
                        // An unreadable directory must not cut the search short in other branches.
                    }
                }
            } else if (entry.getName().toLowerCase(Locale.ROOT).contains(normalizedQuery) && visited.add(path)) {
                includeFile(result, root, id, path);
            }
        }

        return result;
    }

    @Override
    public boolean isChildDocument(String parentDocumentId, String documentId) {
        try {
            final Path root = realPath(baseDir.toPath());
            final Path parent = getDirectoryForDocId(root, parentDocumentId);
            if (!getFileForDocId(root, documentId).startsWith(parent)) return false;
            if (documentId.equals(parentDocumentId)) return true;

            // Deleting a link acts on its named entry, not on the resolved target.
            final Path entryParent = Paths.get(documentId).getParent();
            return entryParent != null && getDirectoryForDocId(root, entryParent.toString()).startsWith(parent);
        } catch (FileNotFoundException ignored) {
            return false;
        }
    }

    private static boolean isDescendant(Path parent, Path child) {
        return !child.equals(parent) && child.startsWith(parent); // Path prefixes match whole components.
    }

    private static Path getFileForDocId(Path root, String docId) throws FileNotFoundException {
        if (docId == null) throw new FileNotFoundException("Missing document ID");
        final Path path;
        try {
            path = Paths.get(docId);
        } catch (InvalidPathException e) {
            throw documentError("Invalid document ID: " + docId, e);
        }
        if (!path.isAbsolute()) throw new FileNotFoundException("Invalid document ID: " + docId);
        for (Path component : path) {
            if (component.toString().equals("..")) throw new FileNotFoundException("Invalid document ID: " + docId);
        }
        final Path resolved = realPath(path);
        if (!resolved.startsWith(root)) throw new FileNotFoundException("Document outside the root: " + docId);
        return resolved;
    }

    private static Path getDirectoryForDocId(Path root, String docId) throws FileNotFoundException {
        final Path path = getFileForDocId(root, docId);
        if (!Files.isDirectory(path)) throw new FileNotFoundException("Not a directory: " + docId);
        return path;
    }

    private Path getRegularFileForDocId(String docId) throws FileNotFoundException {
        Path path = getFileForDocId(realPath(baseDir.toPath()), docId);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
            throw new FileNotFoundException("Not a regular file: " + docId);
        return path;
    }

    private static boolean supportsThumbnail(String mimeType) {
        if (mimeType == null) return false;
        return switch (mimeType) {
            case "image/jpeg", "image/png", "image/gif", "image/webp", "image/bmp",
                 "image/x-ms-bmp", "image/x-icon", "image/x-ico", "image/vnd.microsoft.icon",
                 "image/heic", "image/heif", "image/avif" -> true;
            default -> false;
        };
    }

    private static Path realPath(Path path) throws FileNotFoundException {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            throw documentError("Document not accessible: " + path, e);
        }
    }

    private static FileNotFoundException documentError(String message, Exception cause) {
        FileNotFoundException result = new FileNotFoundException(message);
        result.initCause(cause);
        return result;
    }

    private static String getMimeType(File file, String name) {
        if (file.isDirectory()) {
            return Document.MIME_TYPE_DIR;
        } else {
            final int lastDot = name.lastIndexOf('.');
            if (lastDot >= 0) {
                final String extension = name.substring(lastDot + 1).toLowerCase(Locale.ROOT);
                final String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
                if (mime != null) return mime;
            }
            return "application/octet-stream";
        }
    }

    private static void includeFile(MatrixCursor result, Path root, String docId, Path path) {
        final File file = path.toFile();
        int flags = 0;
        if (file.isDirectory()) {
            if (file.canWrite()) flags |= Document.FLAG_DIR_SUPPORTS_CREATE;
        } else if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && file.canWrite()) {
            flags |= Document.FLAG_SUPPORTS_WRITE;
        }
        if (!path.equals(root) && new File(docId).getParentFile().canWrite()) flags |= Document.FLAG_SUPPORTS_DELETE;

        final String displayName = new File(docId).getName();
        final String mimeType = getMimeType(file, displayName);
        if (supportsThumbnail(mimeType) && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
            flags |= Document.FLAG_SUPPORTS_THUMBNAIL;

        final MatrixCursor.RowBuilder row = result.newRow();
        row.add(Document.COLUMN_DOCUMENT_ID, docId);
        row.add(Document.COLUMN_DISPLAY_NAME, displayName);
        row.add(Document.COLUMN_SIZE, file.length());
        row.add(Document.COLUMN_MIME_TYPE, mimeType);
        row.add(Document.COLUMN_LAST_MODIFIED, file.lastModified());
        row.add(Document.COLUMN_FLAGS, flags);
        row.add(Document.COLUMN_ICON, R.mipmap.ic_launcher);
    }

}

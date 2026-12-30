package com.termux.shared.file.filesystem;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import androidx.annotation.NonNull;

import com.termux.shared.logger.Logger;


public class FileTypes {

    /** Flags to represent regular, directory and symlink file types defined by {@link FileType} */
    public static final int FILE_TYPE_NORMAL_FLAGS = FileType.REGULAR.getValue() | FileType.DIRECTORY.getValue() | FileType.SYMLINK.getValue();

    /** Flags to represent any file type defined by {@link FileType} */
    public static final int FILE_TYPE_ANY_FLAGS = Integer.MAX_VALUE; // 1111111111111111111111111111111 (31 1's)

    public static String convertFileTypeFlagsToNamesString(int fileTypeFlags) {
        StringBuilder fileTypeFlagsStringBuilder = new StringBuilder();

        FileType[] fileTypes = {FileType.REGULAR, FileType.DIRECTORY, FileType.SYMLINK, FileType.CHARACTER, FileType.FIFO, FileType.BLOCK, FileType.UNKNOWN};
        for (FileType fileType : fileTypes) {
            if ((fileTypeFlags & fileType.getValue()) > 0)
                fileTypeFlagsStringBuilder.append(fileType.getName()).append(",");
        }

        String fileTypeFlagsString = fileTypeFlagsStringBuilder.toString();

        if (fileTypeFlagsString.endsWith(","))
            fileTypeFlagsString = fileTypeFlagsString.substring(0, fileTypeFlagsString.lastIndexOf(","));

        return fileTypeFlagsString;
    }

    /** Use lstat for the link itself (including dangling links), stat for its target. */
    @NonNull
    public static FileType getFileType(final String filePath, final boolean followLinks) {
        if (filePath == null || filePath.isEmpty()) return FileType.NO_EXIST;

        try {
            int mode = (followLinks ? Os.stat(filePath) : Os.lstat(filePath)).st_mode;
            if (OsConstants.S_ISREG(mode)) return FileType.REGULAR;
            if (OsConstants.S_ISDIR(mode)) return FileType.DIRECTORY;
            if (OsConstants.S_ISLNK(mode)) return FileType.SYMLINK;
            if (OsConstants.S_ISSOCK(mode)) return FileType.SOCKET;
            if (OsConstants.S_ISCHR(mode)) return FileType.CHARACTER;
            if (OsConstants.S_ISFIFO(mode)) return FileType.FIFO;
            if (OsConstants.S_ISBLK(mode)) return FileType.BLOCK;
            return FileType.UNKNOWN;
        } catch (Exception e) {
            if (e instanceof ErrnoException cause &&
                (cause.errno == OsConstants.ENOENT || cause.errno == OsConstants.ENOTDIR))
                return FileType.NO_EXIST;
            Logger.logError("Failed to get file type for file at path \"" + filePath + "\": " + e.getMessage());
            return FileType.UNKNOWN;
        }
    }

}

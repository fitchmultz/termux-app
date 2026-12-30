package com.termux.api.apis;

import android.content.Context;
import android.content.Intent;
import android.media.MediaScannerConnection;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.util.ResultReturner;
import com.termux.shared.logger.Logger;

import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public class MediaScannerAPI {

    private static final String LOG_TAG = "MediaScannerAPI";

    public static void onReceive(TermuxApiReceiver apiReceiver, final Context context, Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceive");

        final String[] filePaths = intent.getStringArrayExtra("paths");
        final boolean recursive = intent.getBooleanExtra("recursive", false);
        final Integer[] totalScanned = {0};
        final boolean verbose = intent.getBooleanExtra("verbose", false);

        ResultReturner.returnData(apiReceiver, context, intent, out -> {
            if (filePaths == null || filePaths.length == 0) {
                out.println("ERROR: No paths to scan");
                return;
            }
            List<String> paths = new ArrayList<>(filePaths.length);
            for (String filePath : filePaths) {
                if (filePath != null) paths.add(filePath.replace("\\,", ","));
            }
            if (paths.size() < filePaths.length) out.println("ERROR: Null scan paths ignored");
            if (paths.isEmpty()) return;

            scanFiles(out, context, paths.toArray(String[]::new), totalScanned, verbose);
            if (recursive) {
                for (String filePath : paths) {
                    scanFilesRecursively(out, context, new File(filePath), totalScanned, verbose);
                }
            }
            out.println(String.format(Locale.ENGLISH, "Finished scanning %d file(s)", totalScanned[0]));
        });
    }

    private static void scanFiles(PrintWriter out, Context context, String[] filePaths, Integer[] totalScanned, final Boolean verbose) {
        MediaScannerConnection.scanFile(
                context.getApplicationContext(),
                filePaths,
                null,
                (path, uri) -> Logger.logInfo(LOG_TAG, "'" + path + "'" + (uri != null ? " -> '" + uri + "'" : "")));

        if (verbose) for (String path : filePaths) {
                out.println(path);
        }

        totalScanned[0] += filePaths.length;
    }

    static void scanFilesRecursively(PrintWriter out, Context context, File root, Integer[] totalScanned, boolean verbose) {
        Deque<File> subDirs = new ArrayDeque<>();
        Set<String> visitedDirectories = new HashSet<>();
        subDirs.push(root);
        while (!subDirs.isEmpty()) {
            File currentPath = subDirs.pop();
            if (!currentPath.isDirectory() || !currentPath.canRead()) continue;

            File[] fileList;
            try {
                if (!visitedDirectories.add(currentPath.getCanonicalPath())) continue;
                fileList = currentPath.listFiles();
            } catch (IOException | SecurityException e) {
                Logger.logStackTraceWithMessage(LOG_TAG, String.format("Failed to open '%s'", currentPath.toString()), e);
                continue;
            }

            if (fileList != null && fileList.length > 0) {
                String[] filesToScan = new String[fileList.length];
                for (int i = 0; i < fileList.length; i++) {
                    filesToScan[i] = fileList[i].toString();
                    if (fileList[i].isDirectory()) subDirs.push(fileList[i]);
                }
                scanFiles(out, context, filesToScan, totalScanned, verbose);
            }
        }
    }
}
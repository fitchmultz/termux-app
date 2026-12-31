package com.termux.api.apis;

import android.graphics.Bitmap;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;

import static org.junit.Assert.assertTrue;

/** Solid-color PNG fixtures shared by image-decoding API tests. */
final class ApiTestBitmaps {
    private ApiTestBitmaps() {}

    static byte[] solidPngBytes(int width, int height, int argb) {
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        try {
            bitmap.eraseColor(argb);
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, baos));
            return baos.toByteArray();
        } finally {
            bitmap.recycle();
        }
    }

    static void writePngFile(File target, int width, int height, int argb) throws IOException {
        Files.write(target.toPath(), solidPngBytes(width, height, argb));
    }

    static Bitmap writeSolidPng(File target, int width, int height, int argb) throws IOException {
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(argb);
        try (FileOutputStream out = new FileOutputStream(target)) {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out));
        }
        return bitmap;
    }
}

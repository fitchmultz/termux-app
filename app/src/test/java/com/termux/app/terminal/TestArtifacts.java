package com.termux.app.terminal;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.View;

import org.junit.rules.TestWatcher;
import org.junit.runner.Description;
import org.robolectric.RuntimeEnvironment;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertTrue;

/** Owns only test-created frames, never pixels borrowed from the emulator. */
public final class TestArtifacts extends TestWatcher {
    private final List<Bitmap> frames = new ArrayList<>();
    private String suffix;

    @Override protected void starting(Description test) {
        suffix = "-" + test.getTestClass().getSimpleName() + "-sdk-" + RuntimeEnvironment.getApiLevel() + ".png";
    }

    Bitmap frame(int width, int height) {
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        frames.add(bitmap);
        return bitmap;
    }

    Bitmap render(View view) {
        Bitmap bitmap = frame(view.getWidth(), view.getHeight());
        view.draw(new Canvas(bitmap));
        return bitmap;
    }

    void capture(View view, String name) throws IOException {
        capture(render(view), name);
    }

    void capture(Bitmap bitmap, String name) throws IOException {
        Path directory = Files.createDirectories(Path.of("build", "reports", "tests", "workbench"));
        try (OutputStream output = Files.newOutputStream(directory.resolve(name + suffix))) {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output));
        }
    }

    // TestWatcher invokes finished in finally, including on draw and assertion failures.
    @Override protected void finished(Description test) {
        for (Bitmap frame : frames) frame.recycle();
        frames.clear();
    }
}

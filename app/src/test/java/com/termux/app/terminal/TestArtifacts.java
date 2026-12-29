package com.termux.app.terminal;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.View;

import org.junit.rules.TestWatcher;
import org.junit.runner.Description;

import java.util.ArrayList;
import java.util.List;

/** Owns only test-created frames, never pixels borrowed from the emulator. */
public final class TestArtifacts extends TestWatcher {
    private final List<Bitmap> frames = new ArrayList<>();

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

    // TestWatcher invokes finished in finally, including on draw and assertion failures.
    @Override protected void finished(Description test) {
        for (Bitmap frame : frames) frame.recycle();
        frames.clear();
    }
}

package com.termux.terminal;

import android.graphics.Bitmap;
import android.graphics.Canvas;

import java.util.Arrays;

/**
 * A terminal sixel received via `DCS q s..s ST` or `DCS P1; P2; P3; q s..s ST`.
 *
 * **See Also:**
 * - `TerminalEmulator.ESC_DCS__SIXEL`
 * - https://vt100.net/docs/vt3xx-gp/chapter14.html
 * - https://en.wikipedia.org/wiki/Sixel
 * - https://www.digiater.nl/openvms/decus/vax90b1/krypton-nasa/all-about-sixels.text
 */
public class TerminalSixel {

    public static final String LOG_TAG = "TerminalSixel";

    public static final int[] SIXEL__INITIAL_COLOR_MAP = {
        0xFF000000, 0xFF3333CC, 0xFFCC2323, 0xFF33CC33, 0xFFCC33CC, 0xFF33CCCC, 0xFFCCCC33, 0xFF777777,
        0xFF444444, 0xFF565699, 0xFF994444, 0xFF569956, 0xFF995699, 0xFF569999, 0xFF999956, 0xFFCCCCCC
    };

    /** A sixel is a group of six pixels in a vertical column. */
    public static final int SIXEL__LINE_LEN = 6;

    /** A repeat cannot exceed the largest drawable bitmap axis, regardless of compression. */
    public static final int SIXEL__MAX_REPEAT = TerminalBitmap.MAX_BITMAP_DIMENSION;

    private static final long MAX_DOUBLE_GROWTH_PIXELS = 1024L * 1024; // 4 MiB of ARGB_8888


    protected final TerminalSessionClient mClient;

    protected Bitmap mBitmap;

    protected int mWidth;
    protected int mHeight;

    protected int mCurX;
    protected int mCurY;

    protected final int[] mColorMap;
    protected int mColor;
    protected boolean mOpaqueBackground;
    protected int mBackgroundColor;
    protected int mAspectRatioNum = 1;
    protected int mAspectRatioDen = 1;
    private int[] mBand;
    private int mBandY = -1;
    private int mBandDirtyMinX = Integer.MAX_VALUE, mBandDirtyMaxX;


    protected TerminalSixel(TerminalSessionClient client, Bitmap bitmap) {
        this(client, bitmap, false, 0);
    }

    protected TerminalSixel(TerminalSessionClient client, Bitmap bitmap,
                            boolean opaqueBackground, int backgroundColor) {
        mClient = client;
        mBitmap = bitmap;

        mWidth = 0;
        mHeight = 0;
        mCurX = 0;
        mCurY = 0;

        mColorMap = new int[256];
        Arrays.fill(mColorMap, 0xFF000000);
        System.arraycopy(SIXEL__INITIAL_COLOR_MAP, 0, mColorMap, 0, 16);
        mColor = mColorMap[0];

        mOpaqueBackground = opaqueBackground;
        mBackgroundColor = opaqueBackground ? (backgroundColor | 0xFF000000) : 0;
    }


    public static TerminalSixel build(TerminalSessionClient client, int bitmapWidth, int bitmapHeight) {
        return build(client, bitmapWidth, bitmapHeight, false, 0);
    }

    public static TerminalSixel build(TerminalSessionClient client, int bitmapWidth, int bitmapHeight,
                                      boolean opaqueBackground, int backgroundColor) {
        if (!TerminalBitmap.isBitmapSizeValid(bitmapWidth, bitmapHeight)) {
            Logger.logError(client, LOG_TAG, "Invalid initial sixel bitmap dimensions");
            return null;
        }
        try {
            Bitmap bitmap = TerminalBitmap.allocateBitmap(bitmapWidth, bitmapHeight);
            if (bitmap == null) {
                Logger.logError(client, LOG_TAG, "Invalid initial sixel bitmap dimensions");
                return null;
            }
            int fillColor = opaqueBackground ? (backgroundColor | 0xFF000000) : 0;
            bitmap.eraseColor(fillColor);
            return new TerminalSixel(client, bitmap, opaqueBackground, fillColor);
        } catch (RuntimeException | OutOfMemoryError e) {
            Logger.logError(client, LOG_TAG, "Create sixel bitmap failed");
            return null;
        }
    }


    public TerminalSessionClient getClient() {
        return mClient;
    }

    /**
     * Borrows this decoder's working bitmap without transferring ownership.
     * The decoder may mutate or replace it while parsing; callers must not mutate or recycle it.
     * Reading belongs on the parser's owning thread. This is not a completed-screen snapshot.
     */
    public Bitmap getBitmap() {
        flushBand();
        return mBitmap;
    }

    /** End parsing and transfer the working pixels to the caller. */
    Bitmap finishBitmap() {
        Bitmap bitmap = getBitmap();
        mBitmap = null;
        mBand = null;
        return bitmap;
    }

    public int getWidth() {
        return mWidth;
    }

    public int getHeight() {
        return mHeight;
    }

    public int getCurX() {
        return mCurX;
    }

    public int getCurY() {
        return mCurY;
    }

    public int[] getColorMap() {
        return mColorMap;
    }

    public int getColor() {
        return mColor;
    }

    public boolean isOpaqueBackground() {
        return mOpaqueBackground;
    }

    public int getBackgroundColor() {
        return mBackgroundColor;
    }

    public void setPixelAspectRatio(int numerator, int denominator) {
        if (numerator > 0 && denominator > 0) {
            mAspectRatioNum = numerator;
            mAspectRatioDen = denominator;
        }
    }

    public int getPixelAspectRatioNumerator() {
        return mAspectRatioNum;
    }

    public int getPixelAspectRatioDenominator() {
        return mAspectRatioDen;
    }


    public boolean readData(int codePoint, int repeat) {
        if (mBitmap == null || mBitmap.isRecycled()) return false;
        return readDataChecked(codePoint, repeat);
    }

    boolean readDataChecked(int codePoint, int repeat) {
        if (repeat < 0 || repeat > SIXEL__MAX_REPEAT) {
            Logger.logError(mClient, LOG_TAG, "Invalid sixel repeat count");
            return false;
        }

        // Graphics Carriage Return: overprint the same sixel line from the left margin.
        if (codePoint == '$') {
            if (repeat == 0) return true;
            mCurX = 0;
            return true;
        }

        // Graphics New Line: bound even a stream of newlines which paints no pixels.
        if (codePoint == '-') {
            if (repeat == 0) return true;
            long newY = (long) mCurY + SIXEL__LINE_LEN;
            if (newY > TerminalBitmap.MAX_BITMAP_DIMENSION) return false;
            try {
                flushBand();
                mCurX = 0;
                mCurY = (int) newY;
                return true;
            } catch (RuntimeException | OutOfMemoryError e) {
                Logger.logError(mClient, LOG_TAG, "Draw sixel pixels failed");
                return false;
            }
        }

        // Validate BEFORE growing the bitmap. Only '?' through '~' encode sixel pixels.
        if (codePoint < '?' || codePoint > '~') return false;
        if (repeat == 0) return true;
        if (mBitmap == null || mBitmap.isRecycled()) return false;
        long requiredWidth = (long) mCurX + repeat;
        long requiredHeight = (long) mCurY + SIXEL__LINE_LEN;
        long width = Math.max(mWidth, requiredWidth), height = Math.max(mHeight, requiredHeight);
        if (!TerminalBitmap.isBitmapSizeValid(width, height)) {
            Logger.logError(mClient, LOG_TAG, "Sixel data exceeds drawable bitmap dimensions or byte count");
            return false;
        }

        try {
            int bitmapWidth = mBitmap.getWidth(), bitmapHeight = mBitmap.getHeight();
            if (width > bitmapWidth || height > bitmapHeight) {
                RasterSize grown = growRaster(bitmapWidth, bitmapHeight, (int) width, (int) height);
                if (!replaceBitmap(grown.width(), grown.height())) return false;
            }

            int bits = codePoint - '?';
            if (bits != 0) {
                int stride = prepareBand((int) requiredWidth);
                // Clear bits preserve earlier color passes after '$'.
                while (bits != 0) {
                    int row = Integer.numberOfTrailingZeros(bits) * stride;
                    Arrays.fill(mBand, row + mCurX, row + (int) requiredWidth, mColor);
                    bits &= bits - 1;
                }
                mBandDirtyMinX = Math.min(mBandDirtyMinX, mCurX);
                mBandDirtyMaxX = Math.max(mBandDirtyMaxX, (int) requiredWidth);
            }
        } catch (RuntimeException | OutOfMemoryError e) {
            Logger.logError(mClient, LOG_TAG, "Draw sixel pixels failed");
            return false;
        }
        mCurX = (int) requiredWidth;
        mWidth = Math.max(mWidth, mCurX);
        mHeight = Math.max(mHeight, (int) requiredHeight);
        return true;
    }

    record RasterSize(int width, int height) {}

    /** Choose new capacity after validating the required painted and declared extents. */
    static RasterSize growRaster(int bitmapWidth, int bitmapHeight, int width, int height) {
        boolean large = Math.max((long) bitmapWidth * bitmapHeight, (long) width * height) > MAX_DOUBLE_GROWTH_PIXELS;
        long newWidth = grownAxis(bitmapWidth, width, large);
        long newHeight = grownAxis(bitmapHeight, height, large);
        long pixelLimit = TerminalBitmap.MAX_BITMAP_SIZE / 4L;
        // Prioritize headroom on the axis that ran out, while retaining all
        // painted and declared pixels. Unused capacity on the other axis may shrink.
        if (width > bitmapWidth) {
            newWidth = Math.min(newWidth, pixelLimit / height);
            newHeight = Math.min(newHeight, pixelLimit / newWidth);
        } else {
            newHeight = Math.min(newHeight, pixelLimit / width);
            newWidth = Math.min(newWidth, pixelLimit / newHeight);
        }
        return new RasterSize((int) newWidth, (int) newHeight);
    }

    private static long grownAxis(int capacity, int required, boolean large) {
        if (required <= capacity) {
            // Trim idle space on large rasters, but leave enough reserve to avoid copying
            // on every band when growth alternates between the two axes.
            return large ? Math.min(capacity, required + Math.max(1, required / 8)) : capacity;
        }
        int headroom = large ? Math.max(1, capacity / 4) : capacity;
        return Math.min(TerminalBitmap.MAX_BITMAP_DIMENSION, Math.max(required, capacity + headroom));
    }

    private int prepareBand(int requiredWidth) {
        int stride = mBand == null ? 0 : mBand.length / SIXEL__LINE_LEN;
        int fill = mOpaqueBackground ? mBackgroundColor : 0;
        if (requiredWidth > stride) {
            int width = mBitmap.getWidth();
            int[] band = new int[width * SIXEL__LINE_LEN];
            if (fill != 0) Arrays.fill(band, fill);
            if (mBand != null && mBandY == mCurY) {
                for (int row = 0; row < SIXEL__LINE_LEN; row++) {
                    System.arraycopy(mBand, row * stride, band, row * width, stride);
                }
            }
            mBand = band;
            stride = width;
        } else if (mBandY != mCurY) {
            Arrays.fill(mBand, fill);
        }
        mBandY = mCurY;
        return stride;
    }

    private void flushBand() {
        if (mBandDirtyMaxX == 0) return;
        mBitmap.setPixels(mBand, mBandDirtyMinX, mBand.length / SIXEL__LINE_LEN,
            mBandDirtyMinX, mBandY, mBandDirtyMaxX - mBandDirtyMinX, SIXEL__LINE_LEN);
        mBandDirtyMinX = Integer.MAX_VALUE;
        mBandDirtyMaxX = 0;
    }

    private boolean replaceBitmap(int width, int height) {
        flushBand();
        if (width == mBitmap.getWidth() && height == mBitmap.getHeight()) return true;
        Bitmap resized;
        if (mOpaqueBackground) {
            resized = TerminalBitmap.allocateBitmap(width, height);
            if (resized == null) return false;
            try {
                resized.eraseColor(mBackgroundColor);
                new Canvas(resized).drawBitmap(mBitmap, 0, 0, null);
            } catch (RuntimeException | OutOfMemoryError e) {
                resized.recycle();
                throw e;
            }
        } else {
            resized = TerminalBitmap.resizeBitmap(LOG_TAG, "sixel", mClient, mBitmap, width, height);
            if (resized == null) return false;
        }
        if (resized != mBitmap) {
            mBitmap.recycle();
            mBitmap = resized;
        }
        return true;
    }

    /** Reserve/declare raster extents without trusting input dimensions or overflowing int. */
    public boolean resize(int sixelWidth, int sixelHeight) {
        if (mBitmap == null || mBitmap.isRecycled() ||
            !TerminalBitmap.isBitmapSizeValid(sixelWidth, sixelHeight)) {
            return false;
        }

        int width = Math.max(mWidth, sixelWidth);
        int height = Math.max(mHeight, sixelHeight);
        if (!TerminalBitmap.isBitmapSizeValid(width, height)) return false;

        int bitmapWidth = Math.max(mBitmap.getWidth(), width);
        int bitmapHeight = Math.max(mBitmap.getHeight(), height);
        if (!TerminalBitmap.isBitmapSizeValid(bitmapWidth, bitmapHeight)) {
            bitmapWidth = width;
            bitmapHeight = height;
        }
        if (bitmapWidth != mBitmap.getWidth() || bitmapHeight != mBitmap.getHeight()) {
            try {
                if (!replaceBitmap(bitmapWidth, bitmapHeight)) return false;
            } catch (RuntimeException | OutOfMemoryError e) {
                Logger.logError(mClient, LOG_TAG, "Draw sixel pixels failed");
                return false;
            }
        }
        mWidth = width;
        mHeight = height;
        return true;
    }

    public void setColor(int color) {
        if (color >= 0 && color < mColorMap.length) mColor = mColorMap[color];
    }

    public void setRGBColor(int color, int r, int g, int b) {
        if (color >= 0 && color < mColorMap.length &&
            r >= 0 && r <= 100 && g >= 0 && g <= 100 && b >= 0 && b <= 100) {
            // Validate before multiplying: negative or overflowing components must not alter
            // adjacent ARGB components if a caller passes malformed color parameters.
            mColor = 0xff000000
                | (((r * 255 + 50) / 100) << 16)
                | (((g * 255 + 50) / 100) << 8)
                | ((b * 255 + 50) / 100);
            mColorMap[color] = mColor;
        }
    }

    /**
     * Define a color register using DEC VT3xx HLS coordinates:
     * hue 0..360 (0°=blue, 120°=red, 240°=green), lightness 0..100, saturation 0..100.
     */
    public void setHLSColor(int color, int h, int l, int s) {
        if (color >= 0 && color < mColorMap.length &&
            h >= 0 && h <= 360 && l >= 0 && l <= 100 && s >= 0 && s <= 100) {
            mColor = hlsToArgb(h, l, s);
            mColorMap[color] = mColor;
        }
    }

    static int hlsToArgb(int h, int l, int s) {
        if (s == 0) {
            int gray = (l * 255 + 50) / 100;
            return 0xff000000 | (gray << 16) | (gray << 8) | gray;
        }
        double lf = l / 100.0;
        double sf = s / 100.0;
        double max = lf <= 0.5 ? lf * (1.0 + sf) : lf + sf - lf * sf;
        double min = 2.0 * lf - max;
        double range = max - min;
        // DEC hue wheel: 0°=blue, 120°=red, 240°=green -> rotate by +240° to standard 0°=red.
        int standardHue = (h + 240) % 360;
        double hp = standardHue / 60.0;
        double r, g, b;
        if (hp < 1.0) {
            r = max; g = min + range * hp; b = min;
        } else if (hp < 2.0) {
            r = min + range * (2.0 - hp); g = max; b = min;
        } else if (hp < 3.0) {
            r = min; g = max; b = min + range * (hp - 2.0);
        } else if (hp < 4.0) {
            r = min; g = min + range * (4.0 - hp); b = max;
        } else if (hp < 5.0) {
            r = min + range * (hp - 4.0); g = min; b = max;
        } else {
            r = max; g = min; b = min + range * (6.0 - hp);
        }
        int ri = Math.max(0, Math.min(255, (int) Math.round(r * 255.0)));
        int gi = Math.max(0, Math.min(255, (int) Math.round(g * 255.0)));
        int bi = Math.max(0, Math.min(255, (int) Math.round(b * 255.0)));
        return 0xff000000 | (ri << 16) | (gi << 8) | bi;
    }

}

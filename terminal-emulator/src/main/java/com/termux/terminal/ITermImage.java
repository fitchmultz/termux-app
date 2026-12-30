package com.termux.terminal;

import java.util.Arrays;

/**
 * An iTerm image received via `OSC 1337`.
 *
 * - https://iterm2.com/documentation-images.html
 */
public class ITermImage {

    public static final String LOG_TAG = "ITermImage";

    /**
     * Apply upstream's existing OSC image-payload maximum to the whole multipart transfer,
     * including whitespace, not independently to each FilePart. This is not an iTerm protocol
     * or app-heap guarantee: upstream sets MAX_BITMAP_SIZE plus header space for OSC 1337.
     * https://github.com/termux/termux-app/blob/3b270134a50ee50804fc722f6e17d3eac7e12407/terminal-emulator/src/main/java/com/termux/terminal/TerminalEmulator.java#L2704-L2714
     */
    public static final int MAX_ENCODED_IMAGE_SIZE = TerminalBitmap.MAX_BITMAP_SIZE;

    /** Maximum decoded bytes achievable from {@link #MAX_ENCODED_IMAGE_SIZE} base64 characters. */
    static final int MAX_DECODED_IMAGE_SIZE = (int) ((MAX_ENCODED_IMAGE_SIZE / 4L) * 3L);


    /** The {@link Enum} that defines {@link ITermImage} state. */
    public enum ImageState {
        INIT("init", 0),
        ARGUMENTS_READ("arguments_read", 1),
        IMAGE_READING("image_reading", 2),
        IMAGE_READ("image_read", 3),
        IMAGE_DECODED("image_decoded", 4),
        FAILED("failed", 5);

        private final String name;
        private final int value;

        ImageState(final String name, final int value) {
            this.name = name;
            this.value = value;
        }

        public String getName() {
            return name;
        }

        public int getValue() {
            return value;
        }
    }


    protected final TerminalSessionClient mClient;
    protected final boolean mIsMultipart;

    protected int mWidth = -1;
    protected int mHeight = -1;
    protected boolean mInline = false;
    protected boolean mPreserveAspectRatio = true;

    private byte[] mImageData;
    private int mEncodedLength, mImageLength, mBase64Bits, mBase64Accumulator, mBase64Padding;
    protected byte[] mDecodedImage;

    protected ImageState mCurrentState = ImageState.INIT;
    protected ImageState mPreviousState = ImageState.INIT;


    protected ITermImage(TerminalSessionClient client, boolean isMultiPart) {
        mClient = client;
        mIsMultipart = isMultiPart;
    }


    public TerminalSessionClient getClient() {
        return mClient;
    }

    public boolean isMultipart() {
        return mIsMultipart;
    }

    public int getWidth() {
        return mWidth;
    }

    public int getHeight() {
        return mHeight;
    }

    public boolean isInline() {
        return mInline;
    }

    public boolean shouldPreserveAspectRatio() {
        return mPreserveAspectRatio;
    }

    public byte[] getDecodedImage() {
        return mDecodedImage;
    }

    public synchronized ImageState getCurrentState() {
        return mCurrentState;
    }

    public synchronized ImageState getPreviousState() {
        return mPreviousState;
    }


    protected synchronized boolean setState(ImageState newState) {
        if (newState.getValue() < mCurrentState.getValue() || mCurrentState == ImageState.IMAGE_DECODED) {
            Logger.logError(mClient, LOG_TAG,
                "Invalid image state transition from " + mCurrentState.getName() + " to " + newState.getName());
            return false;
        }
        if (mCurrentState != ImageState.FAILED) mPreviousState = mCurrentState;
        mCurrentState = newState;
        return true;
    }

    private void clearImageData() {
        mImageData = null;
        mEncodedLength = mImageLength = mBase64Bits = mBase64Accumulator = mBase64Padding = 0;
    }

    static int nextDecodedBufferCapacity(int currentLength) {
        return (int) Math.min(MAX_DECODED_IMAGE_SIZE, Math.max(4096L, 2L * currentLength));
    }

    private static boolean canAppendEncodedImage(int currentLength, int additionalLength) {
        return currentLength >= 0 && additionalLength >= 0 && currentLength <= MAX_ENCODED_IMAGE_SIZE &&
            additionalLength <= MAX_ENCODED_IMAGE_SIZE - currentLength;
    }

    protected synchronized boolean setStateFailed(String error) {
        // Callers supply fixed diagnostic text only. Never log OSC arguments, encoded data,
        // decoded bytes or decoder exception messages/stack traces containing image payloads.
        if (error != null) Logger.logError(mClient, LOG_TAG, error);
        if (!setState(ImageState.FAILED)) return false;
        clearImageData();
        mDecodedImage = null;
        return true;
    }

    protected synchronized boolean ensureState(ImageState expectedState) {
        return ensureState(expectedState, null);
    }

    protected synchronized boolean ensureState(ImageState expectedState, String functionName) {
        if (mCurrentState != expectedState) {
            Logger.logError(mClient, LOG_TAG,
                "Current image state is " + mCurrentState.getName() + ", expected " + expectedState.getName() +
                (functionName != null ? " in " + functionName : "") +
                " for " + (mIsMultipart ? "multipart" : "singlepart") + " image");
            return false;
        }
        return true;
    }

    public synchronized boolean isArgumentsRead() {
        return mCurrentState == ImageState.ARGUMENTS_READ;
    }

    public synchronized boolean isImageReading() {
        return mCurrentState == ImageState.IMAGE_READING;
    }

    public synchronized boolean isImageRead() {
        return mCurrentState == ImageState.IMAGE_READ;
    }

    public synchronized boolean isImageDecoded() {
        return mCurrentState == ImageState.IMAGE_DECODED;
    }


    private static boolean equalsAsciiIgnoreCase(CharSequence value, int start, int end, String expected) {
        if (start < 0 || end < start || end > value.length() || end - start != expected.length()) return false;
        for (int i = 0; i < expected.length(); i++) {
            char ch = value.charAt(start + i);
            if (ch >= 'A' && ch <= 'Z') ch += 'a' - 'A';
            if (ch != expected.charAt(i)) return false;
        }
        return true;
    }

    private static int parseDimension(CharSequence value, int start, int end, int cellSize, int cells) {
        if (equalsAsciiIgnoreCase(value, start, end, "auto")) return -1;
        int unitPixels = cellSize;
        boolean percent = false;
        int numberEnd = end;
        if (end - start >= 2 && equalsAsciiIgnoreCase(value, end - 2, end, "px")) {
            unitPixels = 1;
            numberEnd -= 2;
        } else if (end > start && value.charAt(end - 1) == '%') {
            percent = true;
            numberEnd--;
        }
        if (numberEnd <= start || unitPixels <= 0 || (percent && cells <= 0))
            throw new IllegalArgumentException("Invalid image dimension");
        // Parse directly from the caller's builder. Even a million leading zeros or an
        // unknown million-character key must not allocate a full-size substring copy.
        long number = 0;
        for (int i = start; i < numberEnd; i++) {
            char digit = value.charAt(i);
            if (digit < '0' || digit > '9' || number > (Long.MAX_VALUE - (digit - '0')) / 10) {
                throw new IllegalArgumentException("Invalid image dimension");
            }
            number = number * 10 + digit - '0';
        }
        double pixels = number * (double) unitPixels;
        if (percent) pixels = pixels * cells / 100.0;
        if (number <= 0 || !Double.isFinite(pixels) || pixels > TerminalBitmap.MAX_BITMAP_DIMENSION) {
            throw new IllegalArgumentException("Image dimension exceeds limit");
        }
        return Math.max(1, (int) pixels);
    }

    public synchronized int readArguments(TerminalEmulator terminalEmulator, StringBuilder oscArgs, int index) {
        if (!ensureState(ImageState.INIT, "readArguments")) return -1;
        if (terminalEmulator == null || oscArgs == null || index < 0 || index > oscArgs.length()) {
            setStateFailed("Invalid image argument range");
            return -1;
        }

        try {
            while (index < oscArgs.length()) {
                char ch = oscArgs.charAt(index);
                if (ch == ':' && !mIsMultipart) break;
                if (ch == ' ') {
                    index++;
                    continue;
                }

                // Scan this field once. Searching for the final ':' again for every
                // short argument would make a large, repeated-argument header quadratic.
                int equals = -1;
                int end = index;
                while (end < oscArgs.length()) {
                    char fieldChar = oscArgs.charAt(end);
                    if (fieldChar == ';' || (!mIsMultipart && fieldChar == ':')) break;
                    if (fieldChar == '=' && equals < 0) equals = end;
                    end++;
                }
                boolean colon = end < oscArgs.length() && oscArgs.charAt(end) == ':';
                if (equals <= index || equals >= end || (!mIsMultipart && end == oscArgs.length())) {
                    setStateFailed("Invalid image argument syntax");
                    return -1;
                }

                // Compare short known keys in-place. Unknown keys/values (including names
                // and declared file sizes) never allocate copies or supply allocation hints.
                if (equalsAsciiIgnoreCase(oscArgs, index, equals, "inline")) {
                    mInline = end == equals + 2 && oscArgs.charAt(equals + 1) == '1';
                } else if (equalsAsciiIgnoreCase(oscArgs, index, equals, "preserveaspectratio")) {
                    mPreserveAspectRatio = !(end == equals + 2 && oscArgs.charAt(equals + 1) == '0');
                } else if (equalsAsciiIgnoreCase(oscArgs, index, equals, "width")) {
                    mWidth = parseDimension(oscArgs, equals + 1, end,
                        terminalEmulator.getCellWidthPixels(), terminalEmulator.getColumns());
                } else if (equalsAsciiIgnoreCase(oscArgs, index, equals, "height")) {
                    mHeight = parseDimension(oscArgs, equals + 1, end,
                        terminalEmulator.getCellHeightPixels(), terminalEmulator.getRows());
                }

                index = end;
                if (colon) break;
                if (index < oscArgs.length()) index++;
            }
            setState(ImageState.ARGUMENTS_READ);
            return index;
        } catch (RuntimeException | OutOfMemoryError e) {
            setStateFailed("Invalid image arguments");
            return -1;
        }
    }


    private boolean appendImage(StringBuilder oscArgs, int index) {
        if (oscArgs == null || index < 0 || index > oscArgs.length()) {
            setStateFailed("Invalid image payload range");
            return false;
        }
        int length = oscArgs.length() - index;
        if (!canAppendEncodedImage(mEncodedLength, length)) {
            setStateFailed("Encoded image exceeds aggregate size limit");
            return false;
        }
        mEncodedLength += length; // Whitespace counts toward the aggregate wire limit.
        try {
            for (int i = index; i < oscArgs.length(); i++) {
                char ch = oscArgs.charAt(i);
                if (ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n') continue;
                if (ch == '=') {
                    if (mBase64Padding < 3) mBase64Padding++;
                    continue;
                }
                int value = ch >= 'A' && ch <= 'Z' ? ch - 'A'
                    : ch >= 'a' && ch <= 'z' ? ch - 'a' + 26
                    : ch >= '0' && ch <= '9' ? ch - '0' + 52 : ch == '+' ? 62 : ch == '/' ? 63 : -1;
                if (value < 0) {
                    setStateFailed("Invalid base64 image character");
                    return false;
                }
                if (mBase64Padding != 0) {
                    setStateFailed("Invalid base64 padding");
                    return false;
                }
                mBase64Accumulator = (mBase64Accumulator << 6) | value;
                mBase64Bits += 6;
                if (mBase64Bits < 8) continue;
                mBase64Bits -= 8;
                if (mImageLength >= MAX_DECODED_IMAGE_SIZE) {
                    setStateFailed("Decoded image exceeds size limit");
                    return false;
                }
                if (mImageData == null || mImageLength == mImageData.length) {
                    int capacity = nextDecodedBufferCapacity(mImageLength);
                    mImageData = mImageData == null ? new byte[capacity] : Arrays.copyOf(mImageData, capacity);
                }
                mImageData[mImageLength++] = (byte) (mBase64Accumulator >>> mBase64Bits);
            }
            return true;
        } catch (RuntimeException | OutOfMemoryError e) {
            setStateFailed("Collecting encoded image failed");
            return false;
        }
    }

    public synchronized boolean readImage(StringBuilder oscArgs, int index) {
        if (!mIsMultipart) {
            if (!ensureState(ImageState.ARGUMENTS_READ, "readImage")) return false;
            if (oscArgs == null || index < 0 || index >= oscArgs.length() || oscArgs.charAt(index) != ':') {
                setStateFailed("Missing singlepart image separator");
                return false;
            }
            setState(ImageState.IMAGE_READING);
            if (!appendImage(oscArgs, index + 1)) return false;
            if (mEncodedLength == 0) {
                setStateFailed("Empty singlepart image");
                return false;
            }
            setState(ImageState.IMAGE_READ);
            return true;
        }

        if (mCurrentState != ImageState.IMAGE_READING && !ensureState(ImageState.ARGUMENTS_READ, "readImage")) {
            return false;
        }
        setState(ImageState.IMAGE_READING);
        // Empty FilePart is valid and must not fail an otherwise valid multipart transfer.
        return appendImage(oscArgs, index);
    }

    public synchronized boolean setMultiPartImageRead() {
        if (!mIsMultipart) {
            Logger.logError(mClient, LOG_TAG, "Multipart image end for a singlepart image");
            return false;
        }
        if (!ensureState(ImageState.IMAGE_READING, "setMultiPartImageRead")) return false;
        return setState(ImageState.IMAGE_READ);
    }


    public synchronized boolean decodeImage() {
        if (!ensureState(ImageState.IMAGE_READ, "decodeImage")) return false;
        try {
            if (mBase64Bits == 6 || (mBase64Padding != 0 &&
                (mBase64Padding > 2 || mBase64Bits != 2 * mBase64Padding))) {
                setStateFailed("Failed to decode base64 image");
                return false;
            }
            if (mImageLength < 2) {
                setStateFailed("Decoded image is empty or exceeds size limit");
                return false;
            }
            mDecodedImage = mImageLength == mImageData.length ? mImageData : Arrays.copyOf(mImageData, mImageLength);
            clearImageData();
            return setState(ImageState.IMAGE_DECODED);
        } catch (RuntimeException | OutOfMemoryError e) {
            setStateFailed("Failed to decode base64 image");
            return false;
        }
    }

}

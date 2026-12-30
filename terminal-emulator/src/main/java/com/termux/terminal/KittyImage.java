package com.termux.terminal;

import java.util.ArrayList;
import java.util.Arrays;

/**
 * Direct-data Kitty graphics frontend, selectively adapted from upstream PR5238 at
 * 27eea1b963dce732e62d4f89ae0a9b71b86a0168 (KittyImage's streaming decoder).
 * https://sw.kovidgoyal.net/kitty/graphics-protocol/
 * Pixels and placements use TerminalBitmap/TerminalBuffer, not a second renderer.
 */
final class KittyImage {
    static final int MAX_PNG_CHUNK_SIZE = 4 * 1024 * 1024;
    char action = 't', delete = 'a';
    int format = 32, quiet, columns, rows;
    long pixelWidth, pixelHeight;
    long sourceX, sourceY, sourceWidth, sourceHeight;
    long imageId, placementId;
    boolean more, noMove, hasQuiet, continuation = true;
    String error;
    private byte[] data;
    private ArrayList<byte[]> chunks;
    private int chunkOffset, length, bits, accumulator, padding, base64Length, expectedLength;

    KittyImage(StringBuilder header) {
        // Continue reading after an error so a later i/q still identifies/silences the reply.
        boolean hasMore = false;
        int start = 0;
        while (start < header.length()) {
            int end = header.indexOf(",", start);
            if (end < 0) end = header.length();
            if (end - start < 3 || header.charAt(start + 1) != '=') {
                fail("EINVAL");
            } else {
                char key = header.charAt(start);
                String value = header.substring(start + 2, end);
                try {
                    switch (key) {
                        case 'a':
                            continuation = false;
                            action = character(value);
                            if ("tTpqd".indexOf(action) < 0) fail("ENOTSUP");
                            break;
                        case 'd':
                            continuation = false;
                            delete = character(value);
                            if ("aAiI".indexOf(delete) < 0) fail("ENOTSUP");
                            break;
                        case 't': continuation = false; if (character(value) != 'd') fail("ENOTSUP"); break;
                        case 'o': case 'e': continuation = false; fail("ENOTSUP"); break;
                        case 'f':
                            continuation = false;
                            format = (int) number(value, 100);
                            if (format != 24 && format != 32 && format != 100) fail("ENOTSUP");
                            break;
                        case 'i': continuation = false; imageId = number(value, 0xffffffffL); break;
                        case 'p': continuation = false; placementId = number(value, 0xffffffffL); break;
                        case 'm': more = number(value, 1) == 1; hasMore = true; break;
                        case 'q': quiet = (int) number(value, 2); hasQuiet = true; break;
                        case 'C': continuation = false; noMove = number(value, 1) == 1; break;
                        case 'c': continuation = false; columns = (int) number(value, TerminalBitmap.MAX_BITMAP_CELLS); break;
                        case 'r': continuation = false; rows = (int) number(value, TerminalBitmap.MAX_BITMAP_CELLS); break;
                        case 's': continuation = false; pixelWidth = number(value, 0xffffffffL); break;
                        case 'v': continuation = false; pixelHeight = number(value, 0xffffffffL); break;
                        case 'x': continuation = false; sourceX = number(value, 0xffffffffL); break;
                        case 'y': continuation = false; sourceY = number(value, 0xffffffffL); break;
                        case 'w': continuation = false; sourceWidth = number(value, 0xffffffffL); break;
                        case 'h': continuation = false; sourceHeight = number(value, 0xffffffffL); break;
                        // Do not silently turn virtual/relative/offset/stacked placements into
                        // ordinary cell images. Zero/default values require no extra capability.
                        case 'I': case 'U': case 'P': case 'Q': case 'X': case 'Y':
                        case 'H': case 'V': case 'z': case 'S': case 'O':
                            continuation = false;
                            if (!value.equals("0")) fail("ENOTSUP");
                            break;
                        default: break; // Unknown extension keys are ignored by the protocol.
                    }
                } catch (IllegalArgumentException invalid) {
                    fail("EINVAL");
                }
            }
            start = end + 1;
        }
        if (!hasMore && error == null) continuation = false;
        if (more && action != 't' && action != 'T' && action != 'q') fail("EINVAL");
    }

    private static char character(String value) {
        if (value.length() != 1) throw new IllegalArgumentException();
        return value.charAt(0);
    }

    private static long number(String value, long maximum) {
        if (value.isEmpty() || value.length() > 10) throw new IllegalArgumentException();
        long result = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') throw new IllegalArgumentException();
            result = result * 10 + c - '0';
        }
        if (result > maximum) throw new IllegalArgumentException();
        return result;
    }

    void fail(String code) {
        if (error == null) error = code;
        data = null; // Failed/cancelled transfers never retain their large partial payload.
        chunks = null;
        chunkOffset = 0;
    }

    void continueWith(KittyImage next) {
        more = next.more;
        if (next.hasQuiet) quiet = next.quiet;
        if (next.error != null) fail(next.error);
    }

    void start() {
        if (error != null || action == 'p' || action == 'd' || data != null || chunks != null) return;
        if (format != 100) {
            if (!TerminalBitmap.isBitmapSizeValid(pixelWidth, pixelHeight)) {
                fail("EINVAL");
                return;
            }
            expectedLength = (int) (pixelWidth * pixelHeight * (format / 8));
        }
    }

    /** Decode incrementally across APC/PTY boundaries; no Base64 text copy is retained. */
    void read(int c) {
        if (error != null) return;
        if (action == 'p' || action == 'd') { fail("EINVAL"); return; }
        if (c == ' ' || c == '\t' || c == '\r' || c == '\n') return;
        if (c == '=') {
            if (++padding > 2) { fail("EBADDATA"); return; }
            base64Length++;
            return;
        }
        int value = c >= 'A' && c <= 'Z' ? c - 'A'
            : c >= 'a' && c <= 'z' ? c - 'a' + 26
            : c >= '0' && c <= '9' ? c - '0' + 52 : c == '+' ? 62 : c == '/' ? 63 : -1;
        if (value < 0 || padding != 0) { fail("EBADDATA"); return; }
        base64Length++;
        accumulator = (accumulator << 6) | value;
        bits += 6;
        if (bits >= 8) {
            bits -= 8;
            if (expectedLength > 0) {
                if (length >= expectedLength) {
                    fail("EINVAL");
                    return;
                }
            } else if (length >= TerminalBitmap.MAX_IMAGE_DATA_SIZE) {
                fail("ENOSPC");
                return;
            }
            if (data == null || chunkOffset == data.length) {
                if (!growBuffer()) return;
            }
            data[chunkOffset++] = (byte) (accumulator >>> bits);
            length++;
        }
    }

    private boolean growBuffer() {
        try {
            if (expectedLength > 0) {
                int capacity = nextRawCapacity(length, expectedLength, data != null);
                data = data == null ? new byte[capacity] : Arrays.copyOf(data, capacity);
                return true;
            }
            int remaining = TerminalBitmap.MAX_IMAGE_DATA_SIZE - length;
            if (data == null) {
                data = new byte[Math.min(remaining, 4096)];
                return true;
            }
            if (data.length < MAX_PNG_CHUNK_SIZE) {
                int cap = Math.min(TerminalBitmap.MAX_IMAGE_DATA_SIZE, MAX_PNG_CHUNK_SIZE);
                int capacity = (int) Math.min(cap, Math.max(4096L, data.length * 2L));
                data = Arrays.copyOf(data, capacity);
                return true;
            }
            if (chunks == null) chunks = new ArrayList<>();
            chunks.add(data);
            data = new byte[Math.min(MAX_PNG_CHUNK_SIZE, remaining)];
            chunkOffset = 0;
            return true;
        } catch (OutOfMemoryError allocation) {
            fail("ENOSPC");
            return false;
        }
    }

    static int nextRawCapacity(int currentLength, int expectedLength, boolean hasBuffer) {
        int capacity = (int) Math.min(expectedLength, Math.max(4096L, currentLength * 2L));
        // Keep the first allocation small, then skip a near-full buffer for raw uploads.
        if (hasBuffer && capacity >= expectedLength - (expectedLength >>> 2)) {
            capacity = expectedLength;
        }
        return capacity;
    }

    byte[] finish() {
        if (error != null) return null;
        if (length == 0 || bits == 6 ||
            (bits != 0 && (accumulator & ((1 << bits) - 1)) != 0) ||
            (padding != 0 && (base64Length % 4 != 0 || (padding == 1 ? bits != 2 : bits != 4)))) {
            fail("EBADDATA");
            return null;
        }
        if (format != 100 && length != expectedLength) { fail("EINVAL"); return null; }
        if (chunks == null) {
            try { return data.length == length ? data : Arrays.copyOf(data, length); }
            catch (OutOfMemoryError allocation) { fail("ENOSPC"); return null; }
        }
        try {
            byte[] result = new byte[length];
            int offset = 0;
            for (int i = 0; i < chunks.size(); i++) {
                byte[] chunk = chunks.set(i, null);
                System.arraycopy(chunk, 0, result, offset, chunk.length);
                offset += chunk.length;
            }
            System.arraycopy(data, 0, result, offset, chunkOffset);
            chunks = null;
            data = null;
            chunkOffset = 0;
            return result;
        } catch (OutOfMemoryError allocation) {
            fail("ENOSPC");
            return null;
        }
    }
}

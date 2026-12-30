package com.termux.shared.net.uri;

import android.net.Uri;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, manifest = Config.NONE)
public class UriUtilsTest {

    // --- R07-16: Preserve trailing '#' when fragment is non-null empty string ---

    @Test
    public void getUriFilePathWithFragmentPreservesTrailingHash() {
        assertEquals("/tmp/foo#", UriUtils.getUriFilePathWithFragment(Uri.parse("file:///tmp/foo#")));
        assertEquals("/tmp/foo#bar", UriUtils.getUriFilePathWithFragment(Uri.parse("file:///tmp/foo#bar")));
        assertEquals("/tmp/foo", UriUtils.getUriFilePathWithFragment(Uri.parse("file:///tmp/foo")));
        assertNull(UriUtils.getUriFilePathWithFragment(null));
    }

    // --- R07-17: Preserve non-null query before fragment for file:// URIs ---

    @Test
    public void getUriFilePathWithFragmentPreservesQueryBeforeFragment() {
        assertEquals("/tmp/a?b#c", UriUtils.getUriFilePathWithFragment(Uri.parse("file:///tmp/a?b#c")));
        assertEquals("/tmp/a?", UriUtils.getUriFilePathWithFragment(Uri.parse("file:///tmp/a?")));
        assertEquals("/tmp/a?#", UriUtils.getUriFilePathWithFragment(Uri.parse("file:///tmp/a?#")));
        assertEquals("/tmp/a?x=1&y=2#frag", UriUtils.getUriFilePathWithFragment(Uri.parse("file:///tmp/a?x=1&y=2#frag")));
        assertEquals("/tmp/a?b#c", UriUtils.getUriFilePathWithFragment(Uri.parse("/tmp/a?b#c")));
        // Content URIs keep query parameters out of the file path.
        assertEquals("/files/photo.jpg",
            UriUtils.getUriFilePathWithFragment(Uri.parse("content://com.example/files/photo.jpg?token=abc")));
    }

    // --- R07-18: RFC 8089 file:/// URIs and required authority for content:// URIs ---

    @Test
    public void getFileUriUsesEmptyAuthorityAndRoundTripsSpecialChars() {
        Uri uri = UriUtils.getFileUri("/tmp/x");
        assertEquals("file:///tmp/x", uri.toString());
        assertEquals("", uri.getAuthority());
        assertEquals("/tmp/x", uri.getPath());

        Uri special = UriUtils.getFileUri("/tmp/a?b#c");
        assertTrue(special.toString().startsWith("file:///tmp/"));
        assertEquals("/tmp/a?b#c", UriUtils.getUriFilePathWithFragment(special));
    }

    @Test
    public void getContentUriRequiresNonEmptyAuthority() {
        assertThrows(IllegalArgumentException.class, () -> UriUtils.getContentUri("/tmp/x"));
        assertThrows(IllegalArgumentException.class, () -> UriUtils.getContentUri("", "/tmp/x"));
        assertThrows(IllegalArgumentException.class, () -> UriUtils.getContentUri(null, "/tmp/x"));

        Uri valid = UriUtils.getContentUri("com.termux.files", "/tmp/x");
        assertEquals("content://com.termux.files/tmp/x", valid.toString());
    }
}

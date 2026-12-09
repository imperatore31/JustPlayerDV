package com.brouken.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import androidx.media3.common.MimeTypes;

import org.junit.Test;

import java.util.Map;

public class ExternalAppsTest {

    @Test
    public void headerLinesAsSentByNuvio() {
        final Map<String, String> headers = ExternalApps.parseHeaders(new String[]{
                "Referer: https://example.com/watch?v=1",
                "User-Agent: Mozilla/5.0 (Linux; Android 14)",
        });
        assertEquals(2, headers.size());
        assertEquals("https://example.com/watch?v=1", headers.get("Referer"));
        assertEquals("Mozilla/5.0 (Linux; Android 14)", headers.get("User-Agent"));
    }

    @Test
    public void namesAndValuesAsInTheMxPlayerApi() {
        final Map<String, String> headers = ExternalApps.parseHeaders(new String[]{
                "Referer", "https://example.com/",
                "Cookie", "a=b; c=d",
        });
        assertEquals(2, headers.size());
        assertEquals("https://example.com/", headers.get("Referer"));
        assertEquals("a=b; c=d", headers.get("Cookie"));
    }

    @Test
    public void invalidEntriesAreSkipped() {
        assertTrue(ExternalApps.parseHeaders(null).isEmpty());
        assertTrue(ExternalApps.parseHeaders(new String[0]).isEmpty());
        // Odd number of entries: the last name has no value
        assertEquals(1, ExternalApps.parseHeaders(new String[]{"Referer", "https://example.com/", "Origin"}).size());
        // Line breaks would let a value inject other headers
        assertTrue(ExternalApps.parseHeaders(new String[]{"X-Test: a\r\nHost: evil"}).isEmpty());
        // Not a header name
        assertTrue(ExternalApps.parseHeaders(new String[]{"Bad Name", "value"}).isEmpty());
    }

    @Test
    public void streamTypesAreNormalized() {
        assertEquals(MimeTypes.APPLICATION_M3U8, ExternalApps.normalizeMimeType("application/x-mpegURL"));
        assertEquals(MimeTypes.APPLICATION_M3U8, ExternalApps.normalizeMimeType("application/x-mpegurl"));
        assertEquals(MimeTypes.APPLICATION_M3U8, ExternalApps.normalizeMimeType("application/vnd.apple.mpegurl"));
        assertEquals(MimeTypes.APPLICATION_M3U8, ExternalApps.normalizeMimeType("Application/VND.Apple.MpegURL; charset=utf-8"));
        assertEquals(MimeTypes.APPLICATION_MPD, ExternalApps.normalizeMimeType("application/dash+xml"));
        assertEquals("video/x-matroska", ExternalApps.normalizeMimeType("video/x-matroska"));
        assertNull(ExternalApps.normalizeMimeType(null));
    }
}

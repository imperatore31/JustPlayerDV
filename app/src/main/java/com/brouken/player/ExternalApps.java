package com.brouken.player;

import androidx.annotation.Nullable;
import androidx.media3.common.MimeTypes;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Helpers for apps that open videos in DV Player as their external player (Nuvio, Stremio,
 * Kodi, file managers, ...).
 */
final class ExternalApps {

    /** HTTP headers for the stream: a String[] of "Name: value" lines or of name, value pairs. */
    static final String EXTRA_HEADERS = "headers";

    // A header name (RFC 9110 token) followed by a colon
    private static final Pattern HEADER_LINE = Pattern.compile("^[!#$%&'*+.^_`|~0-9A-Za-z-]+\\s*:.*", Pattern.DOTALL);
    private static final Pattern HEADER_NAME = Pattern.compile("^[!#$%&'*+.^_`|~0-9A-Za-z-]+$");

    private ExternalApps() {
    }

    /**
     * Reads the HTTP headers an app sent with the video. Two layouts are in use: one
     * "Name: value" line per entry (Nuvio) or alternating names and values (MX Player API).
     * Entries that are not valid headers are skipped.
     */
    static Map<String, String> parseHeaders(@Nullable String[] entries) {
        final Map<String, String> headers = new LinkedHashMap<>();
        if (entries == null || entries.length == 0) {
            return headers;
        }
        boolean lines = true;
        for (String entry : entries) {
            if (entry == null || !HEADER_LINE.matcher(entry).matches()) {
                lines = false;
                break;
            }
        }
        if (lines) {
            for (String entry : entries) {
                final int colon = entry.indexOf(':');
                put(headers, entry.substring(0, colon), entry.substring(colon + 1));
            }
        } else {
            for (int i = 0; i + 1 < entries.length; i += 2) {
                put(headers, entries[i], entries[i + 1]);
            }
        }
        return headers;
    }

    private static void put(Map<String, String> headers, @Nullable String name, @Nullable String value) {
        if (name == null || value == null) {
            return;
        }
        name = name.trim();
        value = value.trim();
        if (!HEADER_NAME.matcher(name).matches() || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) {
            return;
        }
        headers.put(name, value);
    }

    /**
     * Turns the stream types apps put on the link into the ones the player recognises, so that
     * HLS and DASH links are not read as plain files ("application/x-mpegurl" and
     * "application/vnd.apple.mpegurl" are both HLS, but only "application/x-mpegURL" is).
     */
    @Nullable
    static String normalizeMimeType(@Nullable String type) {
        if (type == null) {
            return null;
        }
        String base = type.toLowerCase(Locale.ROOT);
        final int semicolon = base.indexOf(';');
        if (semicolon >= 0) {
            base = base.substring(0, semicolon);
        }
        switch (base.trim()) {
            case "application/x-mpegurl":
            case "application/vnd.apple.mpegurl":
                return MimeTypes.APPLICATION_M3U8;
            case "application/dash+xml":
                return MimeTypes.APPLICATION_MPD;
            default:
                return type;
        }
    }
}

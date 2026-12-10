package com.brouken.player;

import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.ParserException;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.text.SubtitleParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Adds a last extractor that recognises what a link returned when it is not a media file: an
 * HLS, DASH or SmoothStreaming playlist whose address has no extension (common with streaming
 * add-ons, which send the link as a generic video), or a web page / text such as an error page.
 * It is tried only after every real extractor has refused the data, and stops loading with an
 * {@link UnexpectedContentException} that says what was found: the player then opens the link
 * again as a playlist, or tells the user that the server did not send a video.
 */
final class ContentSniffingExtractorsFactory implements ExtractorsFactory {

    private static final int SNIFF_BYTES = 2048;
    private static final int SNIPPET_LENGTH = 120;
    private static final Pattern HTML_TITLE = Pattern.compile("<title[^>]*>([^<]*)</title>", Pattern.CASE_INSENSITIVE);

    private final ExtractorsFactory delegate;

    ContentSniffingExtractorsFactory(ExtractorsFactory delegate) {
        this.delegate = delegate;
    }

    @SuppressWarnings("deprecation")
    @Override
    public ExtractorsFactory experimentalSetTextTrackTranscodingEnabled(boolean textTrackTranscodingEnabled) {
        delegate.experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled);
        return this;
    }

    @Override
    public ExtractorsFactory setSubtitleParserFactory(SubtitleParser.Factory subtitleParserFactory) {
        delegate.setSubtitleParserFactory(subtitleParserFactory);
        return this;
    }

    @Override
    public ExtractorsFactory setParseHagcMetadata(boolean parseHagcMetadata) {
        delegate.setParseHagcMetadata(parseHagcMetadata);
        return this;
    }

    @Override
    public Extractor[] createExtractors() {
        return withSniffer(delegate.createExtractors());
    }

    @Override
    public Extractor[] createExtractors(Uri uri, Map<String, List<String>> responseHeaders) {
        return withSniffer(delegate.createExtractors(uri, responseHeaders));
    }

    private static Extractor[] withSniffer(Extractor[] extractors) {
        final Extractor[] all = new Extractor[extractors.length + 1];
        System.arraycopy(extractors, 0, all, 0, extractors.length);
        all[extractors.length] = new SniffingExtractor();
        return all;
    }

    /** Thrown when a link returned a playlist or a text instead of a media file. */
    static final class UnexpectedContentException extends ParserException {

        /** The playlist type (HLS, DASH or SmoothStreaming), or null for a web page or text. */
        @Nullable
        final String mimeType;

        UnexpectedContentException(String message, @Nullable String mimeType) {
            super(message, /* cause= */ null, /* contentIsMalformed= */ false, C.DATA_TYPE_MEDIA);
            this.mimeType = mimeType;
        }
    }

    /**
     * What the first bytes of a link are, when they are not a media file.
     *
     * @return the exception to stop loading with, or null if the data is not recognised (binary
     *     data of an unsupported format)
     */
    @Nullable
    static UnexpectedContentException detect(byte[] data, int length) {
        int start = 0;
        if (length >= 3 && (data[0] & 0xFF) == 0xEF && (data[1] & 0xFF) == 0xBB && (data[2] & 0xFF) == 0xBF) {
            start = 3; // UTF-8 byte order mark
        }
        while (start < length && isWhitespace(data[start])) {
            start++;
        }
        if (start == length) {
            return new UnexpectedContentException("The server sent an empty response, not a video", null);
        }
        for (int i = start; i < length; i++) {
            final int b = data[i] & 0xFF;
            if ((b < 0x20 && !isWhitespace(data[i])) || b == 0x7F) {
                return null; // binary: a media format the player does not know
            }
        }
        final String text = new String(data, start, length - start, StandardCharsets.UTF_8);
        if (text.startsWith("#EXTM3U")) {
            return new UnexpectedContentException("HLS playlist (m3u8)", MimeTypes.APPLICATION_M3U8);
        }
        if (text.startsWith("<")) {
            if (text.contains("<MPD") || text.contains(":MPD ")) {
                return new UnexpectedContentException("DASH manifest (mpd)", MimeTypes.APPLICATION_MPD);
            }
            if (text.contains("<SmoothStreamingMedia")) {
                return new UnexpectedContentException("SmoothStreaming manifest", MimeTypes.APPLICATION_SS);
            }
            if (text.toLowerCase(Locale.ROOT).contains("<html") || text.regionMatches(true, 0, "<!doctype html", 0, 14)) {
                final Matcher title = HTML_TITLE.matcher(text);
                final String what = title.find() ? title.group(1) : text;
                return new UnexpectedContentException("The server sent a web page, not a video: " + snippet(what), null);
            }
        }
        return new UnexpectedContentException("The server sent a text, not a video: " + snippet(text), null);
    }

    private static boolean isWhitespace(byte b) {
        return b == ' ' || b == '\t' || b == '\r' || b == '\n';
    }

    private static String snippet(String text) {
        final String collapsed = text.replaceAll("\\s+", " ").trim();
        return collapsed.length() <= SNIPPET_LENGTH ? collapsed : collapsed.substring(0, SNIPPET_LENGTH) + "…";
    }

    private static final class SniffingExtractor implements Extractor {

        @Nullable
        private UnexpectedContentException found;

        @Override
        public boolean sniff(ExtractorInput input) throws IOException {
            final byte[] data = new byte[SNIFF_BYTES];
            int length = 0;
            while (length < SNIFF_BYTES) {
                final int read = input.peek(data, length, SNIFF_BYTES - length);
                if (read == C.RESULT_END_OF_INPUT) {
                    break;
                }
                length += read;
            }
            found = detect(data, length);
            return found != null;
        }

        @Override
        public void init(ExtractorOutput output) {
        }

        @Override
        public int read(ExtractorInput input, PositionHolder seekPosition) throws IOException {
            throw found != null ? found : new UnexpectedContentException("Unknown content", null);
        }

        @Override
        public void seek(long position, long timeUs) {
        }

        @Override
        public void release() {
        }
    }
}

package com.brouken.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import androidx.media3.common.MimeTypes;

import org.junit.Test;

import java.nio.charset.StandardCharsets;

public class ContentSniffingExtractorsFactoryTest {

    private static ContentSniffingExtractorsFactory.UnexpectedContentException detect(String text) {
        final byte[] data = text.getBytes(StandardCharsets.UTF_8);
        return ContentSniffingExtractorsFactory.detect(data, data.length);
    }

    @Test
    public void hlsPlaylistWithoutExtension() {
        final ContentSniffingExtractorsFactory.UnexpectedContentException found =
                detect("﻿#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=8000000,RESOLUTION=3840x2160\nvideo/index.m3u8\n");
        assertNotNull(found);
        assertEquals(MimeTypes.APPLICATION_M3U8, found.mimeType);
    }

    @Test
    public void dashManifest() {
        final ContentSniffingExtractorsFactory.UnexpectedContentException found = detect(
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" type=\"static\">");
        assertNotNull(found);
        assertEquals(MimeTypes.APPLICATION_MPD, found.mimeType);
    }

    @Test
    public void errorPageShowsItsTitle() {
        final ContentSniffingExtractorsFactory.UnexpectedContentException found = detect(
                "<!DOCTYPE html>\n<html><head><title>403 Forbidden</title></head><body>Access denied</body></html>");
        assertNotNull(found);
        assertNull(found.mimeType);
        assertTrue(found.getMessage(), found.getMessage().endsWith("web page, not a video: 403 Forbidden"));
    }

    @Test
    public void textAndEmptyResponses() {
        final ContentSniffingExtractorsFactory.UnexpectedContentException json = detect("{\"error\":\"link expired\"}");
        assertNotNull(json);
        assertNull(json.mimeType);
        assertTrue(json.getMessage(), json.getMessage().contains("{\"error\":\"link expired\"}"));

        final ContentSniffingExtractorsFactory.UnexpectedContentException empty = detect(" \r\n");
        assertNotNull(empty);
        assertNull(empty.mimeType);
    }

    @Test
    public void binaryDataIsLeftAlone() {
        // Start of a Matroska file (EBML header)
        final byte[] data = {0x1A, 0x45, (byte) 0xDF, (byte) 0xA3, (byte) 0x9F, 0x42, (byte) 0x86, (byte) 0x81, 0x01};
        assertNull(ContentSniffingExtractorsFactory.detect(data, data.length));
    }
}

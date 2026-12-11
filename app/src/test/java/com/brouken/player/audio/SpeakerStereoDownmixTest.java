package com.brouken.player.audio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class SpeakerStereoDownmixTest {

    @Test
    public void centreChannelIsInTheMiddle() {
        for (int channels = 3; channels <= 8; channels++) {
            if (channels == 4) {
                continue; // quad has no centre
            }
            final float[][] gains = SpeakerStereoDownmix.stereoGains(channels);
            final float[] frame = new float[channels];
            frame[2] = 0.5f; // FC
            assertEquals("channels " + channels, SpeakerStereoDownmix.mix(frame, gains[0]),
                    SpeakerStereoDownmix.mix(frame, gains[1]), 0f);
            assertEquals(0.5f * 0.7071f, SpeakerStereoDownmix.mix(frame, gains[0]), 1e-6f);
        }
    }

    @Test
    public void sidesStayOnTheirSideAndLfeIsLeftOut() {
        // 7.1: FL FR FC LFE BL BR SL SR
        final float[][] gains = SpeakerStereoDownmix.stereoGains(8);
        assertEquals(1f, gains[0][0], 0f);
        assertEquals(0f, gains[1][0], 0f);
        assertEquals(0f, gains[0][1], 0f);
        assertEquals(1f, gains[1][1], 0f);
        assertEquals(0f, gains[0][3], 0f);
        assertEquals(0f, gains[1][3], 0f);
        for (int c : new int[]{4, 6}) {
            assertEquals(0.7071f, gains[0][c], 0f);
            assertEquals(0f, gains[1][c], 0f);
        }
        for (int c : new int[]{5, 7}) {
            assertEquals(0f, gains[0][c], 0f);
            assertEquals(0.7071f, gains[1][c], 0f);
        }
    }

    @Test
    public void onlyMultichannelLayouts() {
        assertNull(SpeakerStereoDownmix.stereoGains(1));
        assertNull(SpeakerStereoDownmix.stereoGains(2));
        assertNull(SpeakerStereoDownmix.stereoGains(10));
    }
}

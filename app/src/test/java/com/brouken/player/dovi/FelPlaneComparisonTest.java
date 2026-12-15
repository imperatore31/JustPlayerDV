package com.brouken.player.dovi;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Random;

public class FelPlaneComparisonTest {

    private static final int W = 480;
    private static final int H = 270;

    /** A picture with smooth luma and textured chroma (like the edges of objects in a film). */
    private static FelGlComposer.Planes picture(long seed) {
        final Random random = new Random(seed);
        final FelGlComposer.Planes p = new FelGlComposer.Planes(W, H);
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < W; x++) {
                final int i = y * W + x;
                p.y[i] = (short) (100 + (x + y) % 300);
                final boolean block = ((x / 12) + (y / 9)) % 2 == 0;
                p.cb[i] = (short) ((block ? 470 : 560) + random.nextInt(5));
                p.cr[i] = (short) ((block ? 540 : 480) + random.nextInt(5));
            }
        }
        return p;
    }

    private static FelGlComposer.Planes copy(FelGlComposer.Planes p) {
        final FelGlComposer.Planes c = new FelGlComposer.Planes(p.width, p.height);
        System.arraycopy(p.y, 0, c.y, 0, p.y.length);
        System.arraycopy(p.cb, 0, c.cb, 0, p.cb.length);
        System.arraycopy(p.cr, 0, c.cr, 0, p.cr.length);
        return c;
    }

    @Test
    public void samePictureIsOk() {
        final FelGlComposer.Planes p = picture(1);
        final FelTestRunner.PlaneComparison c = FelTestRunner.comparePlanes(p, copy(p));
        assertFalse(c.text, c.wrong);
        assertEquals(0, c.meanLuma, 0);
        assertEquals(0, c.shiftX);
        assertEquals(0, c.shiftY);
        assertTrue(c.text, c.text.contains("-> OK"));
    }

    @Test
    public void smallEncodingNoiseIsOk() {
        final FelGlComposer.Planes p = picture(2);
        final FelGlComposer.Planes a = copy(p);
        final Random random = new Random(3);
        for (int i = 0; i < a.y.length; i++) {
            a.y[i] += random.nextInt(3) - 1;
            a.cb[i] += random.nextInt(3) - 1;
            a.cr[i] += random.nextInt(3) - 1;
        }
        final FelTestRunner.PlaneComparison c = FelTestRunner.comparePlanes(p, a);
        assertFalse(c.text, c.wrong);
        assertEquals(0, c.shiftY);
    }

    /** The Lenovo case: chroma plane written 16 rows too early, the colours appear 32 pixels higher. */
    @Test
    public void chromaMovedUpIsWrong() {
        final FelGlComposer.Planes p = picture(4);
        final FelGlComposer.Planes a = copy(p);
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < W; x++) {
                final int from = Math.min(H - 1, y + 16) * W + x;
                a.cb[y * W + x] = y + 16 < H ? p.cb[from] : 512;
                a.cr[y * W + x] = y + 16 < H ? p.cr[from] : 512;
            }
        }
        final FelTestRunner.PlaneComparison c = FelTestRunner.comparePlanes(p, a);
        assertTrue(c.text, c.wrong);
        assertEquals(16, c.shiftY);
        assertEquals(0, c.shiftX);
        assertTrue(c.text, c.text.contains("moved up by 32 pixels"));
    }

    @Test
    public void chromaMovedRightIsWrong() {
        final FelGlComposer.Planes p = picture(5);
        final FelGlComposer.Planes a = copy(p);
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < W; x++) {
                final int from = y * W + Math.max(0, x - 3);
                a.cb[y * W + x] = p.cb[from];
                a.cr[y * W + x] = p.cr[from];
            }
        }
        final FelTestRunner.PlaneComparison c = FelTestRunner.comparePlanes(p, a);
        assertTrue(c.text, c.wrong);
        assertEquals(-3, c.shiftX);
        assertTrue(c.text, c.text.contains("right by 6 pixels"));
    }

    @Test
    public void garbageIsWrong() {
        final FelGlComposer.Planes p = picture(6);
        final FelGlComposer.Planes a = picture(7);
        final Random random = new Random(8);
        for (int i = 0; i < a.y.length; i++) {
            a.y[i] = (short) random.nextInt(1024);
        }
        assertTrue(FelTestRunner.comparePlanes(p, a).wrong);
    }
}

package com.brouken.player.dovi;

import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class FelEffectTest {

    private static FelGlComposer.Planes planes(int value) {
        final FelGlComposer.Planes p = new FelGlComposer.Planes(100, 10);
        java.util.Arrays.fill(p.y, (short) value);
        java.util.Arrays.fill(p.cb, (short) 512);
        java.util.Arrays.fill(p.cr, (short) 512);
        return p;
    }

    @Test
    public void oneCodeEverywhereIsAlmostNone() {
        final FelTestRunner.FelEffect effect = new FelTestRunner.FelEffect();
        effect.add(planes(401), planes(400));
        final String text = effect.describe();
        assertTrue(text, text.contains("(1 whole frames"));
        assertTrue(text, text.contains("luma average 1.00 codes, max 1, 2+ codes on 0.0% of the picture, 8+ on 0.00%"));
        assertTrue(text, text.contains("chroma average 0.00 codes, max 0"));
        assertTrue(text, text.contains("-> almost none"));
    }

    @Test
    public void someLargeChangesAreClear() {
        final FelTestRunner.FelEffect effect = new FelTestRunner.FelEffect();
        final FelGlComposer.Planes with = planes(400);
        for (int i = 0; i < 50; i++) {
            with.cr[i] = 530; // 5% of the chroma samples by 18 codes
        }
        effect.add(with, planes(400));
        final String text = effect.describe();
        assertTrue(text, text.contains("chroma average 0.45 codes, max 18, 2+ codes on 2.5% of the picture, 8+ on 2.50%"));
        assertTrue(text, text.contains("-> clear"));
    }

    @Test
    public void fewMediumChangesAreSmall() {
        final FelTestRunner.FelEffect effect = new FelTestRunner.FelEffect();
        final FelGlComposer.Planes with = planes(400);
        for (int i = 0; i < 30; i++) {
            with.y[i] = 403; // 3% of luma by 3 codes
        }
        effect.add(with, planes(400));
        effect.add(planes(400), planes(400));
        final String text = effect.describe();
        assertTrue(text, text.contains("(2 whole frames"));
        assertTrue(text, text.contains("luma average 0.05 codes, max 3, 2+ codes on 1.5% of the picture"));
        assertTrue(text, text.contains("-> small"));
    }
}

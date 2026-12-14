package com.brouken.player.dovi;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import java.util.List;

public class FelAccessUnitTest {

    @Test
    public void splitsBaseLayerEnhancementLayerAndRpu() throws Exception {
        final byte[] vps = FelTestSupport.vps();
        final byte[] sps = FelTestSupport.sps(3840, 2160);
        final byte[] pps = FelTestSupport.pps();
        final byte[] blSlice = FelTestSupport.slice(19, 1, 40);
        final byte[] elSps = FelTestSupport.sps(1920, 1080);
        final byte[] elSlice = FelTestSupport.slice(19, 7, 20);
        final byte[] rpu = DoviRpuTest.assetAsNal("fel_orig.bin");

        final byte[] au = FelTestSupport.annexB(vps, sps, pps, blSlice,
                FelTestSupport.wrapEl(elSps), FelTestSupport.wrapEl(elSlice), rpu);
        final FelAccessUnit split = FelAccessUnit.split(au, 0, au.length);

        assertArrayEquals(FelTestSupport.annexB(vps, sps, pps, blSlice), split.baseLayer);
        assertArrayEquals(FelTestSupport.annexB(elSps, elSlice), split.enhancementLayer);
        assertArrayEquals(FelTestSupport.annexB(elSps), split.enhancementLayerParameterSets);
        assertArrayEquals(rpu, split.rpu);
        assertEquals(0, split.unwrappedLayerNalUnits);

        final List<byte[]> nals = FelAccessUnit.nalUnits(split.enhancementLayer, 0, split.enhancementLayer.length);
        assertEquals(2, nals.size());
        assertEquals(FelAccessUnit.NAL_SPS, FelAccessUnit.nalType(nals.get(0)));
    }

    @Test
    public void accessUnitWithoutDolbyVision() {
        final byte[] slice = FelTestSupport.slice(1, 3, 30);
        final byte[] au = FelTestSupport.annexB(slice);
        final FelAccessUnit split = FelAccessUnit.split(au, 0, au.length);
        assertArrayEquals(au, split.baseLayer);
        assertEquals(0, split.enhancementLayer.length);
        assertNull(split.rpu);
    }

    @Test
    public void readsPictureSizeFromSps() {
        int[] size = FelAccessUnit.parseSps(FelTestSupport.sps(1920, 1080));
        assertNotNull(size);
        assertArrayEquals(new int[]{1920, 1080, 1, 10}, size);
        size = FelAccessUnit.parseSps(FelTestSupport.sps(3840, 2160));
        assertArrayEquals(new int[]{3840, 2160, 1, 10}, size);
        assertNull(FelAccessUnit.parseSps(FelTestSupport.pps()));
    }

    @Test
    public void levelFromCodecs() {
        assertEquals(6, FelTestRunner.levelOf("dvhe.07.06"));
        assertEquals(9, FelTestRunner.levelOf("dvh1.08.09"));
        assertEquals(-1, FelTestRunner.levelOf("hvc1.2.4.L153"));
        assertEquals(-1, FelTestRunner.levelOf(null));
    }
}

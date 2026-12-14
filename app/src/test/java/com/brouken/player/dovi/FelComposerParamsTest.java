package com.brouken.player.dovi;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Checks the FEL reconstruction parameters against the profile 7 FEL RPU of dovi_tool's test
 * suite (fel_orig.bin).
 */
public class FelComposerParamsTest {

    private static FelComposerParams felParams() throws Exception {
        final byte[] nal = DoviRpuTest.assetAsNal("fel_orig.bin");
        final DoviRpu rpu = DoviRpu.parseUnspec62Nalu(nal, 0, nal.length);
        assertEquals(DoviRpu.ElType.FEL, rpu.getElType());
        final FelComposerParams params = FelComposerParams.fromRpu(rpu);
        assertNotNull(params);
        return params;
    }

    @Test
    public void readsTheMappingAndTheResidualQuantization() throws Exception {
        final FelComposerParams p = felParams();
        assertEquals(10, p.blBitDepth);
        assertEquals(12, p.vdrBitDepth);
        assertTrue(p.residual);
        assertEquals(8, p.numPieces[0]);
        assertEquals(0f, p.pivots[0][0], 0f);
        for (int c = 0; c < 3; c++) {
            assertEquals(512f, p.nlqOffset[c], 0f);
            assertEquals(1 / 4096f, p.nlqSlope[c], 1e-9f);
            assertEquals(0f, p.nlqThreshold[c], 0f);
            assertEquals(0.125f, p.nlqMax[c], 1e-6f);
        }
        for (int i = 0; i < p.numPieces[0]; i++) {
            assertEquals(FelComposerParams.METHOD_POLYNOMIAL, p.method[0][i]);
        }
        assertEquals(FelComposerParams.METHOD_MMR, p.method[1][0]);
        assertEquals(3, p.mmrOrder[1][0]);
    }

    @Test
    public void predictionIsCloseToIdentity() throws Exception {
        final FelComposerParams p = felParams();
        // The luma mapping of this RPU is the identity (code / 1024).
        for (int code = 64; code <= 940; code += 13) {
            assertEquals(code / 1024f, p.predictLuma(code), 1e-4f);
        }
        // Chroma MMR: neutral grey stays neutral.
        assertEquals(0.5f, p.predictChroma(1, 512, 512, 512), 1e-3f);
        assertEquals(0.5f, p.predictChroma(2, 512, 512, 512), 1e-3f);
        // Mid-range colours stay within a few codes.
        for (int y = 300; y <= 700; y += 100) {
            for (int u = 400; u <= 624; u += 56) {
                final int code = FelComposerParams.outputCode(p.predictChroma(1, y, u, 512));
                assertTrue("Cb " + y + "," + u + " -> " + code, Math.abs(code - u) <= 8);
            }
        }
    }

    @Test
    public void residualDeadZoneQuantization() throws Exception {
        final FelComposerParams p = felParams();
        assertEquals(0f, p.residual(0, 512), 0f);
        assertEquals(9.5f / 4096, p.residual(0, 522), 1e-7f);
        assertEquals(-9.5f / 4096, p.residual(0, 502), 1e-7f);
        assertEquals(0.5f / 4096, p.residual(1, 513), 1e-7f);
        assertEquals(510.5f / 4096, p.residual(0, 1023), 1e-7f);
        assertEquals(-511.5f / 4096, p.residual(0, 0), 1e-7f);
        // Limited to vdr_in_max
        p.nlqMax[0] = 0.01f;
        assertEquals(0.01f, p.residual(0, 1023), 1e-7f);
        assertEquals(-0.01f, p.residual(0, 0), 1e-7f);
        p.nlqMax[0] = 0.125f;

        final FelComposerParams prediction = p.withoutResidual();
        assertFalse(prediction.residual);
        assertEquals(0f, prediction.residual(0, 522), 0f);
        assertEquals(p.predictChroma(2, 400, 500, 600), prediction.predictChroma(2, 400, 500, 600), 0f);
    }

    @Test
    public void outputCodesAndLumaDownsampling() {
        assertEquals(0, FelComposerParams.outputCode(-0.1f));
        assertEquals(512, FelComposerParams.outputCode(0.5f));
        assertEquals(1023, FelComposerParams.outputCode(1.2f));
        assertEquals(64, FelComposerParams.outputCode(64 / 1024f + 0.4f / 1024));
        assertEquals(100, FelComposerParams.downsampleLuma(100, 100, 100, 100, 100, 100));
        // ((0 + 400 + 0 + 2) >> 2 = 100, (400 + 800 + 400 + 2) >> 2 = 400) -> (100 + 400 + 1) >> 1 = 250
        assertEquals(250, FelComposerParams.downsampleLuma(0, 200, 0, 400, 400, 400));
    }

    @Test
    public void textureLayoutMatchesTheShaders() throws Exception {
        final FelComposerParams p = felParams();
        final float[] texture = new float[FelComposerParams.TEXTURE_WIDTH * FelComposerParams.TEXTURE_HEIGHT * 4];
        p.writeTexture(texture);
        for (int c = 0; c < 3; c++) {
            final int row = c * FelComposerParams.TEXTURE_WIDTH * 4;
            final int n = p.numPieces[c];
            assertEquals(n, texture[row], 0f);
            assertEquals(1f, texture[row + 1], 0f);
            assertEquals(p.pivots[c][0], texture[row + 2], 0f);
            assertEquals(p.pivots[c][n], texture[row + 3], 0f);
            for (int i = 0; i <= n; i++) {
                assertEquals(p.pivots[c][i], texture[row + 4 + i], 0f);
            }
            assertEquals(p.nlqOffset[c], texture[row + 16], 0f);
            assertEquals(p.nlqSlope[c], texture[row + 17], 0f);
            assertEquals(p.nlqMax[c], texture[row + 19], 0f);
            for (int i = 0; i < n; i++) {
                final int base = row + (8 + 8 * i) * 4;
                assertEquals(p.method[c][i], texture[base], 0f);
                assertEquals(p.mmrOrder[c][i], texture[base + 1], 0f);
                assertEquals(p.mmrConstant[c][i], texture[base + 2], 0f);
                assertEquals(p.poly[c][i][0], texture[base + 4], 0f);
                assertEquals(p.poly[c][i][2], texture[base + 6], 0f);
                for (int k = 0; k < 21; k++) {
                    assertEquals(p.mmr[c][i][k], texture[base + 8 + k], 0f);
                }
            }
        }
    }
}

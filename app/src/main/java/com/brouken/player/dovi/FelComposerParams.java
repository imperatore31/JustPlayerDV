package com.brouken.player.dovi;

import java.util.Locale;

/**
 * Parameters to rebuild a Dolby Vision profile 7 picture from its base layer and its enhancement
 * layer (FEL), taken from one RPU, with a reference implementation of the arithmetic that the GPU
 * composer runs (used by the tests and to check the GPU results on the device).
 *
 * <p>The reconstruction follows the Dolby Vision decoding process (ETSI GS CCM 001):
 * <ul>
 *   <li>prediction: each base layer component is mapped with the piecewise polynomial (luma and
 *       chroma) or multivariate multiple regression (chroma) curve of the RPU; the pivots are
 *       cumulative, inputs are normalized as code / 2^bl_bit_depth;</li>
 *   <li>residual: the enhancement layer sample e is dequantized with the linear dead zone
 *       method: r = sign(e - offset) * ((|e - offset| - 1/2) * slope + threshold), limited to
 *       +-vdr_in_max, and added to the prediction.</li>
 * </ul>
 * All values are normalized: 1.0 is 2^bit_depth.
 */
public final class FelComposerParams {

    public static final int MAX_PIECES = 8;
    public static final int MMR_TERMS = 7;

    /** Width in RGBA texels of one row (one component) of the parameter texture. */
    public static final int TEXTURE_WIDTH = 8 + 8 * MAX_PIECES;
    public static final int TEXTURE_HEIGHT = 3;

    public static final int METHOD_POLYNOMIAL = 0;
    public static final int METHOD_MMR = 1;

    public int blBitDepth = 10;
    public int elBitDepth = 10;
    public int vdrBitDepth = 12;
    public boolean residual;

    public final int[] numPieces = new int[3];
    /** Cumulative pivots, in base layer code values. */
    public final float[][] pivots = new float[3][MAX_PIECES + 1];
    public final int[][] method = new int[3][MAX_PIECES];
    public final float[][][] poly = new float[3][MAX_PIECES][3];
    public final int[][] mmrOrder = new int[3][MAX_PIECES];
    public final float[][] mmrConstant = new float[3][MAX_PIECES];
    /** [component][piece][order * 7 + term], terms y, u, v, yu, yv, uv, yuv. */
    public final float[][][] mmr = new float[3][MAX_PIECES][3 * MMR_TERMS];

    public final float[] nlqOffset = new float[3];
    public final float[] nlqSlope = new float[3];
    public final float[] nlqThreshold = new float[3];
    public final float[] nlqMax = new float[3];

    /**
     * Builds the parameters of an RPU, or returns null when the RPU reuses the mapping of the
     * previous one (use_prev_vdr_rpu_flag): the caller keeps the previous parameters then.
     */
    public static FelComposerParams fromRpu(DoviRpu rpu) throws DoviException {
        final DoviRpu.Mapping mapping = rpu.mapping;
        if (mapping == null) {
            return null;
        }
        final FelComposerParams p = new FelComposerParams();
        p.blBitDepth = (int) rpu.blBitDepthMinus8 + 8;
        p.elBitDepth = (int) rpu.elBitDepthMinus8 + 8;
        p.vdrBitDepth = (int) rpu.vdrBitDepthMinus8 + 8;
        final int denom = rpu.coefficientLog2DenomLength;
        final boolean fixedPoint = rpu.coefficientDataType == 0;

        for (int cmp = 0; cmp < 3; cmp++) {
            final int[] deltas = mapping.pivots[cmp];
            final int pieces = deltas.length - 1;
            if (pieces < 1 || pieces > MAX_PIECES || mapping.pieces[cmp].length != pieces) {
                throw new DoviException("Unexpected number of pieces: " + pieces);
            }
            p.numPieces[cmp] = pieces;
            int pivot = 0;
            for (int i = 0; i <= pieces; i++) {
                pivot += deltas[i];
                p.pivots[cmp][i] = pivot;
            }
            for (int i = 0; i < pieces; i++) {
                final DoviRpu.Piece piece = mapping.pieces[cmp][i];
                if (piece.mappingIdc == DoviRpu.Piece.MAPPING_POLYNOMIAL) {
                    p.method[cmp][i] = METHOD_POLYNOMIAL;
                    for (int j = 0; j < piece.polyCoef.length && j < 3; j++) {
                        p.poly[cmp][i][j] = coefficient(fixedPoint, piece.polyCoefInt[j], piece.polyCoef[j], denom);
                    }
                } else {
                    if (cmp == 0) {
                        throw new DoviException("MMR mapping for luma");
                    }
                    p.method[cmp][i] = METHOD_MMR;
                    p.mmrOrder[cmp][i] = piece.mmrOrderMinus1 + 1;
                    p.mmrConstant[cmp][i] = coefficient(fixedPoint, piece.mmrConstantInt, piece.mmrConstant, denom);
                    for (int k = 0; k < piece.mmrCoef.length; k++) {
                        for (int j = 0; j < MMR_TERMS; j++) {
                            p.mmr[cmp][i][k * MMR_TERMS + j] =
                                    coefficient(fixedPoint, piece.mmrCoefInt[k][j], piece.mmrCoef[k][j], denom);
                        }
                    }
                }
            }
        }

        final DoviRpu.Nlq nlq = mapping.nlq;
        p.residual = nlq != null && !rpu.disableResidualFlag;
        if (p.residual) {
            if (mapping.nlqMethodIdc != 0) {
                throw new DoviException("Unsupported NLQ method " + mapping.nlqMethodIdc);
            }
            for (int cmp = 0; cmp < 3; cmp++) {
                p.nlqOffset[cmp] = nlq.nlqOffset[cmp];
                p.nlqMax[cmp] = coefficient(fixedPoint, nlq.vdrInMaxInt[cmp], nlq.vdrInMax[cmp], denom);
                p.nlqSlope[cmp] = coefficient(fixedPoint, nlq.linearDeadzoneSlopeInt[cmp], nlq.linearDeadzoneSlope[cmp], denom);
                p.nlqThreshold[cmp] = coefficient(fixedPoint, nlq.linearDeadzoneThresholdInt[cmp], nlq.linearDeadzoneThreshold[cmp], denom);
            }
        }
        return p;
    }

    /** Value of an RPU coefficient: integer part + fraction / 2^denom, or a 32-bit float. */
    static float coefficient(boolean fixedPoint, long intPart, long fraction, int denom) {
        if (!fixedPoint) {
            return Float.intBitsToFloat((int) fraction);
        }
        return (float) (intPart + fraction / (double) (1L << denom));
    }

    /** A copy without the enhancement layer residual (prediction only). */
    public FelComposerParams withoutResidual() {
        final FelComposerParams p = new FelComposerParams();
        p.blBitDepth = blBitDepth;
        p.elBitDepth = elBitDepth;
        p.vdrBitDepth = vdrBitDepth;
        p.residual = false;
        for (int c = 0; c < 3; c++) {
            p.numPieces[c] = numPieces[c];
            System.arraycopy(pivots[c], 0, p.pivots[c], 0, pivots[c].length);
            System.arraycopy(method[c], 0, p.method[c], 0, method[c].length);
            System.arraycopy(mmrOrder[c], 0, p.mmrOrder[c], 0, mmrOrder[c].length);
            System.arraycopy(mmrConstant[c], 0, p.mmrConstant[c], 0, mmrConstant[c].length);
            for (int i = 0; i < MAX_PIECES; i++) {
                System.arraycopy(poly[c][i], 0, p.poly[c][i], 0, 3);
                System.arraycopy(mmr[c][i], 0, p.mmr[c][i], 0, mmr[c][i].length);
            }
        }
        return p;
    }

    // ---------------------------------------------------------------------------------------------
    // Parameter texture (RGBA32F, TEXTURE_WIDTH x 3: one row per component)

    /** Writes the parameters in the layout read by {@code FelGlComposer}'s shaders. */
    public void writeTexture(float[] out) {
        java.util.Arrays.fill(out, 0f);
        for (int c = 0; c < 3; c++) {
            final int row = c * TEXTURE_WIDTH * 4;
            final int n = numPieces[c];
            put(out, row, 0, n, residual ? 1 : 0, pivots[c][0], pivots[c][n]);
            for (int i = 0; i <= MAX_PIECES; i++) {
                out[row + 4 + i] = pivots[c][i];
            }
            put(out, row, 4, nlqOffset[c], nlqSlope[c], nlqThreshold[c], nlqMax[c]);
            for (int i = 0; i < MAX_PIECES; i++) {
                final int base = 8 + 8 * i;
                put(out, row, base, method[c][i], mmrOrder[c][i], mmrConstant[c][i], 0);
                put(out, row, base + 1, poly[c][i][0], poly[c][i][1], poly[c][i][2], 0);
                for (int k = 0; k < 3 * MMR_TERMS; k++) {
                    out[row + (base + 2) * 4 + k] = mmr[c][i][k];
                }
            }
        }
    }

    private static void put(float[] out, int row, int texel, float a, float b, float c, float d) {
        final int i = row + texel * 4;
        out[i] = a;
        out[i + 1] = b;
        out[i + 2] = c;
        out[i + 3] = d;
    }

    // ---------------------------------------------------------------------------------------------
    // Reference arithmetic (mirrors the GLSL code of FelGlComposer)

    private int pieceIndex(int cmp, float s) {
        final int n = numPieces[cmp];
        for (int i = 0; i < n; i++) {
            if (s < pivots[cmp][i + 1]) {
                return i;
            }
        }
        return n - 1;
    }

    private float clampToPivots(int cmp, float s) {
        return Math.max(pivots[cmp][0], Math.min(pivots[cmp][numPieces[cmp]], s));
    }

    private static float clampPrediction(double v) {
        return (float) Math.max(0.0, Math.min(65535.0 / 65536.0, v));
    }

    /** Normalized prediction of a base layer luma code. */
    public float predictLuma(float y) {
        return predictPolynomial(0, y);
    }

    private float predictPolynomial(int cmp, float s) {
        final int idx = pieceIndex(cmp, s);
        final double x = clampToPivots(cmp, s) / (double) (1 << blBitDepth);
        final float[] c = poly[cmp][idx];
        return clampPrediction(c[0] + c[1] * x + c[2] * x * x);
    }

    /**
     * Normalized prediction of a base layer chroma code.
     *
     * @param cmp 1 (Cb) or 2 (Cr)
     * @param y luma code at the chroma sample (downsampled)
     */
    public float predictChroma(int cmp, float y, float u, float v) {
        final float own = cmp == 1 ? u : v;
        final int idx = pieceIndex(cmp, own);
        if (method[cmp][idx] == METHOD_POLYNOMIAL) {
            return predictPolynomial(cmp, own);
        }
        final double scale = 1 << blBitDepth;
        final double x0 = clampToPivots(0, y) / scale;
        final double x1 = clampToPivots(1, u) / scale;
        final double x2 = clampToPivots(2, v) / scale;
        final double[] t = {x0, x1, x2, x0 * x1, x0 * x2, x1 * x2, x0 * x1 * x2};
        double r = mmrConstant[cmp][idx];
        for (int k = 0; k < mmrOrder[cmp][idx]; k++) {
            for (int j = 0; j < MMR_TERMS; j++) {
                r += mmr[cmp][idx][k * MMR_TERMS + j] * Math.pow(t[j], k + 1);
            }
        }
        return clampPrediction(r);
    }

    /** Normalized residual of an enhancement layer code (0 without residual). */
    public float residual(int cmp, float e) {
        if (!residual) {
            return 0f;
        }
        final double d = e - nlqOffset[cmp];
        if (d == 0) {
            return 0f;
        }
        final double sign = d < 0 ? -1 : 1;
        final double r = sign * ((Math.abs(d) - 0.5) * nlqSlope[cmp] + nlqThreshold[cmp]);
        return (float) Math.max(-nlqMax[cmp], Math.min(nlqMax[cmp], r));
    }

    /**
     * 10-bit code of the rebuilt value for a profile 8.1 stream with an identity mapping
     * (code / 1024 = value).
     */
    public static int outputCode(float value) {
        final long code = Math.round(value * 1024.0);
        return (int) Math.max(0, Math.min(1023, code));
    }

    /**
     * Luma downsampled at the chroma sample (column 2i, rows 2j and 2j + 1): [1 2 1] / 4 then the
     * average of the two rows, with the integer rounding of the reference decoder.
     */
    public static int downsampleLuma(int left0, int center0, int right0, int left1, int center1, int right1) {
        final int a = (left0 + 2 * center0 + right0 + 2) >> 2;
        final int b = (left1 + 2 * center1 + right1 + 2) >> 2;
        return (a + b + 1) >> 1;
    }

    public String describe() {
        final StringBuilder sb = new StringBuilder();
        for (int c = 0; c < 3; c++) {
            sb.append(c == 0 ? "Y" : c == 1 ? "Cb" : "Cr").append(": ").append(numPieces[c]).append(" piece(s) [");
            for (int i = 0; i < numPieces[c]; i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                sb.append(method[c][i] == METHOD_POLYNOMIAL ? "poly" : "mmr" + mmrOrder[c][i]);
            }
            sb.append("]");
            if (residual) {
                sb.append(String.format(Locale.ROOT, " NLQ offset=%.0f slope=%.3g threshold=%.3g max=%.3g",
                        nlqOffset[c], nlqSlope[c], nlqThreshold[c], nlqMax[c]));
            }
            sb.append('\n');
        }
        return sb.toString();
    }
}

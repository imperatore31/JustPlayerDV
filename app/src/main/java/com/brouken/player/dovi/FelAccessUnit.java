package com.brouken.player.dovi;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * One access unit of a single-track Dolby Vision profile 7 stream (Annex B, as produced by the
 * Media3 extractors), split into its three parts:
 * <ul>
 *   <li>the base layer: every NAL unit that is not Dolby Vision, with start codes,</li>
 *   <li>the enhancement layer: the NAL units wrapped in UNSPEC63 NAL units, unwrapped (the
 *       2-byte UNSPEC63 header removed), with start codes: a plain HEVC stream on its own,</li>
 *   <li>the RPU: the first UNSPEC62 NAL unit, including its 0x7C01 header.</li>
 * </ul>
 */
public final class FelAccessUnit {

    private static final byte[] START_CODE = {0, 0, 0, 1};

    public static final int NAL_VPS = 32;
    public static final int NAL_SPS = 33;
    public static final int NAL_PPS = 34;

    public final byte[] baseLayer;
    public final byte[] enhancementLayer;
    /** UNSPEC62 NAL unit (0x7C01 + escaped RPU), or null. */
    public final byte[] rpu;
    /** VPS, SPS and PPS of the enhancement layer found in this access unit (Annex B), or empty. */
    public final byte[] enhancementLayerParameterSets;
    /** NAL units of layers other than 0 that are not wrapped in UNSPEC63 (not supported). */
    public final int unwrappedLayerNalUnits;

    private FelAccessUnit(byte[] baseLayer, byte[] enhancementLayer, byte[] rpu,
                          byte[] enhancementLayerParameterSets, int unwrappedLayerNalUnits) {
        this.baseLayer = baseLayer;
        this.enhancementLayer = enhancementLayer;
        this.rpu = rpu;
        this.enhancementLayerParameterSets = enhancementLayerParameterSets;
        this.unwrappedLayerNalUnits = unwrappedLayerNalUnits;
    }

    public static FelAccessUnit split(byte[] data, int offset, int length) {
        final int end = offset + length;
        final ByteArrayOutputStream bl = new ByteArrayOutputStream(length);
        final ByteArrayOutputStream el = new ByteArrayOutputStream(length / 4 + 16);
        final ByteArrayOutputStream elParameterSets = new ByteArrayOutputStream();
        byte[] rpu = null;
        int unwrapped = 0;

        int prefix = DoviSampleConverter.findStartCodePrefix(data, offset, end);
        while (prefix < end) {
            final int nalStart = prefix + 3;
            final int nextPrefix = DoviSampleConverter.findStartCodePrefix(data, nalStart, end);
            int nalEnd = nextPrefix;
            if (nextPrefix < end) {
                while (nalEnd > nalStart && data[nalEnd - 1] == 0) {
                    nalEnd--;
                }
            }
            final int nalLength = nalEnd - nalStart;
            if (nalLength >= 2) {
                final int nalType = (data[nalStart] >> 1) & 0x3F;
                if (nalType == DoviSampleConverter.NAL_UNSPEC63) {
                    if (nalLength > 2) {
                        el.write(START_CODE, 0, 4);
                        el.write(data, nalStart + 2, nalLength - 2);
                        if (nalLength >= 4) {
                            final int innerType = (data[nalStart + 2] >> 1) & 0x3F;
                            if (innerType == NAL_VPS || innerType == NAL_SPS || innerType == NAL_PPS) {
                                elParameterSets.write(START_CODE, 0, 4);
                                elParameterSets.write(data, nalStart + 2, nalLength - 2);
                            }
                        }
                    }
                } else if (nalType == DoviSampleConverter.NAL_UNSPEC62) {
                    if (rpu == null) {
                        rpu = new byte[nalLength];
                        System.arraycopy(data, nalStart, rpu, 0, nalLength);
                    }
                } else if (DoviSampleConverter.layerId(data, nalStart) != 0) {
                    unwrapped++;
                } else {
                    bl.write(START_CODE, 0, 4);
                    bl.write(data, nalStart, nalLength);
                }
            } else if (nalLength > 0) {
                bl.write(START_CODE, 0, 4);
                bl.write(data, nalStart, nalLength);
            }
            prefix = nextPrefix;
        }
        return new FelAccessUnit(bl.toByteArray(), el.toByteArray(), rpu, elParameterSets.toByteArray(), unwrapped);
    }

    /** NAL units (without start codes) of an Annex B buffer. */
    public static List<byte[]> nalUnits(byte[] data, int offset, int length) {
        final List<byte[]> result = new ArrayList<>();
        final int end = offset + length;
        int prefix = DoviSampleConverter.findStartCodePrefix(data, offset, end);
        while (prefix < end) {
            final int nalStart = prefix + 3;
            final int nextPrefix = DoviSampleConverter.findStartCodePrefix(data, nalStart, end);
            int nalEnd = nextPrefix;
            if (nextPrefix < end) {
                while (nalEnd > nalStart && data[nalEnd - 1] == 0) {
                    nalEnd--;
                }
            }
            if (nalEnd > nalStart) {
                final byte[] nal = new byte[nalEnd - nalStart];
                System.arraycopy(data, nalStart, nal, 0, nal.length);
                result.add(nal);
            }
            prefix = nextPrefix;
        }
        return result;
    }

    /** HEVC NAL unit type of a NAL unit without start code. */
    public static int nalType(byte[] nal) {
        return nal.length < 2 ? -1 : (nal[0] >> 1) & 0x3F;
    }

    /**
     * Picture size of a HEVC SPS NAL unit (without start code), after the conformance window
     * cropping.
     *
     * @return {width, height, chroma_format_idc, bit_depth_luma}, or null if it cannot be read
     */
    public static int[] parseSps(byte[] nal) {
        if (nalType(nal) != NAL_SPS || nal.length < 4) {
            return null;
        }
        final byte[] data = DoviRpu.clearEmulationPrevention(nal, 2, nal.length - 2);
        final Bits bits = new Bits(data);
        try {
            bits.skip(4); // sps_video_parameter_set_id
            final int maxSubLayersMinus1 = bits.read(3);
            bits.skip(1); // sps_temporal_id_nesting_flag
            // profile_tier_level(1, sps_max_sub_layers_minus1)
            bits.skip(88); // general profile space, tier, profile idc, compatibility and constraint flags
            bits.skip(8);  // general_level_idc
            final boolean[] profilePresent = new boolean[maxSubLayersMinus1];
            final boolean[] levelPresent = new boolean[maxSubLayersMinus1];
            for (int i = 0; i < maxSubLayersMinus1; i++) {
                profilePresent[i] = bits.read(1) == 1;
                levelPresent[i] = bits.read(1) == 1;
            }
            if (maxSubLayersMinus1 > 0) {
                for (int i = maxSubLayersMinus1; i < 8; i++) {
                    bits.skip(2);
                }
            }
            for (int i = 0; i < maxSubLayersMinus1; i++) {
                if (profilePresent[i]) {
                    bits.skip(88);
                }
                if (levelPresent[i]) {
                    bits.skip(8);
                }
            }
            bits.readUe(); // sps_seq_parameter_set_id
            final int chromaFormatIdc = bits.readUe();
            if (chromaFormatIdc == 3) {
                bits.skip(1); // separate_colour_plane_flag
            }
            int width = bits.readUe();
            int height = bits.readUe();
            if (bits.read(1) == 1) { // conformance_window_flag
                final int subWidth = chromaFormatIdc == 1 || chromaFormatIdc == 2 ? 2 : 1;
                final int subHeight = chromaFormatIdc == 1 ? 2 : 1;
                final int left = bits.readUe();
                final int right = bits.readUe();
                final int top = bits.readUe();
                final int bottom = bits.readUe();
                width -= subWidth * (left + right);
                height -= subHeight * (top + bottom);
            }
            final int bitDepthLuma = bits.readUe() + 8;
            if (width <= 0 || height <= 0) {
                return null;
            }
            return new int[]{width, height, chromaFormatIdc, bitDepthLuma};
        } catch (IndexOutOfBoundsException e) {
            return null;
        }
    }

    /** Minimal MSB-first bit reader with Exp-Golomb codes. */
    static final class Bits {
        private final byte[] data;
        private int position;

        Bits(byte[] data) {
            this.data = data;
        }

        int read(int count) {
            int value = 0;
            for (int i = 0; i < count; i++) {
                final int bit = (data[position >> 3] >> (7 - (position & 7))) & 1;
                value = (value << 1) | bit;
                position++;
            }
            return value;
        }

        void skip(int count) {
            position += count;
            if (position > data.length * 8) {
                throw new IndexOutOfBoundsException();
            }
        }

        int readUe() {
            int zeros = 0;
            while (read(1) == 0) {
                zeros++;
                if (zeros > 31) {
                    throw new IndexOutOfBoundsException();
                }
            }
            return (int) ((1L << zeros) - 1 + read(zeros));
        }
    }
}

package com.brouken.player.dovi;

import java.io.ByteArrayOutputStream;

/** Builds small valid HEVC parameter sets for the tests. */
final class FelTestSupport {

    private FelTestSupport() {
    }

    /** MSB-first bit writer with Exp-Golomb codes. */
    static final class BitWriter {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private int current;
        private int bits;

        BitWriter u(int count, long value) {
            for (int i = count - 1; i >= 0; i--) {
                current = (current << 1) | (int) ((value >> i) & 1);
                bits++;
                if (bits == 8) {
                    out.write(current);
                    current = 0;
                    bits = 0;
                }
            }
            return this;
        }

        BitWriter ue(int value) {
            final long v = value + 1L;
            final int length = 64 - Long.numberOfLeadingZeros(v);
            u(length - 1, 0);
            return u(length, v);
        }

        /** rbsp_trailing_bits, then the bytes with emulation prevention. */
        byte[] toRbspNal(int nalType) {
            u(1, 1);
            while (bits != 0) {
                u(1, 0);
            }
            final byte[] rbsp = out.toByteArray();
            final ByteArrayOutputStream nal = new ByteArrayOutputStream();
            nal.write(nalType << 1);
            nal.write(1);
            int zeros = 0;
            for (byte b : rbsp) {
                if (zeros >= 2 && (b & 0xFF) <= 3) {
                    nal.write(3);
                    zeros = 0;
                }
                nal.write(b);
                zeros = b == 0 ? zeros + 1 : 0;
            }
            return nal.toByteArray();
        }
    }

    private static void profileTierLevel(BitWriter w) {
        w.u(2, 0);           // general_profile_space
        w.u(1, 0);           // general_tier_flag
        w.u(5, 2);           // general_profile_idc: Main 10
        w.u(32, 0x20000000L); // general_profile_compatibility_flag[2]
        w.u(1, 1);           // progressive_source
        w.u(1, 0);           // interlaced_source
        w.u(1, 0);           // non_packed_constraint
        w.u(1, 1);           // frame_only_constraint
        w.u(43, 0);
        w.u(1, 0);
        w.u(8, 153);         // general_level_idc: 5.1
    }

    static byte[] vps() {
        final BitWriter w = new BitWriter();
        w.u(4, 0);      // vps_video_parameter_set_id
        w.u(1, 1);      // vps_base_layer_internal_flag
        w.u(1, 1);      // vps_base_layer_available_flag
        w.u(6, 0);      // vps_max_layers_minus1
        w.u(3, 0);      // vps_max_sub_layers_minus1
        w.u(1, 1);      // vps_temporal_id_nesting_flag
        w.u(16, 0xFFFF);
        profileTierLevel(w);
        w.u(1, 1);      // vps_sub_layer_ordering_info_present_flag
        w.ue(4).ue(2).ue(0);
        w.u(6, 0);      // vps_max_layer_id
        w.ue(0);        // vps_num_layer_sets_minus1
        w.u(1, 0);      // vps_timing_info_present_flag
        w.u(1, 0);      // vps_extension_flag
        return w.toRbspNal(FelAccessUnit.NAL_VPS);
    }

    /** SPS of a 4:2:0 10-bit picture, with a conformance window when the size is not a multiple of 8. */
    static byte[] sps(int width, int height) {
        final int codedWidth = (width + 7) / 8 * 8;
        final int codedHeight = (height + 7) / 8 * 8;
        final BitWriter w = new BitWriter();
        w.u(4, 0);      // sps_video_parameter_set_id
        w.u(3, 0);      // sps_max_sub_layers_minus1
        w.u(1, 1);      // sps_temporal_id_nesting_flag
        profileTierLevel(w);
        w.ue(0);        // sps_seq_parameter_set_id
        w.ue(1);        // chroma_format_idc
        w.ue(codedWidth);
        w.ue(codedHeight);
        if (codedWidth != width || codedHeight != height) {
            w.u(1, 1);
            w.ue(0).ue((codedWidth - width) / 2).ue(0).ue((codedHeight - height) / 2);
        } else {
            w.u(1, 0);
        }
        w.ue(2).ue(2);  // bit depths - 8
        w.ue(4);        // log2_max_pic_order_cnt_lsb_minus4
        w.u(1, 1);      // sps_sub_layer_ordering_info_present_flag
        w.ue(4).ue(2).ue(0);
        w.ue(0);        // log2_min_luma_coding_block_size_minus3
        w.ue(3);        // log2_diff_max_min_luma_coding_block_size
        w.ue(0);        // log2_min_luma_transform_block_size_minus2
        w.ue(3);        // log2_diff_max_min_luma_transform_block_size
        w.ue(0).ue(0);  // max_transform_hierarchy_depth inter / intra
        w.u(1, 0);      // scaling_list_enabled_flag
        w.u(1, 0);      // amp_enabled_flag
        w.u(1, 0);      // sample_adaptive_offset_enabled_flag
        w.u(1, 0);      // pcm_enabled_flag
        w.ue(0);        // num_short_term_ref_pic_sets
        w.u(1, 0);      // long_term_ref_pics_present_flag
        w.u(1, 0);      // sps_temporal_mvp_enabled_flag
        w.u(1, 0);      // strong_intra_smoothing_enabled_flag
        w.u(1, 0);      // vui_parameters_present_flag
        w.u(1, 0);      // sps_extension_present_flag
        return w.toRbspNal(FelAccessUnit.NAL_SPS);
    }

    static byte[] pps() {
        final BitWriter w = new BitWriter();
        w.ue(0).ue(0);  // pps_pic_parameter_set_id, pps_seq_parameter_set_id
        w.u(7, 0);      // dependent_slice_segments .. cabac_init_present
        w.ue(0).ue(0);  // num_ref_idx_l0/l1_default_active_minus1
        w.ue(0);        // init_qp_minus26 (se: 0)
        w.u(2, 0);      // constrained_intra_pred, transform_skip
        w.u(1, 0);      // cu_qp_delta_enabled_flag
        w.ue(0).ue(0);  // cb/cr qp offsets (se: 0)
        w.u(4, 0);
        w.u(2, 0);      // tiles, entropy sync
        w.u(1, 0);      // loop_filter_across_slices
        w.u(1, 0);      // deblocking_filter_control_present
        w.u(1, 0);      // pps_scaling_list_data_present
        w.u(1, 0);      // lists_modification_present
        w.ue(0);        // log2_parallel_merge_level_minus2
        w.u(1, 0);      // slice_segment_header_extension_present
        w.u(1, 0);      // pps_extension_present
        return w.toRbspNal(FelAccessUnit.NAL_PPS);
    }

    static byte[] annexB(byte[]... nals) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] nal : nals) {
            out.write(0);
            out.write(0);
            out.write(0);
            out.write(1);
            out.write(nal, 0, nal.length);
        }
        return out.toByteArray();
    }

    /** UNSPEC63 NAL unit wrapping another NAL unit. */
    static byte[] wrapEl(byte[] nal) {
        final byte[] out = new byte[nal.length + 2];
        out[0] = 0x7E;
        out[1] = 0x01;
        System.arraycopy(nal, 0, out, 2, nal.length);
        return out;
    }

    /** A fake slice NAL unit of the given type and layer. */
    static byte[] slice(int type, int fill, int length) {
        final byte[] nal = new byte[length];
        nal[0] = (byte) (type << 1);
        nal[1] = 1;
        for (int i = 2; i < length; i++) {
            nal[i] = (byte) (0x40 | ((fill + i) & 0x3F));
        }
        return nal;
    }
}

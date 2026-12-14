package com.brouken.player.dovi;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Minimal Matroska writer for one HEVC video track (optionally Dolby Vision, signalled with a
 * dvvC/dvcC BlockAdditionMapping as MakeMKV and mkvmerge do), with Cues so that the file can be
 * seeked. Frames are written in decoding order with their presentation time, as length-prefixed
 * (4 bytes) NAL units.
 */
public final class MkvWriter implements Closeable {

    /** Track description. */
    public static final class Track {
        public int width;
        public int height;
        /** Frame duration in nanoseconds, or 0. */
        public long frameDurationNs;
        /** HEVCDecoderConfigurationRecord. */
        public byte[] hvcC;
        /** DOVIDecoderConfigurationRecord (24 bytes), or null for plain HEVC. */
        public byte[] doviConfig;
        public int maxCll;
        public int maxFall;
        /** Matroska Colour values (ISO/IEC 23091-4): BT.2020 + PQ by default. */
        public int matrixCoefficients = 9;
        public int primaries = 9;
        public int transferCharacteristics = 16;
        /** 1 = broadcast (limited) range. */
        public int range = 1;
    }

    private static final int ID_EBML = 0x1A45DFA3;
    private static final int ID_SEGMENT = 0x18538067;
    private static final int ID_SEEK_HEAD = 0x114D9B74;
    private static final int ID_SEEK = 0x4DBB;
    private static final int ID_SEEK_ID = 0x53AB;
    private static final int ID_SEEK_POSITION = 0x53AC;
    private static final int ID_INFO = 0x1549A966;
    private static final int ID_TRACKS = 0x1654AE6B;
    private static final int ID_CLUSTER = 0x1F43B675;
    private static final int ID_CUES = 0x1C53BB6B;

    private static final int CLUSTER_SIZE_LIMIT = 16 * 1024 * 1024;

    private final FileChannel channel;
    private final long segmentSizePosition;
    private final long segmentDataStart;
    private final long durationPosition;
    private final long cuesSeekPositionPosition;

    private long clusterStart = -1;
    private long clusterSizePosition;
    private long clusterTimeMs;
    private long clusterBytes;
    private final List<long[]> cues = new ArrayList<>();
    private long maxEndMs;
    private final long frameDurationMs;
    private long frames;
    private long bytes;

    public MkvWriter(FileChannel channel, Track track) throws IOException {
        this.channel = channel;
        this.frameDurationMs = Math.max(1, Math.round(track.frameDurationNs / 1e6));
        channel.position(0);
        channel.truncate(0);

        final Ebml header = new Ebml();
        header.uint(0x4286, 1);      // EBMLVersion
        header.uint(0x42F7, 1);      // EBMLReadVersion
        header.uint(0x42F2, 4);      // EBMLMaxIDLength
        header.uint(0x42F3, 8);      // EBMLMaxSizeLength
        header.string(0x4282, "matroska");
        header.uint(0x4287, 4);      // DocTypeVersion
        header.uint(0x4285, 2);      // DocTypeReadVersion
        write(new Ebml().master(ID_EBML, header).toByteArray());

        // Segment with an 8-byte size, patched by finish().
        final Ebml segmentHeader = new Ebml();
        segmentHeader.id(ID_SEGMENT);
        segmentSizePosition = channel.position() + segmentHeader.size();
        segmentHeader.unknownSize8();
        write(segmentHeader.toByteArray());
        segmentDataStart = channel.position();

        // SeekHead with fixed-size positions: Info, Tracks and Cues (patched by finish()).
        final byte[] info = buildInfo();
        final byte[] tracks = buildTracks(track);
        final long seekHeadSize = seekHeadBytes(0, 0, 0).length;
        final long infoPosition = seekHeadSize;
        final long tracksPosition = infoPosition + info.length;
        final byte[] seekHead = seekHeadBytes(infoPosition, tracksPosition, 0);
        // Offset of the Cues SeekPosition value: the last 8 bytes of the SeekHead.
        cuesSeekPositionPosition = segmentDataStart + seekHead.length - 8;
        write(seekHead);
        // Duration value: the last 8 bytes of Info (written last in buildInfo()).
        durationPosition = channel.position() + info.length - 8;
        write(info);
        write(tracks);
    }

    private static byte[] seekHeadBytes(long infoPosition, long tracksPosition, long cuesPosition) {
        final Ebml seekHead = new Ebml();
        seekHead.master(ID_SEEK, seek(ID_INFO, infoPosition));
        seekHead.master(ID_SEEK, seek(ID_TRACKS, tracksPosition));
        seekHead.master(ID_SEEK, seek(ID_CUES, cuesPosition));
        return new Ebml().master(ID_SEEK_HEAD, seekHead).toByteArray();
    }

    private static Ebml seek(int id, long position) {
        final Ebml seek = new Ebml();
        seek.binary(ID_SEEK_ID, idBytes(id));
        seek.uint8(ID_SEEK_POSITION, position);
        return seek;
    }

    private static byte[] buildInfo() {
        final Ebml info = new Ebml();
        info.uint(0x2AD7B1, 1_000_000);           // TimestampScale: 1 ms
        info.string(0x4D80, "DV Player");         // MuxingApp
        info.string(0x5741, "DV Player FEL test"); // WritingApp
        info.float8(0x4489, 0);                  // Duration (patched), must stay last
        return new Ebml().master(ID_INFO, info).toByteArray();
    }

    private static byte[] buildTracks(Track track) {
        final Ebml colour = new Ebml();
        colour.uint(0x55B1, track.matrixCoefficients);
        colour.uint(0x55B9, track.range);
        colour.uint(0x55BA, track.transferCharacteristics);
        colour.uint(0x55BB, track.primaries);
        if (track.maxCll > 0) {
            colour.uint(0x55BC, track.maxCll);
        }
        if (track.maxFall > 0) {
            colour.uint(0x55BD, track.maxFall);
        }
        final Ebml video = new Ebml();
        video.uint(0xB0, track.width);
        video.uint(0xBA, track.height);
        video.master(0x55B0, colour);

        final Ebml entry = new Ebml();
        entry.uint(0xD7, 1);        // TrackNumber
        entry.uint(0x73C5, 1);      // TrackUID
        entry.uint(0x83, 1);        // TrackType: video
        entry.uint(0x9C, 0);        // FlagLacing
        entry.string(0x86, "V_MPEGH/ISO/HEVC");
        entry.binary(0x63A2, track.hvcC);
        if (track.frameDurationNs > 0) {
            entry.uint(0x23E383, track.frameDurationNs);
        }
        entry.master(0xE0, video);
        if (track.doviConfig != null) {
            final int profile = (track.doviConfig[2] & 0xFF) >> 1;
            final Ebml mapping = new Ebml();
            // BlockAddIDType must precede BlockAddIDExtraData (Media3 checks the type first).
            mapping.uint(0x41E7, profile > 7 ? 0x64767643L /* dvvC */ : 0x64766343L /* dvcC */);
            mapping.binary(0x41ED, track.doviConfig);
            entry.master(0x41E4, mapping);
        }
        final Ebml tracks = new Ebml();
        tracks.master(0xAE, entry);
        return new Ebml().master(ID_TRACKS, tracks).toByteArray();
    }

    /**
     * Writes one frame.
     *
     * @param data length-prefixed (4 bytes) NAL units
     */
    public void writeFrame(long timeUs, boolean keyFrame, byte[] data, int offset, int length) throws IOException {
        final long timeMs = Math.round(timeUs / 1000.0);
        if (clusterStart < 0 || keyFrame || clusterBytes > CLUSTER_SIZE_LIMIT
                || timeMs - clusterTimeMs > 30_000 || timeMs - clusterTimeMs < -30_000) {
            startCluster(timeMs, keyFrame);
        }
        final int relative = (int) (timeMs - clusterTimeMs);
        final ByteArrayOutputStream block = new ByteArrayOutputStream(16);
        block.write(0x81);                      // track number 1
        block.write((relative >> 8) & 0xFF);
        block.write(relative & 0xFF);
        block.write(keyFrame ? 0x80 : 0x00);    // flags
        final long payloadSize = block.size() + (long) length;
        final Ebml head = new Ebml();
        head.id(0xA3);
        head.size(payloadSize);
        final byte[] headBytes = head.toByteArray();
        write(headBytes);
        write(block.toByteArray());
        write(ByteBuffer.wrap(data, offset, length));
        clusterBytes += headBytes.length + payloadSize;
        frames++;
        bytes += length;
        maxEndMs = Math.max(maxEndMs, timeMs + frameDurationMs);
    }

    private void startCluster(long timeMs, boolean keyFrame) throws IOException {
        endCluster();
        clusterStart = channel.position();
        clusterTimeMs = timeMs;
        clusterBytes = 0;
        final Ebml head = new Ebml();
        head.id(ID_CLUSTER);
        clusterSizePosition = clusterStart + head.size();
        head.unknownSize8();
        head.uint(0xE7, Math.max(0, timeMs)); // Timestamp
        write(head.toByteArray());
        if (keyFrame) {
            cues.add(new long[]{Math.max(0, timeMs), clusterStart - segmentDataStart});
        }
    }

    private void endCluster() throws IOException {
        if (clusterStart < 0) {
            return;
        }
        final long end = channel.position();
        patchSize8(clusterSizePosition, end - (clusterSizePosition + 8));
        channel.position(end);
        clusterStart = -1;
    }

    /** Writes the Cues and the element sizes. The channel is not closed. */
    public void finish() throws IOException {
        endCluster();
        final long cuesPosition = channel.position();
        final Ebml cueList = new Ebml();
        for (long[] cue : cues) {
            final Ebml positions = new Ebml();
            positions.uint(0xF7, 1);       // CueTrack
            positions.uint(0xF1, cue[1]);  // CueClusterPosition
            final Ebml point = new Ebml();
            point.uint(0xB3, cue[0]);      // CueTime
            point.master(0xB7, positions);
            cueList.master(0xBB, point);
        }
        write(new Ebml().master(ID_CUES, cueList).toByteArray());
        final long end = channel.position();

        final ByteBuffer cuesOffset = ByteBuffer.allocate(8);
        cuesOffset.putLong(0, cuesPosition - segmentDataStart);
        channel.write(cuesOffset, cuesSeekPositionPosition);
        final ByteBuffer duration = ByteBuffer.allocate(8);
        duration.putDouble(0, (double) maxEndMs);
        channel.write(duration, durationPosition);
        patchSize8(segmentSizePosition, end - segmentDataStart);
        channel.position(end);
        channel.force(false);
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }

    public long getFrameCount() {
        return frames;
    }

    /** Bytes of frame data written. */
    public long getDataBytes() {
        return bytes;
    }

    private void patchSize8(long position, long size) throws IOException {
        final ByteBuffer buffer = ByteBuffer.allocate(8);
        buffer.put((byte) 0x01);
        for (int i = 6; i >= 0; i--) {
            buffer.put((byte) (size >>> (8 * i)));
        }
        buffer.flip();
        channel.write(buffer, position);
    }

    private void write(byte[] data) throws IOException {
        write(ByteBuffer.wrap(data));
    }

    private void write(ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            channel.write(buffer);
        }
    }

    static byte[] idBytes(int id) {
        if ((id & 0xFF000000) != 0) {
            return new byte[]{(byte) (id >>> 24), (byte) (id >>> 16), (byte) (id >>> 8), (byte) id};
        } else if ((id & 0xFF0000) != 0) {
            return new byte[]{(byte) (id >>> 16), (byte) (id >>> 8), (byte) id};
        } else if ((id & 0xFF00) != 0) {
            return new byte[]{(byte) (id >>> 8), (byte) id};
        }
        return new byte[]{(byte) id};
    }

    /** EBML element builder. */
    static final class Ebml {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        int size() {
            return out.size();
        }

        byte[] toByteArray() {
            return out.toByteArray();
        }

        void id(int id) {
            final byte[] bytes = idBytes(id);
            out.write(bytes, 0, bytes.length);
        }

        void size(long size) {
            int length = 1;
            while (length < 8 && size >= (1L << (7 * length)) - 1) {
                length++;
            }
            out.write((int) ((1 << (8 - length)) | (size >>> (8 * (length - 1)))));
            for (int i = length - 2; i >= 0; i--) {
                out.write((int) (size >>> (8 * i)) & 0xFF);
            }
        }

        /** 8-byte size field (value patched later). */
        void unknownSize8() {
            out.write(0x01);
            for (int i = 0; i < 7; i++) {
                out.write(0xFF);
            }
        }

        void uint(int id, long value) {
            int length = 1;
            while (length < 8 && (value >>> (8 * length)) != 0) {
                length++;
            }
            id(id);
            size(length);
            for (int i = length - 1; i >= 0; i--) {
                out.write((int) (value >>> (8 * i)) & 0xFF);
            }
        }

        /** Unsigned integer always written on 8 bytes (patchable). */
        void uint8(int id, long value) {
            id(id);
            size(8);
            for (int i = 7; i >= 0; i--) {
                out.write((int) (value >>> (8 * i)) & 0xFF);
            }
        }

        void float8(int id, double value) {
            id(id);
            size(8);
            final long bits = Double.doubleToLongBits(value);
            for (int i = 7; i >= 0; i--) {
                out.write((int) (bits >>> (8 * i)) & 0xFF);
            }
        }

        void string(int id, String value) {
            binary(id, value.getBytes(StandardCharsets.UTF_8));
        }

        void binary(int id, byte[] value) {
            id(id);
            size(value.length);
            out.write(value, 0, value.length);
        }

        Ebml master(int id, Ebml content) {
            final byte[] bytes = content.toByteArray();
            id(id);
            size(bytes.length);
            out.write(bytes, 0, bytes.length);
            return this;
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Codec configuration records

    /**
     * Builds an HEVCDecoderConfigurationRecord from VPS, SPS and PPS NAL units (without start
     * codes). The profile/tier/level fields are copied from the SPS.
     */
    public static byte[] buildHvcC(List<byte[]> vps, List<byte[]> sps, List<byte[]> pps) {
        if (sps.isEmpty()) {
            throw new IllegalArgumentException("No SPS");
        }
        final byte[] spsData = DoviRpu.clearEmulationPrevention(sps.get(0), 0, sps.get(0).length);
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(1); // configurationVersion
        // general_profile_space .. general_level_idc: 12 bytes starting after the 2-byte NAL
        // header and the vps_id / max_sub_layers / temporal_id_nesting byte.
        for (int i = 0; i < 12; i++) {
            out.write(3 + i < spsData.length ? spsData[3 + i] & 0xFF : 0);
        }
        out.write(0xF0); // min_spatial_segmentation_idc (12 bits) = 0
        out.write(0x00);
        out.write(0xFC); // parallelismType = 0
        out.write(0xFD); // chroma_format_idc = 1 (4:2:0)
        out.write(0xFA); // bit_depth_luma_minus8 = 2
        out.write(0xFA); // bit_depth_chroma_minus8 = 2
        out.write(0x00); // avgFrameRate
        out.write(0x00);
        out.write(0x0F); // constantFrameRate 0, numTemporalLayers 1, temporalIdNested 1, lengthSizeMinusOne 3
        final List<List<byte[]>> arrays = new ArrayList<>();
        final int[] types = {FelAccessUnit.NAL_VPS, FelAccessUnit.NAL_SPS, FelAccessUnit.NAL_PPS};
        arrays.add(vps);
        arrays.add(sps);
        arrays.add(pps);
        int count = 0;
        for (List<byte[]> list : arrays) {
            if (!list.isEmpty()) {
                count++;
            }
        }
        out.write(count);
        for (int a = 0; a < 3; a++) {
            final List<byte[]> list = arrays.get(a);
            if (list.isEmpty()) {
                continue;
            }
            out.write(0x80 | types[a]); // array_completeness = 1
            out.write(list.size() >> 8);
            out.write(list.size() & 0xFF);
            for (byte[] nal : list) {
                out.write(nal.length >> 8);
                out.write(nal.length & 0xFF);
                out.write(nal, 0, nal.length);
            }
        }
        return out.toByteArray();
    }

    /** hvcC from the parameter sets found in an Annex B buffer. */
    public static byte[] buildHvcC(byte[] annexB) {
        final List<byte[]> vps = new ArrayList<>();
        final List<byte[]> sps = new ArrayList<>();
        final List<byte[]> pps = new ArrayList<>();
        for (byte[] nal : FelAccessUnit.nalUnits(annexB, 0, annexB.length)) {
            final int type = FelAccessUnit.nalType(nal);
            if (type == FelAccessUnit.NAL_VPS && vps.isEmpty()) {
                vps.add(nal);
            } else if (type == FelAccessUnit.NAL_SPS && sps.isEmpty()) {
                sps.add(nal);
            } else if (type == FelAccessUnit.NAL_PPS) {
                pps.add(nal);
            }
        }
        return buildHvcC(vps, sps, pps);
    }

    /**
     * DOVIDecoderConfigurationRecord: version 1.0, the given profile and level, RPU and base layer
     * present, no enhancement layer, base layer compatible with HDR10 (compatibility id 1).
     */
    public static byte[] buildDoviConfig(int profile, int level) {
        final byte[] config = new byte[24];
        config[0] = 1; // dv_version_major
        config[1] = 0; // dv_version_minor
        final int bits = (profile << 9) | (level << 3) | (1 << 2) /* rpu */ | 1 /* bl */;
        config[2] = (byte) (bits >> 8);
        config[3] = (byte) bits;
        config[4] = (byte) (1 << 4); // dv_bl_signal_compatibility_id = 1
        return config;
    }

    /**
     * Converts an Annex B access unit to length-prefixed (4 bytes) NAL units, optionally appending
     * one more NAL unit (e.g. the RPU) at the end.
     */
    public static byte[] toLengthPrefixed(byte[] annexB, int offset, int length, byte[] extraNal) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream(length + 64 + (extraNal != null ? extraNal.length : 0));
        for (byte[] nal : FelAccessUnit.nalUnits(annexB, offset, length)) {
            writeLengthPrefixed(out, nal);
        }
        if (extraNal != null) {
            writeLengthPrefixed(out, extraNal);
        }
        return out.toByteArray();
    }

    private static void writeLengthPrefixed(ByteArrayOutputStream out, byte[] nal) {
        out.write(nal.length >>> 24);
        out.write((nal.length >>> 16) & 0xFF);
        out.write((nal.length >>> 8) & 0xFF);
        out.write(nal.length & 0xFF);
        out.write(nal, 0, nal.length);
    }
}

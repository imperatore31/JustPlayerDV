package com.brouken.player.dovi;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.DataReader;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.extractor.DefaultExtractorInput;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.mkv.MatroskaExtractor;
import androidx.media3.extractor.text.SubtitleParser;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Writes a small profile 8.1 MKV and reads it back with Media3's Matroska extractor. */
public class MkvWriterTest {

    private static final int FRAMES = 60;
    private static final long FRAME_US = 41_708;

    private static final class Capture implements ExtractorOutput, TrackOutput {
        Format format;
        SeekMap seekMap;
        final List<byte[]> samples = new ArrayList<>();
        final List<Long> times = new ArrayList<>();
        final List<Integer> flags = new ArrayList<>();
        private final ByteArrayOutputStream pending = new ByteArrayOutputStream();

        @Override
        public TrackOutput track(int id, int type) {
            assertEquals(C.TRACK_TYPE_VIDEO, type);
            return this;
        }

        @Override
        public void endTracks() {
        }

        @Override
        public void seekMap(SeekMap seekMap) {
            this.seekMap = seekMap;
        }

        @Override
        public void format(Format format) {
            this.format = format;
        }

        @Override
        public int sampleData(DataReader input, int length, boolean allowEndOfInput, int sampleDataPart) throws IOException {
            final byte[] buffer = new byte[length];
            final int read = input.read(buffer, 0, length);
            if (read == C.RESULT_END_OF_INPUT) {
                return C.RESULT_END_OF_INPUT;
            }
            pending.write(buffer, 0, read);
            return read;
        }

        @Override
        public void sampleData(ParsableByteArray data, int length, int sampleDataPart) {
            final byte[] buffer = new byte[length];
            data.readBytes(buffer, 0, length);
            pending.write(buffer, 0, length);
        }

        @Override
        public void sampleMetadata(long timeUs, int flags, int size, int offset, @Nullable CryptoData cryptoData) {
            final byte[] all = pending.toByteArray();
            final int end = all.length - offset;
            samples.add(Arrays.copyOfRange(all, end - size, end));
            times.add(timeUs);
            this.flags.add(flags);
            pending.reset();
            pending.write(all, end, all.length - end);
        }
    }

    private static final class ArrayReader implements DataReader {
        private final byte[] data;
        private int position;

        ArrayReader(byte[] data, int position) {
            this.data = data;
            this.position = position;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) {
            if (position >= data.length) {
                return C.RESULT_END_OF_INPUT;
            }
            final int count = Math.min(length, data.length - position);
            System.arraycopy(data, position, buffer, offset, count);
            position += count;
            return count;
        }
    }

    private static byte[] rpu81() throws Exception {
        final byte[] nal = DoviRpuTest.assetAsNal("fel_orig.bin");
        return DoviRpu.convertUnspec62NaluToProfile81(nal, 0, nal.length);
    }

    /**
     * Media3's Matroska extractor needs working android.util collections: the stubs of the Android
     * Gradle plugin's unit tests return null, so the round trip only runs where they work (e.g.
     * with Robolectric or real implementations on the classpath).
     */
    static boolean androidCollectionsWork() {
        try {
            final android.util.SparseArray<String> array = new android.util.SparseArray<>();
            array.put(1, "x");
            return "x".equals(array.get(1)) && new android.util.Pair<>("a", "b").first != null;
        } catch (Throwable t) {
            return false;
        }
    }

    @Test
    public void writtenFileIsReadByMedia3AsProfile81() throws Exception {
        assumeTrue("android.util collections are stubs here", androidCollectionsWork());
        final byte[] hvcC = MkvWriter.buildHvcC(FelTestSupport.annexB(
                FelTestSupport.vps(), FelTestSupport.sps(3840, 2160), FelTestSupport.pps()));
        final byte[] rpu = rpu81();
        final File file = File.createTempFile("fel", ".mkv");
        final List<byte[]> written = new ArrayList<>();
        try {
            try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
                final MkvWriter.Track track = new MkvWriter.Track();
                track.width = 3840;
                track.height = 2160;
                track.frameDurationNs = FRAME_US * 1000;
                track.hvcC = hvcC;
                track.doviConfig = MkvWriter.buildDoviConfig(8, 6);
                track.maxCll = 1000;
                track.maxFall = 400;
                final MkvWriter writer = new MkvWriter(raf.getChannel(), track);
                for (int i = 0; i < FRAMES; i++) {
                    final boolean key = i % 24 == 0;
                    final byte[] slice = FelTestSupport.slice(key ? 19 : 1, i, 100 + i);
                    final byte[] annexB = FelTestSupport.annexB(slice);
                    written.add(FelTestSupport.annexB(slice, rpu));
                    final byte[] sample = MkvWriter.toLengthPrefixed(annexB, 0, annexB.length, rpu);
                    writer.writeFrame(i * FRAME_US, key, sample, 0, sample.length);
                }
                writer.finish();
                assertEquals(FRAMES, writer.getFrameCount());
            }
            final byte[] data = Files.readAllBytes(file.toPath());

            final Extractor extractor = new MatroskaExtractor(SubtitleParser.Factory.UNSUPPORTED);
            ExtractorInput input = new DefaultExtractorInput(new ArrayReader(data, 0), 0, data.length);
            assertTrue(extractor.sniff(input));
            input = new DefaultExtractorInput(new ArrayReader(data, 0), 0, data.length);
            final Capture capture = new Capture();
            extractor.init(capture);
            final PositionHolder position = new PositionHolder();
            int seeks = 0;
            while (true) {
                final int result = extractor.read(input, position);
                if (result == Extractor.RESULT_END_OF_INPUT) {
                    break;
                }
                if (result == Extractor.RESULT_SEEK) {
                    assertTrue("Too many seeks", ++seeks < 10);
                    input = new DefaultExtractorInput(new ArrayReader(data, (int) position.position),
                            position.position, data.length);
                }
            }

            final Format format = capture.format;
            assertNotNull(format);
            assertEquals(MimeTypes.VIDEO_DOLBY_VISION, format.sampleMimeType);
            assertEquals("dvhe.08.06", format.codecs);
            assertEquals(3840, format.width);
            assertEquals(2160, format.height);
            assertNotNull(format.colorInfo);
            assertEquals(C.COLOR_SPACE_BT2020, format.colorInfo.colorSpace);
            assertEquals(C.COLOR_TRANSFER_ST2084, format.colorInfo.colorTransfer);
            assertEquals(C.COLOR_RANGE_LIMITED, format.colorInfo.colorRange);

            assertNotNull(capture.seekMap);
            assertTrue(capture.seekMap.isSeekable());
            assertEquals(FRAMES * FRAME_US / 1000 * 1000, capture.seekMap.getDurationUs(), 2000);
            assertEquals(24 * FRAME_US, capture.seekMap.getSeekPoints(30 * FRAME_US).first.timeUs, 1000);

            assertEquals(FRAMES, capture.samples.size());
            for (int i = 0; i < FRAMES; i++) {
                assertEquals("time " + i, i * FRAME_US, capture.times.get(i), 1000);
                assertEquals("key " + i, i % 24 == 0, (capture.flags.get(i) & C.BUFFER_FLAG_KEY_FRAME) != 0);
                assertArrayEquals("sample " + i, written.get(i), capture.samples.get(i));
            }
        } finally {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
    }

    @Test
    public void doviConfigurationRecord() {
        final byte[] config = MkvWriter.buildDoviConfig(8, 6);
        assertEquals(24, config.length);
        assertEquals(1, config[0]);
        assertEquals(0, config[1]);
        // profile 8 (7 bits), level 6 (6 bits), rpu 1, el 0, bl 1
        assertEquals((8 << 1) | (6 >> 5), config[2] & 0xFF);
        assertEquals(((6 & 0x1F) << 3) | 0b101, config[3] & 0xFF);
        assertEquals(1 << 4, config[4] & 0xFF);
    }

    @Test
    public void lengthPrefixedConversion() {
        final byte[] a = FelTestSupport.slice(1, 0, 10);
        final byte[] b = FelTestSupport.slice(1, 5, 7);
        final byte[] annexB = FelTestSupport.annexB(a);
        final byte[] out = MkvWriter.toLengthPrefixed(annexB, 0, annexB.length, b);
        assertEquals(4 + 10 + 4 + 7, out.length);
        assertEquals(10, out[3]);
        assertEquals(7, out[4 + 10 + 3]);
    }
}

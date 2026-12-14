package com.brouken.player.dovi;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.net.Uri;

import androidx.media3.datasource.ByteArrayDataSource;

import org.junit.Test;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.file.Files;

/** Reads a synthetic single-track profile 7 FEL Matroska clip like the FEL test does. */
public class FelTestRunnerTest {

    private static final int FRAMES = 120;
    private static final long FRAME_US = 41_708;

    private static byte[] buildProfile7Mkv(File dir) throws Exception {
        final byte[] vps = FelTestSupport.vps();
        final byte[] sps = FelTestSupport.sps(3840, 2160);
        final byte[] pps = FelTestSupport.pps();
        final byte[] elSps = FelTestSupport.sps(1920, 1080);
        final byte[] rpu = DoviRpuTest.assetAsNal("fel_orig.bin");
        final File file = new File(dir, "p7.mkv");
        try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            final MkvWriter.Track track = new MkvWriter.Track();
            track.width = 3840;
            track.height = 2160;
            track.frameDurationNs = FRAME_US * 1000;
            track.hvcC = MkvWriter.buildHvcC(FelTestSupport.annexB(vps, sps, pps));
            track.doviConfig = MkvWriter.buildDoviConfig(7, 6);
            final MkvWriter writer = new MkvWriter(raf.getChannel(), track);
            for (int i = 0; i < FRAMES; i++) {
                final boolean key = i % 24 == 0;
                final byte[] blSlice = FelTestSupport.slice(key ? 19 : 1, i, 200);
                final byte[] elSlice = FelTestSupport.slice(key ? 19 : 1, i + 3, 50);
                final byte[] au = key
                        ? FelTestSupport.annexB(vps, sps, pps, blSlice, FelTestSupport.wrapEl(elSps),
                        FelTestSupport.wrapEl(elSlice), rpu)
                        : FelTestSupport.annexB(blSlice, FelTestSupport.wrapEl(elSlice), rpu);
                final byte[] sample = MkvWriter.toLengthPrefixed(au, 0, au.length, null);
                writer.writeFrame(i * FRAME_US, key, sample, 0, sample.length);
            }
            writer.finish();
        }
        return Files.readAllBytes(file.toPath());
    }

    @Test
    public void readsTheClipAfterTheStart() throws Exception {
        assumeTrue("android.util collections are stubs here", MkvWriterTest.androidCollectionsWork());
        final File dir = Files.createTempDirectory("feltest").toFile();
        final byte[] mkv = buildProfile7Mkv(dir);

        final FelTestRunner.Options options = new FelTestRunner.Options();
        options.source = Uri.parse("file:///p7.mkv");
        options.startUs = 2_000_000;
        options.durationUs = 2_000_000;
        final FelTestRunner runner = new FelTestRunner(dir, () -> new ByteArrayDataSource(mkv), options,
                (phase, percent, detail) -> { });
        try {
            runner.readClip();
            final String report = runner.getReport();
            // The seek goes to the keyframe before 2 s (frame 24), the clip ends before the
            // first keyframe 2 s later (frame 72).
            assertTrue(report, report.contains("Seek: to 0:00:01"));
            assertEquals(report, 48, runner.frames.size());
            assertEquals(0, runner.frames.get(0).timeUs);
            assertTrue(runner.frames.get(0).keyFrame);
            assertTrue(runner.frames.get(24).keyFrame);
            assertEquals(47 * FRAME_US, runner.frames.get(47).timeUs, 1000);
            assertArrayEquals(new int[]{1920, 1080, 1, 10}, runner.elSps);
            assertEquals(DoviRpu.ElType.FEL, runner.elType);
            assertEquals(6, runner.level);
            assertEquals(FRAME_US, runner.frameDurationUs, 500);
            for (FelTestRunner.Frame frame : runner.frames) {
                assertTrue(frame.blSize > 200);
                assertTrue(frame.elSize >= 50);
                assertNotNull(frame.params);
                assertNotNull(frame.rpu81);
                final DoviRpu converted = DoviRpu.parseUnspec62Nalu(frame.rpu81, 0, frame.rpu81.length);
                assertEquals(8, converted.getProfile());
            }
        } finally {
            runner.closeTemp();
            for (File f : dir.listFiles()) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
            //noinspection ResultOfMethodCallIgnored
            dir.delete();
        }
    }
}

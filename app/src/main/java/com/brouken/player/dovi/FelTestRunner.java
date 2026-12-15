package com.brouken.player.dovi;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.DataSpace;
import android.media.Image;
import android.media.ImageWriter;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.os.StatFs;
import android.provider.MediaStore;
import android.view.Surface;

import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.media3.common.C;
import androidx.media3.common.DataReader;
import androidx.media3.common.Format;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.extractor.DefaultExtractorInput;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.DiscardingTrackOutput;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.SeekPoint;
import androidx.media3.extractor.TrackOutput;

import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * "FEL test": cuts a short clip from a Dolby Vision profile 7 FEL video and writes, into
 * Movies/DV Player:
 * <ul>
 *   <li>A: the clip converted to profile 8.1 as during playback (enhancement layer dropped, no
 *       re-encoding);</li>
 *   <li>B: the full enhancement layer picture rebuilt on the GPU (base layer + FEL residual),
 *       re-encoded as 10-bit HEVC with the profile 8.1 RPUs: real Dolby Vision with the FEL
 *       detail;</li>
 *   <li>C (optional): like B but without the residual, to see what the re-encoding alone does.</li>
 * </ul>
 * It also measures how fast the device composes and encodes, to tell whether doing it while
 * playing would be possible. Encoders differ in what input they take: P010 buffers, P010 images on
 * an input surface, or 10-bit RGB drawn by the GPU on that surface are tried in turn, and the first
 * encoded picture is decoded again and compared with the composed one. Everything runs on the
 * calling thread, except the encoder output which is taken on its own thread.
 */
@RequiresApi(29)
public final class FelTestRunner {

    public static final int PHASE_READING = 0;
    public static final int PHASE_FILE_A = 1;
    public static final int PHASE_FILE_B = 2;
    public static final int PHASE_FILE_C = 3;

    public interface Listener {
        /**
         * Called on the runner thread.
         *
         * @param phase one of the PHASE_ constants
         * @param detail position or frame count, not translated
         */
        void onProgress(int phase, int percent, String detail);
    }

    /** Gets the whole report after each new line (on the thread that wrote it), to keep it if the app is closed. */
    public interface ReportListener {
        void onReport(String report);
    }

    public static final class Options {
        public Uri source;
        public String sourceName = "video";
        public long startUs;
        public long durationUs = 60_000_000L;
        public boolean withoutResidualFile;
    }

    public static final class Result {
        @Nullable public Uri fileA;
        @Nullable public Uri fileB;
        @Nullable public Uri fileC;
        public boolean success;
        public String report = "";
    }

    private static final String MIME_HEVC = "video/hevc";
    private static final int COLOR_FORMAT_P010 = 54;
    /** Qualcomm QOMX_COLOR_FORMATYUV420SemiPlanarP010Venus: P010 with the video hardware alignment. */
    private static final int COLOR_FORMAT_QCOM_P010_VENUS = 0x7FA30C0A;
    private static final int TARGET_BITRATE = 120_000_000;
    /** Constant bitrate for B and C: twice a UHD Blu-ray base layer, so that re-encoding loses little. */
    private static final int CBR_BITRATE = 100_000_000;
    private static final long MAX_DURATION_US = 180_000_000L;
    private static final long TIMEOUT_US = 5_000;
    private static final int[] PROBE_FRAMES = {0, 24, 240};
    /** A progress line in the report every 15 s of video (speed, memory, temperature). */
    private static final int STATUS_FRAMES = 360;
    /** File B: how much the FEL layer changes the picture, measured every 10 s of video. */
    private static final int FEL_EFFECT_FRAMES = 240;

    private final Context context;
    private final File cacheDir;
    @Nullable private final Supplier<DataSource> dataSourceFactory;
    private final Options options;
    private final Listener listener;
    private final StringBuilder report = new StringBuilder();
    @Nullable private volatile ReportListener reportListener;
    private volatile boolean cancelled;

    // Clip read from the source (package-private for the tests)
    final List<Frame> frames = new ArrayList<>();
    private Format videoFormat;
    private String containerName = "?";
    private File blTemp;
    private File elTemp;
    private FileChannel blChannel;
    private FileChannel elChannel;
    private int maxBlSize;
    private int maxElSize;
    private long blBytes;
    private long elBytes;
    private byte[] elParameterSets;
    int[] elSps;
    private int[] blSps;
    DoviRpu.ElType elType = DoviRpu.ElType.NONE;
    private int[] level6;
    long frameDurationUs;
    int level;

    static final class Frame {
        long timeUs;
        boolean keyFrame;
        long blOffset;
        int blSize;
        long elOffset;
        int elSize;
        @Nullable byte[] rpu81;
        @Nullable FelComposerParams params;
    }

    public FelTestRunner(Context context, Options options, Listener listener) {
        this.context = context.getApplicationContext();
        this.cacheDir = context.getCacheDir();
        this.dataSourceFactory = null;
        this.options = options;
        this.listener = listener;
    }

    /** For the tests: reads from the given data source, writes the temporary files in cacheDir. */
    FelTestRunner(File cacheDir, Supplier<DataSource> dataSourceFactory, Options options, Listener listener) {
        this.context = null;
        this.cacheDir = cacheDir;
        this.dataSourceFactory = dataSourceFactory;
        this.options = options;
        this.listener = listener;
    }

    public void cancel() {
        cancelled = true;
    }

    public void setReportListener(@Nullable ReportListener reportListener) {
        this.reportListener = reportListener;
    }

    /** Adds a line about something that happened outside the test (e.g. the app went to the background). */
    public void note(String text) {
        line(text);
    }

    public Result run() {
        final Result result = new Result();
        final long started = System.nanoTime();
        line("DV Player - FEL test - " + new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(new Date()));
        line("Device: " + Build.MANUFACTURER + " " + Build.MODEL + " (" + Build.DEVICE + "), Android "
                + Build.VERSION.RELEASE + " API " + Build.VERSION.SDK_INT
                + (Build.VERSION.SDK_INT >= 31 ? ", SoC " + Build.SOC_MANUFACTURER + " " + Build.SOC_MODEL : ""));
        line("Source: " + options.sourceName + ", start " + formatTime(options.startUs)
                + ", length " + options.durationUs / 1_000_000 + " s");
        try {
            checkFreeSpace();
            readClip();
            checkCancelled();
            line("");
            line("== File A (profile 8.1, no re-encoding) ==");
            result.fileA = writeFileA();
            checkCancelled();
            line("");
            line("== File B (FEL rebuilt on the GPU, re-encoded) ==");
            result.fileB = encodePass(true, "B");
            if (options.withoutResidualFile) {
                checkCancelled();
                line("");
                line("== File C (same as B without the FEL residual) ==");
                result.fileC = encodePass(false, "C");
            }
            result.success = true;
            line("");
            line(String.format(Locale.ROOT, "Done in %.0f s.", (System.nanoTime() - started) / 1e9));
        } catch (Throwable t) {
            line("");
            line(cancelled ? "CANCELLED" : "ERROR: " + describe(t));
            if (!cancelled) {
                final StackTraceElement[] stack = t.getStackTrace();
                for (int i = 0; i < Math.min(6, stack.length); i++) {
                    line("  at " + stack[i]);
                }
            }
        } finally {
            closeTemp();
        }
        result.report = report.toString();
        return result;
    }

    // ---------------------------------------------------------------------------------------------
    // Reading

    void readClip() throws Exception {
        if (options.durationUs <= 0 || options.durationUs > MAX_DURATION_US) {
            throw new IllegalArgumentException("Length must be between 1 and " + MAX_DURATION_US / 1_000_000 + " s");
        }
        blTemp = new File(cacheDir, "fel_test_bl.bin");
        elTemp = new File(cacheDir, "fel_test_el.bin");
        blChannel = new RandomAccessFile(blTemp, "rw").getChannel();
        elChannel = new RandomAccessFile(elTemp, "rw").getChannel();
        blChannel.truncate(0);
        elChannel.truncate(0);

        progress(PHASE_READING, 0, "");
        final long readStarted = System.nanoTime();
        final DataSource dataSource = dataSourceFactory != null ? dataSourceFactory.get() : new DefaultDataSource(context, false);
        final Uri uri = options.source;
        long length = dataSource.open(new DataSpec(uri));
        ExtractorInput input = new DefaultExtractorInput(dataSource, 0, length);

        Extractor extractor = null;
        for (Extractor candidate : new DefaultExtractorsFactory().createExtractors(uri, Collections.emptyMap())) {
            try {
                if (candidate.sniff(input)) {
                    extractor = candidate;
                    break;
                }
            } catch (EOFException e) {
                // Not this format
            } finally {
                input.resetPeekPosition();
            }
        }
        if (extractor == null) {
            dataSource.close();
            throw new IOException("Unsupported container");
        }
        containerName = extractor.getUnderlyingImplementation().getClass().getSimpleName();
        final ClipReader reader = new ClipReader();
        extractor.init(reader);

        final PositionHolder positionHolder = new PositionHolder();
        boolean seekDecided = false;
        long samplesBeforeSeekMap = 0;
        try {
            while (!reader.finished) {
                checkCancelled();
                if (!seekDecided && (reader.seekMap != null || reader.samples > 2000)) {
                    seekDecided = true;
                    final SeekMap seekMap = reader.seekMap;
                    if (options.startUs > 0 && seekMap != null && seekMap.isSeekable()) {
                        final SeekPoint point = seekMap.getSeekPoints(options.startUs).first;
                        extractor.seek(point.position, point.timeUs);
                        reader.resetPending();
                        dataSource.close();
                        length = openAt(dataSource, uri, point.position);
                        input = new DefaultExtractorInput(dataSource, point.position, length);
                        reader.minStartUs = Math.min(point.timeUs, options.startUs);
                        line("Seek: to " + formatTime(point.timeUs) + " (byte " + point.position + ")");
                    } else if (options.startUs > 0) {
                        reader.minStartUs = options.startUs;
                        samplesBeforeSeekMap = reader.samples;
                        line("Seek: not possible (" + (seekMap == null ? "no seek map" : "not seekable")
                                + "), reading from the start");
                    }
                }
                final int result;
                try {
                    result = extractor.read(input, positionHolder);
                } catch (ReaderAbort abort) {
                    throw abort.cause;
                }
                if (result == Extractor.RESULT_SEEK) {
                    dataSource.close();
                    length = openAt(dataSource, uri, positionHolder.position);
                    input = new DefaultExtractorInput(dataSource, positionHolder.position, length);
                } else if (result == Extractor.RESULT_END_OF_INPUT) {
                    break;
                }
            }
        } finally {
            extractor.release();
            dataSource.close();
        }
        if (samplesBeforeSeekMap > 0) {
            line("Samples read before the seek decision: " + samplesBeforeSeekMap);
        }
        final double readSeconds = (System.nanoTime() - readStarted) / 1e9;

        if (videoFormat == null) {
            throw new IOException("No video track");
        }
        line("Container: " + containerName + ", video " + videoFormat.sampleMimeType + " " + videoFormat.codecs
                + " " + videoFormat.width + "x" + videoFormat.height
                + (videoFormat.frameRate > 0 ? String.format(Locale.ROOT, " %.3f fps", videoFormat.frameRate) : ""));
        if (reader.videoTracks > 1) {
            line("Note: " + reader.videoTracks + " video tracks (dual-track files are not supported, the first one is used)");
        }
        if (reader.encrypted) {
            throw new IOException("Encrypted video");
        }
        if (frames.isEmpty()) {
            throw new IOException("No frames found after " + formatTime(options.startUs)
                    + " (is the start beyond the end of the video?)");
        }
        if (reader.rpus == 0) {
            throw new IOException("No Dolby Vision RPU in the video track: not a single-track Dolby Vision profile 7 video");
        }
        if (elBytes == 0) {
            throw new IOException("No enhancement layer in the video track (profile " + reader.profile + ")");
        }
        if (elType != DoviRpu.ElType.FEL) {
            throw new IOException("This video has a " + elType + " enhancement layer: the test needs a FEL video"
                    + " (a MEL adds nothing, profile 8.1 already shows all of it)");
        }

        // Frame rate from the timestamps
        final long[] times = new long[frames.size()];
        for (int i = 0; i < times.length; i++) {
            times[i] = frames.get(i).timeUs;
        }
        Arrays.sort(times);
        frameDurationUs = times.length > 1 ? (times[times.length - 1] - times[0]) / (times.length - 1) : 41_708;
        final double fps = frameDurationUs > 0 ? 1e6 / frameDurationUs : 0;

        // Profile 8 level for the new files: from the source codecs string, else from size and rate
        level = levelOf(videoFormat.codecs);
        if (level <= 0) {
            final boolean uhd = videoFormat.width * videoFormat.height > 1920 * 1080;
            level = uhd ? (fps <= 24.5 ? 6 : fps <= 30.5 ? 7 : fps <= 48.5 ? 8 : 9) : (fps <= 24.5 ? 3 : fps <= 30.5 ? 4 : 5);
        }

        // Frames before the first full RPU take the first mapping
        FelComposerParams first = null;
        for (Frame frame : frames) {
            if (frame.params != null) {
                first = frame.params;
                break;
            }
        }
        if (first == null) {
            throw new IOException("No RPU with a mapping in the clip");
        }
        int filled = 0;
        for (Frame frame : frames) {
            if (frame.params != null) {
                break;
            }
            frame.params = first;
            filled++;
        }

        final double seconds = frames.size() * frameDurationUs / 1e6;
        line(String.format(Locale.ROOT, "Clip: %d frames, %.1f s, %.3f fps, read in %.1f s", frames.size(), seconds, fps, readSeconds));
        line(String.format(Locale.ROOT, "Base layer: %dx%d%s, %.1f Mbit/s, largest frame %d KB",
                videoFormat.width, videoFormat.height,
                blSps != null ? " (SPS " + blSps[0] + "x" + blSps[1] + " " + blSps[3] + "-bit)" : "",
                blBytes * 8 / Math.max(0.001, seconds) / 1e6, maxBlSize / 1024));
        line(String.format(Locale.ROOT, "Enhancement layer: %s, %.1f Mbit/s (%.0f%% of the base layer), largest frame %d KB",
                elSps != null ? elSps[0] + "x" + elSps[1] + " " + elSps[3] + "-bit" : "size unknown",
                elBytes * 8 / Math.max(0.001, seconds) / 1e6, 100.0 * elBytes / Math.max(1, blBytes), maxElSize / 1024));
        line("RPUs: " + reader.rpus + " (profile " + reader.profile + ", " + elType + "), with mapping " + reader.rpusWithMapping
                + ", reusing the previous one " + reader.rpusReusing + ", errors " + reader.rpuErrors
                + (reader.lastRpuError != null ? " (" + reader.lastRpuError + ")" : "")
                + (filled > 0 ? ", first " + filled + " frame(s) without mapping" : ""));
        if (reader.leadingDropped > 0) {
            line("Leading frames dropped after the start (RASL): " + reader.leadingDropped);
        }
        if (reader.unwrapped > 0) {
            line("Warning: " + reader.unwrapped + " enhancement layer NAL units not wrapped in UNSPEC63 (ignored)");
        }
        if (reader.dmCheck != null) {
            line("DM coefficients: " + reader.dmCheck);
        }
        line("First mapping: " + first.describe().trim().replace("\n", "; "));
        if (elSps == null) {
            throw new IOException("Enhancement layer SPS not found");
        }
        if (elSps[0] * 2 != videoFormat.width || elSps[1] * 2 != videoFormat.height) {
            throw new IOException("Enhancement layer " + elSps[0] + "x" + elSps[1] + " is not half the base layer size"
                    + " (" + videoFormat.width + "x" + videoFormat.height + "): not supported by the test yet");
        }
    }

    private static long openAt(DataSource dataSource, Uri uri, long position) throws IOException {
        final long length = dataSource.open(new DataSpec.Builder().setUri(uri).setPosition(position).build());
        return length == C.LENGTH_UNSET ? C.LENGTH_UNSET : position + length;
    }

    /** Thrown inside the extractor callbacks to stop reading with a checked exception. */
    private static final class ReaderAbort extends RuntimeException {
        final Exception cause;

        ReaderAbort(Exception cause) {
            super(cause);
            this.cause = cause;
        }
    }

    private final class ClipReader implements ExtractorOutput, TrackOutput {
        SeekMap seekMap;
        boolean finished;
        boolean encrypted;
        long minStartUs = Long.MAX_VALUE;
        long samples;
        int videoTracks;
        private boolean videoTrackTaken;

        private boolean started;
        private long clipStartUs;
        private long endUs;
        private FelComposerParams lastParams;

        long rpus;
        long rpusWithMapping;
        long rpusReusing;
        long rpuErrors;
        String lastRpuError;
        int profile;
        long leadingDropped;
        long unwrapped;
        String dmCheck;

        private byte[] pending = new byte[1 << 20];
        private int pendingLength;

        ClipReader() {
            if (options.startUs <= 0) {
                minStartUs = 0;
            }
        }

        // ExtractorOutput

        @Override
        public TrackOutput track(int id, int type) {
            if (type == C.TRACK_TYPE_VIDEO) {
                videoTracks++;
                if (!videoTrackTaken) {
                    videoTrackTaken = true;
                    return this;
                }
            }
            return new DiscardingTrackOutput();
        }

        @Override
        public void endTracks() {
        }

        @Override
        public void seekMap(SeekMap seekMap) {
            this.seekMap = seekMap;
        }

        // TrackOutput

        @Override
        public void format(Format format) {
            videoFormat = format;
        }

        void resetPending() {
            pendingLength = 0;
        }

        private void ensureCapacity(int size) {
            if (size > pending.length) {
                pending = Arrays.copyOf(pending, Math.max(size, pending.length * 2));
            }
        }

        @Override
        public int sampleData(DataReader input, int length, boolean allowEndOfInput, int sampleDataPart) throws IOException {
            ensureCapacity(pendingLength + length);
            final int read = input.read(pending, pendingLength, length);
            if (read == C.RESULT_END_OF_INPUT) {
                if (allowEndOfInput) {
                    return C.RESULT_END_OF_INPUT;
                }
                throw new EOFException();
            }
            pendingLength += read;
            return read;
        }

        @Override
        public void sampleData(ParsableByteArray data, int length, int sampleDataPart) {
            ensureCapacity(pendingLength + length);
            data.readBytes(pending, pendingLength, length);
            pendingLength += length;
        }

        @Override
        public void sampleMetadata(long timeUs, int flags, int size, int offset, @Nullable CryptoData cryptoData) {
            final int end = pendingLength - offset;
            final int start = end - size;
            if (start < 0 || end < 0) {
                pendingLength = 0;
                return;
            }
            samples++;
            if (cryptoData != null) {
                encrypted = true;
                finished = true;
            } else if (!finished) {
                int sampleStart = start;
                int sampleSize = size;
                if ((flags & C.BUFFER_FLAG_HAS_SUPPLEMENTAL_DATA) != 0 && size >= 4) {
                    // Matroska block additions: size (4 bytes) || sample || supplemental data
                    final int mainSize = ((pending[start] & 0xFF) << 24) | ((pending[start + 1] & 0xFF) << 16)
                            | ((pending[start + 2] & 0xFF) << 8) | (pending[start + 3] & 0xFF);
                    if (mainSize >= 0 && mainSize <= size - 4) {
                        sampleStart = start + 4;
                        sampleSize = mainSize;
                    }
                }
                try {
                    onSample(timeUs, (flags & C.BUFFER_FLAG_KEY_FRAME) != 0, pending, sampleStart, sampleSize);
                } catch (Exception e) {
                    throw new ReaderAbort(e);
                }
            }
            final int remaining = pendingLength - end;
            if (remaining > 0) {
                System.arraycopy(pending, end, pending, 0, remaining);
            }
            pendingLength = remaining;
        }

        private void onSample(long timeUs, boolean keyFrame, byte[] data, int offset, int length) throws Exception {
            if (!started) {
                if (!keyFrame || timeUs < minStartUs) {
                    return;
                }
                started = true;
                clipStartUs = timeUs;
                endUs = timeUs + options.durationUs;
                line("Clip starts at " + formatTime(timeUs));
            } else if (keyFrame && timeUs >= endUs) {
                finished = true;
                return;
            } else if (timeUs < clipStartUs) {
                leadingDropped++;
                return;
            }
            if (frames.size() % 24 == 0) {
                progress(PHASE_READING, (int) Math.min(100, 100 * (timeUs - clipStartUs) / options.durationUs),
                        formatTime(timeUs));
            }

            final FelAccessUnit au = FelAccessUnit.split(data, offset, length);
            final Frame frame = new Frame();
            frame.timeUs = timeUs - clipStartUs;
            frame.keyFrame = keyFrame;
            frame.blOffset = blChannel.position();
            frame.blSize = au.baseLayer.length;
            writeFully(blChannel, au.baseLayer);
            frame.elOffset = elChannel.position();
            frame.elSize = au.enhancementLayer.length;
            writeFully(elChannel, au.enhancementLayer);
            maxBlSize = Math.max(maxBlSize, frame.blSize);
            maxElSize = Math.max(maxElSize, frame.elSize);
            blBytes += frame.blSize;
            elBytes += frame.elSize;
            unwrapped += au.unwrappedLayerNalUnits;

            if (elSps == null && au.enhancementLayerParameterSets.length > 0) {
                for (byte[] nal : FelAccessUnit.nalUnits(au.enhancementLayerParameterSets, 0, au.enhancementLayerParameterSets.length)) {
                    if (FelAccessUnit.nalType(nal) == FelAccessUnit.NAL_SPS) {
                        elSps = FelAccessUnit.parseSps(nal);
                        elParameterSets = au.enhancementLayerParameterSets;
                        break;
                    }
                }
            }
            if (blSps == null && keyFrame) {
                for (byte[] nal : FelAccessUnit.nalUnits(au.baseLayer, 0, au.baseLayer.length)) {
                    if (FelAccessUnit.nalType(nal) == FelAccessUnit.NAL_SPS) {
                        blSps = FelAccessUnit.parseSps(nal);
                        break;
                    }
                }
            }

            if (au.rpu != null) {
                rpus++;
                try {
                    final DoviRpu rpu = DoviRpu.parseUnspec62Nalu(au.rpu, 0, au.rpu.length);
                    profile = rpu.getProfile();
                    if (rpu.getElType() != DoviRpu.ElType.NONE) {
                        elType = rpu.getElType();
                    }
                    final FelComposerParams params = FelComposerParams.fromRpu(rpu);
                    if (params != null) {
                        rpusWithMapping++;
                        lastParams = params;
                    } else {
                        rpusReusing++;
                    }
                    if (level6 == null) {
                        level6 = rpu.getLevel6();
                    }
                    final int[] yccBefore = rpu.dmData != null ? rpu.dmData.yccToRgbCoef.clone() : null;
                    final long[] offsetBefore = rpu.dmData != null ? rpu.dmData.yccToRgbOffset.clone() : null;
                    final int[] lmsBefore = rpu.dmData != null ? rpu.dmData.rgbToLmsCoef.clone() : null;
                    rpu.convertToProfile81();
                    frame.rpu81 = rpu.writeHevcUnspec62Nalu();
                    if (dmCheck == null && rpu.dmData != null && yccBefore != null) {
                        final boolean same = Arrays.equals(yccBefore, rpu.dmData.yccToRgbCoef)
                                && Arrays.equals(offsetBefore, rpu.dmData.yccToRgbOffset)
                                && Arrays.equals(lmsBefore, rpu.dmData.rgbToLmsCoef);
                        dmCheck = same ? "same as profile 8.1 (the rebuilt picture keeps the source colour matrix)"
                                : "DIFFERENT from profile 8.1: ycc " + Arrays.toString(yccBefore) + " lms " + Arrays.toString(lmsBefore);
                    }
                } catch (DoviException | RuntimeException e) {
                    rpuErrors++;
                    lastRpuError = e.getMessage();
                }
            }
            frame.params = lastParams;
            frames.add(frame);
        }
    }

    private static void writeFully(FileChannel channel, byte[] data) throws IOException {
        final ByteBuffer buffer = ByteBuffer.wrap(data);
        while (buffer.hasRemaining()) {
            channel.write(buffer);
        }
    }

    private static void readFully(FileChannel channel, long position, ByteBuffer target, int size) throws IOException {
        final int limit = target.position() + size;
        if (limit > target.capacity()) {
            throw new IOException("Frame of " + size + " bytes larger than the decoder buffer (" + target.capacity() + ")");
        }
        final ByteBuffer slice = target.duplicate();
        slice.limit(limit);
        long at = position;
        while (slice.hasRemaining()) {
            final int read = channel.read(slice, at);
            if (read < 0) {
                throw new EOFException();
            }
            at += read;
        }
        target.position(limit);
    }

    private byte[] readSample(FileChannel channel, long position, int size) throws IOException {
        final ByteBuffer buffer = ByteBuffer.allocate(size);
        readFully(channel, position, buffer, size);
        return buffer.array();
    }

    // ---------------------------------------------------------------------------------------------
    // File A

    private Uri writeFileA() throws Exception {
        progress(PHASE_FILE_A, 0, "");
        final long started = System.nanoTime();
        final List<byte[]> csd = DoviSampleConverter.filterInitializationData(videoFormat.initializationData);
        byte[] hvcC = null;
        if (!csd.isEmpty()) {
            final java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
            for (byte[] b : csd) {
                all.write(b, 0, b.length);
            }
            try {
                hvcC = MkvWriter.buildHvcC(all.toByteArray());
            } catch (IllegalArgumentException e) {
                hvcC = null;
            }
        }
        if (hvcC == null) {
            hvcC = MkvWriter.buildHvcC(readSample(blChannel, frames.get(0).blOffset, frames.get(0).blSize));
        }
        final Output output = new Output("A");
        long rpusMissing = 0;
        try {
            final MkvWriter writer = new MkvWriter(output.channel, track(hvcC));
            for (int i = 0; i < frames.size(); i++) {
                checkCancelled();
                final Frame frame = frames.get(i);
                final byte[] bl = readSample(blChannel, frame.blOffset, frame.blSize);
                if (frame.rpu81 == null) {
                    rpusMissing++;
                }
                final byte[] sample = MkvWriter.toLengthPrefixed(bl, 0, bl.length, frame.rpu81);
                writer.writeFrame(frame.timeUs, frame.keyFrame, sample, 0, sample.length);
                if (i % 48 == 0) {
                    progress(PHASE_FILE_A, 100 * i / frames.size(), i + " / " + frames.size());
                }
            }
            writer.finish();
            output.publish();
            line(String.format(Locale.ROOT, "%s: %d frames, %.1f MB, %.1f Mbit/s, written in %.1f s%s",
                    output.name, writer.getFrameCount(), writer.getDataBytes() / 1e6,
                    writer.getDataBytes() * 8 / (frames.size() * frameDurationUs / 1e6) / 1e6,
                    (System.nanoTime() - started) / 1e9,
                    rpusMissing > 0 ? ", " + rpusMissing + " frames without RPU" : ""));
            return output.uri;
        } catch (Exception e) {
            output.discard();
            throw e;
        }
    }

    private MkvWriter.Track track(byte[] hvcC) {
        final MkvWriter.Track track = new MkvWriter.Track();
        track.width = videoFormat.width;
        track.height = videoFormat.height;
        track.frameDurationNs = frameDurationUs * 1000;
        track.hvcC = hvcC;
        track.doviConfig = MkvWriter.buildDoviConfig(8, level);
        if (level6 != null) {
            track.maxCll = level6[2];
            track.maxFall = level6[3];
        }
        return track;
    }

    /** Dolby Vision level of a codecs string such as dvhe.07.06, or -1. */
    static int levelOf(@Nullable String codecs) {
        if (codecs == null || !(codecs.startsWith("dvh") || codecs.startsWith("dav"))) {
            return -1;
        }
        final String[] parts = codecs.split("\\.");
        if (parts.length < 3) {
            return -1;
        }
        try {
            return Integer.parseInt(parts[2]);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Files B and C

    /** How the composed pictures reach the encoder. */
    enum InputPath {
        BUFFER_P010("P010 buffers"),
        IMAGE_WRITER_P010("P010 images on the encoder input surface"),
        GL_RGB10("10-bit RGB drawn by the GPU on the encoder input surface (close, not bit-exact)");

        final String description;

        InputPath(String description) {
            this.description = description;
        }
    }

    private static final class Attempt {
        final MediaCodecInfo encoder;
        final InputPath path;
        /** Colour format of the P010 buffers (buffer path only). */
        final int colorFormat;
        /** The colour format is among the input formats the encoder lists. */
        final boolean listed;

        Attempt(MediaCodecInfo encoder, InputPath path, int colorFormat, boolean listed) {
            this.encoder = encoder;
            this.path = path;
            this.colorFormat = colorFormat;
            this.listed = listed;
        }

        String describe() {
            if (path == InputPath.BUFFER_P010) {
                return encoder.getName() + ", P010 buffers in the " + describeColorFormat(colorFormat) + " format"
                        + (listed ? "" : " (not listed by the encoder, trying anyway)");
            }
            return encoder.getName() + ", " + path.description;
        }
    }

    /** A way of encoding that did not give a usable file: the next one is tried. */
    private static final class AttemptFailed extends Exception {
        AttemptFailed(String message, @Nullable Throwable cause) {
            super(message, cause);
        }
    }

    private static final int MAX_IMAGES = 3;
    /** Encoded frames after which an error is a real error and not a way of encoding that does not work. */
    private static final int MIN_FRAMES_FOR_WORKING = 10;
    private static final long STUCK_NS = 30_000_000_000L;

    @Nullable private Attempt workingAttempt;
    private boolean gpuReported;
    private boolean calibrationReported;
    @Nullable private MediaCodecInfo lastDescribedEncoder;

    private Uri encodePass(boolean withResidual, String label) throws Exception {
        final int width = videoFormat.width;
        final int height = videoFormat.height;
        final MediaCodecInfo blInfo = findDecoder(width, height);
        final MediaCodecInfo elInfo = findDecoder(elSps[0], elSps[1]);
        if (blInfo == null || elInfo == null) {
            throw new IOException("No 10-bit HEVC decoder for " + width + "x" + height);
        }
        final List<Attempt> attempts = new ArrayList<>();
        if (workingAttempt != null) {
            attempts.add(workingAttempt);
        } else {
            line("Decoders: " + blInfo.getName() + " (base layer), " + elInfo.getName() + " (enhancement layer)");
            for (MediaCodecInfo info : listEncoders(width, height)) {
                final boolean listed = listsColorFormat(info, COLOR_FORMAT_P010);
                final boolean venus = listsColorFormat(info, COLOR_FORMAT_QCOM_P010_VENUS);
                if (listed) {
                    attempts.add(new Attempt(info, InputPath.BUFFER_P010, COLOR_FORMAT_P010, true));
                }
                if (venus) {
                    attempts.add(new Attempt(info, InputPath.BUFFER_P010, COLOR_FORMAT_QCOM_P010_VENUS, true));
                }
                attempts.add(new Attempt(info, InputPath.IMAGE_WRITER_P010, 0, false));
                if (!listed && !venus) {
                    attempts.add(new Attempt(info, InputPath.BUFFER_P010, COLOR_FORMAT_P010, false));
                }
                attempts.add(new Attempt(info, InputPath.GL_RGB10, 0, false));
            }
            if (attempts.isEmpty()) {
                throw new IOException("No HEVC encoder with a 10-bit profile (Main10) for " + width + "x" + height
                        + " on this device: re-encoding is not possible");
            }
        }
        final boolean announce = workingAttempt == null;
        for (int i = 0; i < attempts.size(); i++) {
            final Attempt attempt = attempts.get(i);
            if (announce) {
                line("-- Attempt " + (i + 1) + " of " + attempts.size() + ": " + attempt.describe());
            }
            try {
                final Uri uri = encodeAttempt(withResidual, label, blInfo, attempt);
                workingAttempt = attempt;
                return uri;
            } catch (AttemptFailed failed) {
                line("   did not work: " + failed.getMessage());
            }
        }
        throw new IOException(attempts.size() == 1 ? "The encoder did not work this time (see above)"
                : "None of the " + attempts.size() + " ways of feeding a 10-bit HEVC encoder worked on this device (see above)");
    }

    private Uri encodeAttempt(boolean withResidual, String label, MediaCodecInfo blInfo, Attempt attempt) throws Exception {
        final int width = videoFormat.width;
        final int height = videoFormat.height;
        final double fps = 1e6 / frameDurationUs;
        final long passStarted = System.nanoTime();
        final int phase = withResidual ? PHASE_FILE_B : PHASE_FILE_C;
        final InputPath path = attempt.path;
        final boolean verbose = withResidual;
        progress(phase, 0, "");

        FelGlComposer composer = null;
        MediaCodec blDecoder = null;
        MediaCodec elDecoder = null;
        EncoderSetup encoder = null;
        ImageWriter imageWriter = null;
        HandlerThread writerThread = null;
        EncoderOutput encoderOutput = null;
        Watchdog watchdog = null;
        final Output output = new Output(label);
        boolean published = false;
        String stage = "encoder setup";
        try {
            final MediaCodecInfo.CodecCapabilities caps = attempt.encoder.getCapabilitiesForType(MIME_HEVC);
            if (verbose && attempt.encoder != lastDescribedEncoder) {
                lastDescribedEncoder = attempt.encoder;
                describeEncoder(attempt.encoder, width, height);
            }
            // The full settings first, then simpler ones if the encoder refuses them
            final int bitrate = Math.min(TARGET_BITRATE, caps.getVideoCapabilities().getBitrateRange().getUpper());
            final boolean vbr = caps.getEncoderCapabilities().isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
            final byte[] hdrStaticInfo = videoFormat.colorInfo != null ? videoFormat.colorInfo.hdrStaticInfo : null;
            final boolean hdr10Available = hdrStaticInfo != null
                    && supportsProfile(caps, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10);
            final int inputColorFormat = path == InputPath.BUFFER_P010 ? attempt.colorFormat
                    : MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface;
            final List<String> tried = new ArrayList<>();
            final StringBuilder refused = new StringBuilder();
            String settings = null;
            // Constant bitrate first: with VBR the Qualcomm encoder used only a fifth of the bitrate asked
            final boolean cbr = caps.getEncoderCapabilities().isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
            for (int variant = cbr ? -1 : 0; variant < 7 && encoder == null; variant++) {
                final boolean constant = variant < 0;
                final boolean speedHint = variant <= 0;
                final boolean hdr10 = hdr10Available && variant <= 1;
                final boolean withProfile = variant <= 5;
                final boolean withLevel = variant <= 2;
                final boolean colourAndMode = variant <= 3;
                final int rate = constant ? Math.min(CBR_BITRATE, bitrate) : variant >= 5 ? Math.min(bitrate, 40_000_000) : bitrate;
                final int profile = hdr10 ? MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
                        : MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10;
                final int level = withProfile && withLevel ? chooseLevel(caps, profile) : 0;
                final MediaFormat format = MediaFormat.createVideoFormat(MIME_HEVC, width, height);
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT, inputColorFormat);
                format.setInteger(MediaFormat.KEY_BIT_RATE, rate);
                if (constant) {
                    format.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
                } else if (colourAndMode && vbr) {
                    format.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
                }
                format.setFloat(MediaFormat.KEY_FRAME_RATE, (float) fps);
                format.setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, 1f);
                if (withProfile) {
                    format.setInteger(MediaFormat.KEY_PROFILE, profile);
                    if (level > 0) {
                        format.setInteger(MediaFormat.KEY_LEVEL, level);
                    }
                }
                if (hdr10) {
                    format.setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, ByteBuffer.wrap(hdrStaticInfo));
                }
                if (colourAndMode) {
                    format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020);
                    format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084);
                    format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
                }
                if (speedHint) {
                    format.setInteger(MediaFormat.KEY_PRIORITY, 1);
                    format.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE);
                }
                final String description = String.format(Locale.ROOT, "%s, %.0f Mbit/s%s%s%s%s%s",
                        withProfile ? profileName(profile) + (level > 0 ? " level " + levelName(level) : "") : "no profile",
                        rate / 1e6, constant ? " CBR" : colourAndMode && vbr ? " VBR" : "", hdr10 ? ", HDR10 info" : "",
                        colourAndMode ? ", BT.2020 PQ limited" : ", no colour info",
                        speedHint ? ", speed hint" : "", ", keyframe every second");
                if (tried.contains(format.toString())) {
                    continue;
                }
                tried.add(format.toString());
                try {
                    encoder = startEncoder(attempt.encoder.getName(), format, path != InputPath.BUFFER_P010);
                    settings = description;
                } catch (IOException e) {
                    refused.append("\n   refused: ").append(description).append(" -> ").append(e.getMessage());
                }
            }
            if (verbose && refused.length() > 0) {
                line(refused.substring(1));
            }
            if (encoder == null) {
                throw new AttemptFailed("the encoder refused every setting tried", null);
            }
            final MediaCodec codec = encoder.codec;
            if (verbose) {
                line("Encoder settings: " + settings);
            }
            if (path == InputPath.BUFFER_P010) {
                final int inputColor = codec.getInputFormat().getInteger(MediaFormat.KEY_COLOR_FORMAT, -1);
                if (inputColor != attempt.colorFormat) {
                    throw new AttemptFailed("the encoder input format is " + describeColorFormat(inputColor) + ", not "
                            + describeColorFormat(attempt.colorFormat), null);
                }
            }

            stage = "GPU setup";
            composer = new FelGlComposer(width, height, elSps[0], elSps[1], path == InputPath.GL_RGB10 ? encoder.inputSurface : null);
            if (verbose && !gpuReported) {
                gpuReported = true;
                line("GPU: " + composer.getRenderer());
            }
            if (verbose && path == InputPath.GL_RGB10) {
                line("GPU output: " + composer.getOutputDescription());
            }
            final AtomicInteger releasedImages = new AtomicInteger();
            if (path == InputPath.IMAGE_WRITER_P010) {
                stage = "image writer setup";
                writerThread = new HandlerThread("FelImageWriter");
                writerThread.start();
                imageWriter = ImageWriter.newInstance(encoder.inputSurface, MAX_IMAGES, ImageFormat.YCBCR_P010);
                imageWriter.setOnImageReleasedListener(writer -> releasedImages.incrementAndGet(),
                        new Handler(writerThread.getLooper()));
            }

            stage = "decoder setup";
            final List<byte[]> blCsd = DoviSampleConverter.filterInitializationData(videoFormat.initializationData);
            final MediaFormat blFormat = MediaFormat.createVideoFormat(MIME_HEVC, width, height);
            if (!blCsd.isEmpty()) {
                blFormat.setByteBuffer("csd-0", ByteBuffer.wrap(concat(blCsd)));
            }
            blFormat.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxBlSize + 1024);
            final MediaFormat elFormat = MediaFormat.createVideoFormat(MIME_HEVC, elSps[0], elSps[1]);
            if (elParameterSets != null) {
                elFormat.setByteBuffer("csd-0", ByteBuffer.wrap(elParameterSets));
            }
            elFormat.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxElSize + 1024);
            final MediaCodecInfo elInfo = findDecoder(elSps[0], elSps[1]);
            final StringBuilder decoderNotes = new StringBuilder();
            blDecoder = configure(blInfo.getName(), blFormat, composer.getBaseLayerSurface(), false, decoderNotes);
            elDecoder = configure(elInfo.getName(), elFormat, composer.getEnhancementLayerSurface(), false, decoderNotes);

            final Map<Long, Frame> byTime = new HashMap<>();
            for (Frame frame : frames) {
                byTime.put(frame.timeUs, frame);
            }
            final IdentityHashMap<FelComposerParams, FelComposerParams> withoutResidual = new IdentityHashMap<>();
            final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            final long[] composeTimes = new long[3];
            final AtomicLong activity = new AtomicLong(System.nanoTime());
            encoderOutput = new EncoderOutput(output, byTime, codec);
            encoderOutput.start();
            if (path != InputPath.BUFFER_P010) {
                // ImageWriter and eglSwapBuffers can block for ever if the encoder stops taking pictures
                watchdog = new Watchdog(codec, activity, encoderOutput);
                watchdog.start();
            }

            stage = "encoding";
            int blNext = 0;
            int elNext = 0;
            boolean blInputDone = false;
            boolean elInputDone = false;
            boolean blOutputDone = false;
            boolean elOutputDone = false;
            boolean encoderInputDone = false;
            int blIndex = -1;
            long blTime = 0;
            int elIndex = -1;
            long elTime = 0;
            int composed = 0;
            int mismatches = 0;
            long queuedImages = 0;
            long waitEncoderNs = 0;
            long latchNs = 0;
            String blOutputFormat = null;
            String elOutputFormat = null;
            String inputPath = path == InputPath.GL_RGB10 ? "GPU 10-bit RGB (" + composer.getOutputDescription() + ")" : null;
            FelGlComposer.Planes composedPlanes = null;
            long composedPlanesTimeUs = 0;
            // 0: to do, 1: done, 2: to do after the decoders are released
            int checkState = 0;
            String checkResult = null;
            boolean bitDepthChecked = false;
            line("Status at the start: " + systemStatus());
            final FelEffect felEffect = new FelEffect();
            long measureNs = 0;
            long segmentStartNs = System.nanoTime();
            int segmentStartFrame = 0;

            while (!encoderOutput.done) {
                checkCancelled();
                if (encoderOutput.error != null) {
                    throw new IOException("Encoder output: " + describe(encoderOutput.error), encoderOutput.error);
                }
                if (System.nanoTime() - Math.max(activity.get(), encoderOutput.lastOutputNs) > STUCK_NS) {
                    throw new IOException("Stuck: no progress for 30 s (BL input " + blNext + ", EL input " + elNext
                            + ", composed " + composed + ", encoded " + encoderOutput.frames
                            + ", BL done " + blOutputDone + ", EL done " + elOutputDone + ")");
                }
                if (!bitDepthChecked && encoderOutput.bitDepth > 0) {
                    bitDepthChecked = true;
                    if (encoderOutput.bitDepth != 10) {
                        throw new AttemptFailed("the encoder made " + encoderOutput.bitDepth + "-bit video, not 10-bit", null);
                    }
                }
                if (checkState == 0 && composedPlanes != null && encoderOutput.firstFrame != null) {
                    if (encoderOutput.firstFrameTimeUs != composedPlanesTimeUs) {
                        checkState = 1;
                        checkResult = "not done (the first encoded frame is not the first composed one)";
                    } else {
                        try {
                            checkResult = checkEncodedPicture(composer, blInfo, encoderOutput, composedPlanes);
                            checkState = 1;
                        } catch (AttemptFailed failed) {
                            throw failed;
                        } catch (Exception e) {
                            if (cancelled) {
                                throw e;
                            }
                            checkState = 2;
                            checkResult = "postponed (" + describe(e) + ")";
                        }
                    }
                    if (verbose) {
                        line("Check of the encoded picture (frame 0 decoded again): " + checkResult);
                    }
                    activity.set(System.nanoTime());
                }

                // Feed the decoders
                if (!blInputDone) {
                    final int index = blDecoder.dequeueInputBuffer(blIndex >= 0 ? 0 : TIMEOUT_US / 5);
                    if (index >= 0) {
                        if (blNext < frames.size()) {
                            final Frame frame = frames.get(blNext++);
                            final ByteBuffer buffer = blDecoder.getInputBuffer(index);
                            buffer.clear();
                            readFully(blChannel, frame.blOffset, buffer, frame.blSize);
                            blDecoder.queueInputBuffer(index, 0, frame.blSize, frame.timeUs,
                                    frame.keyFrame ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                        } else {
                            blDecoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            blInputDone = true;
                        }
                    }
                }
                if (!elInputDone) {
                    while (elNext < frames.size() && frames.get(elNext).elSize == 0) {
                        elNext++;
                    }
                    final int index = elDecoder.dequeueInputBuffer(0);
                    if (index >= 0) {
                        if (elNext < frames.size()) {
                            final Frame frame = frames.get(elNext++);
                            final ByteBuffer buffer = elDecoder.getInputBuffer(index);
                            buffer.clear();
                            readFully(elChannel, frame.elOffset, buffer, frame.elSize);
                            elDecoder.queueInputBuffer(index, 0, frame.elSize, frame.timeUs,
                                    frame.keyFrame ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                        } else {
                            elDecoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            elInputDone = true;
                        }
                    }
                }

                // Decoder outputs
                if (blIndex < 0 && !blOutputDone) {
                    final int index = blDecoder.dequeueOutputBuffer(info, TIMEOUT_US / 5);
                    if (index >= 0) {
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            blOutputDone = true;
                            blDecoder.releaseOutputBuffer(index, false);
                        } else {
                            blIndex = index;
                            blTime = info.presentationTimeUs;
                        }
                        activity.set(System.nanoTime());
                    } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        blOutputFormat = describeOutputFormat(blDecoder.getOutputFormat());
                    }
                }
                if (elIndex < 0 && !elOutputDone) {
                    final int index = elDecoder.dequeueOutputBuffer(info, TIMEOUT_US / 5);
                    if (index >= 0) {
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            elOutputDone = true;
                            elDecoder.releaseOutputBuffer(index, false);
                        } else {
                            elIndex = index;
                            elTime = info.presentationTimeUs;
                        }
                        activity.set(System.nanoTime());
                    } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        elOutputFormat = describeOutputFormat(elDecoder.getOutputFormat());
                    }
                }

                if (blIndex >= 0 && elIndex >= 0) {
                    if (blTime != elTime) {
                        // A frame only one decoder produced: drop the earlier one
                        mismatches++;
                        if (blTime < elTime) {
                            blDecoder.releaseOutputBuffer(blIndex, false);
                            blIndex = -1;
                        } else {
                            elDecoder.releaseOutputBuffer(elIndex, false);
                            elIndex = -1;
                        }
                        continue;
                    }
                    // A place in the encoder for the picture
                    final long waitStart = System.nanoTime();
                    int encoderIndex = -1;
                    Image image = null;
                    if (path == InputPath.BUFFER_P010) {
                        encoderIndex = codec.dequeueInputBuffer(TIMEOUT_US);
                        if (encoderIndex < 0) {
                            waitEncoderNs += System.nanoTime() - waitStart;
                            continue;
                        }
                    } else if (path == InputPath.IMAGE_WRITER_P010) {
                        if (queuedImages - releasedImages.get() >= MAX_IMAGES && queuedImages - encoderOutput.frames > 1) {
                            Thread.sleep(1);
                            waitEncoderNs += System.nanoTime() - waitStart;
                            continue;
                        }
                        image = imageWriter.dequeueInputImage();
                    }
                    waitEncoderNs += System.nanoTime() - waitStart;
                    try {
                        final long latchStart = System.nanoTime();
                        blDecoder.releaseOutputBuffer(blIndex, true);
                        elDecoder.releaseOutputBuffer(elIndex, true);
                        blIndex = -1;
                        elIndex = -1;
                        if (!composer.awaitFrames(5000)) {
                            throw new IOException("The decoded frames did not reach the GPU");
                        }
                        latchNs += System.nanoTime() - latchStart;
                        final Frame frame = byTime.get(blTime);
                        FelComposerParams params = frame != null && frame.params != null ? frame.params : frames.get(0).params;
                        if (!withResidual) {
                            FelComposerParams copy = withoutResidual.get(params);
                            if (copy == null) {
                                copy = params.withoutResidual();
                                withoutResidual.put(params, copy);
                            }
                            params = copy;
                        }
                        if (composed == 0) {
                            final String calibration = composer.calibrate();
                            if (verbose && !calibrationReported) {
                                line("YUV calibration (frame 0): " + calibration);
                                line("Geometry: " + composer.describeGeometry());
                            }
                        }
                        if (verbose && !calibrationReported && Arrays.binarySearch(PROBE_FRAMES, composed) >= 0) {
                            if (composed == PROBE_FRAMES[PROBE_FRAMES.length - 1]) {
                                line("YUV calibration (frame " + composed + "): " + composer.calibrate());
                            }
                            line("Check (frame " + composed + "): " + composer.probe(params));
                        }

                        if (path == InputPath.BUFFER_P010) {
                            final EncoderInput sink = new EncoderInput(codec, encoderIndex, width, height,
                                    attempt.colorFormat == COLOR_FORMAT_QCOM_P010_VENUS);
                            composer.compose(params, sink, composeTimes);
                            inputPath = sink.path;
                            codec.queueInputBuffer(encoderIndex, 0, sink.size, blTime, 0);
                        } else if (path == InputPath.IMAGE_WRITER_P010) {
                            final ImageInput sink = new ImageInput(image, width, height);
                            composer.compose(params, sink, composeTimes);
                            inputPath = sink.path;
                            image.setTimestamp(blTime * 1000);
                            if (Build.VERSION.SDK_INT >= 33) {
                                try {
                                    image.setDataSpace(DataSpace.pack(DataSpace.STANDARD_BT2020, DataSpace.TRANSFER_ST2084,
                                            DataSpace.RANGE_LIMITED));
                                } catch (RuntimeException e) {
                                    // Keep the writer's colour space
                                }
                            }
                            imageWriter.queueInputImage(image);
                            image = null;
                            queuedImages++;
                        } else {
                            composer.compose(params, null, composeTimes);
                        }
                        if (composed == 0) {
                            composedPlanes = composer.readComposedPlanes();
                            composedPlanesTimeUs = blTime;
                        }
                        if (path == InputPath.GL_RGB10) {
                            final long outputStart = System.nanoTime();
                            composer.renderToOutput(blTime * 1000);
                            composeTimes[2] += System.nanoTime() - outputStart;
                        }
                        if (verbose && composed % FEL_EFFECT_FRAMES == 0) {
                            // The same frame without the FEL layer, after the encoder got it (not timed)
                            final long measureStart = System.nanoTime();
                            final FelGlComposer.Planes with = composed == 0 && composedPlanes != null
                                    ? composedPlanes : composer.readComposedPlanes();
                            composer.compose(params.withoutResidual(), null, new long[3]);
                            felEffect.add(with, composer.readComposedPlanes());
                            measureNs += System.nanoTime() - measureStart;
                        }
                    } finally {
                        if (image != null) {
                            image.close();
                        }
                    }
                    composed++;
                    activity.set(System.nanoTime());
                    if (composed % STATUS_FRAMES == 0) {
                        final long now = System.nanoTime();
                        line(String.format(Locale.ROOT, "Progress: frame %d of %d, %.1f fps (%.1f in the last %d), encoded %d; %s",
                                composed, frames.size(), composed / ((now - passStarted) / 1e9),
                                (composed - segmentStartFrame) / ((now - segmentStartNs) / 1e9), composed - segmentStartFrame,
                                encoderOutput.frames, systemStatus()));
                        segmentStartNs = now;
                        segmentStartFrame = composed;
                    }
                    if (composed % 12 == 0) {
                        progress(phase, 100 * composed / frames.size(), String.format(Locale.ROOT, "%d / %d, %.1f fps",
                                composed, frames.size(), composed / ((System.nanoTime() - passStarted) / 1e9)));
                    }
                } else if (blIndex >= 0 && elOutputDone) {
                    mismatches++;
                    blDecoder.releaseOutputBuffer(blIndex, false);
                    blIndex = -1;
                } else if (elIndex >= 0 && blOutputDone) {
                    mismatches++;
                    elDecoder.releaseOutputBuffer(elIndex, false);
                    elIndex = -1;
                }

                if (blOutputDone && elOutputDone && blIndex < 0 && elIndex < 0 && !encoderInputDone) {
                    if (path == InputPath.BUFFER_P010) {
                        final int index = codec.dequeueInputBuffer(TIMEOUT_US);
                        if (index >= 0) {
                            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            encoderInputDone = true;
                        }
                    } else {
                        codec.signalEndOfInputStream();
                        encoderInputDone = true;
                    }
                }
                if (encoderInputDone) {
                    encoderOutput.join(10);
                }
            }
            if (encoderOutput.error != null) {
                throw new IOException("Encoder output: " + describe(encoderOutput.error), encoderOutput.error);
            }
            if (encoderOutput.bitDepth > 0 && encoderOutput.bitDepth != 10) {
                throw new AttemptFailed("the encoder made " + encoderOutput.bitDepth + "-bit video, not 10-bit", null);
            }
            final MkvWriter writer = encoderOutput.writer;
            if (writer == null) {
                throw new AttemptFailed("the encoder produced no frames", null);
            }

            if (checkState != 1) {
                // Check postponed (or not done because no frame came in time): the decoders are free now
                releaseCodec(blDecoder);
                blDecoder = null;
                releaseCodec(elDecoder);
                elDecoder = null;
                stage = "check";
                if (composedPlanes != null && encoderOutput.firstFrame != null
                        && encoderOutput.firstFrameTimeUs == composedPlanesTimeUs) {
                    try {
                        checkResult = checkEncodedPicture(composer, blInfo, encoderOutput, composedPlanes);
                    } catch (AttemptFailed failed) {
                        throw failed;
                    } catch (Exception e) {
                        if (cancelled) {
                            throw e;
                        }
                        checkResult = "not possible (" + describe(e) + ")";
                    }
                } else {
                    checkResult = "not possible (first encoded frame missing)";
                }
                if (verbose) {
                    line("Check of the encoded picture (frame 0 decoded again): " + checkResult);
                }
            }

            writer.finish();
            output.publish();
            published = true;
            final double seconds = (System.nanoTime() - passStarted - measureNs) / 1e9;
            final double clipSeconds = frames.size() * frameDurationUs / 1e6;
            final double speed = composed / seconds;
            line(String.format(Locale.ROOT, "%s: %d frames, %.1f MB, %.1f Mbit/s", output.name,
                    writer.getFrameCount(), writer.getDataBytes() / 1e6, writer.getDataBytes() * 8 / clipSeconds / 1e6));
            line(String.format(Locale.ROOT, "Speed: %d frames in %.1f s = %.1f fps, %.2fx real time (the video is %.3f fps)%s",
                    composed, seconds, speed, speed / fps, fps,
                    speed >= fps ? " -> fast enough for playback" : " -> too slow for playback"));
            if (composed > 0) {
                line(String.format(Locale.ROOT, "Per frame: GPU composition %.1f ms, read back %.1f ms, %s %.1f ms,"
                                + " waiting for decoded frames %.1f ms, waiting for the encoder %.1f ms",
                        composeTimes[0] / 1e6 / composed, composeTimes[1] / 1e6 / composed,
                        path == InputPath.GL_RGB10 ? "drawing for the encoder" : "copy to the encoder",
                        composeTimes[2] / 1e6 / composed, latchNs / 1e6 / composed, waitEncoderNs / 1e6 / composed));
            }
            if (verbose && felEffect.frames > 0) {
                line(felEffect.describe());
            }
            if (verbose) {
                calibrationReported = true;
                line("Encoder input: " + inputPath + "; frames dropped (BL/EL mismatch): " + mismatches
                        + "; frames without RPU: " + encoderOutput.withoutRpu);
                line("Encoder output: " + (encoderOutput.outputFormat != null ? encoderOutput.outputFormat : "format not reported")
                        + (encoderOutput.bitDepth > 0 ? ", " + encoderOutput.bitDepth + "-bit" : ""));
                if (blOutputFormat != null) {
                    line("BL decoder output: " + blOutputFormat);
                }
                if (elOutputFormat != null) {
                    line("EL decoder output: " + elOutputFormat);
                }
                if (decoderNotes.length() > 0) {
                    line("Decoders: " + decoderNotes.substring(2));
                }
            } else if (mismatches > 0) {
                line("Frames dropped (BL/EL mismatch): " + mismatches);
            }
            return output.uri;
        } catch (AttemptFailed failed) {
            throw failed;
        } catch (Exception e) {
            if (cancelled) {
                throw e;
            }
            final long encoded = encoderOutput != null ? encoderOutput.frames : 0;
            if (encoded < MIN_FRAMES_FOR_WORKING) {
                final boolean stuck = watchdog != null && watchdog.fired;
                throw new AttemptFailed((stuck ? "the encoder stopped taking pictures (stopped after 40 s; "
                        + describe(e) + ")" : describe(e)) + " [" + stage + ", " + encoded + " frames encoded]", e);
            }
            throw e;
        } finally {
            if (watchdog != null) {
                watchdog.interrupt();
                watchdog.join(5000);
            }
            if (encoderOutput != null) {
                encoderOutput.finish();
            }
            if (!published) {
                output.discard();
            }
            releaseCodec(blDecoder);
            releaseCodec(elDecoder);
            if (imageWriter != null) {
                imageWriter.close();
            }
            if (composer != null) {
                composer.release();
            }
            if (encoder != null) {
                releaseCodec(encoder.codec);
                if (encoder.inputSurface != null) {
                    encoder.inputSurface.release();
                }
            }
            if (writerThread != null) {
                writerThread.quitSafely();
            }
        }
    }

    /**
     * Decodes the first encoded frame onto the composer's check surface and compares it with the
     * composed picture.
     *
     * @throws AttemptFailed if the encoded picture is clearly not the composed one
     * @throws Exception if the check could not be done
     */
    private String checkEncodedPicture(FelGlComposer composer, MediaCodecInfo decoderInfo, EncoderOutput out,
                                       FelGlComposer.Planes expected) throws Exception {
        final byte[] frame = out.firstFrame;
        final byte[] config = out.config;
        final MediaFormat format = MediaFormat.createVideoFormat(MIME_HEVC, videoFormat.width, videoFormat.height);
        if (config != null) {
            format.setByteBuffer("csd-0", ByteBuffer.wrap(config));
        }
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, frame.length + 1024);
        final MediaCodec decoder = configure(decoderInfo.getName(), format, composer.getCheckSurface(), false, new StringBuilder());
        try {
            final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            final long deadline = System.nanoTime() + 5_000_000_000L;
            boolean queued = false;
            boolean endQueued = false;
            while (true) {
                checkCancelled();
                if (System.nanoTime() > deadline) {
                    throw new IOException("no decoded picture after 5 s");
                }
                if (!endQueued) {
                    final int index = decoder.dequeueInputBuffer(TIMEOUT_US);
                    if (index >= 0) {
                        if (!queued) {
                            final ByteBuffer buffer = decoder.getInputBuffer(index);
                            buffer.clear();
                            buffer.put(frame);
                            decoder.queueInputBuffer(index, 0, frame.length, out.firstFrameTimeUs, MediaCodec.BUFFER_FLAG_KEY_FRAME);
                            queued = true;
                        } else {
                            decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            endQueued = true;
                        }
                    }
                }
                final int index = decoder.dequeueOutputBuffer(info, TIMEOUT_US);
                if (index >= 0) {
                    decoder.releaseOutputBuffer(index, true);
                    break;
                }
            }
            if (!composer.awaitCheckFrame(3000)) {
                throw new IOException("the decoded picture did not reach the GPU");
            }
        } finally {
            releaseCodec(decoder);
        }
        final PlaneComparison comparison = comparePlanes(expected, composer.readCheckPlanes());
        if (comparison.wrong) {
            throw new AttemptFailed("the encoded picture is not the composed one: " + comparison.text, null);
        }
        return comparison.text;
    }

    static final class PlaneComparison {
        boolean wrong;
        String text;
        double meanLuma;
        double meanChroma;
        /** Best match of the encoded colours with the composed ones moved by (shiftX, shiftY) chroma samples. */
        int shiftX;
        int shiftY;
    }

    /**
     * Compares a decoded picture with the composed one on the whole chroma grid, and looks for
     * colours moved against the picture (a wrong chroma plane offset or stride).
     */
    static PlaneComparison comparePlanes(FelGlComposer.Planes expected, FelGlComposer.Planes actual) {
        final int w = expected.width;
        final int h = expected.height;
        final int n = w * h;
        long sumLuma = 0;
        long sumChroma = 0;
        long sumBottom = 0;
        int maxLuma = 0;
        int maxChroma = 0;
        final int bottomRows = Math.min(16, h);
        for (int i = 0; i < n; i++) {
            final int luma = Math.abs(actual.y[i] - expected.y[i]);
            final int cb = Math.abs(actual.cb[i] - expected.cb[i]);
            final int cr = Math.abs(actual.cr[i] - expected.cr[i]);
            sumLuma += luma;
            sumChroma += cb + cr;
            if (i >= (h - bottomRows) * w) {
                sumBottom += cb + cr;
            }
            maxLuma = Math.max(maxLuma, luma);
            maxChroma = Math.max(maxChroma, Math.max(cb, cr));
        }
        final PlaneComparison result = new PlaneComparison();
        result.meanLuma = (double) sumLuma / n;
        result.meanChroma = sumChroma / (2.0 * n);
        final double meanBottom = sumBottom / (2.0 * bottomRows * w);

        // Colour error with the composed chroma moved by (dx, dy), on the same interior points
        final int marginX = 8;
        final int marginY = 24;
        double errorAtZero = 0;
        double bestError = 0;
        if (w > 2 * marginX + 1 && h > 2 * marginY + 1) {
            errorAtZero = chromaError(expected, actual, 0, 0, marginX, marginY);
            bestError = errorAtZero;
            for (int dy = -marginY; dy <= marginY; dy++) {
                final double error = dy == 0 ? errorAtZero : chromaError(expected, actual, 0, dy, marginX, marginY);
                if (error < bestError) {
                    bestError = error;
                    result.shiftX = 0;
                    result.shiftY = dy;
                }
            }
            for (int dx = -marginX; dx <= marginX; dx++) {
                if (dx == 0) {
                    continue;
                }
                final double error = chromaError(expected, actual, dx, 0, marginX, marginY);
                if (error < bestError) {
                    bestError = error;
                    result.shiftX = dx;
                    result.shiftY = 0;
                }
            }
        }
        final boolean moved = (result.shiftX != 0 || result.shiftY != 0) && errorAtZero > 0.75 && bestError < 0.7 * errorAtZero;
        result.wrong = moved || result.meanLuma > 8 || result.meanChroma > 8;
        final String verdict;
        if (moved) {
            verdict = "WRONG, the colours are moved " + describeShift(result.shiftX, result.shiftY) + " against the picture";
        } else if (result.wrong) {
            verdict = "WRONG";
        } else if (result.meanLuma <= 3 && result.meanChroma <= 3) {
            verdict = "OK";
        } else {
            verdict = "worse than expected, compare by eye";
        }
        final int centre = (h / 2) * w + w / 2;
        result.text = String.format(Locale.ROOT, "whole picture, average difference luma %.1f (max %d), chroma %.1f (max %d),"
                        + " chroma in the last %d rows %.1f (10-bit codes); colours best matched %s (error %.2f, %.2f in place)"
                        + " -> %s; centre composed Y/Cb/Cr %d/%d/%d, encoded %d/%d/%d",
                result.meanLuma, maxLuma, result.meanChroma, maxChroma, bottomRows * 2, meanBottom,
                result.shiftX == 0 && result.shiftY == 0 ? "in place" : describeShift(result.shiftX, result.shiftY),
                bestError, errorAtZero, verdict,
                expected.y[centre], expected.cb[centre], expected.cr[centre], actual.y[centre], actual.cb[centre], actual.cr[centre]);
        return result;
    }

    /** Mean Cb/Cr difference between actual(x, y) and expected(x + dx, y + dy) on a grid of interior points. */
    private static double chromaError(FelGlComposer.Planes expected, FelGlComposer.Planes actual, int dx, int dy,
                                      int marginX, int marginY) {
        final int w = expected.width;
        final int h = expected.height;
        final int stepX = Math.max(1, (w - 2 * marginX) / 240);
        final int stepY = Math.max(1, (h - 2 * marginY) / 270);
        long sum = 0;
        long count = 0;
        for (int y = marginY; y < h - marginY; y += stepY) {
            for (int x = marginX; x < w - marginX; x += stepX) {
                final int a = y * w + x;
                final int e = (y + dy) * w + x + dx;
                sum += Math.abs(actual.cb[a] - expected.cb[e]) + Math.abs(actual.cr[a] - expected.cr[e]);
                count++;
            }
        }
        return count > 0 ? sum / (2.0 * count) : 0;
    }

    /** Where the encoded colours are, against the composed picture (shift in chroma samples, 2 pixels each). */
    private static String describeShift(int dx, int dy) {
        final StringBuilder sb = new StringBuilder();
        if (dy != 0) {
            sb.append(dy > 0 ? "up" : "down").append(" by ").append(Math.abs(dy) * 2).append(" pixels");
        }
        if (dx != 0) {
            sb.append(sb.length() > 0 ? " and " : "").append(dx > 0 ? "left" : "right").append(" by ")
                    .append(Math.abs(dx) * 2).append(" pixels");
        }
        return sb.toString();
    }

    /**
     * How much the FEL layer changes the picture: the same frames rebuilt with and without it,
     * compared over the whole picture (luma at the chroma positions, in 10-bit codes).
     */
    static final class FelEffect {
        int frames;
        private final long[] samples = new long[2];
        private final long[] sum = new long[2];
        private final int[] max = new int[2];
        private final long[] twoOrMore = new long[2];
        private final long[] eightOrMore = new long[2];

        void add(FelGlComposer.Planes with, FelGlComposer.Planes without) {
            frames++;
            add(0, with.y, without.y);
            add(1, with.cb, without.cb);
            add(1, with.cr, without.cr);
        }

        private void add(int plane, short[] a, short[] b) {
            final int n = Math.min(a.length, b.length);
            long total = 0;
            int largest = max[plane];
            long two = 0;
            long eight = 0;
            for (int i = 0; i < n; i++) {
                final int d = Math.abs(a[i] - b[i]);
                total += d;
                if (d > largest) {
                    largest = d;
                }
                if (d >= 2) {
                    two++;
                    if (d >= 8) {
                        eight++;
                    }
                }
            }
            samples[plane] += n;
            sum[plane] += total;
            max[plane] = largest;
            twoOrMore[plane] += two;
            eightOrMore[plane] += eight;
        }

        double share(long[] counts, int plane) {
            return samples[plane] > 0 ? 100.0 * counts[plane] / samples[plane] : 0;
        }

        String describe() {
            final double two = Math.max(share(twoOrMore, 0), share(twoOrMore, 1));
            final double eight = Math.max(share(eightOrMore, 0), share(eightOrMore, 1));
            final String verdict;
            if (two < 1 && eight < 0.1) {
                verdict = "almost none: the FEL layer of this film changes the picture very little, B looks like A";
            } else if (eight < 1) {
                verdict = "small: some details change a little";
            } else {
                verdict = "clear: the FEL layer changes visible parts of the picture";
            }
            return String.format(Locale.ROOT, "FEL effect (%d whole frames rebuilt with and without the FEL layer): %s; %s -> %s",
                    frames, describe("luma", 0), describe("chroma", 1), verdict);
        }

        private String describe(String name, int plane) {
            return String.format(Locale.ROOT, "%s average %.2f codes, max %d, 2+ codes on %.1f%% of the picture, 8+ on %.2f%%",
                    name, samples[plane] > 0 ? (double) sum[plane] / samples[plane] : 0, max[plane],
                    share(twoOrMore, plane), share(eightOrMore, plane));
        }
    }

    /** Takes the encoder output, with the profile 8.1 RPU of each frame, into the MKV file (own thread). */
    private final class EncoderOutput extends Thread {
        private final Output output;
        private final Map<Long, Frame> byTime;
        private final MediaCodec encoder;
        private volatile boolean stopRequested;
        volatile MkvWriter writer;
        volatile byte[] config;
        volatile boolean done;
        volatile Throwable error;
        volatile long frames;
        volatile long withoutRpu;
        volatile long lastOutputNs = System.nanoTime();
        volatile long firstFrameTimeUs;
        volatile byte[] firstFrame;
        volatile int bitDepth = -1;
        volatile String outputFormat;

        EncoderOutput(Output output, Map<Long, Frame> byTime, MediaCodec encoder) {
            super("FelEncoderOutput");
            this.output = output;
            this.byTime = byTime;
            this.encoder = encoder;
        }

        @Override
        public void run() {
            final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            try {
                while (!done && !stopRequested) {
                    final int index = encoder.dequeueOutputBuffer(info, 10_000);
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        outputFormat = describeEncoderOutputFormat(encoder.getOutputFormat());
                        continue;
                    }
                    if (index < 0) {
                        continue;
                    }
                    final ByteBuffer buffer = encoder.getOutputBuffer(index);
                    final byte[] data = new byte[info.size];
                    if (buffer != null && info.size > 0) {
                        buffer.position(info.offset);
                        buffer.get(data, 0, info.size);
                    }
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        config = data;
                        noteBitDepth(data);
                    } else if (info.size > 0) {
                        if (writer == null) {
                            if (config == null) {
                                noteBitDepth(data);
                            }
                            writer = new MkvWriter(output.channel, track(MkvWriter.buildHvcC(config != null ? config : data)));
                        }
                        if (firstFrame == null) {
                            firstFrameTimeUs = info.presentationTimeUs;
                            firstFrame = data;
                        }
                        final Frame frame = byTime.get(info.presentationTimeUs);
                        final byte[] rpu = frame != null ? frame.rpu81 : null;
                        if (rpu == null) {
                            withoutRpu++;
                        }
                        final byte[] sample = MkvWriter.toLengthPrefixed(data, 0, data.length, rpu);
                        writer.writeFrame(info.presentationTimeUs, (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0,
                                sample, 0, sample.length);
                        frames++;
                    }
                    encoder.releaseOutputBuffer(index, false);
                    lastOutputNs = System.nanoTime();
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        done = true;
                    }
                }
            } catch (Throwable t) {
                if (!stopRequested) {
                    error = t;
                }
            }
        }

        private void noteBitDepth(byte[] annexB) {
            for (byte[] nal : FelAccessUnit.nalUnits(annexB, 0, annexB.length)) {
                if (FelAccessUnit.nalType(nal) == FelAccessUnit.NAL_SPS) {
                    final int[] sps = FelAccessUnit.parseSps(nal);
                    if (sps != null) {
                        bitDepth = sps[3];
                    }
                    return;
                }
            }
        }

        void finish() throws InterruptedException {
            stopRequested = true;
            join(2000);
        }
    }

    /**
     * Stops the encoder when nothing moves for 40 s (or 5 s after a cancel): a blocked
     * ImageWriter or eglSwapBuffers call then returns with an error instead of waiting for ever.
     */
    private final class Watchdog extends Thread {
        private final MediaCodec encoder;
        private final AtomicLong activity;
        private final EncoderOutput encoderOutput;
        volatile boolean fired;

        Watchdog(MediaCodec encoder, AtomicLong activity, EncoderOutput encoderOutput) {
            super("FelWatchdog");
            this.encoder = encoder;
            this.activity = activity;
            this.encoderOutput = encoderOutput;
        }

        @Override
        public void run() {
            long cancelledAt = 0;
            try {
                while (!isInterrupted()) {
                    Thread.sleep(1000);
                    final long now = System.nanoTime();
                    if (cancelled && cancelledAt == 0) {
                        cancelledAt = now;
                    }
                    final long last = Math.max(activity.get(), encoderOutput.lastOutputNs);
                    if (now - last > STUCK_NS + 10_000_000_000L || (cancelledAt != 0 && now - cancelledAt > 5_000_000_000L)) {
                        fired = true;
                        try {
                            encoder.stop();
                        } catch (RuntimeException e) {
                            // The main thread gets the error
                        }
                        return;
                    }
                }
            } catch (InterruptedException e) {
                // Attempt finished
            }
        }
    }

    /** Copies the composed P010 planes into an encoder input buffer. */
    private static final class EncoderInput implements FelGlComposer.PlaneSink {
        private final MediaCodec encoder;
        private final int index;
        private final int width;
        private final int height;
        /** Qualcomm P010 layout (whole buffer queued, rows aligned for the video hardware). */
        private final boolean venus;
        int size;
        String path;

        EncoderInput(MediaCodec encoder, int index, int width, int height, boolean venus) {
            this.encoder = encoder;
            this.index = index;
            this.width = width;
            this.height = height;
            this.venus = venus;
        }

        @Override
        public void write(ByteBuffer y, int yRowBytes, ByteBuffer uv, int uvRowBytes) throws IOException {
            final ByteBuffer raw = encoder.getInputBuffer(index);
            final int capacity = raw != null ? raw.capacity() : width * height * 3;
            Image image;
            try {
                image = encoder.getInputImage(index);
            } catch (RuntimeException e) {
                image = null;
            }
            if (image != null && copyToP010Image(image, y, yRowBytes, uv, uvRowBytes, width, height)) {
                size = capacity;
                path = "Image P010 (row stride " + image.getPlanes()[0].getRowStride() + ")";
                return;
            }
            // ByteBuffer with the layout of the input format
            final ByteBuffer buffer = encoder.getInputBuffer(index);
            final MediaFormat format = encoder.getInputFormat();
            int stride = format.containsKey(MediaFormat.KEY_STRIDE) ? format.getInteger(MediaFormat.KEY_STRIDE) : width * 2;
            if (stride < width * 2) {
                stride *= 2; // stride in samples
            }
            final int reportedSliceHeight = format.containsKey(MediaFormat.KEY_SLICE_HEIGHT)
                    ? format.getInteger(MediaFormat.KEY_SLICE_HEIGHT) : height;
            int sliceHeight = reportedSliceHeight;
            if (venus) {
                // Qualcomm video buffers: luma rows aligned to 32 (the encoder may report the picture height)
                sliceHeight = Math.max(sliceHeight, (height + 31) / 32 * 32);
            }
            if (sliceHeight < height || (long) stride * sliceHeight + (long) stride * height / 2 > buffer.capacity()) {
                sliceHeight = height;
            }
            final int uvOffset = stride * sliceHeight;
            final int total = uvOffset + stride * (height / 2);
            if (total > buffer.capacity()) {
                throw new IOException("Encoder input buffer too small: " + buffer.capacity() + " < " + total);
            }
            buffer.clear();
            copyRows(y, yRowBytes, buffer, stride, height, width * 2);
            final ByteBuffer uvTarget = buffer.duplicate();
            uvTarget.position(uvOffset);
            copyRows(uv, uvRowBytes, uvTarget.slice(), stride, height / 2, width * 2);
            size = venus ? buffer.capacity() : total;
            path = "ByteBuffer P010 (stride " + stride + ", slice height " + sliceHeight
                    + (sliceHeight != reportedSliceHeight ? " (the encoder said " + reportedSliceHeight + ")" : "")
                    + ", buffer " + buffer.capacity() + " bytes, " + size + " queued)";
        }
    }

    /** Copies the composed P010 planes into an image of an ImageWriter on the encoder input surface. */
    private static final class ImageInput implements FelGlComposer.PlaneSink {
        private final Image image;
        private final int width;
        private final int height;
        String path;

        ImageInput(Image image, int width, int height) {
            this.image = image;
            this.width = width;
            this.height = height;
        }

        @Override
        public void write(ByteBuffer y, int yRowBytes, ByteBuffer uv, int uvRowBytes) throws IOException {
            if (image.getWidth() < width || image.getHeight() < height) {
                throw new IOException("Image of " + image.getWidth() + "x" + image.getHeight() + " from the encoder surface");
            }
            if (!copyToP010Image(image, y, yRowBytes, uv, uvRowBytes, width, height)) {
                throw new IOException("Unexpected image layout from the encoder surface: " + describeImage(image));
            }
            path = "ImageWriter P010 (" + describeImage(image) + ")";
        }
    }

    /**
     * Copies P010 planes into a P010 image (planes with pixel strides 2, 4, 4).
     *
     * @return false if the image has another layout (nothing copied)
     */
    static boolean copyToP010Image(Image image, ByteBuffer y, int yRowBytes, ByteBuffer uv, int uvRowBytes,
                                   int width, int height) throws IOException {
        final Image.Plane[] planes = image.getPlanes();
        if (planes.length != 3 || planes[0].getPixelStride() != 2 || planes[1].getPixelStride() != 4
                || planes[2].getPixelStride() != 4) {
            return false;
        }
        copyRows(y, yRowBytes, planes[0].getBuffer(), planes[0].getRowStride(), height, width * 2);
        final ByteBuffer u = planes[1].getBuffer();
        final ByteBuffer v = planes[2].getBuffer();
        final int uStride = planes[1].getRowStride();
        final int vStride = planes[2].getRowStride();
        final int rowBytes = width * 2;
        for (int row = 0; row < height / 2; row++) {
            final int dst = row * uStride;
            final int count = Math.min(rowBytes, u.capacity() - dst);
            if (count != rowBytes && count != rowBytes - 2) {
                throw new IOException("Unexpected chroma plane size " + u.capacity() + " (row " + row + ")");
            }
            final ByteBuffer src = uv.duplicate();
            src.position(row * uvRowBytes);
            src.limit(row * uvRowBytes + count);
            final ByteBuffer target = u.duplicate();
            target.limit(target.capacity());
            target.position(dst);
            target.put(src);
            if (count < rowBytes) {
                // The U buffer ends at the last Cb sample: the last Cr sample goes through V.
                final ByteBuffer last = uv.duplicate();
                last.position(row * uvRowBytes + count);
                last.limit(row * uvRowBytes + rowBytes);
                final ByteBuffer vTarget = v.duplicate();
                vTarget.limit(vTarget.capacity());
                vTarget.position(row * vStride + (width / 2 - 1) * 4);
                vTarget.put(last);
            }
        }
        return true;
    }

    private static String describeImage(Image image) {
        final StringBuilder sb = new StringBuilder("format 0x").append(Integer.toHexString(image.getFormat()))
                .append(' ').append(image.getWidth()).append('x').append(image.getHeight());
        try {
            final Image.Plane[] planes = image.getPlanes();
            sb.append(", ").append(planes.length).append(" planes, pixel/row strides");
            for (Image.Plane plane : planes) {
                sb.append(' ').append(plane.getPixelStride()).append('/').append(plane.getRowStride());
            }
        } catch (RuntimeException e) {
            sb.append(", planes not readable (").append(describe(e)).append(')');
        }
        return sb.toString();
    }

    private static void copyRows(ByteBuffer src, int srcStride, ByteBuffer dst, int dstStride, int rows, int rowBytes) {
        final ByteBuffer s = src.duplicate();
        final ByteBuffer d = dst.duplicate();
        d.limit(d.capacity());
        if (srcStride == dstStride && (long) dstStride * rows <= d.capacity()) {
            s.position(0);
            s.limit(srcStride * rows);
            d.position(0);
            d.put(s);
            return;
        }
        for (int row = 0; row < rows; row++) {
            s.limit(row * srcStride + rowBytes);
            s.position(row * srcStride);
            d.position(row * dstStride);
            d.put(s);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Codecs

    @Nullable
    private static MediaCodecInfo findDecoder(int width, int height) {
        MediaCodecInfo fallback = null;
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (info.isEncoder() || !supportsType(info, MIME_HEVC)) {
                continue;
            }
            final MediaCodecInfo.CodecCapabilities caps;
            try {
                caps = info.getCapabilitiesForType(MIME_HEVC);
            } catch (IllegalArgumentException e) {
                continue;
            }
            final MediaCodecInfo.VideoCapabilities video = caps.getVideoCapabilities();
            if (video == null || !video.isSizeSupported(width, height)) {
                continue;
            }
            if (!supportsProfile(caps, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
                    && !supportsProfile(caps, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10)) {
                continue;
            }
            if (info.isHardwareAccelerated()) {
                return info;
            }
            if (fallback == null) {
                fallback = info;
            }
        }
        return fallback;
    }

    /**
     * Writes every HEVC encoder of the device into the report and returns those that can encode
     * 10-bit video of the given size, hardware first.
     */
    private List<MediaCodecInfo> listEncoders(int width, int height) {
        final List<MediaCodecInfo> hardware = new ArrayList<>();
        final List<MediaCodecInfo> software = new ArrayList<>();
        line("HEVC encoders on this device:");
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.ALL_CODECS).getCodecInfos()) {
            if (!info.isEncoder() || !supportsType(info, MIME_HEVC)) {
                continue;
            }
            final StringBuilder sb = new StringBuilder("  ").append(info.getName());
            if (info.isAlias()) {
                sb.append(" (alias of ").append(info.getCanonicalName()).append(')');
            }
            sb.append(info.isHardwareAccelerated() ? ", hardware" : ", software");
            final MediaCodecInfo.CodecCapabilities caps;
            try {
                caps = info.getCapabilitiesForType(MIME_HEVC);
            } catch (RuntimeException e) {
                line(sb.append(", capabilities not readable (").append(describe(e)).append(')').toString());
                continue;
            }
            final MediaCodecInfo.VideoCapabilities video = caps.getVideoCapabilities();
            final boolean sizeSupported = video != null && video.isSizeSupported(width, height);
            final boolean main10 = supportsProfile(caps, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
                    || supportsProfile(caps, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10)
                    || supportsProfile(caps, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus);
            sb.append(", ").append(width).append('x').append(height).append(sizeSupported ? " yes" : " NO");
            sb.append(", profiles ").append(describeProfiles(caps));
            sb.append(", inputs");
            for (int format : caps.colorFormats) {
                sb.append(' ').append(describeColorFormat(format));
            }
            if (video != null) {
                sb.append(", max ").append(video.getBitrateRange().getUpper() / 1_000_000).append(" Mbit/s");
            }
            if (Build.VERSION.SDK_INT >= 33) {
                sb.append(", HDR editing ").append(caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_HdrEditing)
                        ? "yes" : "no");
            }
            line(sb.toString());
            if (sizeSupported && main10 && !info.isAlias()) {
                (info.isHardwareAccelerated() ? hardware : software).add(info);
            }
        }
        hardware.addAll(software);
        return hardware;
    }

    private static String describeProfiles(MediaCodecInfo.CodecCapabilities caps) {
        final StringBuilder sb = new StringBuilder();
        final List<Integer> seen = new ArrayList<>();
        for (MediaCodecInfo.CodecProfileLevel level : caps.profileLevels) {
            if (seen.contains(level.profile)) {
                continue;
            }
            seen.add(level.profile);
            if (sb.length() > 0) {
                sb.append('/');
            }
            sb.append(profileName(level.profile));
        }
        return sb.length() > 0 ? sb.toString() : "none listed";
    }

    private static String profileName(int profile) {
        switch (profile) {
            case MediaCodecInfo.CodecProfileLevel.HEVCProfileMain:
                return "Main";
            case MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10:
                return "Main10";
            case MediaCodecInfo.CodecProfileLevel.HEVCProfileMainStill:
                return "MainStill";
            case MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10:
                return "Main10HDR10";
            case MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus:
                return "Main10HDR10+";
            default:
                return "0x" + Integer.toHexString(profile);
        }
    }

    static String describeColorFormat(int format) {
        switch (format) {
            case 19:
                return "I420";
            case 21:
                return "NV12";
            case COLOR_FORMAT_P010:
                return "P010";
            case 0x7F420888:
                return "YUVFlexible";
            case 0x7F000789:
                return "Surface";
            case 0x7F36A888:
                return "RGBAFlexible";
            case 0x7F36B888:
                return "RGBFlexible";
            case 0x7F00A000:
                return "ABGR8888";
            case 0x7F00AAA2:
                return "ABGR2101010";
            case 0x7FA30C00:
                return "QC-NV21";
            case 0x7FA30C04:
                return "QC-NV12";
            case 0x7FA30C06:
                return "QC-NV12-UBWC";
            case 0x7FA30C07:
                return "QC-RGBA8888";
            case 0x7FA30C08:
                return "QC-RGBA8888-UBWC";
            case 0x7FA30C09:
                return "QC-TP10-UBWC";
            case COLOR_FORMAT_QCOM_P010_VENUS:
                return "QC-P010";
            case -1:
                return "not given";
            default:
                return "0x" + Integer.toHexString(format);
        }
    }

    private static boolean listsColorFormat(MediaCodecInfo info, int colorFormat) {
        try {
            for (int format : info.getCapabilitiesForType(MIME_HEVC).colorFormats) {
                if (format == colorFormat) {
                    return true;
                }
            }
        } catch (RuntimeException e) {
            // not listed
        }
        return false;
    }

    private static boolean supportsType(MediaCodecInfo info, String mime) {
        for (String type : info.getSupportedTypes()) {
            if (type.equalsIgnoreCase(mime)) {
                return true;
            }
        }
        return false;
    }

    private static boolean supportsProfile(MediaCodecInfo.CodecCapabilities caps, int profile) {
        for (MediaCodecInfo.CodecProfileLevel level : caps.profileLevels) {
            if (level.profile == profile) {
                return true;
            }
        }
        return false;
    }

    private void describeEncoder(MediaCodecInfo info, int width, int height) {
        final MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(MIME_HEVC);
        final MediaCodecInfo.VideoCapabilities video = caps.getVideoCapabilities();
        String achievable = "unknown";
        try {
            final android.util.Range<Double> range = video.getAchievableFrameRatesFor(width, height);
            if (range != null) {
                achievable = String.format(Locale.ROOT, "%.0f-%.0f", range.getLower(), range.getUpper());
            }
        } catch (IllegalArgumentException e) {
            achievable = "n/a";
        }
        String supported = "?";
        try {
            supported = String.format(Locale.ROOT, "%.0f", video.getSupportedFrameRatesFor(width, height).getUpper());
        } catch (IllegalArgumentException e) {
            // keep "?"
        }
        line("Encoder: " + info.getName() + (info.isHardwareAccelerated() ? " (hardware)" : " (software)")
                + ", max " + video.getBitrateRange().getUpper() / 1_000_000 + " Mbit/s, " + width + "x" + height
                + " up to " + supported + " fps (measured by the maker: " + achievable + " fps)"
                + ", HDR10 profile " + (supportsProfile(caps, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10) ? "yes" : "no"));
    }

    /** Configures and starts a codec, asking first for maximum speed (falls back to the plain settings). */
    private static MediaCodec configure(String name, MediaFormat format, @Nullable Surface surface, boolean encoder,
                                        StringBuilder notes) throws IOException {
        final MediaFormat fast = new MediaFormat(format);
        fast.setInteger(MediaFormat.KEY_PRIORITY, 1);
        fast.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE);
        MediaCodec codec = MediaCodec.createByCodecName(name);
        try {
            codec.configure(fast, surface, null, encoder ? MediaCodec.CONFIGURE_FLAG_ENCODE : 0);
            codec.start();
            return codec;
        } catch (RuntimeException e) {
            codec.release();
            notes.append(", ").append(name).append(" without the speed hint (").append(describe(e)).append(')');
        }
        codec = MediaCodec.createByCodecName(name);
        try {
            codec.configure(format, surface, null, encoder ? MediaCodec.CONFIGURE_FLAG_ENCODE : 0);
            codec.start();
            return codec;
        } catch (RuntimeException e) {
            codec.release();
            throw new IOException("Cannot start " + name + ": " + describe(e), e);
        }
    }

    private static final class EncoderSetup {
        final MediaCodec codec;
        @Nullable final Surface inputSurface;

        EncoderSetup(MediaCodec codec, @Nullable Surface inputSurface) {
            this.codec = codec;
            this.inputSurface = inputSurface;
        }
    }

    /** Configures and starts an encoder, with an input surface if asked. */
    private static EncoderSetup startEncoder(String name, MediaFormat format, boolean surfaceInput) throws IOException {
        final MediaCodec codec = MediaCodec.createByCodecName(name);
        Surface surface = null;
        String step = "configure";
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            if (surfaceInput) {
                step = "createInputSurface";
                surface = codec.createInputSurface();
            }
            step = "start";
            codec.start();
            return new EncoderSetup(codec, surface);
        } catch (RuntimeException e) {
            if (surface != null) {
                surface.release();
            }
            codec.release();
            throw new IOException(step + ": " + describe(e), e);
        }
    }

    /**
     * HEVC level for the encoder: 5.1 High tier (4K up to 60 fps, 160 Mbit/s, as UHD Blu-ray) if the
     * encoder goes that far for the profile, else the highest it lists.
     */
    private static int chooseLevel(MediaCodecInfo.CodecCapabilities caps, int profile) {
        int max = 0;
        for (MediaCodecInfo.CodecProfileLevel level : caps.profileLevels) {
            if (level.profile == profile) {
                max = Math.max(max, level.level);
            }
        }
        return max >= MediaCodecInfo.CodecProfileLevel.HEVCHighTierLevel51
                ? MediaCodecInfo.CodecProfileLevel.HEVCHighTierLevel51 : max;
    }

    /** "5.1 High" for HEVCHighTierLevel51 (the constants are powers of two: Main/High for each level). */
    static String levelName(int level) {
        final String[] levels = {"1", "2", "2.1", "3", "3.1", "4", "4.1", "5", "5.1", "5.2", "6", "6.1", "6.2"};
        final int bit = Integer.numberOfTrailingZeros(level);
        if (Integer.bitCount(level) != 1 || bit / 2 >= levels.length) {
            return "0x" + Integer.toHexString(level);
        }
        return levels[bit / 2] + (bit % 2 == 0 ? " Main" : " High");
    }

    private static void releaseCodec(@Nullable MediaCodec codec) {
        if (codec == null) {
            return;
        }
        try {
            codec.stop();
        } catch (RuntimeException e) {
            // Already stopped or failed
        }
        codec.release();
    }

    private static String describeOutputFormat(MediaFormat format) {
        final StringBuilder sb = new StringBuilder();
        sb.append(format.getInteger(MediaFormat.KEY_WIDTH, -1)).append('x').append(format.getInteger(MediaFormat.KEY_HEIGHT, -1));
        if (format.containsKey("crop-right")) {
            sb.append(" crop ").append(format.getInteger("crop-left", 0)).append(',').append(format.getInteger("crop-top", 0))
                    .append('-').append(format.getInteger("crop-right", 0)).append(',').append(format.getInteger("crop-bottom", 0));
        }
        if (format.containsKey(MediaFormat.KEY_COLOR_FORMAT)) {
            sb.append(" color format ").append(format.getInteger(MediaFormat.KEY_COLOR_FORMAT));
        }
        return sb.toString();
    }

    private static String describeEncoderOutputFormat(MediaFormat format) {
        final StringBuilder sb = new StringBuilder();
        sb.append(format.getInteger(MediaFormat.KEY_WIDTH, -1)).append('x').append(format.getInteger(MediaFormat.KEY_HEIGHT, -1));
        if (format.containsKey(MediaFormat.KEY_PROFILE)) {
            sb.append(", profile ").append(profileName(format.getInteger(MediaFormat.KEY_PROFILE)));
        }
        final int standard = format.getInteger(MediaFormat.KEY_COLOR_STANDARD, 0);
        final int transfer = format.getInteger(MediaFormat.KEY_COLOR_TRANSFER, 0);
        final int range = format.getInteger(MediaFormat.KEY_COLOR_RANGE, 0);
        sb.append(", colour ")
                .append(standard == MediaFormat.COLOR_STANDARD_BT2020 ? "BT.2020"
                        : standard == MediaFormat.COLOR_STANDARD_BT709 ? "BT.709" : "standard " + standard)
                .append('/')
                .append(transfer == MediaFormat.COLOR_TRANSFER_ST2084 ? "PQ"
                        : transfer == MediaFormat.COLOR_TRANSFER_HLG ? "HLG"
                        : transfer == MediaFormat.COLOR_TRANSFER_SDR_VIDEO ? "SDR" : "transfer " + transfer)
                .append('/')
                .append(range == MediaFormat.COLOR_RANGE_LIMITED ? "limited"
                        : range == MediaFormat.COLOR_RANGE_FULL ? "full" : "range " + range);
        return sb.toString();
    }

    private static byte[] concat(List<byte[]> parts) {
        int length = 0;
        for (byte[] part : parts) {
            length += part.length;
        }
        final byte[] out = new byte[length];
        int at = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, out, at, part.length);
            at += part.length;
        }
        return out;
    }

    // ---------------------------------------------------------------------------------------------
    // Output files (Movies/DV Player)

    private final class Output {
        final String name;
        final Uri uri;
        final FileChannel channel;
        private final ParcelFileDescriptor descriptor;

        Output(String label) throws IOException {
            String base = options.sourceName.replaceAll("\\.[A-Za-z0-9]{2,4}$", "").replaceAll("[^A-Za-z0-9 ._-]", "_");
            if (base.length() > 40) {
                base = base.substring(0, 40);
            }
            name = "FEL test " + label + " - " + base + " " + new SimpleDateFormat("HHmmss", Locale.ROOT).format(new Date()) + ".mkv";
            final ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            values.put(MediaStore.MediaColumns.MIME_TYPE, "video/x-matroska");
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/DV Player");
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            final ContentResolver resolver = context.getContentResolver();
            uri = resolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
            if (uri == null) {
                throw new IOException("Cannot create " + name + " in Movies/DV Player");
            }
            descriptor = resolver.openFileDescriptor(uri, "rw");
            if (descriptor == null) {
                resolver.delete(uri, null, null);
                throw new IOException("Cannot open " + name);
            }
            channel = new ParcelFileDescriptor.AutoCloseOutputStream(descriptor).getChannel();
        }

        void publish() throws IOException {
            channel.close();
            final ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            context.getContentResolver().update(uri, values, null, null);
        }

        void discard() {
            try {
                channel.close();
            } catch (IOException e) {
                // ignore
            }
            try {
                context.getContentResolver().delete(uri, null, null);
            } catch (RuntimeException e) {
                // ignore
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers

    private void checkFreeSpace() throws IOException {
        final long free = new StatFs(cacheDir.getPath()).getAvailableBytes();
        // Temporary copy (~100 Mbit/s) + A + B (+ C) at ~120 Mbit/s each
        final long needed = options.durationUs / 1_000_000 * (options.withoutResidualFile ? 60 : 45) * 1_000_000L;
        line(String.format(Locale.ROOT, "Free space: %.1f GB (about %.1f GB needed)", free / 1e9, needed / 1e9));
        if (free < needed) {
            throw new IOException("Not enough free space");
        }
    }

    void closeTemp() {
        try {
            if (blChannel != null) {
                blChannel.close();
            }
            if (elChannel != null) {
                elChannel.close();
            }
        } catch (IOException e) {
            // ignore
        }
        if (blTemp != null) {
            //noinspection ResultOfMethodCallIgnored
            blTemp.delete();
        }
        if (elTemp != null) {
            //noinspection ResultOfMethodCallIgnored
            elTemp.delete();
        }
    }

    private void checkCancelled() throws IOException {
        if (cancelled) {
            throw new IOException("Cancelled");
        }
    }

    private void progress(int phase, int percent, String detail) {
        listener.onProgress(phase, percent, detail);
    }

    private void line(String text) {
        synchronized (report) {
            report.append(text).append('\n');
            final ReportListener listener = reportListener;
            if (listener != null) {
                // Under the lock, so that the copies arrive in order
                listener.onReport(report.toString());
            }
        }
    }

    /** Memory and temperature of the device, for the progress lines of the report. */
    String systemStatus() {
        final StringBuilder sb = new StringBuilder();
        final long rssKb = readRssKb();
        if (rssKb > 0) {
            sb.append("app memory ").append(rssKb / 1024).append(" MB");
        }
        final Runtime runtime = Runtime.getRuntime();
        sb.append(sb.length() > 0 ? ", " : "").append("Java ").append((runtime.totalMemory() - runtime.freeMemory()) >> 20)
                .append(" of ").append(runtime.maxMemory() >> 20).append(" MB");
        if (context != null) {
            try {
                final android.app.ActivityManager manager = context.getSystemService(android.app.ActivityManager.class);
                if (manager != null) {
                    final android.app.ActivityManager.MemoryInfo memory = new android.app.ActivityManager.MemoryInfo();
                    manager.getMemoryInfo(memory);
                    sb.append(String.format(Locale.ROOT, ", device free %.1f of %.1f GB%s", memory.availMem / 1e9,
                            memory.totalMem / 1e9, memory.lowMemory ? " (LOW)" : ""));
                }
                if (Build.VERSION.SDK_INT >= 29) {
                    final android.os.PowerManager power = context.getSystemService(android.os.PowerManager.class);
                    if (power != null) {
                        sb.append(", temperature: ").append(thermalStatusName(power.getCurrentThermalStatus()));
                        if (Build.VERSION.SDK_INT >= 30) {
                            final float headroom = power.getThermalHeadroom(0);
                            if (!Float.isNaN(headroom)) {
                                sb.append(String.format(Locale.ROOT, " (%.0f%% of the slow-down limit)", headroom * 100));
                            }
                        }
                    }
                }
            } catch (RuntimeException e) {
                sb.append(", (").append(e.getClass().getSimpleName()).append(")");
            }
        }
        return sb.toString();
    }

    static String thermalStatusName(int status) {
        switch (status) {
            case 0:
                return "normal";
            case 1:
                return "warm (light)";
            case 2:
                return "hot (moderate, may slow down)";
            case 3:
                return "very hot (severe, slowing down)";
            case 4:
                return "critical";
            case 5:
                return "emergency";
            case 6:
                return "about to shut down";
            default:
                return "unknown (" + status + ")";
        }
    }

    private static long readRssKb() {
        try (java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.FileReader("/proc/self/status"))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("VmRSS:")) {
                    return Long.parseLong(line.substring(6).trim().split("\\s+")[0]);
                }
            }
        } catch (IOException | RuntimeException e) {
            // Not available
        }
        return -1;
    }

    /** The report so far (for the screen while running). */
    public String getReport() {
        synchronized (report) {
            return report.toString();
        }
    }

    static String formatTime(long timeUs) {
        final long seconds = Math.max(0, timeUs) / 1_000_000;
        return String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, (seconds / 60) % 60, seconds % 60);
    }

    private static String describe(Throwable t) {
        final String message = t.getMessage();
        String text = t.getClass().getSimpleName() + (message != null ? ": " + message : "");
        if (t instanceof MediaCodec.CodecException) {
            final MediaCodec.CodecException e = (MediaCodec.CodecException) t;
            text += " (error 0x" + Integer.toHexString(e.getErrorCode()) + ", " + e.getDiagnosticInfo() + ")";
        }
        return text;
    }
}

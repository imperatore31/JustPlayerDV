package com.brouken.player.dovi;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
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
 * playing would be possible. Everything runs on the calling thread.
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
    private static final int TARGET_BITRATE = 120_000_000;
    private static final long MAX_DURATION_US = 180_000_000L;
    private static final long TIMEOUT_US = 5_000;
    private static final int[] PROBE_FRAMES = {0, 24, 240};

    private final Context context;
    private final File cacheDir;
    @Nullable private final Supplier<DataSource> dataSourceFactory;
    private final Options options;
    private final Listener listener;
    private final StringBuilder report = new StringBuilder();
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

    private Uri encodePass(boolean withResidual, String label) throws Exception {
        final int width = videoFormat.width;
        final int height = videoFormat.height;
        final double fps = 1e6 / frameDurationUs;
        final long passStarted = System.nanoTime();
        final int phase = withResidual ? PHASE_FILE_B : PHASE_FILE_C;
        progress(phase, 0, "");

        final MediaCodecInfo blInfo = findCodec(false, width, height);
        final MediaCodecInfo elInfo = findCodec(false, elSps[0], elSps[1]);
        final MediaCodecInfo encoderInfo = findCodec(true, width, height);
        if (blInfo == null || elInfo == null) {
            throw new IOException("No 10-bit HEVC decoder for " + width + "x" + height);
        }
        if (encoderInfo == null) {
            throw new IOException("No 10-bit HEVC encoder with P010 input for " + width + "x" + height
                    + " on this device: re-encoding is not possible");
        }
        if (withResidual) {
            line("Decoders: " + blInfo.getName() + " (base layer), " + elInfo.getName() + " (enhancement layer)");
            describeEncoder(encoderInfo, width, height);
        }

        FelGlComposer composer = null;
        MediaCodec blDecoder = null;
        MediaCodec elDecoder = null;
        MediaCodec encoder = null;
        final Output output = new Output(label);
        boolean published = false;
        try {
            composer = new FelGlComposer(width, height, elSps[0], elSps[1]);
            if (withResidual) {
                line("GPU: " + composer.getRenderer());
            }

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
            final StringBuilder notes = new StringBuilder();
            blDecoder = configure(blInfo.getName(), blFormat, composer.getBaseLayerSurface(), false, notes);
            elDecoder = configure(elInfo.getName(), elFormat, composer.getEnhancementLayerSurface(), false, notes);

            final MediaFormat encoderFormat = MediaFormat.createVideoFormat(MIME_HEVC, width, height);
            final MediaCodecInfo.CodecCapabilities caps = encoderInfo.getCapabilitiesForType(MIME_HEVC);
            final int bitrate = Math.min(TARGET_BITRATE, caps.getVideoCapabilities().getBitrateRange().getUpper());
            encoderFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT, COLOR_FORMAT_P010);
            encoderFormat.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            if (caps.getEncoderCapabilities().isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)) {
                encoderFormat.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
            }
            encoderFormat.setFloat(MediaFormat.KEY_FRAME_RATE, (float) fps);
            encoderFormat.setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, 1f);
            final byte[] hdrStaticInfo = videoFormat.colorInfo != null ? videoFormat.colorInfo.hdrStaticInfo : null;
            final boolean hdr10Profile = hdrStaticInfo != null
                    && supportsProfile(caps, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10);
            encoderFormat.setInteger(MediaFormat.KEY_PROFILE, hdr10Profile
                    ? MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 : MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10);
            if (hdr10Profile) {
                encoderFormat.setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, ByteBuffer.wrap(hdrStaticInfo));
            }
            encoderFormat.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020);
            encoderFormat.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084);
            encoderFormat.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
            encoder = configure(encoderInfo.getName(), encoderFormat, null, true, notes);
            if (withResidual) {
                line(String.format(Locale.ROOT, "Encoder settings: %.0f Mbit/s VBR, %s, keyframe every second%s",
                        bitrate / 1e6, hdr10Profile ? "Main10 HDR10" : "Main10", notes));
            }

            final Map<Long, Frame> byTime = new HashMap<>();
            for (Frame frame : frames) {
                byTime.put(frame.timeUs, frame);
            }
            final IdentityHashMap<FelComposerParams, FelComposerParams> withoutResidual = new IdentityHashMap<>();
            final EncoderOutput encoderOutput = new EncoderOutput(output, byTime);
            final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            final long[] composeTimes = new long[3];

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
            long waitEncoderNs = 0;
            long latchNs = 0;
            String blOutputFormat = null;
            String elOutputFormat = null;
            String inputPath = null;
            long lastActivity = System.nanoTime();
            long lastOutputs = 0;

            while (!encoderOutput.done) {
                checkCancelled();
                if (encoderOutput.outputs != lastOutputs) {
                    lastOutputs = encoderOutput.outputs;
                    lastActivity = System.nanoTime();
                } else if (System.nanoTime() - lastActivity > 30_000_000_000L) {
                    throw new IOException("Stuck: no progress for 30 s (BL input " + blNext + ", EL input " + elNext
                            + ", composed " + composed + ", encoded " + encoderOutput.outputs
                            + ", BL done " + blOutputDone + ", EL done " + elOutputDone + ")");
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

                encoderOutput.drain(encoder, info, 0);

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
                        lastActivity = System.nanoTime();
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
                        lastActivity = System.nanoTime();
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
                    final long waitStart = System.nanoTime();
                    final int encoderIndex = encoder.dequeueInputBuffer(TIMEOUT_US);
                    waitEncoderNs += System.nanoTime() - waitStart;
                    if (encoderIndex < 0) {
                        continue;
                    }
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
                    if (Arrays.binarySearch(PROBE_FRAMES, composed) >= 0 && withResidual) {
                        if (composed == 0 || composed == PROBE_FRAMES[PROBE_FRAMES.length - 1]) {
                            line("YUV calibration (frame " + composed + "): " + composer.calibrate());
                        }
                        if (composed == 0) {
                            line("Geometry: " + composer.describeGeometry());
                        }
                        line("Check (frame " + composed + "): " + composer.probe(params));
                    } else if (composed == 0) {
                        composer.calibrate();
                    }
                    final EncoderInput sink = new EncoderInput(encoder, encoderIndex, width, height);
                    composer.compose(params, sink, composeTimes);
                    inputPath = sink.path;
                    encoder.queueInputBuffer(encoderIndex, 0, sink.size, blTime, 0);
                    composed++;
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
                    final int index = encoder.dequeueInputBuffer(TIMEOUT_US);
                    if (index >= 0) {
                        encoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        encoderInputDone = true;
                    }
                }
                if (encoderInputDone) {
                    encoderOutput.drain(encoder, info, TIMEOUT_US);
                }
            }

            final MkvWriter writer = encoderOutput.writer;
            if (writer == null) {
                throw new IOException("The encoder produced no frames");
            }
            writer.finish();
            output.publish();
            published = true;
            final double seconds = (System.nanoTime() - passStarted) / 1e9;
            final double clipSeconds = frames.size() * frameDurationUs / 1e6;
            final double speed = composed / seconds;
            line(String.format(Locale.ROOT, "%s: %d frames, %.1f MB, %.1f Mbit/s", output.name,
                    writer.getFrameCount(), writer.getDataBytes() / 1e6, writer.getDataBytes() * 8 / clipSeconds / 1e6));
            line(String.format(Locale.ROOT, "Speed: %d frames in %.1f s = %.1f fps, %.2fx real time (the video is %.3f fps)%s",
                    composed, seconds, speed, speed / fps, fps,
                    speed >= fps ? " -> fast enough for playback" : " -> too slow for playback"));
            if (composed > 0) {
                line(String.format(Locale.ROOT, "Per frame: GPU composition %.1f ms, read back %.1f ms, copy to the encoder %.1f ms,"
                                + " waiting for decoded frames %.1f ms, waiting for the encoder %.1f ms",
                        composeTimes[0] / 1e6 / composed, composeTimes[1] / 1e6 / composed, composeTimes[2] / 1e6 / composed,
                        latchNs / 1e6 / composed, waitEncoderNs / 1e6 / composed));
            }
            if (withResidual) {
                line("Encoder input: " + inputPath + "; frames dropped (BL/EL mismatch): " + mismatches
                        + "; frames without RPU: " + encoderOutput.withoutRpu);
                if (blOutputFormat != null) {
                    line("BL decoder output: " + blOutputFormat);
                }
                if (elOutputFormat != null) {
                    line("EL decoder output: " + elOutputFormat);
                }
            } else if (mismatches > 0) {
                line("Frames dropped (BL/EL mismatch): " + mismatches);
            }
            return output.uri;
        } finally {
            if (!published) {
                output.discard();
            }
            releaseCodec(blDecoder);
            releaseCodec(elDecoder);
            releaseCodec(encoder);
            if (composer != null) {
                composer.release();
            }
        }
    }

    /** Writes the encoder output, with the profile 8.1 RPU of each frame, into the MKV file. */
    private final class EncoderOutput {
        final Output output;
        final Map<Long, Frame> byTime;
        MkvWriter writer;
        byte[] config;
        boolean done;
        long withoutRpu;
        long outputs;

        EncoderOutput(Output output, Map<Long, Frame> byTime) {
            this.output = output;
            this.byTime = byTime;
        }

        void drain(MediaCodec encoder, MediaCodec.BufferInfo info, long timeoutUs) throws IOException {
            while (!done) {
                final int index = encoder.dequeueOutputBuffer(info, timeoutUs);
                if (index < 0) {
                    return;
                }
                final ByteBuffer buffer = encoder.getOutputBuffer(index);
                final byte[] data = new byte[info.size];
                if (buffer != null && info.size > 0) {
                    buffer.position(info.offset);
                    buffer.get(data, 0, info.size);
                }
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    config = data;
                } else if (info.size > 0) {
                    if (writer == null) {
                        writer = new MkvWriter(output.channel, track(MkvWriter.buildHvcC(config != null ? config : data)));
                    }
                    final Frame frame = byTime.get(info.presentationTimeUs);
                    final byte[] rpu = frame != null ? frame.rpu81 : null;
                    if (rpu == null) {
                        withoutRpu++;
                    }
                    final byte[] sample = MkvWriter.toLengthPrefixed(data, 0, data.length, rpu);
                    writer.writeFrame(info.presentationTimeUs, (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0,
                            sample, 0, sample.length);
                }
                encoder.releaseOutputBuffer(index, false);
                outputs++;
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    done = true;
                }
            }
        }
    }

    /** Copies the composed P010 planes into an encoder input buffer. */
    private static final class EncoderInput implements FelGlComposer.PlaneSink {
        private final MediaCodec encoder;
        private final int index;
        private final int width;
        private final int height;
        int size;
        String path;

        EncoderInput(MediaCodec encoder, int index, int width, int height) {
            this.encoder = encoder;
            this.index = index;
            this.width = width;
            this.height = height;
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
            if (image != null && image.getPlanes().length == 3 && image.getPlanes()[0].getPixelStride() == 2
                    && image.getPlanes()[1].getPixelStride() == 4 && image.getPlanes()[2].getPixelStride() == 4) {
                final Image.Plane[] planes = image.getPlanes();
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
                size = capacity;
                path = "Image P010 (row stride " + planes[0].getRowStride() + ")";
                return;
            }
            // ByteBuffer with the layout of the input format
            final ByteBuffer buffer = encoder.getInputBuffer(index);
            final MediaFormat format = encoder.getInputFormat();
            int stride = format.containsKey(MediaFormat.KEY_STRIDE) ? format.getInteger(MediaFormat.KEY_STRIDE) : width * 2;
            if (stride < width * 2) {
                stride *= 2; // stride in samples
            }
            int sliceHeight = format.containsKey(MediaFormat.KEY_SLICE_HEIGHT) ? format.getInteger(MediaFormat.KEY_SLICE_HEIGHT) : height;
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
            size = total;
            path = "ByteBuffer P010 (stride " + stride + ", slice height " + sliceHeight + ")";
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
    }

    // ---------------------------------------------------------------------------------------------
    // Codecs

    @Nullable
    private static MediaCodecInfo findCodec(boolean encoder, int width, int height) {
        MediaCodecInfo fallback = null;
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (info.isEncoder() != encoder || !supportsType(info, MIME_HEVC)) {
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
            if (encoder) {
                boolean p010 = false;
                for (int format : caps.colorFormats) {
                    p010 |= format == COLOR_FORMAT_P010;
                }
                if (!p010) {
                    continue;
                }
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
        }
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
        return t.getClass().getSimpleName() + (message != null ? ": " + message : "");
    }
}

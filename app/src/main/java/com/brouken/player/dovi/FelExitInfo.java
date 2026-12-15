package com.brouken.player.dovi;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.os.Build;

import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Why the app was closed during a FEL test, as Android recorded it (Android 11+): the reason
 * (crash, low memory, closed by the user...), whether the app was on screen, its memory and, for a
 * crash in native code, the crashing thread and the last warnings of the log.
 */
public final class FelExitInfo {

    private static final int MAX_TRACE_BYTES = 4 << 20;
    private static final int MAX_FRAMES = 16;
    private static final int MAX_LOG_LINES = 12;

    private FelExitInfo() {
    }

    /** Text for the report, or null if Android recorded no closing of the app since sinceMs. */
    @Nullable
    public static String describeExitSince(Context context, long sinceMs) {
        if (Build.VERSION.SDK_INT < 30) {
            return null;
        }
        try {
            final ActivityManager manager = context.getSystemService(ActivityManager.class);
            if (manager == null) {
                return null;
            }
            // Newest first: the first closing after the start of the test is the one that stopped it
            ApplicationExitInfo first = null;
            for (ApplicationExitInfo exit : manager.getHistoricalProcessExitReasons(null, 0, 16)) {
                if (exit.getTimestamp() < sinceMs) {
                    break;
                }
                if (exit.getPid() != android.os.Process.myPid()
                        && context.getPackageName().equals(exit.getProcessName())) {
                    first = exit;
                }
            }
            return first != null ? describe(first) : null;
        } catch (RuntimeException e) {
            return "What Android recorded could not be read: " + e;
        }
    }

    @RequiresApi(30)
    private static String describe(ApplicationExitInfo exit) {
        final StringBuilder sb = new StringBuilder();
        sb.append("Android says: ").append(reasonName(exit.getReason(), exit.getStatus()));
        sb.append(", at ").append(new SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new Date(exit.getTimestamp())));
        sb.append(", the app was ").append(importanceName(exit.getImportance()));
        if (exit.getPss() > 0 || exit.getRss() > 0) {
            sb.append(", memory ").append(exit.getPss() / 1024).append(" MB (RSS ").append(exit.getRss() / 1024).append(" MB)");
        }
        if (exit.getDescription() != null && !exit.getDescription().isEmpty()) {
            sb.append("\n  Details: ").append(exit.getDescription());
        }
        final String trace = readTrace(exit);
        if (trace != null && !trace.isEmpty()) {
            sb.append('\n').append(trace);
        }
        return sb.toString();
    }

    @Nullable
    @RequiresApi(30)
    private static String readTrace(ApplicationExitInfo exit) {
        final boolean nativeCrash = exit.getReason() == ApplicationExitInfo.REASON_CRASH_NATIVE;
        final boolean anr = exit.getReason() == ApplicationExitInfo.REASON_ANR;
        if (!(anr || (nativeCrash && Build.VERSION.SDK_INT >= 31))) {
            return null;
        }
        try (InputStream in = exit.getTraceInputStream()) {
            if (in == null) {
                return null;
            }
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            final byte[] buffer = new byte[64 << 10];
            int read;
            while (out.size() < MAX_TRACE_BYTES && (read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            return nativeCrash ? describeTombstone(out.toByteArray()) : describeAnrTrace(new String(out.toByteArray(), StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            return "  (the crash record could not be read: " + e + ")";
        }
    }

    static String reasonName(int reason, int status) {
        switch (reason) {
            case 1: // REASON_EXIT_SELF
                return "the app closed itself (exit code " + status + ")";
            case 2: // REASON_SIGNALED
                return "the app was killed (signal " + status + ")";
            case 3: // REASON_LOW_MEMORY
                return "closed by Android because the device was low on memory";
            case 4: // REASON_CRASH
                return "crash (error in the app's Java code)";
            case 5: // REASON_CRASH_NATIVE
                return "crash in native code (signal " + status + ")";
            case 6: // REASON_ANR
                return "the app stopped responding (ANR)";
            case 7: // REASON_INITIALIZATION_FAILURE
                return "the app could not start";
            case 8: // REASON_PERMISSION_CHANGE
                return "closed after a permission change";
            case 9: // REASON_EXCESSIVE_RESOURCE_USAGE
                return "closed by Android because it used too much CPU or other resources";
            case 10: // REASON_USER_REQUESTED
                return "closed by the user (swiped away, force stop or similar)";
            case 11: // REASON_USER_STOPPED
                return "closed because the user profile was stopped";
            case 12: // REASON_DEPENDENCY_DIED
                return "closed because a component it depends on stopped";
            case 13: // REASON_OTHER
                return "closed by the system (other reason)";
            case 14: // REASON_FREEZER
                return "closed by the system while frozen in the background";
            case 15: // REASON_PACKAGE_STATE_CHANGE
                return "closed because the app was disabled or changed";
            case 16: // REASON_PACKAGE_UPDATED
                return "closed because the app was updated";
            default:
                return "unknown reason (" + reason + ", status " + status + ")";
        }
    }

    static String importanceName(int importance) {
        if (importance <= 100) {
            return "on screen";
        } else if (importance <= 125) {
            return "running a foreground service";
        } else if (importance <= 200) {
            return "visible";
        } else if (importance <= 230) {
            return "perceptible";
        } else if (importance < 400) {
            return "in the background (importance " + importance + ")";
        } else if (importance < 1000) {
            return "in the background, not visible (importance " + importance + ")";
        }
        return "not running (importance " + importance + ")";
    }

    /** The "main" thread of an ANR trace (text), at most 20 lines. */
    static String describeAnrTrace(String trace) {
        final String[] lines = trace.split("\n");
        int start = 0;
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].startsWith("\"main\"")) {
                start = i;
                break;
            }
        }
        final StringBuilder sb = new StringBuilder("  Main thread:");
        for (int i = start; i < lines.length && i < start + 20; i++) {
            sb.append("\n    ").append(lines[i].trim());
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------------------------------------
    // Native crash record (tombstone, protocol buffer of Android 12+)

    /**
     * The signal, abort message, causes, the backtrace of the crashing thread and the last warnings
     * of the log from a tombstone protocol buffer (field numbers of debuggerd's tombstone.proto).
     */
    static String describeTombstone(byte[] data) {
        final StringBuilder sb = new StringBuilder();
        long tid = -1;
        String signal = null;
        String abort = null;
        final List<String> causes = new ArrayList<>();
        final List<CrashThread> threads = new ArrayList<>();
        final List<String> logs = new ArrayList<>();
        try {
            final Proto tombstone = new Proto(data, 0, data.length);
            while (tombstone.next()) {
                switch (tombstone.field) {
                    case 6: // tid
                        tid = tombstone.varint();
                        break;
                    case 10: // signal_info
                        signal = describeSignal(tombstone.message());
                        break;
                    case 14: // abort_message
                        abort = tombstone.string();
                        break;
                    case 15: { // causes
                        final Proto cause = tombstone.message();
                        while (cause.next()) {
                            if (cause.field == 1) {
                                causes.add(cause.string());
                            } else {
                                cause.skip();
                            }
                        }
                        break;
                    }
                    case 16: { // threads: map entry (1 = tid, 2 = Thread)
                        final Proto entry = tombstone.message();
                        while (entry.next()) {
                            if (entry.field == 2) {
                                threads.add(readThread(entry.message()));
                            } else {
                                entry.skip();
                            }
                        }
                        break;
                    }
                    case 18: // log_buffers
                        readLogBuffer(tombstone.message(), logs);
                        break;
                    default:
                        tombstone.skip();
                }
            }
        } catch (RuntimeException e) {
            sb.append("  (crash record partly unreadable: ").append(e.getMessage()).append(")\n");
        }
        if (signal != null) {
            sb.append("  Signal: ").append(signal).append('\n');
        }
        if (abort != null && !abort.isEmpty()) {
            sb.append("  Abort message: ").append(shorten(abort, 300)).append('\n');
        }
        for (String cause : causes) {
            sb.append("  Cause: ").append(shorten(cause, 300)).append('\n');
        }
        CrashThread crashed = null;
        for (CrashThread thread : threads) {
            if (thread.id == tid) {
                crashed = thread;
            }
        }
        if (crashed == null && !threads.isEmpty() && tid < 0) {
            crashed = threads.get(0);
        }
        if (crashed != null) {
            sb.append("  Thread \"").append(crashed.name).append("\" (").append(crashed.id).append("):\n");
            for (int i = 0; i < crashed.frames.size() && i < MAX_FRAMES; i++) {
                sb.append(String.format(Locale.ROOT, "    #%02d %s\n", i, crashed.frames.get(i)));
            }
        }
        if (!logs.isEmpty()) {
            sb.append("  Last warnings and errors in the log:\n");
            for (int i = Math.max(0, logs.size() - MAX_LOG_LINES); i < logs.size(); i++) {
                sb.append("    ").append(logs.get(i)).append('\n');
            }
        }
        if (sb.length() > 0 && sb.charAt(sb.length() - 1) == '\n') {
            sb.setLength(sb.length() - 1);
        }
        return sb.toString();
    }

    private static final class CrashThread {
        long id;
        String name = "?";
        final List<String> frames = new ArrayList<>();
    }

    private static String describeSignal(Proto signal) {
        String name = null;
        String code = null;
        long number = 0;
        boolean hasFault = false;
        long fault = 0;
        while (signal.next()) {
            switch (signal.field) {
                case 1:
                    number = signal.varint();
                    break;
                case 2:
                    name = signal.string();
                    break;
                case 4:
                    code = signal.string();
                    break;
                case 8:
                    hasFault = signal.varint() != 0;
                    break;
                case 9:
                    fault = signal.varint();
                    break;
                default:
                    signal.skip();
            }
        }
        return (name != null ? name : "signal " + number) + (code != null ? " (" + code + ")" : "")
                + (hasFault ? ", fault address 0x" + Long.toHexString(fault) : "");
    }

    private static CrashThread readThread(Proto proto) {
        final CrashThread thread = new CrashThread();
        while (proto.next()) {
            switch (proto.field) {
                case 1:
                    thread.id = proto.varint();
                    break;
                case 2:
                    thread.name = proto.string();
                    break;
                case 4:
                    thread.frames.add(describeFrame(proto.message()));
                    break;
                default:
                    proto.skip();
            }
        }
        return thread;
    }

    private static String describeFrame(Proto frame) {
        long relPc = 0;
        String function = null;
        long offset = 0;
        String file = null;
        while (frame.next()) {
            switch (frame.field) {
                case 1:
                    relPc = frame.varint();
                    break;
                case 4:
                    function = frame.string();
                    break;
                case 5:
                    offset = frame.varint();
                    break;
                case 6:
                    file = frame.string();
                    break;
                default:
                    frame.skip();
            }
        }
        final String shortFile = file == null ? "?" : file.substring(file.lastIndexOf('/') + 1);
        return shortFile + (function != null && !function.isEmpty() ? " (" + shorten(function, 120) + "+" + offset + ")"
                : " (pc 0x" + Long.toHexString(relPc) + ")");
    }

    private static void readLogBuffer(Proto buffer, List<String> logs) {
        while (buffer.next()) {
            if (buffer.field != 2) {
                buffer.skip();
                continue;
            }
            final Proto message = buffer.message();
            long priority = 0;
            String tag = "";
            String text = "";
            while (message.next()) {
                switch (message.field) {
                    case 4:
                        priority = message.varint();
                        break;
                    case 5:
                        tag = message.string();
                        break;
                    case 6:
                        text = message.string();
                        break;
                    default:
                        message.skip();
                }
            }
            if (priority >= 5) { // warnings, errors and fatal messages
                final char letter = priority == 5 ? 'W' : priority == 6 ? 'E' : 'F';
                logs.add(letter + " " + tag + ": " + shorten(text.trim(), 200));
            }
        }
    }

    private static String shorten(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max) + "...";
    }

    /** Minimal protocol buffer reader: fields of one message. */
    static final class Proto {
        private final byte[] data;
        private int position;
        private final int end;
        int field;
        private int wireType;

        Proto(byte[] data, int start, int end) {
            this.data = data;
            this.position = start;
            this.end = end;
        }

        boolean next() {
            if (position >= end) {
                return false;
            }
            final long key = varintRaw();
            field = (int) (key >>> 3);
            wireType = (int) (key & 7);
            return true;
        }

        long varint() {
            if (wireType != 0) {
                throw new IllegalArgumentException("field " + field + " is not a number");
            }
            return varintRaw();
        }

        String string() {
            final int length = length();
            final String value = new String(data, position, length, StandardCharsets.UTF_8);
            position += length;
            return value;
        }

        Proto message() {
            final int length = length();
            final Proto child = new Proto(data, position, position + length);
            position += length;
            return child;
        }

        void skip() {
            switch (wireType) {
                case 0:
                    varintRaw();
                    break;
                case 1:
                    advance(8);
                    break;
                case 2:
                    advance(length());
                    break;
                case 5:
                    advance(4);
                    break;
                default:
                    throw new IllegalArgumentException("wire type " + wireType);
            }
        }

        private int length() {
            if (wireType != 2) {
                throw new IllegalArgumentException("field " + field + " has no length");
            }
            final long length = varintRaw();
            if (length < 0 || length > end - position) {
                throw new IllegalArgumentException("field " + field + " longer than its message");
            }
            return (int) length;
        }

        private void advance(int count) {
            if (count > end - position) {
                throw new IllegalArgumentException("truncated");
            }
            position += count;
        }

        private long varintRaw() {
            long value = 0;
            for (int shift = 0; shift < 64; shift += 7) {
                if (position >= end) {
                    throw new IllegalArgumentException("truncated");
                }
                final int b = data[position++] & 0xFF;
                value |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) {
                    return value;
                }
            }
            throw new IllegalArgumentException("bad number");
        }
    }
}

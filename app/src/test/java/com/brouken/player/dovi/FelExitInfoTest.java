package com.brouken.player.dovi;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

public class FelExitInfoTest {

    /** Tiny protocol buffer writer for the test records. */
    private static final class Writer {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();

        private void raw(long value) {
            while ((value & ~0x7FL) != 0) {
                out.write((int) ((value & 0x7F) | 0x80));
                value >>>= 7;
            }
            out.write((int) value);
        }

        Writer number(int field, long value) {
            raw((long) field << 3);
            raw(value);
            return this;
        }

        Writer bytes(int field, byte[] value) {
            raw(((long) field << 3) | 2);
            raw(value.length);
            out.write(value, 0, value.length);
            return this;
        }

        Writer string(int field, String value) {
            return bytes(field, value.getBytes(StandardCharsets.UTF_8));
        }

        Writer message(int field, Writer value) {
            return bytes(field, value.out.toByteArray());
        }

        Writer fixed64(int field, long value) {
            raw(((long) field << 3) | 1);
            for (int i = 0; i < 8; i++) {
                out.write((int) (value >>> (8 * i)));
            }
            return this;
        }

        byte[] toBytes() {
            return out.toByteArray();
        }
    }

    private static Writer frame(String file, String function, long offset) {
        return new Writer().number(1, 0x1234).number(2, 0x7000001234L).string(4, function).number(5, offset).string(6, file);
    }

    private static Writer thread(int id, String name, Writer... frames) {
        final Writer thread = new Writer().number(1, id).string(2, name)
                .message(3, new Writer().string(1, "x0").number(2, 0));
        for (Writer frame : frames) {
            thread.message(4, frame);
        }
        return thread;
    }

    private static Writer log(int priority, String tag, String message) {
        return new Writer().string(1, "12-15 16:02:01.123").number(2, 100).number(3, 101).number(4, priority)
                .string(5, tag).string(6, message);
    }

    @Test
    public void tombstoneShowsSignalCrashedThreadAndWarnings() {
        final byte[] record = new Writer()
                .number(1, 1)
                .string(2, "Lenovo/TB-Q706F/fingerprint")
                .number(5, 100)
                .number(6, 101)
                .message(10, new Writer().number(1, 11).string(2, "SIGSEGV").number(3, 1).string(4, "SEGV_MAPERR")
                        .number(8, 1).number(9, 0x10))
                .string(14, "")
                .message(15, new Writer().string(1, "null pointer dereference"))
                .message(16, new Writer().number(1, 100).message(2, thread(100, "main",
                        frame("/system/lib64/libc.so", "__epoll_pwait", 8))))
                .message(16, new Writer().number(1, 101).message(2, thread(101, "FelTest",
                        frame("/vendor/lib64/libOmxVenc.so", "venc_dev::venc_set_param", 120),
                        frame("/system/lib64/libstagefright_omx.so", "", 0))))
                .message(17, new Writer().number(1, 0x1000).number(2, 0x2000).string(7, "/system/lib64/libc.so"))
                .message(18, new Writer().string(1, "main")
                        .message(2, log(4, "FelTest", "info line"))
                        .message(2, log(6, "OMX-VENC", "venc_dev: error in set param"))
                        .message(2, log(5, "MediaCodec", "codec warning")))
                .fixed64(99, 42)
                .toBytes();
        final String text = FelExitInfo.describeTombstone(record);
        assertTrue(text, text.contains("Signal: SIGSEGV (SEGV_MAPERR), fault address 0x10"));
        assertTrue(text, text.contains("Cause: null pointer dereference"));
        assertTrue(text, text.contains("Thread \"FelTest\" (101):"));
        assertTrue(text, text.contains("#00 libOmxVenc.so (venc_dev::venc_set_param+120)"));
        assertTrue(text, text.contains("#01 libstagefright_omx.so (pc 0x1234)"));
        assertFalse(text, text.contains("__epoll_pwait"));
        assertTrue(text, text.contains("E OMX-VENC: venc_dev: error in set param"));
        assertTrue(text, text.contains("W MediaCodec: codec warning"));
        assertFalse(text, text.contains("info line"));
        assertFalse(text, text.contains("Abort message"));
    }

    @Test
    public void truncatedTombstoneKeepsWhatWasRead() {
        final byte[] record = new Writer()
                .number(6, 7)
                .message(10, new Writer().number(1, 6).string(2, "SIGABRT").string(4, "SI_TKILL"))
                .string(14, "Abort message from the codec")
                .message(16, new Writer().number(1, 7).message(2, thread(7, "FelEncoderOutput",
                        frame("/apex/libc.so", "abort", 164))))
                .toBytes();
        final byte[] cut = Arrays.copyOf(record, record.length - 5);
        final String text = FelExitInfo.describeTombstone(cut);
        assertTrue(text, text.contains("Signal: SIGABRT (SI_TKILL)"));
        assertTrue(text, text.contains("Abort message: Abort message from the codec"));
        assertTrue(text, text.contains("partly unreadable"));
        // The full record has the thread too
        final String full = FelExitInfo.describeTombstone(record);
        assertTrue(full, full.contains("Thread \"FelEncoderOutput\" (7):\n    #00 libc.so (abort+164)"));
    }

    @Test
    public void anrTraceShowsTheMainThread() {
        final String trace = "----- pid 100 at 2026-12-15 -----\nCmd line: com.brouken.player\n\n"
                + "\"Signal Catcher\" daemon prio=10 tid=2\n  native: #00 pc 1\n\n"
                + "\"main\" prio=5 tid=1 Blocked\n  at com.brouken.player.FelTestActivity.updateState(FelTestActivity.java:220)\n";
        final String text = FelExitInfo.describeAnrTrace(trace);
        assertTrue(text, text.startsWith("  Main thread:\n    \"main\" prio=5 tid=1 Blocked\n    at com.brouken.player.FelTestActivity.updateState"));
    }

    @Test
    public void names() {
        assertEquals("closed by Android because the device was low on memory", FelExitInfo.reasonName(3, 0));
        assertEquals("crash in native code (signal 11)", FelExitInfo.reasonName(5, 11));
        assertEquals("on screen", FelExitInfo.importanceName(100));
        assertEquals("in the background, not visible (importance 400)", FelExitInfo.importanceName(400));
        assertEquals("hot (moderate, may slow down)", FelTestRunner.thermalStatusName(2));
    }
}

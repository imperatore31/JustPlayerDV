package com.brouken.player.dovi;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class FelTestRunnerNamesTest {

    @Test
    public void levelNames() {
        assertEquals("1 Main", FelTestRunner.levelName(0x1));
        assertEquals("1 High", FelTestRunner.levelName(0x2));
        assertEquals("5 Main", FelTestRunner.levelName(0x4000));
        assertEquals("5.1 Main", FelTestRunner.levelName(0x10000));
        assertEquals("5.1 High", FelTestRunner.levelName(0x20000));
        assertEquals("6.2 High", FelTestRunner.levelName(0x2000000));
        assertEquals("0x3", FelTestRunner.levelName(0x3));
    }

    @Test
    public void colorFormatNames() {
        assertEquals("P010", FelTestRunner.describeColorFormat(54));
        assertEquals("QC-P010", FelTestRunner.describeColorFormat(0x7FA30C0A));
        assertEquals("QC-TP10-UBWC", FelTestRunner.describeColorFormat(0x7FA30C09));
        assertEquals("Surface", FelTestRunner.describeColorFormat(0x7F000789));
        assertEquals("0x7fa30c05", FelTestRunner.describeColorFormat(0x7FA30C05));
    }
}

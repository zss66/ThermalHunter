package com.thermalhunter.core;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class CoreLogicTest {

    @Test
    public void estimateProcPowerDoesNotExplodeAtLightLoad() {
        // Light load: 20% of 1 core out of 30% total tracked CPU at 5000 mW整机功耗
        // Old formula gave 2333 mW; new formula scales cpu budget by totalCpu/200 -> 500 mW
        assertEquals(500L, Analyzer.estimateProcPowerMw(5000L, 20.0, 30.0));
        // Very light load: 2% of 1 core at 2000 mW -> 20 mW
        assertEquals(20L, Analyzer.estimateProcPowerMw(2000L, 2.0, 5.0));
    }

    @Test
    public void estimateProcPowerCapsTotalCpuBudgetAt70PercentUnderHeavyLoad() {
        // Heavy load: 150% out of 300% total CPU at 8000 mW -> 8000 * 0.7 * (150/300) = 2800 mW
        assertEquals(2800L, Analyzer.estimateProcPowerMw(8000L, 150.0, 300.0));
        assertEquals(0L, Analyzer.estimateProcPowerMw(0L, 50.0, 100.0));
        assertEquals(0L, Analyzer.estimateProcPowerMw(5000L, 0.0, 100.0));
    }

    @Test
    public void shellAndBoardThermalZoneClassificationIsDistinct() {
        assertTrue(Analyzer.isShellZone("tz_shell"));
        assertTrue(Analyzer.isShellZone("tz_game_shell"));
        assertTrue(Analyzer.isShellZone("skin:vtskin"));
        assertFalse(Analyzer.isShellZone("ap_ntc"));
        assertFalse(Analyzer.isShellZone("bat_board1_ntc"));

        assertTrue(Analyzer.isBoardZone("ap_ntc"));
        assertTrue(Analyzer.isBoardZone("bat_board1_ntc"));
        assertFalse(Analyzer.isBoardZone("tz_shell"));
        assertFalse(Analyzer.isBoardZone("usbcon_ntc"));
        assertFalse(Analyzer.isSocZone("usbcon_ntc"));
    }
}

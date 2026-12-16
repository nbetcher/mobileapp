package coredevices.pebble.battery

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val T0 = 1_760_000_000L
private const val HOUR = 3600L
private const val HOUR_MS = 3_600_000L

private fun sample(
    hour: Int,
    soc: Double? = 80.0,
    drop: Double? = 1.0,
    chargeMs: Long? = 0,
    dischargeMs: Long? = HOUR_MS,
    voltage: Double? = 3.9,
    tte: Long? = null,
    temp: Double? = null,
    socMin: Double? = null,
) = BatterySample(
    timestampSec = T0 + hour * HOUR,
    utcOffsetSec = null,
    fwVersion = "v4.48.3",
    layoutId = "test",
    socPct = soc,
    socDropPct = drop,
    socMinPct = socMin,
    voltageV = voltage,
    voltageDeltaV = null,
    timeToEmptySec = tte,
    chargeTimeMs = chargeMs,
    dischargeTimeMs = dischargeMs,
    temperatureC = temp,
)

private fun assertClose(expected: Double, actual: Double?) {
    assertTrue(actual != null && abs(expected - actual) < 1e-9, "expected $expected, got $actual")
}

class BatterySummaryTest {
    @Test
    fun emptyInputIsEmptySummary() {
        assertEquals(BatterySummary.Empty, BatterySummary.from(emptyList()))
        assertEquals(0, BatterySummary.Empty.missingHours)
    }

    @Test
    fun dischargeRateFromHourlyDrops() {
        val samples = (0 until 12).map { sample(it, soc = 90.0 - it, drop = 0.5) }
        // 12 x 0.5% over 12 unplugged hours = 12%/day
        assertClose(12.0, BatterySummary.from(samples).dischargeRatePctPerDay)
    }

    @Test
    fun dischargeRateIgnoresPeriodsWithCharging() {
        val discharging = (0 until 8).map { sample(it, drop = 1.0) }
        val charging = (8 until 12).map { sample(it, drop = 0.0, chargeMs = HOUR_MS / 2, dischargeMs = HOUR_MS / 2) }
        // 8% over 8 unplugged hours = 24%/day; charging periods contribute neither drop nor time
        assertClose(24.0, BatterySummary.from(discharging + charging).dischargeRatePctPerDay)
    }

    @Test
    fun dischargeRateNeedsEnoughUnpluggedTime() {
        val samples = (0 until 5).map { sample(it) }
        assertNull(BatterySummary.from(samples).dischargeRatePctPerDay)
    }

    @Test
    fun dischargeRateIsNullWhenAlwaysCharging() {
        val samples = (0 until 24).map { sample(it, drop = 0.0, chargeMs = HOUR_MS, dischargeMs = 0) }
        val summary = BatterySummary.from(samples)
        assertNull(summary.dischargeRatePctPerDay)
        assertEquals(24 * HOUR_MS, summary.totalChargeTimeMs)
    }

    @Test
    fun missingDropMetricFallsBackToContiguousSocDifference() {
        val samples = (0 until 8).map { sample(it, soc = 80.0 - 2 * it, drop = null) }
        // First sample has no predecessor; 7 periods of 2% over 7 hours = 48%/day
        assertClose(48.0, BatterySummary.from(samples).dischargeRatePctPerDay)
    }

    @Test
    fun fallbackDoesNotBridgeGaps() {
        val before = (0 until 4).map { sample(it, soc = 80.0 - it, drop = null) }
        val after = (10 until 14).map { sample(it, soc = 50.0 - it, drop = null) }
        // Only 3 + 3 contiguous periods count (6h, 6%); the 30% across the gap does not
        assertClose(24.0, BatterySummary.from(before + after).dischargeRatePctPerDay)
    }

    @Test
    fun samplesWithoutBatteryDataAreIgnoredForStats() {
        val samples = (0 until 8).map { sample(it, soc = 70.0, drop = 0.25) } +
            sample(8, soc = null, drop = null, voltage = null)
        val summary = BatterySummary.from(samples)
        assertEquals(9, summary.sampleCount)
        assertEquals(T0 + 8 * HOUR, summary.lastReportSec)
        assertEquals(T0 + 7 * HOUR, summary.latestTimestampSec)
        assertClose(70.0, summary.latestSocPct)
        assertClose(6.0, summary.dischargeRatePctPerDay)
    }

    @Test
    fun latestValuesComeFromNewestSampleAndMayBeNull() {
        val samples = listOf(
            sample(2, soc = 60.0, voltage = 3.8, tte = null, temp = null),
            sample(0, soc = 62.0, voltage = 3.85, tte = 90_000, temp = 25.0),
        )
        val summary = BatterySummary.from(samples)
        assertEquals(T0 + 2 * HOUR, summary.latestTimestampSec)
        assertClose(60.0, summary.latestSocPct)
        assertClose(3.8, summary.latestVoltageV)
        assertNull(summary.latestTimeToEmptySec)
        assertNull(summary.latestTemperatureC)
    }

    @Test
    fun minSocUsesPeriodMinimumWhenAvailable() {
        val samples = listOf(sample(0, soc = 40.0), sample(1, soc = 35.0, socMin = 33.5), sample(2, soc = 90.0))
        assertClose(33.5, BatterySummary.from(samples).minSocPct)
    }

    @Test
    fun minSocIsNullWithoutBatteryData() {
        assertNull(BatterySummary.from(listOf(sample(0, soc = null, drop = null))).minSocPct)
    }

    @Test
    fun gapsAreDetectedBetweenSamples() {
        val samples = listOf(sample(0), sample(1), sample(5), sample(6), sample(9))
        val summary = BatterySummary.from(samples)
        assertEquals(
            listOf(BatteryGap(T0 + HOUR, T0 + 5 * HOUR), BatteryGap(T0 + 6 * HOUR, T0 + 9 * HOUR)),
            summary.gaps,
        )
        assertEquals(3 + 2, summary.missingHours)
    }

    @Test
    fun silenceAfterLastSampleCountsAsMissing() {
        val samples = listOf(sample(0), sample(1), sample(2), sample(3))
        val summary = BatterySummary.from(samples, untilSec = T0 + 15 * HOUR)
        assertEquals(listOf(BatteryGap(T0 + 3 * HOUR, T0 + 15 * HOUR)), summary.gaps)
        assertEquals(11, summary.missingHours)
    }

    @Test
    fun reportStillInFlightIsNotMissing() {
        val samples = listOf(sample(0), sample(1))
        assertTrue(BatterySummary.from(samples, untilSec = T0 + 3 * HOUR).gaps.isEmpty())
    }

    @Test
    fun slightlyLateHeartbeatIsNotAGap() {
        val late = sample(1).copy(timestampSec = T0 + HOUR + 20 * 60)
        assertTrue(BatterySummary.from(listOf(sample(0), late)).gaps.isEmpty())
    }

    @Test
    fun socSegmentsBreakAtGapsAndMissingBatteryData() {
        val samples = listOf(
            sample(0), sample(1), sample(2, soc = null), sample(3), sample(4), sample(8), sample(9),
        )
        val segments = batterySocSegments(samples.shuffled())
        assertEquals(
            listOf(listOf(0L, 1L), listOf(3L, 4L), listOf(8L, 9L)),
            segments.map { seg -> seg.map { (it.timestampSec - T0) / HOUR } },
        )
    }

    @Test
    fun socSegmentsOfEmptyInputIsEmpty() {
        assertTrue(batterySocSegments(emptyList()).isEmpty())
    }

    @Test
    fun nearestSampleWithinTolerance() {
        val samples = listOf(sample(0), sample(1, soc = null), sample(3))
        assertEquals(T0, nearestBatterySample(samples, T0 + HOUR, HOUR)?.timestampSec)
        assertEquals(T0 + 3 * HOUR, nearestBatterySample(samples, T0 + 2 * HOUR + 1, HOUR)?.timestampSec)
        assertNull(nearestBatterySample(samples, T0 + 10 * HOUR, HOUR))
    }
}

package coredevices.pebble.battery

import kotlin.math.abs
import kotlin.math.roundToLong

/** Heartbeats are hourly; anything further apart than this is a gap in the history. */
const val BATTERY_GAP_THRESHOLD_SEC = 90 * 60L

/** Less unplugged time than this is too little to estimate a daily drain rate. */
const val MIN_DISCHARGE_FOR_RATE_MS = 6 * 60 * 60 * 1000L

private const val HOUR_SEC = 3600L

/** Heartbeats reach the phone up to about an hour after the period they cover. */
private const val REPORT_DELAY_SEC = HOUR_SEC
private const val DAY_MS = 24 * 60 * 60 * 1000.0

/** Missing heartbeats after [fromSec], up to the next received sample (or the end of the range). */
data class BatteryGap(val fromSec: Long, val toSec: Long) {
    val missingHours: Int
        get() = (((toSec - fromSec).toDouble() / HOUR_SEC).roundToLong() - 1).coerceAtLeast(1).toInt()
}

data class BatterySummary(
    val sampleCount: Int,
    /** Newest sample in the range, with or without battery data. */
    val lastReportSec: Long?,
    /** Values below come from the newest sample that carries battery data. */
    val latestTimestampSec: Long?,
    val latestSocPct: Double?,
    val latestVoltageV: Double?,
    val latestTemperatureC: Double?,
    val latestTimeToEmptySec: Long?,
    /** Average SoC drop per day of unplugged time; null when there is too little discharge data. */
    val dischargeRatePctPerDay: Double?,
    val totalChargeTimeMs: Long,
    val minSocPct: Double?,
    val gaps: List<BatteryGap>,
) {
    val missingHours: Int get() = gaps.sumOf { it.missingHours }

    companion object {
        val Empty = BatterySummary(
            sampleCount = 0,
            lastReportSec = null,
            latestTimestampSec = null,
            latestSocPct = null,
            latestVoltageV = null,
            latestTemperatureC = null,
            latestTimeToEmptySec = null,
            dischargeRatePctPerDay = null,
            totalChargeTimeMs = 0,
            minSocPct = null,
            gaps = emptyList(),
        )

        /** [untilSec] is the end of the observed range (usually now); silence before it counts as missing. */
        fun from(samples: List<BatterySample>, untilSec: Long? = null): BatterySummary {
            if (samples.isEmpty()) return Empty
            val sorted = samples.sortedBy { it.timestampSec }
            val latest = sorted.lastOrNull { it.socPct != null }
            return BatterySummary(
                sampleCount = sorted.size,
                lastReportSec = sorted.last().timestampSec,
                latestTimestampSec = latest?.timestampSec,
                latestSocPct = latest?.socPct,
                latestVoltageV = latest?.voltageV,
                latestTemperatureC = latest?.temperatureC,
                latestTimeToEmptySec = latest?.timeToEmptySec,
                dischargeRatePctPerDay = dischargeRate(sorted),
                totalChargeTimeMs = sorted.sumOf { (it.chargeTimeMs ?: 0L).coerceAtLeast(0L) },
                minSocPct = sorted.flatMap { listOfNotNull(it.socPct, it.socMinPct) }.minOrNull(),
                gaps = gaps(sorted, untilSec),
            )
        }
    }
}

/** Splits samples (ascending) into runs of contiguous SoC readings, breaking at gaps and at samples without battery data. */
fun batterySocSegments(samples: List<BatterySample>): List<List<BatterySample>> {
    val segments = mutableListOf<List<BatterySample>>()
    var current = mutableListOf<BatterySample>()
    for (sample in samples.sortedBy { it.timestampSec }) {
        val prev = current.lastOrNull()
        if (sample.socPct == null || (prev != null && sample.timestampSec - prev.timestampSec > BATTERY_GAP_THRESHOLD_SEC)) {
            if (current.isNotEmpty()) segments.add(current)
            current = mutableListOf()
        }
        if (sample.socPct != null) current.add(sample)
    }
    if (current.isNotEmpty()) segments.add(current)
    return segments
}

/** The sample with battery data closest to [targetSec], if one lies within [toleranceSec]. */
fun nearestBatterySample(samples: List<BatterySample>, targetSec: Long, toleranceSec: Long): BatterySample? =
    samples
        .filter { it.socPct != null && abs(it.timestampSec - targetSec) <= toleranceSec }
        .minByOrNull { abs(it.timestampSec - targetSec) }

private fun gaps(sorted: List<BatterySample>, untilSec: Long?): List<BatteryGap> {
    val between = sorted.zipWithNext()
        .filter { (a, b) -> b.timestampSec - a.timestampSec > BATTERY_GAP_THRESHOLD_SEC }
        .map { (a, b) -> BatteryGap(a.timestampSec, b.timestampSec) }
    val last = sorted.last().timestampSec
    val trailing = untilSec
        ?.takeIf { it - last > BATTERY_GAP_THRESHOLD_SEC + REPORT_DELAY_SEC }
        ?.let { BatteryGap(last, it) }
    return between + listOfNotNull(trailing)
}

private fun dischargeRate(sorted: List<BatterySample>): Double? {
    var dropPct = 0.0
    var dischargeMs = 0L
    sorted.forEachIndexed { i, sample ->
        val drop = periodDrop(sorted.getOrNull(i - 1), sample) ?: return@forEachIndexed
        val periodDischargeMs = sample.dischargeTimeMs ?: return@forEachIndexed
        if (periodDischargeMs <= 0) return@forEachIndexed
        dropPct += drop
        dischargeMs += periodDischargeMs
    }
    if (dischargeMs < MIN_DISCHARGE_FOR_RATE_MS) return null
    return dropPct / (dischargeMs / DAY_MS)
}

/** SoC drop over one unplugged period; null when the period involved charging or the drop is unknown. */
private fun periodDrop(prev: BatterySample?, sample: BatterySample): Double? {
    if (sample.socPct == null) return null
    val chargeMs = sample.chargeTimeMs ?: return null
    if (chargeMs > 0) return null
    sample.socDropPct?.let { return it.coerceAtLeast(0.0) }
    // Firmware without a usable drop metric: derive it from the previous contiguous reading.
    val prevSoc = prev?.socPct ?: return null
    if (sample.timestampSec - prev.timestampSec > BATTERY_GAP_THRESHOLD_SEC) return null
    return (prevSoc - sample.socPct).coerceAtLeast(0.0)
}

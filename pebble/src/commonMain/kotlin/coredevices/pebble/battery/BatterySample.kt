package coredevices.pebble.battery

/** Battery metrics of one hourly native heartbeat record. */
data class BatterySample(
    /** End of the hourly period, UTC epoch seconds. */
    val timestampSec: Long,
    val utcOffsetSec: Int?,
    val fwVersion: String?,
    val layoutId: String,
    val socPct: Double?,
    val socDropPct: Double?,
    val socMinPct: Double?,
    val voltageV: Double?,
    val voltageDeltaV: Double?,
    val timeToEmptySec: Long?,
    val chargeTimeMs: Long?,
    val dischargeTimeMs: Long?,
    val temperatureC: Double?,
)

package coredevices.pebble.ui

import CommonApiConfig
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import coredevices.pebble.battery.BatteryHistoryRepository
import coredevices.pebble.battery.BatterySample
import coredevices.pebble.battery.BatterySummary
import coredevices.pebble.battery.batterySocSegments
import io.rebble.libpebblecommon.connection.CommonConnectedDevice
import io.rebble.libpebblecommon.connection.KnownPebbleDevice
import io.rebble.libpebblecommon.connection.LibPebble
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import kotlin.time.Instant

enum class BatteryRange(val hours: Int, val label: String) {
    Day(24, "24h"),
    Week(7 * 24, "7 days"),
    Month(30 * 24, "30 days"),
}

data class BatteryWatchOption(val serial: String, val name: String)

data class BatteryHistoryState(
    val range: BatteryRange,
    /** Chart window in epoch seconds, aligned to local hours; one scrub slot per hour. */
    val startSec: Long,
    val endSec: Long,
    val samples: List<BatterySample>,
    /** Whether the watch has stored reports at all, possibly outside this window. */
    val hasStoredHistory: Boolean,
    val summary: BatterySummary,
    val socSegments: List<List<BatterySample>>,
    /** X axis labels as (fraction of the window, text), in local time. */
    val axisLabels: List<Pair<Float, String>>,
)

class BatteryHistoryViewModel(
    private val libPebble: LibPebble,
    private val repository: BatteryHistoryRepository,
    apiConfig: CommonApiConfig,
) : ViewModel() {
    val cloudReportAvailable: Boolean = !apiConfig.bugUrl.isNullOrBlank()

    private val pickedSerial = MutableStateFlow<String?>(null)
    private val _range = MutableStateFlow(BatteryRange.Day)
    val range: StateFlow<BatteryRange> = _range.asStateFlow()

    private val storedSerials: Flow<List<String>> = repository.observeSerials()
        .shareIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), replay = 1)

    private val connectedSerial: Flow<String?> = libPebble.watches
        .map { devices -> devices.filterIsInstance<CommonConnectedDevice>().firstOrNull()?.serial }
        .distinctUntilChanged()

    // Sticky once resolved, so a watch disconnecting doesn't switch the screen to another watch.
    private val selection: Flow<String?> = combine(pickedSerial, connectedSerial, storedSerials) { picked, connected, stored ->
        Triple(picked, connected, stored)
    }
        .scan(null as String?) { previous, (picked, connected, stored) ->
            picked ?: previous ?: connected ?: stored.firstOrNull()
        }
        .drop(1)
        .distinctUntilChanged()
        .shareIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), replay = 1)

    val selectedSerial: StateFlow<String?> = selection
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val watches: StateFlow<List<BatteryWatchOption>> = combine(storedSerials, libPebble.watches, selection) { stored, devices, selected ->
        val serials = if (selected != null && selected !in stored) listOf(selected) + stored else stored
        val known = devices.filterIsInstance<KnownPebbleDevice>()
        serials.map { serial ->
            BatteryWatchOption(serial, known.firstOrNull { it.serial == serial }?.displayName() ?: serial)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val liveBatteryLevel: StateFlow<Int?> = combine(libPebble.watches, selection) { devices, serial ->
        devices.filterIsInstance<CommonConnectedDevice>().firstOrNull { it.serial == serial }?.batteryLevel
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Null while loading. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val history: StateFlow<BatteryHistoryState?> = combine(selection, _range) { serial, range -> serial to range }
        .flatMapLatest { (serial, range) ->
            val samples: Flow<List<BatterySample>> = if (serial == null) {
                flowOf(emptyList())
            } else {
                repository.observeSamples(serial, windowFor(range, Clock.System.now()).first)
            }
            combine(samples, storedSerials) { list, stored ->
                buildState(range, list, serial != null && serial in stored, Clock.System.now())
            }
                .flowOn(Dispatchers.Default)
                .onStart<BatteryHistoryState?> { emit(null) }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun selectSerial(serial: String) {
        pickedSerial.value = serial
    }

    /** Applies the route's serial once, so returning to the screen keeps the user's pick. */
    fun applyRouteSerial(serial: String) {
        pickedSerial.compareAndSet(null, serial)
    }

    fun selectRange(range: BatteryRange) {
        _range.value = range
    }
}

private const val HOUR_SEC = 3600L

/** Window ending at the end of the current local hour, so hourly slots line up with local clock hours. */
private fun windowFor(range: BatteryRange, now: Instant, tz: TimeZone = TimeZone.currentSystemDefault()): Pair<Long, Long> {
    val local = now.toLocalDateTime(tz)
    val hourStart = LocalDateTime(local.date, LocalTime(local.hour, 0)).toInstant(tz).epochSeconds
    val end = hourStart + HOUR_SEC
    return (end - range.hours * HOUR_SEC) to end
}

private fun buildState(
    range: BatteryRange,
    samples: List<BatterySample>,
    hasStoredHistory: Boolean,
    now: Instant,
): BatteryHistoryState {
    val tz = TimeZone.currentSystemDefault()
    val (start, end) = windowFor(range, now, tz)
    val inWindow = samples.filter { it.timestampSec in start..end }
    return BatteryHistoryState(
        range = range,
        startSec = start,
        endSec = end,
        samples = inWindow,
        hasStoredHistory = hasStoredHistory || inWindow.isNotEmpty(),
        summary = BatterySummary.from(inWindow, untilSec = now.epochSeconds),
        socSegments = batterySocSegments(inWindow),
        axisLabels = axisLabels(range, start, tz),
    )
}

private fun axisLabels(range: BatteryRange, startSec: Long, tz: TimeZone): List<Pair<Float, String>> {
    val labels = mutableListOf<Pair<Float, String>>()
    var day = 0
    for (i in 0 until range.hours) {
        val local = Instant.fromEpochSeconds(startSec + i * HOUR_SEC).toLocalDateTime(tz)
        val fraction = i.toFloat() / range.hours
        when (range) {
            BatteryRange.Day -> if (local.hour % 6 == 0) labels.add(fraction to formatHourLabel(local.hour))
            BatteryRange.Week -> if (local.hour == 0) labels.add(fraction to local.dayOfWeek.shortName())
            BatteryRange.Month -> if (local.hour == 0) {
                if (day % 6 == 0) labels.add(fraction to "${local.day} ${local.month.shortName()}")
                day++
            }
        }
    }
    return labels
}

private fun formatHourLabel(hour: Int): String {
    val h12 = if (hour % 12 == 0) 12 else hour % 12
    return "$h12 ${if (hour < 12) "AM" else "PM"}"
}

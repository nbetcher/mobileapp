package coredevices.pebble.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coreapp.pebble.generated.resources.Res
import coreapp.pebble.generated.resources.battery_title
import coredevices.pebble.battery.BatterySample
import coredevices.pebble.battery.BatterySummary
import coredevices.pebble.battery.nearestBatterySample
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.compose.resources.getString
import org.koin.compose.viewmodel.koinViewModel
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.time.Clock
import kotlin.time.Instant

private val BatteryHeaderColor = Color(0xFF3C8D40)
private val BatteryBgColor = Color(0xFF2F7A33)
private val BatteryLineColor = Color(0xFFB9F6CA)
private const val HOUR_SEC = 3600L
private const val RECENT_REPORT_SEC = 2 * HOUR_SEC

@Composable
fun BatterySettingsScreen(navBarNav: NavBarNav, topBarParams: TopBarParams, serial: String?) {
    val vm = koinViewModel<BatteryHistoryViewModel>()
    val watches by vm.watches.collectAsState()
    val selectedSerial by vm.selectedSerial.collectAsState()
    val range by vm.range.collectAsState()
    val history by vm.history.collectAsState()
    val liveLevel by vm.liveBatteryLevel.collectAsState()

    LaunchedEffect(Unit) {
        topBarParams.searchAvailable(null)
        topBarParams.title(getString(Res.string.battery_title))
        topBarParams.actions {}
    }
    LaunchedEffect(serial) {
        if (serial != null) vm.applyRouteSerial(serial)
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        if (watches.size > 1) {
            WatchPicker(watches, selectedSerial, vm::selectSerial)
        }
        BatteryRangeSelector(range, vm::selectRange)
        Spacer(Modifier.height(8.dp))
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            BatteryHistoryCard(history, range, liveLevel)
            Text(
                "Battery history is recorded on this phone from your watch's hourly reports.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            if (vm.cloudReportAvailable) {
                TextButton(
                    onClick = { navBarNav.navigateTo(PebbleNavBarRoutes.BatteryCloudReportRoute) },
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                ) {
                    Icon(Icons.AutoMirrored.Filled.OpenInNew, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Cloud battery report")
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun WatchPicker(watches: List<BatteryWatchOption>, selected: String?, onSelect: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val current = watches.firstOrNull { it.serial == selected }
    Box {
        TextButton(onClick = { expanded = true }) {
            Text(current?.name ?: "Select watch", style = MaterialTheme.typography.titleSmall)
            Icon(Icons.Default.ArrowDropDown, contentDescription = "Choose watch")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            for (watch in watches) {
                DropdownMenuItem(
                    text = { Text(watch.name) },
                    onClick = {
                        expanded = false
                        onSelect(watch.serial)
                    },
                )
            }
        }
    }
}

@Composable
private fun BatteryRangeSelector(selected: BatteryRange, onSelect: (BatteryRange) -> Unit) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        BatteryRange.entries.forEachIndexed { i, r ->
            SegmentedButton(
                selected == r,
                { onSelect(r) },
                SegmentedButtonDefaults.itemShape(i, BatteryRange.entries.size),
                label = { Text(r.label) },
            )
        }
    }
}

@Composable
private fun BatteryHistoryCard(state: BatteryHistoryState?, range: BatteryRange, liveLevel: Int?) {
    val scrub = rememberScrubState()
    LaunchedEffect(range) { scrub.scrubIndex = null }
    val summary = state?.summary ?: BatterySummary.Empty
    val slotIndex = scrub.scrubIndex?.takeIf { state != null && it in 0 until state.range.hours }
    val slotCenterSec = if (state != null && slotIndex != null) state.startSec + slotIndex * HOUR_SEC + HOUR_SEC / 2 else null
    val scrubbed = if (state != null && slotCenterSec != null) nearestBatterySample(state.samples, slotCenterSec, HOUR_SEC) else null

    val mainValue = when {
        slotCenterSec != null -> scrubbed?.socPct?.let(::formatPct) ?: "--"
        liveLevel != null -> "$liveLevel%"
        else -> summary.latestSocPct?.let(::formatPct) ?: "--"
    }
    val label = when {
        slotCenterSec != null -> ""
        liveLevel != null -> "Now"
        summary.latestSocPct != null -> "Last report"
        else -> ""
    }
    val subtitle = when {
        scrubbed != null -> "at ${formatDateTime(scrubbed.timestampSec)}"
        slotCenterSec != null -> "no data at ${formatDateTime(slotCenterSec - HOUR_SEC / 2)}"
        else -> summary.lastReportSec?.let { "Last report ${formatDateTime(it)}" } ?: ""
    }
    val tte = when {
        slotCenterSec != null -> scrubbed?.timeToEmptySec
        // Next to the live level, only a current estimate makes sense.
        liveLevel != null -> summary.latestTimeToEmptySec?.takeIf { isRecent(summary.latestTimestampSec) }
        else -> summary.latestTimeToEmptySec
    }

    Surface(shape = CardShape, color = BatteryBgColor, shadowElevation = 2.dp) {
        Column {
            BatteryCardHeader(label, mainValue, subtitle, secondLabel = tte?.let { "Est. remaining" }, secondValue = tte?.let(::formatDuration))
            when {
                state == null -> BatteryPlaceholder("Loading...", "")
                summary.sampleCount == 0 && state.hasStoredHistory -> BatteryPlaceholder(
                    "No reports in this range",
                    "Your watch hasn't sent battery reports in the last ${range.label}. Reports resume about an hour " +
                        "after it reconnects. Choose a longer range to see older history.",
                )
                summary.sampleCount == 0 -> BatteryPlaceholder(
                    "No battery history yet",
                    "Your watch reports its battery every hour. The first report shows up here about an hour " +
                        "after the watch connects. Requires a Core Devices watch on firmware v4.9.158 or newer.",
                )
                else -> {
                    BatterySocChart(state, scrubbed, scrub)
                    BatteryStats(summary)
                }
            }
        }
    }
}

@Composable
private fun BatterySocChart(state: BatteryHistoryState, scrubbed: BatterySample?, scrub: ScrubState) {
    val span = (state.endSec - state.startSec).toFloat()
    fun point(s: BatterySample): Offset? = s.socPct?.let { Offset((s.timestampSec - state.startSec) / span, it.toFloat()) }
    val segments = remember(state) { state.socSegments.map { segment -> segment.mapNotNull(::point) } }
    FixedRangeLineChart(
        segments = segments,
        labels = state.axisLabels,
        slots = state.range.hours,
        color = BatteryLineColor,
        scrub = scrub,
        tm = rememberTextMeasurer(),
        highlight = scrubbed?.let(::point),
        valueSuffix = "%",
    )
}

@Composable
private fun BatteryStats(summary: BatterySummary) {
    BatteryStatsRow(
        "Avg drain" to (summary.dischargeRatePctPerDay?.let { "${formatDecimal(it, 1)}%/day" } ?: "--"),
        "Charging" to formatDuration(summary.totalChargeTimeMs / 1000),
        "Lowest" to (summary.minSocPct?.let(::formatPct) ?: "--"),
    )
    BatteryStatsRow(
        *listOfNotNull(
            summary.latestVoltageV?.let { "Voltage" to "${formatDecimal(it, 2)} V" },
            summary.latestTemperatureC?.let { "Temperature" to "${formatDecimal(it, 1)}°C" },
            "Reports" to "${summary.sampleCount}",
            "Missing" to if (summary.gaps.isEmpty()) "None" else "${summary.missingHours}h",
        ).toTypedArray(),
    )
}

@Composable
private fun BatteryCardHeader(label: String, mainValue: String, subtitle: String, secondLabel: String?, secondValue: String?) {
    Column(Modifier.fillMaxWidth().background(BatteryHeaderColor).padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text("Battery", color = Color.White, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        if (label.isNotEmpty()) {
            Text(label.uppercase(), color = Color.White.copy(alpha = 0.6f), style = MaterialTheme.typography.labelSmall, letterSpacing = 1.sp)
        }
        Spacer(Modifier.height(2.dp))
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.Bottom) {
            Text(mainValue, color = Color.White, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            if (secondLabel != null && secondValue != null) {
                Column(horizontalAlignment = Alignment.End) {
                    Text(secondLabel.uppercase(), color = Color.White.copy(alpha = 0.5f), style = MaterialTheme.typography.labelSmall)
                    Text(secondValue, color = Color.White, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                }
            }
        }
        Text(subtitle, color = Color.White.copy(alpha = 0.6f), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun BatteryPlaceholder(title: String, subtitle: String) {
    Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(title, color = Color.White, style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(4.dp))
        Text(subtitle, color = Color.White.copy(alpha = 0.6f), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
    }
}

@Composable
private fun BatteryStatsRow(vararg stats: Pair<String, String>) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), Arrangement.SpaceEvenly) {
        for ((label, value) in stats) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(value, style = MaterialTheme.typography.bodyMedium, color = Color.White, fontWeight = FontWeight.Bold)
                Text(label, style = MaterialTheme.typography.labelSmall, color = Color.White.copy(alpha = 0.6f))
            }
        }
    }
}

private fun isRecent(epochSec: Long?): Boolean =
    epochSec != null && Clock.System.now().epochSeconds - epochSec <= RECENT_REPORT_SEC

private fun formatPct(pct: Double): String = "${pct.roundToInt()}%"

private fun formatDecimal(value: Double, decimals: Int): String {
    var factor = 1L
    repeat(decimals) { factor *= 10 }
    val scaled = (abs(value) * factor).roundToLong()
    val sign = if (value < 0 && scaled != 0L) "-" else ""
    val fraction = (scaled % factor).toString().padStart(decimals, '0')
    return if (decimals == 0) "$sign$scaled" else "$sign${scaled / factor}.$fraction"
}

private fun formatDuration(seconds: Long): String {
    val totalMinutes = (seconds / 60).coerceAtLeast(0)
    val days = totalMinutes / (24 * 60)
    val hours = (totalMinutes / 60) % 24
    val minutes = totalMinutes % 60
    return when {
        days > 0 -> "${days}d ${hours}h"
        hours > 0 -> "${hours}h ${minutes}m"
        else -> "${minutes}m"
    }
}

private fun formatDateTime(epochSec: Long): String {
    val tz = TimeZone.currentSystemDefault()
    val dt = Instant.fromEpochSeconds(epochSec).toLocalDateTime(tz)
    val today = Clock.System.now().toLocalDateTime(tz).date
    val h12 = if (dt.hour % 12 == 0) 12 else dt.hour % 12
    val ampm = if (dt.hour < 12) "AM" else "PM"
    return "${formatDayLabel(dt.date, today)} $h12:${dt.minute.toString().padStart(2, '0')} $ampm"
}

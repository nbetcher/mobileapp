package coredevices.pebble.battery

import co.touchlab.kermit.Logger
import coredevices.database.BatteryHeartbeatRecordEntity
import coredevices.database.BatteryHistoryStore
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone
import kotlinx.datetime.offsetAt
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

private class PendingBatteryRecord(
    val serial: String,
    val phoneFwVersion: String?,
    val tzOffsetMinutes: Int,
    val payload: ByteArray,
    val receivedAt: Long,
)

/**
 * Stores raw analytics heartbeats locally for the battery history screen. Must stay isolated from
 * the analytics upload path that calls [offer].
 */
class BatteryHistoryRecorder(
    private val storeProvider: () -> BatteryHistoryStore,
    private val clock: Clock = Clock.System,
) {
    private val logger = Logger.withTag("BatteryHistoryRecorder")
    private val channel = Channel<PendingBatteryRecord>(CHANNEL_CAPACITY, BufferOverflow.DROP_OLDEST)
    private val started = atomic(false)
    private var lastPruneAt: Instant? = null

    fun offer(serial: String, phoneFwVersion: String?, payload: ByteArray) {
        try {
            val now = clock.now()
            val tzOffsetMinutes = TimeZone.currentSystemDefault().offsetAt(now).totalSeconds / 60
            channel.trySend(
                PendingBatteryRecord(
                    serial = serial,
                    phoneFwVersion = phoneFwVersion,
                    tzOffsetMinutes = tzOffsetMinutes,
                    payload = payload.copyOf(),
                    receivedAt = now.toEpochMilliseconds(),
                )
            )
        } catch (t: Throwable) {
            logger.w(t) { "Failed to queue battery heartbeat" }
        }
    }

    fun start(scope: CoroutineScope) {
        if (!started.compareAndSet(expect = false, update = true)) return
        scope.launch(Dispatchers.Default) {
            for (item in channel) {
                try {
                    record(item)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    logger.w(t) { "Failed to store battery heartbeat for ${item.serial}" }
                }
            }
        }
    }

    private suspend fun record(item: PendingBatteryRecord) {
        val store = storeProvider()
        val id = store.insert(
            BatteryHeartbeatRecordEntity(
                serial = item.serial,
                dedupeKey = dedupeKey(item.payload),
                phoneFwVersion = item.phoneFwVersion,
                tzOffsetMinutes = item.tzOffsetMinutes,
                payload = item.payload,
                receivedAt = item.receivedAt,
            )
        )
        logger.v { "Stored battery heartbeat for ${item.serial} (id=$id)" }
        pruneIfDue(store)
    }

    private suspend fun pruneIfDue(store: BatteryHistoryStore) {
        val now = clock.now()
        val last = lastPruneAt
        if (last != null && now - last < PRUNE_INTERVAL) return
        lastPruneAt = now
        val deleted = store.deleteReceivedBefore((now - RETENTION).toEpochMilliseconds())
        val trimmed = store.serialsOverLimit(MAX_ROWS_PER_SERIAL)
        trimmed.forEach { store.trimSerialToNewest(it, MAX_ROWS_PER_SERIAL) }
        logger.d { "Pruned battery history: $deleted expired, trimmed $trimmed" }
    }

    companion object {
        private const val CHANNEL_CAPACITY = 512
        private const val DEDUPE_HEADER_BYTES = 36
        internal const val MAX_ROWS_PER_SERIAL = 5000L
        internal val RETENTION = 180.days
        internal val PRUNE_INTERVAL = 1.hours

        // The header covers the record timestamp and build id in every known packing.
        internal fun dedupeKey(payload: ByteArray): String {
            val header = payload.toHexString(endIndex = minOf(DEDUPE_HEADER_BYTES, payload.size))
            return "${payload.size}:${payload.contentHashCode()}:$header"
        }
    }
}

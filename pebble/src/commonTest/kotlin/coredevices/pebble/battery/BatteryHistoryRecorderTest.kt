package coredevices.pebble.battery

import coredevices.database.BatteryHeartbeatRecordEntity
import coredevices.database.BatteryHistoryStore
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

private sealed interface RecorderStoreCall {
    data class Insert(val record: BatteryHeartbeatRecordEntity) : RecorderStoreCall
    data class DeleteReceivedBefore(val cutoff: Long) : RecorderStoreCall
    data class SerialsOverLimit(val limit: Long) : RecorderStoreCall
    data class Trim(val serial: String, val keep: Long) : RecorderStoreCall
}

private class RecorderFakeStore(
    private val failInsertsForSerial: String? = null,
    private val overLimit: List<String> = emptyList(),
    private val onInsert: (Int) -> Unit = {},
) : BatteryHistoryStore {
    val calls = Channel<RecorderStoreCall>(Channel.UNLIMITED)
    private var inserts = 0

    override suspend fun insert(record: BatteryHeartbeatRecordEntity): Long {
        calls.send(RecorderStoreCall.Insert(record))
        onInsert(inserts++)
        if (record.serial == failInsertsForSerial) throw IllegalStateException("insert failed")
        return inserts.toLong()
    }

    override fun observeRecords(serial: String, receivedAtOrAfter: Long): Flow<List<BatteryHeartbeatRecordEntity>> = emptyFlow()
    override fun observeSerials(): Flow<List<String>> = emptyFlow()

    override suspend fun deleteReceivedBefore(cutoff: Long): Int {
        calls.send(RecorderStoreCall.DeleteReceivedBefore(cutoff))
        return 0
    }

    override suspend fun serialsOverLimit(limit: Long): List<String> {
        calls.send(RecorderStoreCall.SerialsOverLimit(limit))
        return overLimit
    }

    override suspend fun trimSerialToNewest(serial: String, keep: Long) {
        calls.send(RecorderStoreCall.Trim(serial, keep))
    }
}

private class RecorderFakeClock(start: Instant) : Clock {
    @Volatile
    var instant: Instant = start
    override fun now(): Instant = instant
}

private class RecorderThrowingClock(private val error: Throwable = IllegalStateException("clock failed")) : Clock {
    override fun now(): Instant = throw error
}

class BatteryHistoryRecorderTest {
    private val t0 = Instant.fromEpochMilliseconds(1_750_000_000_000)

    private suspend fun RecorderFakeStore.nextInsert(): BatteryHeartbeatRecordEntity =
        assertIs<RecorderStoreCall.Insert>(calls.receive()).record

    @Test
    fun offerNeverThrowsWhenClockThrows() {
        val recorder = BatteryHistoryRecorder(storeProvider = { RecorderFakeStore() }, clock = RecorderThrowingClock())
        recorder.offer("serial", "v4.9.160", byteArrayOf(1, 2, 3))
    }

    @Test
    fun offerNeverThrowsOnError() {
        val recorder = BatteryHistoryRecorder(
            storeProvider = { RecorderFakeStore() },
            clock = RecorderThrowingClock(NotImplementedError("clock error")),
        )
        recorder.offer("serial", "v4.9.160", byteArrayOf(1, 2, 3))
    }

    @Test
    fun offerDoesNotResolveStore() {
        var resolved = 0
        val recorder = BatteryHistoryRecorder(
            storeProvider = { resolved++; throw IllegalStateException("no store") },
            clock = RecorderFakeClock(t0),
        )
        repeat(600) { recorder.offer("serial", null, byteArrayOf(it.toByte())) }
        assertEquals(0, resolved)
    }

    @Test
    fun storesRecordWithCapturedMetadata() = runTest {
        val store = RecorderFakeStore()
        val recorder = BatteryHistoryRecorder(storeProvider = { store }, clock = RecorderFakeClock(t0))
        val payload = ByteArray(40) { it.toByte() }

        recorder.offer("Q123", "v4.9.160", payload)
        recorder.start(backgroundScope)

        val record = store.nextInsert()
        assertEquals("Q123", record.serial)
        assertEquals("v4.9.160", record.phoneFwVersion)
        assertEquals(t0.toEpochMilliseconds(), record.receivedAt)
        assertEquals(BatteryHistoryRecorder.dedupeKey(payload), record.dedupeKey)
        assertContentEquals(payload, record.payload)
    }

    @Test
    fun payloadIsCopiedOnOffer() = runTest {
        val store = RecorderFakeStore()
        val recorder = BatteryHistoryRecorder(storeProvider = { store }, clock = RecorderFakeClock(t0))
        val payload = byteArrayOf(1, 2, 3, 4)

        recorder.offer("serial", null, payload)
        payload.fill(9)
        recorder.start(backgroundScope)

        assertContentEquals(byteArrayOf(1, 2, 3, 4), store.nextInsert().payload)
    }

    @Test
    fun consumerSurvivesProviderFailure() = runTest {
        val store = RecorderFakeStore()
        var calls = 0
        val recorder = BatteryHistoryRecorder(
            storeProvider = {
                when (calls++) {
                    0 -> throw IllegalStateException("koin failed")
                    1 -> throw NotImplementedError("store error")
                    else -> store
                }
            },
            clock = RecorderFakeClock(t0),
        )

        recorder.offer("first", null, byteArrayOf(1))
        recorder.offer("second", null, byteArrayOf(2))
        recorder.offer("third", null, byteArrayOf(3))
        recorder.start(backgroundScope)

        assertEquals("third", store.nextInsert().serial)
    }

    @Test
    fun consumerSurvivesStoreFailure() = runTest {
        val store = RecorderFakeStore(failInsertsForSerial = "bad")
        val recorder = BatteryHistoryRecorder(storeProvider = { store }, clock = RecorderFakeClock(t0))

        recorder.offer("bad", null, byteArrayOf(1))
        recorder.offer("good", null, byteArrayOf(2))
        recorder.start(backgroundScope)

        assertEquals("bad", store.nextInsert().serial)
        assertEquals("good", store.nextInsert().serial)
        assertIs<RecorderStoreCall.DeleteReceivedBefore>(store.calls.receive())
    }

    @Test
    fun startIsIdempotent() = runTest {
        val store = RecorderFakeStore()
        val recorder = BatteryHistoryRecorder(storeProvider = { store }, clock = RecorderFakeClock(t0))

        recorder.start(backgroundScope)
        recorder.start(backgroundScope)
        recorder.offer("serial", null, byteArrayOf(1))

        assertEquals("serial", store.nextInsert().serial)
    }

    @Test
    fun prunesAtMostHourly() = runTest {
        val clock = RecorderFakeClock(t0)
        // The clock moves while each item is stored, so the prune check sees the item's own time.
        val insertTimes = listOf(t0, t0 + 30.minutes, t0 + 61.minutes)
        val store = RecorderFakeStore(overLimit = listOf("A")) { clock.instant = insertTimes[it] }
        val recorder = BatteryHistoryRecorder(storeProvider = { store }, clock = clock)

        repeat(3) { recorder.offer("A", null, byteArrayOf(it.toByte())) }
        recorder.start(backgroundScope)

        val maxRows = BatteryHistoryRecorder.MAX_ROWS_PER_SERIAL
        val retention = BatteryHistoryRecorder.RETENTION
        val expected = listOf(
            RecorderStoreCall.DeleteReceivedBefore((insertTimes[0] - retention).toEpochMilliseconds()),
            RecorderStoreCall.SerialsOverLimit(maxRows),
            RecorderStoreCall.Trim("A", maxRows),
            RecorderStoreCall.DeleteReceivedBefore((insertTimes[2] - retention).toEpochMilliseconds()),
            RecorderStoreCall.SerialsOverLimit(maxRows),
            RecorderStoreCall.Trim("A", maxRows),
        )
        val calls = List(9) { store.calls.receive() }
        assertEquals(listOf(0, 4, 5), calls.indices.filter { calls[it] is RecorderStoreCall.Insert })
        assertEquals(expected, calls.filter { it !is RecorderStoreCall.Insert })
    }

    @Test
    fun dedupeKeyIsStableForIdenticalPayloads() {
        val a = ByteArray(120) { (it * 7).toByte() }
        assertEquals(BatteryHistoryRecorder.dedupeKey(a), BatteryHistoryRecorder.dedupeKey(a.copyOf()))
    }

    @Test
    fun dedupeKeyDiffersForDifferentHeaders() {
        val a = ByteArray(120) { (it * 7).toByte() }
        val b = a.copyOf().also { it[5] = (it[5] + 1).toByte() }
        assertNotEquals(BatteryHistoryRecorder.dedupeKey(a), BatteryHistoryRecorder.dedupeKey(b))
    }

    @Test
    fun dedupeKeyFormat() {
        val long = ByteArray(120) { 0xAB.toByte() }
        assertEquals("120:${long.contentHashCode()}:" + "ab".repeat(36), BatteryHistoryRecorder.dedupeKey(long))

        val short = byteArrayOf(0x01, 0x0F)
        assertEquals("2:${short.contentHashCode()}:010f", BatteryHistoryRecorder.dedupeKey(short))
        assertTrue(BatteryHistoryRecorder.dedupeKey(ByteArray(0)).startsWith("0:"))
    }
}

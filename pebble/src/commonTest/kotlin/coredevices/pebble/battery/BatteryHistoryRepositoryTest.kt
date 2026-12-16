package coredevices.pebble.battery

import coredevices.database.BatteryHeartbeatRecordEntity
import coredevices.database.BatteryHistoryStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.days

private class RepositoryFakeStore(
    private val records: Flow<List<BatteryHeartbeatRecordEntity>> = flowOf(emptyList()),
    private val serials: Flow<List<String>> = flowOf(emptyList()),
) : BatteryHistoryStore {
    var queriedSerial: String? = null
    var queriedReceivedAtOrAfter: Long? = null

    override suspend fun insert(record: BatteryHeartbeatRecordEntity): Long = error("unused")

    override fun observeRecords(serial: String, receivedAtOrAfter: Long): Flow<List<BatteryHeartbeatRecordEntity>> {
        queriedSerial = serial
        queriedReceivedAtOrAfter = receivedAtOrAfter
        return records
    }

    override fun observeSerials(): Flow<List<String>> = serials
    override suspend fun deleteReceivedBefore(cutoff: Long): Int = error("unused")
    override suspend fun serialsOverLimit(limit: Long): List<String> = error("unused")
    override suspend fun trimSerialToNewest(serial: String, keep: Long): Unit = error("unused")
}

private const val SKIP = "skip"

// Payloads are "<timestampSec>:<socPct>" strings so samples can be traced back to their row.
private fun fakeDecode(payload: ByteArray): HeartbeatDecodeResult {
    val text = payload.decodeToString()
    if (text == SKIP) return HeartbeatDecodeResult.Skipped("test")
    val (timestamp, soc) = text.split(":")
    return HeartbeatDecodeResult.Decoded(
        BatterySample(
            timestampSec = timestamp.toLong(),
            utcOffsetSec = null,
            fwVersion = null,
            layoutId = "test",
            socPct = soc.toDouble(),
            socDropPct = null,
            socMinPct = null,
            voltageV = null,
            voltageDeltaV = null,
            timeToEmptySec = null,
            chargeTimeMs = null,
            dischargeTimeMs = null,
            temperatureC = null,
        )
    )
}

private fun record(id: Long, payload: String) = BatteryHeartbeatRecordEntity(
    id = id,
    serial = "Q123",
    dedupeKey = "key$id",
    phoneFwVersion = null,
    tzOffsetMinutes = 0,
    payload = payload.encodeToByteArray(),
    receivedAt = id,
)

class BatteryHistoryRepositoryTest {
    private fun repository(store: BatteryHistoryStore) =
        BatteryHistoryRepository(storeProvider = { store }, decode = ::fakeDecode)

    @Test
    fun decodesFiltersDedupesAndSorts() = runTest {
        val store = RepositoryFakeStore(
            records = flowOf(
                listOf(
                    record(1, "500:10"),
                    record(2, "3000:30"),
                    record(3, SKIP),
                    record(4, "2000:20"),
                    record(5, "3000:99"),
                    record(6, "1000:15"),
                )
            )
        )

        val samples = repository(store).observeSamples("Q123", sinceEpochSec = 1000).first()

        assertEquals(listOf(1000L, 2000L, 3000L), samples.map { it.timestampSec })
        assertEquals(listOf(15.0, 20.0, 30.0), samples.map { it.socPct })
    }

    @Test
    fun queriesRowsReceivedUpToAWeekBeforeRange() = runTest {
        val store = RepositoryFakeStore()
        val since = 1_750_000_000L

        repository(store).observeSamples("Q123", since).first()

        assertEquals("Q123", store.queriedSerial)
        assertEquals((since - 7.days.inWholeSeconds) * 1000, store.queriedReceivedAtOrAfter)
    }

    @Test
    fun reemitsWhenRecordsChange() = runTest {
        val records = MutableStateFlow(listOf(record(1, "1000:50")))
        val sizes = repository(RepositoryFakeStore(records = records)).observeSamples("Q123", 0)
            .take(2)
            .onEach { if (it.size == 1) records.value = listOf(record(1, "1000:50"), record(2, "4600:49")) }
            .map { it.size }
            .toList()

        assertEquals(listOf(1, 2), sizes)
    }

    @Test
    fun emitsEmptyListWhenStoreFlowFails() = runTest {
        val store = RepositoryFakeStore(records = flow { throw IllegalStateException("db failed") })
        assertEquals(emptyList<BatterySample>(), repository(store).observeSamples("Q123", 0).first())
    }

    @Test
    fun emitsEmptyListWhenStoreUnavailable() = runTest {
        val repository = BatteryHistoryRepository(
            storeProvider = { throw IllegalStateException("no store") },
            decode = ::fakeDecode,
        )
        assertEquals(emptyList<BatterySample>(), repository.observeSamples("Q123", 0).first())
        assertEquals(emptyList<String>(), repository.observeSerials().first())
    }

    @Test
    fun observesSerials() = runTest {
        val store = RepositoryFakeStore(serials = flowOf(listOf("B", "A")))
        assertEquals(listOf("B", "A"), repository(store).observeSerials().first())
    }

    @Test
    fun emitsEmptySerialsWhenStoreFlowFails() = runTest {
        val store = RepositoryFakeStore(serials = flow { throw IllegalStateException("db failed") })
        assertEquals(emptyList<String>(), repository(store).observeSerials().first())
    }
}

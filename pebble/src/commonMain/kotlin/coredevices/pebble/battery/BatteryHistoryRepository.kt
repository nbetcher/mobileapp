package coredevices.pebble.battery

import co.touchlab.kermit.Logger
import coredevices.database.BatteryHeartbeatRecordEntity
import coredevices.database.BatteryHistoryStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlin.time.Duration.Companion.days

class BatteryHistoryRepository(
    private val storeProvider: () -> BatteryHistoryStore,
    private val decode: (ByteArray) -> HeartbeatDecodeResult = HeartbeatDecoder::decode,
) {
    private val logger = Logger.withTag("BatteryHistoryRepository")

    fun observeSerials(): Flow<List<String>> =
        flow { emitAll(storeProvider().observeSerials()) }
            .catch { e ->
                logger.w(e) { "Failed to load battery history serials" }
                emit(emptyList())
            }

    fun observeSamples(serial: String, sinceEpochSec: Long): Flow<List<BatterySample>> {
        val receivedAtOrAfter = (sinceEpochSec - LATE_DELIVERY_WINDOW.inWholeSeconds) * 1000
        return flow { emitAll(storeProvider().observeRecords(serial, receivedAtOrAfter)) }
            .map { records -> decodeSamples(records, sinceEpochSec) }
            .flowOn(Dispatchers.Default)
            .catch { e ->
                logger.w(e) { "Failed to load battery history for $serial" }
                emit(emptyList())
            }
    }

    private fun decodeSamples(records: List<BatteryHeartbeatRecordEntity>, sinceEpochSec: Long): List<BatterySample> =
        records.mapNotNull { (decode(it.payload) as? HeartbeatDecodeResult.Decoded)?.sample }
            .filter { it.timestampSec >= sinceEpochSec }
            .distinctBy { it.timestampSec }
            .sortedBy { it.timestampSec }

    companion object {
        // Watches deliver heartbeats via datalogging, which can arrive days after the period they cover.
        private val LATE_DELIVERY_WINDOW = 7.days
    }
}

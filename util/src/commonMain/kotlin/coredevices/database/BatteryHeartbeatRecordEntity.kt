package coredevices.database

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Entity(
    tableName = "battery_heartbeat_records",
    indices = [Index(value = ["serial", "dedupeKey"], unique = true), Index(value = ["serial", "receivedAt"])],
)
data class BatteryHeartbeatRecordEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val serial: String,
    val dedupeKey: String,
    val phoneFwVersion: String?,
    val tzOffsetMinutes: Int,
    val payload: ByteArray,
    val receivedAt: Long,
)

interface BatteryHistoryStore {
    /** Returns -1 when a record with the same serial and dedupeKey already exists. */
    suspend fun insert(record: BatteryHeartbeatRecordEntity): Long
    fun observeRecords(serial: String, receivedAtOrAfter: Long): Flow<List<BatteryHeartbeatRecordEntity>>
    /** Distinct serials, most recently received first. */
    fun observeSerials(): Flow<List<String>>
    suspend fun deleteReceivedBefore(cutoff: Long): Int
    suspend fun serialsOverLimit(limit: Long): List<String>
    /** Deletes all but the newest [keep] rows for [serial], ordered by receivedAt then id. */
    suspend fun trimSerialToNewest(serial: String, keep: Long)
}

@Dao
interface BatteryHistoryDao : BatteryHistoryStore {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    override suspend fun insert(record: BatteryHeartbeatRecordEntity): Long

    @Query(
        "SELECT * FROM battery_heartbeat_records WHERE serial = :serial AND receivedAt >= :receivedAtOrAfter " +
            "ORDER BY receivedAt ASC, id ASC"
    )
    override fun observeRecords(serial: String, receivedAtOrAfter: Long): Flow<List<BatteryHeartbeatRecordEntity>>

    @Query(
        "SELECT serial FROM battery_heartbeat_records GROUP BY serial " +
            "ORDER BY MAX(receivedAt) DESC, MAX(id) DESC"
    )
    override fun observeSerials(): Flow<List<String>>

    @Query("DELETE FROM battery_heartbeat_records WHERE receivedAt < :cutoff")
    override suspend fun deleteReceivedBefore(cutoff: Long): Int

    @Query("SELECT serial FROM battery_heartbeat_records GROUP BY serial HAVING COUNT(*) > :limit")
    override suspend fun serialsOverLimit(limit: Long): List<String>

    @Query(
        "DELETE FROM battery_heartbeat_records WHERE serial = :serial AND id NOT IN (" +
            "SELECT id FROM battery_heartbeat_records WHERE serial = :serial " +
            "ORDER BY receivedAt DESC, id DESC LIMIT :keep)"
    )
    override suspend fun trimSerialToNewest(serial: String, keep: Long)
}

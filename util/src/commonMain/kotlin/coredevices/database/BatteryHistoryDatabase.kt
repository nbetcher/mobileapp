package coredevices.database

import PlatformContext
import androidx.room.ConstructedBy
import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.RoomDatabaseConstructor
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO

internal const val BATTERY_HISTORY_DATABASE_FILENAME = "battery_history.db"

// Separate file from CoreDatabase so the local battery path shares no connection pool or lock with the upload queue.
@Database(
    entities = [BatteryHeartbeatRecordEntity::class],
    version = 1,
    exportSchema = true,
)
@ConstructedBy(BatteryHistoryDatabaseConstructor::class)
abstract class BatteryHistoryDatabase : RoomDatabase() {
    abstract fun batteryHistoryDao(): BatteryHistoryDao
}

@Suppress("NO_ACTUAL_FOR_EXPECT")
expect object BatteryHistoryDatabaseConstructor : RoomDatabaseConstructor<BatteryHistoryDatabase> {
    override fun initialize(): BatteryHistoryDatabase
}

fun getBatteryHistoryDatabase(ctx: PlatformContext): BatteryHistoryDatabase {
    return getBatteryHistoryDatabaseBuilder(ctx)
        .fallbackToDestructiveMigrationOnDowngrade(dropAllTables = true)
        .setDriver(BundledSQLiteDriver())
        .setQueryCoroutineContext(Dispatchers.IO)
        .build()
}

internal expect fun getBatteryHistoryDatabaseBuilder(ctx: PlatformContext): RoomDatabase.Builder<BatteryHistoryDatabase>

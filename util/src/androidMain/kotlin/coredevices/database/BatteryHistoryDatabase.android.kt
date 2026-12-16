package coredevices.database

import PlatformContext
import androidx.room.Room
import androidx.room.RoomDatabase

internal actual fun getBatteryHistoryDatabaseBuilder(ctx: PlatformContext): RoomDatabase.Builder<BatteryHistoryDatabase> {
    val appContext = ctx.context.applicationContext
    val dbFile = appContext.getDatabasePath(BATTERY_HISTORY_DATABASE_FILENAME)
    return Room.databaseBuilder<BatteryHistoryDatabase>(
        context = appContext,
        name = dbFile.absolutePath
    )
}

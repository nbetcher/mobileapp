package coredevices.database

import PlatformContext
import androidx.room.Room
import androidx.room.RoomDatabase
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSUserDomainMask

internal actual fun getBatteryHistoryDatabaseBuilder(ctx: PlatformContext): RoomDatabase.Builder<BatteryHistoryDatabase> {
    val dbFilePath = batteryHistoryDocumentDirectory() + "/$BATTERY_HISTORY_DATABASE_FILENAME"
    return Room.databaseBuilder<BatteryHistoryDatabase>(
        name = dbFilePath,
    )
}

private fun batteryHistoryDocumentDirectory(): String {
    val documentDirectory = NSFileManager.defaultManager.URLForDirectory(
        directory = NSDocumentDirectory,
        inDomain = NSUserDomainMask,
        appropriateForURL = null,
        create = false,
        error = null,
    )
    return requireNotNull(documentDirectory?.path)
}

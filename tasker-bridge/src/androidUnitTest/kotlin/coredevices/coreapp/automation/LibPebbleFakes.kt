package coredevices.coreapp.automation

import io.mockk.every
import io.mockk.mockk
import io.rebble.libpebblecommon.connection.CommonConnectedDevice
import io.rebble.libpebblecommon.connection.ConnectionFailureInfo
import io.rebble.libpebblecommon.connection.ConnectionFailureReason
import io.rebble.libpebblecommon.connection.FirmwareUpdateCheckResult
import io.rebble.libpebblecommon.connection.FirmwareUpdateCheckState
import io.rebble.libpebblecommon.connection.PebbleConnectionEvent
import io.rebble.libpebblecommon.connection.PebbleIdentifier
import io.rebble.libpebblecommon.connection.endpointmanager.FirmwareUpdater.FirmwareUpdateStatus
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Instant

// libpebble3 keeps these constructors internal, so tests use mocks with the read fields stubbed.

data class TestIdentifier(override val asString: String) : PebbleIdentifier

fun firmwareCheckState(
    checking: Boolean,
    result: FirmwareUpdateCheckResult?,
    checkedAt: Instant? = null,
): FirmwareUpdateCheckState = mockk {
    every { checkingForUpdates } returns checking
    every { this@mockk.result } returns result
    every { this@mockk.checkedAt } returns checkedAt
}

fun inProgress(progress: StateFlow<Float>, update: FirmwareUpdateCheckResult.FoundUpdate = mockk()): FirmwareUpdateStatus.InProgress =
    mockk {
        every { this@mockk.update } returns update
        every { this@mockk.progress } returns progress
    }

fun waitingToStart(update: FirmwareUpdateCheckResult.FoundUpdate): FirmwareUpdateStatus.WaitingToStart =
    mockk { every { this@mockk.update } returns update }

fun waitingForReboot(update: FirmwareUpdateCheckResult.FoundUpdate): FirmwareUpdateStatus.WaitingForReboot =
    mockk { every { this@mockk.update } returns update }

fun connectedEvent(device: CommonConnectedDevice): PebbleConnectionEvent.PebbleConnectedEvent =
    mockk { every { this@mockk.device } returns device }

fun disconnectedEvent(identifier: PebbleIdentifier): PebbleConnectionEvent.PebbleDisconnectedEvent =
    mockk { every { this@mockk.identifier } returns identifier }

fun connectionFailure(reason: ConnectionFailureReason, times: Int): ConnectionFailureInfo = mockk {
    every { this@mockk.reason } returns reason
    every { this@mockk.times } returns times
}

package coredevices.coreapp.automation

import android.content.Context
import coredevices.coreapp.automation.command.CommandExecutor
import coredevices.coreapp.automation.command.CommandHandler
import coredevices.coreapp.automation.command.AutomationJobs
import coredevices.coreapp.automation.command.LibPebbleCommandHandler
import coredevices.coreapp.automation.command.LibPebbleWatchControl
import coredevices.coreapp.automation.command.WatchControl
import coredevices.coreapp.automation.command.WatchControlCommands
import coredevices.coreapp.automation.events.EventDispatcher
import coredevices.coreapp.automation.events.ListenerHub
import coredevices.coreapp.automation.service.LibPebbleStateProvider
import coredevices.coreapp.automation.service.StateProvider
import coredevices.coreapp.automation.trust.AndroidPackageInspector
import coredevices.coreapp.automation.trust.CallerVerifier
import coredevices.coreapp.automation.trust.ClientTrustStore
import coredevices.coreapp.automation.trust.ConsentController
import coredevices.coreapp.automation.trust.PackageInspector
import io.rebble.libpebblecommon.connection.LibPebble
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module
import kotlin.uuid.Uuid

/**
 * Koin module for the automation bridge. Loaded by the host app's startKoin (MainApplication).
 * `Context` is resolved from `androidContext()` registered by the host (no koin-android needed).
 */
val taskerModule = module {
    single { EventDispatcher(bootId = Uuid.random().toString()) }
    single { ListenerHub(get()) }
    single { ClientTrustStore(get<Context>()) }
    single { AutomationSettings(get<Context>()) }
    single<PackageInspector> { AndroidPackageInspector(get<Context>().packageManager) }
    single { CallerVerifier(get(), get<ClientTrustStore>()) }
    single { ConsentController(get<Context>(), get()) }
    single { BridgeWatches(get(), CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineName("BridgeWatches"))) }
    single<StateProvider> { LibPebbleStateProvider(get(), get(), get<Context>()) }
    single<WatchControl> { LibPebbleWatchControl() }
    single { AutomationFiles(get<Context>(), CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("AutomationFiles"))) }
    single { AutomationJobs(CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("AutomationJobs")), get()) }
    single {
        val trustStore = get<ClientTrustStore>()
        val settings = get<AutomationSettings>()
        WatchControlCommands(get<LibPebble>(), get(), get(), get(), canReceiveJobResult = { owner ->
            trustStore.get(owner)?.categories?.contains("system") == true && settings.isCategoryEnabled("system")
        })
    }
    single<CommandHandler> {
        LibPebbleCommandHandler(get<LibPebble>(), get<EventDispatcher>(), control = get(), controlCommands = get())
    }
    single { CommandExecutor(get<CommandHandler>()) }
    single {
        ClientTether(
            appContext = get<Context>(),
            libPebble = get<LibPebble>(),
            trustStore = get<ClientTrustStore>(),
            inspector = get<PackageInspector>(),
        )
    }
    singleOf(::AutomationBridge)
}

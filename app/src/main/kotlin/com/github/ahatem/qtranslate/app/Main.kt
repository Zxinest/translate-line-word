package com.github.ahatem.qtranslate.app

import com.github.ahatem.qtranslate.api.language.LanguageCode
import com.github.ahatem.qtranslate.api.plugin.NotificationType
import com.github.ahatem.qtranslate.core.main.mvi.MainState
import com.github.ahatem.qtranslate.core.settings.data.Configuration
import com.github.ahatem.qtranslate.core.settings.data.SettingsRepository
import com.github.ahatem.qtranslate.core.settings.system.WindowsStartupRegistration
import com.github.ahatem.qtranslate.core.shared.logging.LoggerFactory
import com.github.ahatem.qtranslate.core.shared.notification.AppNotification
import com.github.ahatem.qtranslate.core.shared.notification.NotificationCode
import com.github.ahatem.qtranslate.core.shared.AppConstants
import com.github.ahatem.qtranslate.ui.swing.main.MainAppFrame
import com.github.ahatem.qtranslate.ui.swing.main.menus.StandbyTray
import com.github.ahatem.qtranslate.ui.swing.shared.icon.IconSet
import com.github.michaelbull.result.fold
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import java.awt.SystemTray
import java.io.File
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

fun main(args: Array<String>) = runBlocking {

    if (args.firstOrNull() == "--release-probe") {
        require(args.size == 2) { "Expected packaged distribution directory" }
        runReleaseArtifactProbe(arrayOf(args[1]))
        return@runBlocking
    }

    val focus = DesktopFocus()
    // A login launch registered by WindowsStartupRegistration carries `--startup`; a manual
    // launch never does — even with `launchOnSystemStartup` enabled — so the setting alone
    // must never decide visibility (#226).
    val launchedFromSystemStartup = WindowsStartupRegistration.isStartupLaunch(args)
    // Hidden only when the window can actually be restored: without a tray the process would
    // be invisible with no recovery path, so fall back to a visible window.
    val startHidden = WindowsStartupRegistration.shouldStartHidden(
        launchedFromStartup = launchedFromSystemStartup,
        traySupported = SystemTray.isSupported()
    )

    if (!SingleInstanceGuard.tryLock(onFocusRequested = {
            SwingUtilities.invokeLater {
                focus.request()
            }
        })) {
        return@runBlocking
    }

    Runtime.getRuntime().addShutdownHook(Thread {
        SingleInstanceGuard.release()
    })

    AppUiSetup.setSystemProperties()
    AppUiSetup.setRenderingHints()

    // A data directory that cannot be created or written is reported rather than worked around. There
    // is no logger yet, and the fallback would be the one location the user did not choose, so the
    // message goes straight to stderr and to a dialog where there is a display for it.
    val dataLayout = try {
        AppDataLayout.resolveForCurrentProcess(LegacyDataConflictPrompt())
    } catch (failure: AppDataLayoutException) {
        System.err.println(failure.message)
        AppDataFailureDialog.show(failure)
        kotlin.system.exitProcess(1)
    }
    val appData = dataLayout.userDataRoot

    // Before the first logger is asked for. Logback reads its configuration lazily, on the first
    // SLF4J call, and `logback.xml` resolves the log directory from this property with a fallback
    // of a relative `logs/`. Setting it late means the fallback wins and the log lands in whatever
    // the working directory happens to be, which for a double-clicked JAR is anyone's guess.
    System.setProperty("logDir", File(appData, "logs").absolutePath)

    val logFactory = LogbackLoggerFactory()
    val logger     = logFactory.getLogger("Main")

    logger.info("QTranslate ${AppConstants.APP_VERSION} starting...")
    logger.info("Data mode: ${dataLayout.mode}")
    logger.info("Installation root: ${dataLayout.installationRoot?.absolutePath ?: "(none)"}")
    logger.info("App data directory: ${appData.absolutePath}")
    if (dataLayout.adoptedLegacyPortableData) {
        logger.info(
            "Existing data beside the application was kept and marked portable by writing " +
                    "${AppDataLayout.PORTABLE_MARKER}; nothing was moved or deleted."
        )
    }
    if (startHidden) {
        logger.info("Launched from Windows startup — starting hidden in the system tray")
    }

    val json         = Json { ignoreUnknownKeys = true; isLenient = true }
    val settingsRepo = SettingsRepository(appData, json, logFactory.getLogger("SettingsRepository"))

    var configLoadTimedOut = false
    val initialConfig = withTimeoutOrNull(AppConstants.CONFIG_LOAD_TIMEOUT_MS) {
        settingsRepo.loadInitialConfiguration()
    } ?: run {
        logger.warn("Configuration load timed out after ${AppConstants.CONFIG_LOAD_TIMEOUT_MS}ms — using defaults")
        configLoadTimedOut = true
        Configuration.DEFAULT
    }

    logger.info("Configuration loaded: theme=${initialConfig.themeId}, scale=${initialConfig.uiScale}")

    val stores = ProfileStores(appData, logFactory)
    var config = initialConfig
    var hidden = startHidden
    var editor: MainState? = null
    while (true) {
        val standby = runDesktopSession(
            config, hidden, editor, focus, dataLayout, logFactory, settingsRepo, stores, configLoadTimedOut
        )
        val action = standby.tray.awaitAction()
        SwingUtilities.invokeAndWait { standby.tray.remove() }
        if (action == StandbyTray.Action.EXIT) {
            if (standby.config.clearHistoryOnExit) {
                runCatching { stores.history.clearHistory() }.onFailure { logger.error("History cleanup failed", it) }
            }
            exitProcess(0)
        }
        config = standby.config
        hidden = !standby.wasVisible
        editor = standby.editor
        configLoadTimedOut = false
    }
}

// EDT only. A second launch must never wake a paused session or queue a delayed show.
internal class DesktopFocus {
    private var show: (() -> Unit)? = null
    private var starting = true
    private var pending = false

    fun request() {
        if (starting) pending = true else show?.invoke()
    }

    fun attach(present: () -> Unit) {
        show = present
        starting = false
        if (pending) present()
        pending = false
    }

    fun detach() {
        show = null
    }
}

private data class Standby(
    val tray: StandbyTray,
    val config: Configuration,
    val editor: MainState,
    val wasVisible: Boolean,
    val uiJob: Job
)

private suspend fun runDesktopSession(
    initialConfig: Configuration,
    startHidden: Boolean,
    editor: MainState?,
    focus: DesktopFocus,
    dataLayout: ResolvedAppData,
    logFactory: LoggerFactory,
    settingsRepo: SettingsRepository,
    stores: ProfileStores,
    configLoadTimedOut: Boolean
): Standby {
    val logger = logFactory.getLogger("Main")
    val paused = CompletableDeferred<Standby>()
    val deps = buildDependencies(
        appData          = dataLayout.userDataRoot,
        stores           = stores,
        restoredEditor   = editor,
        loggerFactory    = logFactory,
        settingsRepo     = settingsRepo,
        initialConfig    = initialConfig,
        installationRoot = dataLayout.installationRoot
    )
    if (editor == null) AppUiSetup.apply(initialConfig, deps.themeManager)

    // The single owner of application exit: every real exit route funnels into this through
    // MainAppFrame's onApplicationExit callback below.
    val applicationShutdown = ApplicationShutdown(
        persistWindowBounds = { size, position ->
            deps.settingsStore.persistScopedUpdateAndAwait {
                it.copy(mainWindowSize = size, mainWindowPosition = position)
            }
        },
        shutdownMainStore      = { deps.mainStore.onShutdown() },
        shutdownPluginManager  = { deps.pluginManager.shutdown() },
        closeHostHttpClient    = { deps.httpClient.close() },
        cancelAppScope         = { deps.appScope.cancel() },
        logger                 = logFactory.getLogger("ApplicationShutdown"),
        exit                   = { exitProcess(0) }
    )

    // The "launch on system startup" checkbox used to persist its flag without any code ever
    // acting on it, so enabling it on Windows changed nothing (#226). This keeps the per-user
    // startup entry in sync with the setting instead: the initial emission repairs a missing or
    // stale entry left by an older install location, and later emissions apply OK/Apply from the
    // settings dialog or any other save path. Best effort — a failure only logs, never blocks
    // startup. Windows-only; other platforms keep their previous behavior exactly.
    if (WindowsStartupRegistration.isSupported()) {
        val startupRegistration = WindowsStartupRegistration()
        deps.appScope.launch {
            settingsRepo.configuration
                .map { it.launchOnSystemStartup }
                .distinctUntilChanged()
                .collect { enabled ->
                    val synced = runCatching { startupRegistration.reconcile(enabled) }
                        .getOrDefault(false)
                    if (synced) {
                        logger.debug("Windows startup entry synced (enabled=$enabled)")
                    } else {
                        logger.warn("Windows startup entry could not be synced (enabled=$enabled)")
                    }
                }
        }
    }

    // Starting with defaults when settings existed is not a detail to leave in a log file. From
    // the user's side the app looks freshly installed, and the natural response — setting
    // everything up again — overwrites the file that still holds the original.
    settingsRepo.lastRecovery?.let { recovery ->
        logger.error("Configuration recovery: ${recovery.reason}")
        deps.notificationBus.post(
            AppNotification(
                type = NotificationType.ERROR,
                code = NotificationCode.Custom(
                    title = "Settings could not be loaded",
                    body = recovery.reason
                )
            )
        )
    }
    if (configLoadTimedOut) {
        deps.notificationBus.post(
            AppNotification(
                type = NotificationType.WARNING,
                code = NotificationCode.Custom(
                    title = "Settings took too long to load",
                    body = "QTranslate started with default settings so it would not hang. " +
                        "Your saved settings are still on disk — restarting may load them."
                )
            )
        )
    }

    // Only when the user has not chosen. Keying this off "en" meant an explicit choice of English
    // was read as no choice at all, so detection ran again on every launch and put the interface
    // back into the machine's language.
    val savedLanguage = if (initialConfig.interfaceLanguage.isBlank()) {
        OsLanguageDetector.detect(deps.localizationManager.availableLanguages)
    } else {
        LanguageCode(initialConfig.interfaceLanguage)
    }
    runCatching {
        deps.localizationManager.loadLanguage(savedLanguage)
        // The resolved tag, not the stored one, which is blank until the user chooses.
        logger.info("Interface language loaded: ${savedLanguage.tag}")
    }.onFailure { e ->
        logger.warn("Failed to load interface language '${savedLanguage.tag}': ${e.message}")
    }

    // The window is shown before plugins are loaded. Everything it needs to paint — theme,
    // scale and interface language — is already resolved, and services reach the UI through
    // SelectActiveServiceUseCase.observe(), so the selector and Plugins panel fill in on
    // their own as plugins finish initialising. Waiting here instead would leave the screen
    // empty for as long as the slowest plugin takes, and several do network work at startup.
    SwingUtilities.invokeLater {
        // Chosen before anything is drawn: icons are built once and held by the components
        // showing them, so this has to be set while there is still nothing on screen.
        // The folder the extra sets live in, beside languages and themes.
        IconSet.installTo(deps.appDataDirectory, dataLayout.installationRoot)
        IconSet.use(deps.settingsStore.state.value.workingConfiguration.iconSetId)

        val frame = MainAppFrame(
            mainStore        = deps.mainStore,
            settingsStore    = deps.settingsStore,
            iconManager      = deps.iconManager,
            themeManager     = deps.themeManager,
            localizer        = deps.localizationManager,
            pluginManager    = deps.pluginManager,
            notificationBus  = deps.notificationBus,
            logger           = logFactory.getLogger("MainAppFrame"),
            initiallyHidden  = startHidden,
            appSecrets       = deps.appSecrets,
            translateString  = { text, target ->
                deps.translateStringUseCase(text, target).fold(
                    success = { Result.success(it) },
                    failure = { Result.failure(IllegalStateException(it.message)) }
                )
            },
            onApplicationExit = { size, position -> applicationShutdown.requestShutdown(size, position) },
            onPause = { tray, size, position, visible, uiJob ->
                focus.detach()
                val saved = deps.settingsStore.state.value.originalConfiguration
                val snapshot = deps.mainStore.editorSnapshot()
                deps.appScope.cancel()
                paused.complete(
                    Standby(
                        tray, saved.copy(mainWindowSize = size, mainWindowPosition = position),
                        snapshot, visible, uiJob
                    )
                )
            }
        )
        logger.info("Main window launched")

        focus.attach(frame::showAndFocus)
    }

    logger.info("Loading plugins...")
    val discovery = deps.appScope.launch {
        runCatching { deps.pluginManager.loadAndProcessPlugins() }
            .onSuccess { logger.info("Plugins loaded successfully") }
            .onFailure {
                if (it !is CancellationException) logger.error("Failed to load plugins", it)
                throw CancellationException("Plugin discovery incomplete").apply { initCause(it) }
            }
    }

    val standby = paused.await()
    deps.stopForStandby(discovery)
    standby.uiJob.join()
    runCatching {
        deps.settingsStore.persistScopedUpdateAndAwait {
            it.copy(mainWindowSize = standby.config.mainWindowSize, mainWindowPosition = standby.config.mainWindowPosition)
        }
    }.onFailure { logger.error("Could not save window bounds", it) }
    logger.info("Standby ready")
    return standby.copy(config = deps.settingsStore.state.value.originalConfiguration)
}

internal suspend fun AppDependencies.stopForStandby(discovery: Job) {
    appScope.cancel()
    mainStore.onShutdown(exiting = false)
    appScope.coroutineContext.job.join()
    try {
        pluginManager.shutdown(saveRegistry = !discovery.isCancelled)
    } finally {
        httpClient.close()
    }
}

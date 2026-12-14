package com.github.ahatem.qtranslate.core.main.mvi

import com.github.ahatem.qtranslate.api.core.Logger
import com.github.ahatem.qtranslate.api.plugin.Service
import com.github.ahatem.qtranslate.api.plugin.ServiceError
import com.github.ahatem.qtranslate.api.plugin.ServiceRole
import com.github.ahatem.qtranslate.api.plugin.SupportedLanguages
import com.github.ahatem.qtranslate.api.tts.TTSAudio
import com.github.ahatem.qtranslate.api.translator.TranslationRequest
import com.github.ahatem.qtranslate.api.translator.TranslationResponse
import com.github.ahatem.qtranslate.api.translator.Translator
import com.github.ahatem.qtranslate.core.audio.AudioPlayer
import com.github.ahatem.qtranslate.core.document.DocumentTranslationUseCase
import com.github.ahatem.qtranslate.core.history.HistoryRepository
import com.github.ahatem.qtranslate.core.history.HistorySnapshot
import com.github.ahatem.qtranslate.core.main.domain.usecase.CheckForUpdatesUseCase
import com.github.ahatem.qtranslate.core.main.domain.usecase.FetchInlineDefinitionUseCase
import com.github.ahatem.qtranslate.core.main.domain.usecase.HandleTextToSpeechUseCase
import com.github.ahatem.qtranslate.core.main.domain.usecase.LookupWordUseCase
import com.github.ahatem.qtranslate.core.main.domain.usecase.OcrAndTranslateUseCase
import com.github.ahatem.qtranslate.core.main.domain.usecase.ParallelComparisonUseCase
import com.github.ahatem.qtranslate.core.main.domain.usecase.PerformSpellCheckUseCase
import com.github.ahatem.qtranslate.core.main.domain.usecase.RewriteUseCase
import com.github.ahatem.qtranslate.core.main.domain.usecase.SearchImagesUseCase
import com.github.ahatem.qtranslate.core.main.domain.usecase.SelectActiveServiceUseCase
import com.github.ahatem.qtranslate.core.main.domain.usecase.SummarizeUseCase
import com.github.ahatem.qtranslate.core.main.domain.usecase.SwapLanguagesUseCase
import com.github.ahatem.qtranslate.core.main.domain.usecase.TranslateTextUseCase
import com.github.ahatem.qtranslate.core.settings.data.ActiveServiceManager
import com.github.ahatem.qtranslate.core.settings.data.AutoCopyTranslation
import com.github.ahatem.qtranslate.core.settings.data.Configuration
import com.github.ahatem.qtranslate.core.settings.data.ServicePreset
import com.github.ahatem.qtranslate.core.shared.logging.LoggerFactory
import com.github.ahatem.qtranslate.core.shared.notification.NotificationBus
import com.github.ahatem.qtranslate.core.updater.Updater
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import java.nio.file.Files
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The store decides; the UI owns the clipboard. These assert the events the store actually emits,
 * through the real dispatch path.
 *
 * Request ownership is proved in TranslationCompletionAutoCopyTest; what matters here is that a
 * result the store is handed turns into the right event.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MainStoreAutoCopyTest {

    @Test
    fun `manual translate consumes the pending edit and still copies once`() = runTest {
        val fixture = Fixture(this, AutoCopyTranslation.ALL, instant = true)
        try {
            fixture.store.dispatch(MainIntent.UpdateInputText("hello"))
            runCurrent()
            fixture.copiedAfter { fixture.store.dispatch(MainIntent.Translate()) }
            advanceUntilIdle()
            assertEquals(listOf("hello"), fixture.requests)
            assertEquals(listOf("t:hello"), fixture.recordedCopies())
        } finally {
            fixture.cleanUp()
        }
    }

    @Test
    fun `closing a completed popup before debounce does not translate again`() = runTest {
        val fixture = Fixture(this, AutoCopyTranslation.ALL, instant = true)
        try {
            fixture.store.dispatch(MainIntent.ShowQuickTranslate("hello"))
            runCurrent()
            fixture.store.dispatch(MainIntent.HideQuickTranslate)
            advanceUntilIdle()
            assertEquals(listOf("hello"), fixture.requests)
            assertEquals(false, fixture.store.state.value.isQuickTranslateDialogVisible)
        } finally {
            fixture.cleanUp()
        }
    }

    @Test
    fun `dismiss before queued popup starts leaves the popup closed without a request`() = runTest {
        val fixture = Fixture(this, AutoCopyTranslation.ALL)
        try {
            fixture.store.dispatch(MainIntent.ShowQuickTranslate("hello"))
            fixture.store.dispatch(MainIntent.HideQuickTranslate)
            advanceUntilIdle()
            assertEquals(emptyList(), fixture.requests)
            assertEquals(false, fixture.store.state.value.isQuickTranslateDialogVisible)
            assertEquals(emptyList(), fixture.recordedCopies())
        } finally {
            fixture.cleanUp()
        }
    }

    @Test
    fun `restoring history supersedes pending typing without calling the provider`() = runTest {
        val fixture = Fixture(this, AutoCopyTranslation.ALL, instant = true)
        try {
            fixture.store.dispatch(MainIntent.UpdateInputText("draft"))
            runCurrent()
            val entry = HistorySnapshot("hello", "saved", "en", "zh", "t")
            fixture.store.dispatch(MainIntent.RestoreHistoryEntry(entry))
            advanceUntilIdle()
            assertEquals(emptyList(), fixture.requests)
            assertEquals("saved", fixture.store.state.value.translatedText)
        } finally {
            fixture.cleanUp()
        }
    }

    @Test
    fun `cancel during debounce prevents a request but later edits still translate`() = runTest {
        val fixture = Fixture(this, AutoCopyTranslation.ALL, instant = true)
        try {
            fixture.store.dispatch(MainIntent.UpdateInputText("draft"))
            runCurrent()
            fixture.store.dispatch(MainIntent.CancelTranslation)
            advanceUntilIdle()
            assertEquals(emptyList(), fixture.requests)
            fixture.store.dispatch(MainIntent.UpdateInputText("second"))
            fixture.store.dispatch(MainIntent.UpdateInputText("third"))
            advanceUntilIdle()
            assertEquals(listOf("third"), fixture.requests)
            assertEquals("t:third", fixture.store.state.value.translatedText)
        } finally {
            fixture.cleanUp()
        }
    }

    @Test
    fun `superseded replacement cannot paste the new popup result`() = runTest {
        val fixture = Fixture(this, AutoCopyTranslation.ALL, slowText = "first")
        try {
            fixture.store.dispatch(MainIntent.ReplaceWithTranslation("first"))
            runCurrent()
            assertEquals(true, fixture.store.state.value.isReplacingSelection)
            fixture.copiedAfter { fixture.store.dispatch(MainIntent.ShowQuickTranslate("second")) }
            advanceUntilIdle()
            assertEquals(listOf("first", "second"), fixture.requests)
            assertEquals(false, fixture.store.state.value.isReplacingSelection)
            assertEquals(emptyList(), fixture.pastes())
            assertEquals(listOf("t:second"), fixture.recordedCopies())
        } finally {
            fixture.cleanUp()
        }
    }

    @Test
    fun `cancel before replacement starts sends neither request nor paste`() = runTest {
        val fixture = Fixture(this, AutoCopyTranslation.ALL)
        try {
            fixture.store.dispatch(MainIntent.ReplaceWithTranslation("first"))
            fixture.store.dispatch(MainIntent.CancelTranslation)
            advanceUntilIdle()
            assertEquals(emptyList(), fixture.requests)
            assertEquals(emptyList(), fixture.pastes())
        } finally {
            fixture.cleanUp()
        }
    }

    @Test
    fun `rapid selections retain only the latest request and preserve a pin`() = runTest {
        val fixture = Fixture(this, AutoCopyTranslation.ALL)
        try {
            fixture.copiedAfter { fixture.store.dispatch(MainIntent.ShowQuickTranslate("start")) }
            fixture.store.dispatch(MainIntent.ToggleQuickTranslateDialogPin)
            fixture.copiedAfter {
                repeat(20) { fixture.store.dispatch(MainIntent.ShowQuickTranslate("word $it")) }
            }
            advanceUntilIdle()
            assertEquals(listOf("start", "word 19"), fixture.requests)
            assertEquals("t:word 19", fixture.store.state.value.translatedText)
            assertEquals(true, fixture.store.state.value.isQuickTranslateDialogPinned)
            assertEquals(listOf("t:start", "t:word 19"), fixture.recordedCopies())
        } finally {
            fixture.cleanUp()
        }
    }

    @Test
    fun `late popup dismissal does not cancel the main request that took over`() = runTest {
        val fixture = Fixture(this, AutoCopyTranslation.ALL, slowText = "main")
        try {
            fixture.copiedAfter { fixture.store.dispatch(MainIntent.ShowQuickTranslate("quick")) }
            fixture.copiedAfter {
                fixture.store.dispatch(MainIntent.UpdateInputText("main"))
                fixture.store.dispatch(MainIntent.Translate())
                runCurrent()
                fixture.store.dispatch(MainIntent.HideQuickTranslate)
            }
            assertEquals(listOf("quick", "main"), fixture.requests)
            assertEquals("t:main", fixture.store.state.value.translatedText)
            assertEquals(false, fixture.store.state.value.isQuickTranslateDialogVisible)
        } finally {
            fixture.cleanUp()
        }
    }

    @Test
    fun `cancel a running popup and keep later edits functional`() = runTest {
        val fixture = Fixture(this, AutoCopyTranslation.ALL, instant = true, slowText = "slow")
        try {
            fixture.store.dispatch(MainIntent.ShowQuickTranslate("slow"))
            runCurrent()
            assertEquals(true, fixture.store.state.value.isLoading)
            fixture.store.dispatch(MainIntent.HideQuickTranslate)
            fixture.store.dispatch(MainIntent.UpdateInputText("next"))
            advanceUntilIdle()
            assertEquals(listOf("slow", "next"), fixture.requests)
            assertEquals("t:next", fixture.store.state.value.translatedText)
            assertEquals(emptyList(), fixture.recordedCopies())
        } finally {
            fixture.cleanUp()
        }
    }

    @Test
    fun `editing or requesting another quick translation immediately clears comparison rows`() = runTest {
        for (instant in listOf(false, true)) {
            val fixture = Fixture(this, AutoCopyTranslation.ALL, instant = instant, compare = true)
            try {
                val store = fixture.store
                fixture.copiedAfter { store.dispatch(MainIntent.ShowQuickTranslate("hello")) }
                runCurrent()
                assertEquals("other:hello", store.state.value.comparisonResults.single().text)
                store.dispatch(MainIntent.RetranslateQuickTranslate)
                assertEquals(emptyList(), store.state.value.comparisonResults)
                runCurrent()
                assertEquals("other:hello", store.state.value.comparisonResults.single().text)
                store.dispatch(MainIntent.UpdateInputText("new input"))
                assertEquals(emptyList(), store.state.value.comparisonResults)
            } finally {
                fixture.cleanUp()
            }
        }
    }

    @Test
    fun `an eligible main translation emits one copy event carrying the result`() = runTest {
        val fixture = Fixture(this, AutoCopyTranslation.ALL)
        try {
            val copied = fixture.copiedAfter {
                fixture.store.dispatch(MainIntent.UpdateInputText("hello"))
                fixture.store.dispatch(MainIntent.Translate())
            }

            assertEquals("t:hello", copied)
        } finally {
            fixture.cleanUp()
        }
    }

    @Test
    fun `a quick translation emits one copy event`() = runTest {
        val fixture = Fixture(this, AutoCopyTranslation.QUICK_TRANSLATE_ONLY)
        try {
            val copied = fixture.copiedAfter {
                fixture.store.dispatch(MainIntent.ShowQuickTranslate("hello"))
            }

            assertEquals("t:hello", copied)
        } finally {
            fixture.cleanUp()
        }
    }

    @Test
    fun `an internal refresh emits nothing under all`() = runTest {
        val fixture = Fixture(this, AutoCopyTranslation.ALL)
        try {
            // The extra-output fallback has no translated result to work from, so it falls back to
            // a full translation: internal support work, not something to be handed over.
            fixture.store.dispatch(MainIntent.UpdateInputText("hello"))
            fixture.store.dispatch(MainIntent.RefreshExtraOutput(null))
            advanceUntilIdle()

            assertEquals(emptyList(), fixture.recordedCopies())
        } finally {
            fixture.cleanUp()
        }
    }

    @Test
    fun `a failed translation emits nothing`() = runTest {
        val fixture = Fixture(this, AutoCopyTranslation.ALL, failing = true)
        try {
            fixture.store.dispatch(MainIntent.UpdateInputText("hello"))
            fixture.store.dispatch(MainIntent.Translate())
            advanceUntilIdle()

            assertEquals(emptyList(), fixture.recordedCopies())
        } finally {
            fixture.cleanUp()
        }
    }

    @Test
    fun `a blank result emits nothing`() = runTest {
        val fixture = Fixture(this, AutoCopyTranslation.ALL, blank = true)
        try {
            fixture.store.dispatch(MainIntent.UpdateInputText("hello"))
            fixture.store.dispatch(MainIntent.Translate())
            advanceUntilIdle()

            assertEquals(emptyList(), fixture.recordedCopies())
        } finally {
            fixture.cleanUp()
        }
    }

    @Test
    fun `instant translation emits nothing even under all`() = runTest {
        val fixture = Fixture(this, AutoCopyTranslation.ALL, instant = true)
        try {
            fixture.store.dispatch(MainIntent.UpdateInputText("hello"))
            advanceUntilIdle()

            assertEquals(emptyList(), fixture.recordedCopies())
        } finally {
            fixture.cleanUp()
        }
    }

    @Test
    fun `the setting off emits nothing`() = runTest {
        val fixture = Fixture(this, AutoCopyTranslation.OFF)
        try {
            fixture.store.dispatch(MainIntent.UpdateInputText("hello"))
            fixture.store.dispatch(MainIntent.Translate())
            advanceUntilIdle()

            assertEquals(emptyList(), fixture.recordedCopies())
        } finally {
            fixture.cleanUp()
        }
    }

    @Test
    fun `replacing the selection pastes and does not copy`() = runTest {
        val fixture = Fixture(this, AutoCopyTranslation.ALL)
        try {
            fixture.pastedAfter { fixture.store.dispatch(MainIntent.ReplaceWithTranslation("hello")) }

            assertEquals(
                emptyList(),
                fixture.recordedCopies(),
                "the result is delivered by pasting rather than copied"
            )
        } finally {
            fixture.cleanUp()
        }
    }

    /**
     * A MainStore wired to test translators. Auto-update checks are off and no TTS or OCR service
     * is registered, so nothing reaches the network.
     *
     * The store observes several flows for the life of the application, so the fixture gives it a
     * scope of its own and cancels that at the end.
     */
    private class Fixture(
        private val testScope: TestScope,
        autoCopy: AutoCopyTranslation,
        failing: Boolean = false,
        blank: Boolean = false,
        instant: Boolean = false,
        slowText: String? = null,
        compare: Boolean = false
    ) {
        private val scope = CoroutineScope(
            SupervisorJob() + testScope.coroutineContext[ContinuationInterceptor]!!
        )
        private val directory = Files.createTempDirectory("qtranslate-mainstore-autocopy").toFile()
        private val httpClient = HttpClient()
        private val translator = EchoTranslator(failing, blank, slowText)
        private val services = MutableStateFlow(buildMap<String, Service> {
            put(translator.key, translator)
            if (compare) put("other", EchoTranslator(false, false, null, key = "other"))
        })
        private val history = HistoryRepository(directory, SILENT_LOGGER, Json)
        val requests get() = translator.requests
        private val preset = ServicePreset(
            id = "preset",
            name = "preset",
            selectedServices = mapOf(ServiceRole.TRANSLATOR to translator.key),
            comparisonTranslatorIds = if (compare) listOf("other") else emptyList(),
        )
        private val settings = MutableStateFlow(
            Configuration.DEFAULT.copy(
                servicePresets = listOf(preset),
                activeServicePresetId = preset.id,
                autoCopyTranslation = autoCopy,
                autoCheckForUpdates = false,
                isInstantTranslationEnabled = instant,
            )
        )
        private val manager = ActiveServiceManager(services, settings)

        val store = MainStore(
            scope = scope,
            settingsState = settings,
            historyRepository = history,
            checkForUpdatesUseCase = CheckForUpdatesUseCase(
                currentVersion = "0.0.0",
                settingsState = settings,
                updater = Updater("ahatem", "QTranslate", httpClient, SILENT_LOGGER),
                notificationBus = NotificationBus(),
                loggerFactory = SILENT_FACTORY,
            ),
            handleTextToSpeechUseCase = HandleTextToSpeechUseCase(manager, settings, SilentAudioPlayer, SILENT_FACTORY),
            performSpellCheckUseCase = PerformSpellCheckUseCase(manager, SILENT_FACTORY),
            selectActiveServiceUseCase = SelectActiveServiceUseCase(
                activeServices = services,
                settingsState = settings,
                activeServiceManager = manager,
                scope = scope,
                loggerFactory = SILENT_FACTORY,
            ),
            translateTextUseCase = TranslateTextUseCase(
                scope = scope,
                settingsState = settings,
                activeServiceManager = manager,
                historyRepository = history,
                summarizeUseCase = SummarizeUseCase(manager, SILENT_FACTORY),
                rewriteUseCase = RewriteUseCase(manager, SILENT_FACTORY),
                loggerFactory = SILENT_FACTORY,
                parallelComparisonUseCase = ParallelComparisonUseCase(scope, manager, SILENT_FACTORY),
            ),
            swapLanguagesUseCase = SwapLanguagesUseCase(),
            ocrAndTranslateUseCase = OcrAndTranslateUseCase(manager, SILENT_FACTORY),
            summarizeUseCase = SummarizeUseCase(manager, SILENT_FACTORY),
            rewriteUseCase = RewriteUseCase(manager, SILENT_FACTORY),
            lookupWordUseCase = LookupWordUseCase(scope, manager, SILENT_FACTORY),
            searchImagesUseCase = SearchImagesUseCase(scope, manager, SILENT_FACTORY),
            fetchInlineDefinitionUseCase = FetchInlineDefinitionUseCase(scope, manager, SILENT_FACTORY),
            documentTranslationUseCase = DocumentTranslationUseCase(manager, SILENT_FACTORY),
        )

        private val seen = mutableListOf<MainEvent>()

        /**
         * Events as they are emitted. One collector feeds both the recorded history and the awaits
         * below: [MainStore.events] is a channel-backed flow, so a second subscriber would take
         * events away from the first rather than see a copy of them.
         */
        private val emitted = Channel<MainEvent>(Channel.UNLIMITED)
        private val emittedEvents = emitted.receiveAsFlow()
        private val recorder = scope.launch {
            store.events.collect {
                seen += it
                emitted.send(it)
            }
        }

        /**
         * Runs [block] with a subscription already in place and waits for the copy event it is
         * expected to produce. Subscribing first is what makes this deterministic: an event emitted
         * before the wait is still buffered, so nothing is lost and no scheduler ordering is relied
         * upon.
         *
         * @return the text of the first copy event.
         */
        suspend fun copiedAfter(block: () -> Unit): String {
            val arrival = testScope.async {
                emittedEvents.filterIsInstance<MainEvent.CopyToClipboard>().first().text
            }
            testScope.runCurrent()
            block()
            return arrival.await()
        }

        /** As [copiedAfter], for the paste path. */
        suspend fun pastedAfter(block: () -> Unit) {
            val arrival = testScope.async {
                emittedEvents.filterIsInstance<MainEvent.PasteTranslation>().first()
            }
            testScope.runCurrent()
            block()
            arrival.await()
            testScope.advanceUntilIdle()
        }

        /** Copy events observed so far, for flows that are expected to produce none. */
        fun recordedCopies(): List<String> =
            seen.filterIsInstance<MainEvent.CopyToClipboard>().map { it.text }

        fun pastes(): List<String> =
            seen.filterIsInstance<MainEvent.PasteTranslation>().map { it.translatedText }

        fun cleanUp() {
            recorder.cancel()
            emitted.cancel()
            scope.cancel()
            httpClient.close()
            directory.deleteRecursively()
        }
    }

    private class EchoTranslator(
        private val failing: Boolean,
        private val blank: Boolean,
        private val slowText: String?,
        override val key: String = "t"
    ) : Translator {
        override val name = key
        override val version = "test"
        override val supportedLanguages = SupportedLanguages.All

        val requests = mutableListOf<String>()

        override suspend fun translate(request: TranslationRequest): Result<TranslationResponse, ServiceError> {
            requests += request.text
            if (request.text == slowText) delay(2000)
            return when {
                failing -> Err(ServiceError.NetworkError("down"))
                blank -> Ok(TranslationResponse("   "))
                else -> Ok(TranslationResponse("$key:${request.text}"))
            }
        }
    }

    private object SilentAudioPlayer : AudioPlayer {
        override val isPlaying: StateFlow<Boolean> = MutableStateFlow(false)
        override fun play(audio: TTSAudio.Bytes) = Unit
        override fun stop() = Unit
        override fun close() = Unit
    }

    private companion object {
        val SILENT_LOGGER = object : Logger {
            override fun debug(message: String) = Unit
            override fun info(message: String) = Unit
            override fun warn(message: String) = Unit
            override fun error(message: String, error: Throwable?) = Unit
        }

        val SILENT_FACTORY = object : LoggerFactory {
            override fun getLogger(name: String): Logger = SILENT_LOGGER
        }
    }
}

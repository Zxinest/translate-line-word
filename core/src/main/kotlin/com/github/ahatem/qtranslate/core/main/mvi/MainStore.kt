package com.github.ahatem.qtranslate.core.main.mvi

import com.github.ahatem.qtranslate.api.language.LanguageCode
import com.github.ahatem.qtranslate.api.plugin.NotificationType
import com.github.ahatem.qtranslate.api.plugin.ServiceRole
import com.github.ahatem.qtranslate.api.spellchecker.Correction
import com.github.ahatem.qtranslate.core.document.DocumentTranslationException
import com.github.ahatem.qtranslate.core.document.DocumentTranslationRequest
import com.github.ahatem.qtranslate.core.document.DocumentTranslationUseCase
import com.github.ahatem.qtranslate.core.history.HistoryRepository
import com.github.ahatem.qtranslate.core.history.HistorySnapshot
import com.github.ahatem.qtranslate.core.localization.getDisplayName
import com.github.ahatem.qtranslate.core.main.domain.language.LanguageSelectionCompat
import com.github.ahatem.qtranslate.core.main.domain.usecase.*
import com.github.ahatem.qtranslate.core.settings.data.Configuration
import com.github.ahatem.qtranslate.core.settings.data.LayoutPresetIds
import com.github.ahatem.qtranslate.core.settings.data.effectiveLayoutPresetId
import com.github.ahatem.qtranslate.core.settings.data.isComparisonEligible
import com.github.ahatem.qtranslate.core.settings.data.ExtraOutputRequest
import com.github.ahatem.qtranslate.core.settings.data.SelectionReadSource
import com.github.ahatem.qtranslate.core.settings.data.TextSource
import com.github.ahatem.qtranslate.core.shared.AppConstants
import com.github.ahatem.qtranslate.core.shared.StatusCode
import com.github.ahatem.qtranslate.core.shared.arch.Store
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference

private data class ComparisonConfigKey(
    val activePresetId: String?,
    val primaryTranslatorId: String?,
    val comparisonTranslatorIds: List<String>,
    val translationRules: List<com.github.ahatem.qtranslate.core.settings.data.TranslationRule>,
    val disabledServices: Set<String>
)

internal data class SpellCheckInput(
    val text: String,
    val sourceLanguage: LanguageCode,
    val detectedSourceLanguage: LanguageCode?,
    val isEnabled: Boolean,
) {
    fun matches(state: MainState, enabled: Boolean): Boolean = this == from(state, enabled)

    companion object {
        fun from(state: MainState, enabled: Boolean) = SpellCheckInput(
            state.inputText,
            state.sourceLanguage,
            state.detectedSourceLanguage.takeIf { state.sourceLanguage == LanguageCode.AUTO },
            enabled,
        )
    }
}

internal fun spellCheckInputs(states: Flow<MainState>, enabled: Flow<Boolean>): Flow<SpellCheckInput> =
    combine(
        states.map { SpellCheckInput.from(it, false) }.distinctUntilChanged(),
        enabled.distinctUntilChanged(),
    ) { input, isEnabled -> input.copy(isEnabled = isEnabled) }.distinctUntilChanged()

internal fun MainState.clearSpellCorrectionsForInputChange(previous: SpellCheckInput?, incoming: SpellCheckInput): MainState =
    if (previous != null && previous != incoming) copy(spellCheckCorrections = emptyList()) else this

/**
 * MVI store for the main translation screen.
 *
 * ### Responsibilities
 * - Owning [MainState] and exposing it as a [StateFlow]
 * - Routing [MainIntent]s to the appropriate use cases
 * - Emitting one-shot [MainEvent]s for the UI (e.g. status bar messages)
 * - Setting up background observers for instant translation and spell checking
 *
 * ### Dispatch model
 * Simple synchronous state mutations (text input, language selection, etc.) are
 * applied directly via [MutableStateFlow.update] without launching a coroutine.
 * Only intents that require suspend operations launch on [scope].
 * This prevents out-of-order state updates from rapid synchronous dispatches.
 *
 * ### OCR flow
 * [MainIntent.OcrAndTranslateImage] extracts text via [OcrAndTranslateUseCase],
 * writes the result into [MainState.inputText], then triggers translation — the
 * same path as if the user had typed the text manually.
 */
class MainStore(
    private val scope: CoroutineScope,
    private val settingsState: StateFlow<Configuration>,
    private val historyRepository: HistoryRepository,
    private val checkForUpdatesUseCase: CheckForUpdatesUseCase,
    private val handleTextToSpeechUseCase: HandleTextToSpeechUseCase,
    private val performSpellCheckUseCase: PerformSpellCheckUseCase,
    private val selectActiveServiceUseCase: SelectActiveServiceUseCase,
    private val translateTextUseCase: TranslateTextUseCase,
    private val swapLanguagesUseCase: SwapLanguagesUseCase,
    private val ocrAndTranslateUseCase: OcrAndTranslateUseCase,
    private val summarizeUseCase: SummarizeUseCase,
    private val rewriteUseCase: RewriteUseCase,
    private val lookupWordUseCase: LookupWordUseCase,
    private val searchImagesUseCase: SearchImagesUseCase,
    private val fetchInlineDefinitionUseCase: FetchInlineDefinitionUseCase,
    private val documentTranslationUseCase: DocumentTranslationUseCase,
    restoredEditor: MainState? = null
) : Store<MainState, MainIntent, MainEvent> {

    private var documentTranslationJob: Job? = null
    private var documentTranslationGeneration = 0L
    // Capture ownership at dispatch, before background coroutines can run out of order.
    private data class Request(val id: Long, val quick: Boolean)
    private val latest = AtomicReference(Request(0, false))
    // Only edits can schedule instant translation. Restoring a snapshot, showing a
    // selection or publishing a result must never generate another provider request.
    private class Edit(val text: String, val request: Request)
    private val pendingEdit = MutableStateFlow<Edit?>(null)

    private val _state = MutableStateFlow(
        restoredEditor ?: MainState(
            isLookupDockOpen         = settingsState.value.showDictionaryPanel,
            isQuickDictionaryPinned  = settingsState.value.isQuickDictionaryPinned,
            targetLanguage           = LanguageCode(settingsState.value.preferredTargetLanguage),
            sourceLanguage           = LanguageCode(settingsState.value.preferredSourceLanguage)
        )
    )
    override val state: StateFlow<MainState> = _state.asStateFlow()

    private val _eventChannel = Channel<MainEvent>(Channel.BUFFERED)
    override val events: Flow<MainEvent> = _eventChannel.receiveAsFlow()

    init {
        loadInitialHistory()
        observeAvailableServices()
        observeInstantTranslation()
        observeSpellChecking(restoredEditor)
        observeTtsPlayback()
        observeComparisonConfiguration()
        observeComparisonEligibility()
        if (restoredEditor == null) checkForUpdates()
    }

    // -------------------------------------------------------------------------
    // Init observers
    // -------------------------------------------------------------------------

    private fun loadInitialHistory() {
        scope.launch {
            val history = historyRepository.loadHistory()
            _state.update { it.copy(history = history, historyIndex = history.size) }
        }
    }

    private fun observeAvailableServices() {
        scope.launch {
            selectActiveServiceUseCase.observe().collect { selection ->
                _state.update { current ->
                    val advertised = LanguageSelectionCompat.visibleLanguages(
                        selection.availableLanguages,
                        listOf(current.targetLanguage, current.sourceLanguage)
                    )
                    val sortedLanguages = advertised.sortedWith(
                        compareBy<LanguageCode> { lc -> lc.tag != "auto" }
                            .thenBy { lc -> lc.getDisplayName() }
                    )

                    // If the previously selected target language is not available in the new
                    // list (e.g. because pinnedLanguages hides it, or the translator doesn't
                    // support it), fall back to the saved preference then to the first available
                    // non-auto language so the user is never silently translated to the wrong language.
                    val targetLang = LanguageSelectionCompat.resolveTargetLanguage(
                        current.targetLanguage,
                        sortedLanguages,
                        settingsState.value.preferredTargetLanguage
                    )

                    current.copy(
                        availableServices  = selection.availableServices,
                        availableLanguages = sortedLanguages,
                        serviceOptions     = selection.serviceOptions,
                        targetLanguage     = targetLang
                    )
                }
            }
        }
    }

    @OptIn(FlowPreview::class)
    private fun observeInstantTranslation() {
        scope.launch {
            pendingEdit.debounce(AppConstants.INSTANT_TRANSLATION_DEBOUNCE_MS).collect { edit ->
                if (edit == null || !pendingEdit.compareAndSet(edit, null)) return@collect
                val current = _state.value
                if (settingsState.value.isInstantTranslationEnabled && !current.isQuickTranslateDialogVisible &&
                    current.inputText == edit.text
                ) {
                    translateText(TranslationOrigin.INSTANT, request = edit.request)
                }
            }
        }
    }

    private fun onEdited(text: String) {
        if (!settingsState.value.isInstantTranslationEnabled) {
            pendingEdit.value = null
            clearComparisonState()
            return
        }
        val request = supersedeTranslation()
        if (text.isBlank()) {
            _state.update {
                it.copy(translatedText = "", extraOutputText = "", translationFailed = false, detectedSourceLanguage = null)
            }
        } else if (text.length >= AppConstants.INSTANT_TRANSLATE_MIN_CHARS && !_state.value.isQuickTranslateDialogVisible) {
            pendingEdit.value = Edit(text, request)
        }
    }

    private fun supersedeTranslation(quick: Boolean = false): Request {
        pendingEdit.value = null
        val request = latest.updateAndGet { Request(it.id + 1, quick) }
        translateTextUseCase.cancel()
        _state.update {
            // A pending popup opens when loading ends. Keep it pending across two
            // consecutive Quick requests so it cannot flash an empty result.
            it.copy(
                comparisonResults = emptyList(),
                isReplacingSelection = false,
                isLoading = quick && it.isLoading,
                isExtraOutputLoading = false
            )
        }
        return request
    }

    /** Mirrors [HandleTextToSpeechUseCase.isPlaying] into [MainState.isTtsPlaying]
     *  so the UI can reactively toggle listen ↔ stop buttons. */
    private fun observeTtsPlayback() {
        scope.launch {
            handleTextToSpeechUseCase.isPlaying.collect { playing ->
                _state.update { it.copy(isTtsPlaying = playing) }
            }
        }
    }

    private fun observeComparisonConfiguration() {
        scope.launch {
            settingsState
                .map { config ->
                    val preset = config.getActivePreset()
                    ComparisonConfigKey(
                        activePresetId = config.activeServicePresetId,
                        primaryTranslatorId = preset?.selectedServices?.get(ServiceRole.TRANSLATOR),
                        comparisonTranslatorIds = preset?.comparisonTranslatorIds.orEmpty(),
                        translationRules = config.translationRules,
                        disabledServices = config.disabledServices
                    )
                }
                .distinctUntilChanged()
                .drop(1)
                .collect { clearComparisonState() }
        }
    }

    /**
     * Announces the deterministic Classic fallback once per entry: a requested
     * Comparison with fewer than two effective translators shows Classic
     * without rewriting the saved preference. Edge-triggered, so staying
     * ineligible never spams; recovering eligibility re-arms the notice.
     * Fires on subscribe too, covering startup with a stale saved layout.
     */
    private var comparisonFallbackAnnounced = false

    private fun observeComparisonEligibility() {
        scope.launch {
            combine(
                settingsState,
                state.map { it.availableServices }
            ) { config, services ->
                val availableIds = services
                    .filter { it.type == ServiceRole.TRANSLATOR }
                    .map { it.id }
                config.layoutPresetId == LayoutPresetIds.COMPARISON &&
                    !config.isComparisonEligible(availableIds)
            }
                .distinctUntilChanged()
                .collect { needsFallback ->
                    if (shouldAnnounceComparisonFallback(needsFallback, comparisonFallbackAnnounced)) {
                        comparisonFallbackAnnounced = true
                        updateStatusBar(
                            StatusCode.ComparisonNeedsTwoTranslators,
                            NotificationType.WARNING,
                            true
                        )
                    } else if (!needsFallback) {
                        comparisonFallbackAnnounced = false
                    }
                }
        }
    }

    private fun availableTranslatorIds(): List<String> = _state.value.availableTranslatorIds

    private fun mainComparisonPolicy(): ComparisonPolicy {
        val config = settingsState.value
        return mainTranslationComparisonPolicy(config.effectiveLayoutPresetId(availableTranslatorIds()))
    }

    private fun quickComparisonPolicy(): ComparisonPolicy =
        quickTranslationComparisonPolicy(settingsState.value.isComparisonEligible(availableTranslatorIds()))

    @OptIn(FlowPreview::class)
    private fun observeSpellChecking(restoredEditor: MainState?) {
        scope.launch {
            var previous: SpellCheckInput? = null
            spellCheckInputs(state, settingsState.map { it.isSpellCheckingEnabled })
                // Never submit the restored text. An immediate edit before collection starts
                // must still reach the spelling service.
                .dropWhile { restoredEditor != null && it.matches(restoredEditor, it.isEnabled) }
                .onEach { input ->
                    _state.update { it.clearSpellCorrectionsForInputChange(previous, input) }
                    previous = input
                }
                .debounce(AppConstants.SPELL_CHECK_DEBOUNCE_MS)
                .collectLatest(::handleSpellCheck)
        }
    }

    private fun checkForUpdates() {
        scope.launch {
            checkForUpdatesUseCase(onStatusUpdate = ::updateStatusBar)
        }
    }

    // -------------------------------------------------------------------------
    // Intent dispatch
    // -------------------------------------------------------------------------

    override fun dispatch(intent: MainIntent) {
        if (scope.coroutineContext[Job]?.isActive == false) return
        when (intent) {

            // ---- Synchronous state mutations — no coroutine needed ----

            is MainIntent.UpdateInputText -> {
                // Remove line breaks if enabled — replaces \n with space so
                // PDF-copied text translates as complete sentences (Mohamed's request)
                val cleaned = if (settingsState.value.isRemoveLineBreaksEnabled)
                    intent.text.replace("\n", " ").replace("\r", "").replace("  ", " ").trim()
                else intent.text
                if (_state.value.inputText == cleaned) return
                _state.update { it.copy(inputText = cleaned, detectedSourceLanguage = null, spellCheckCorrections = emptyList()) }
                onEdited(cleaned)
            }

            is MainIntent.SelectSourceLanguage ->
                run {
                    clearComparisonState()
                    _state.update { it.copy(sourceLanguage = intent.language, detectedSourceLanguage = null, spellCheckCorrections = emptyList()) }
                }

            is MainIntent.SelectTargetLanguage ->
                run {
                    clearComparisonState()
                    _state.update { it.copy(targetLanguage = intent.language) }
                }

            is MainIntent.ApplyCorrection ->
                run {
                    val before = _state.getAndUpdate { current ->
                        val replacement = if (intent.correction in current.spellCheckCorrections)
                            replaceCorrectionAtRange(current.inputText, intent.correction, intent.suggestion)
                        else null
                        replacement?.let { current.copy(inputText = it, spellCheckCorrections = emptyList()) } ?: current
                    }
                    val after = _state.value.inputText
                    if (after != before.inputText) onEdited(after)
                }

            // Closing clears the pin. A pin says "keep this one around", not "and every one
            // after it" — leaving it set meant the next popup opened wearing the pinned border
            // and then auto-hid anyway, which is the worst of both.
            MainIntent.HideQuickTranslate -> {
                val previous = latest.getAndUpdate { if (it.quick) Request(it.id + 1, false) else it }
                if (!previous.quick) {
                    // A main-window request may already have taken over the shared output.
                    _state.update { it.copy(isQuickTranslateDialogVisible = false, isQuickTranslateDialogPinned = false) }
                    return
                }
                // Quick shares its result with the main window, so closing the popup keeps a
                // finished translation and its comparisons. Work still running is cancelled, with
                // ownership invalidated so a late result cannot land afterwards. Comparison rows
                // are cleared only while the primary or a comparison is unfinished: extra output
                // alone is published after them and does not make a finished set incomplete.
                val close = _state.value.quickCloseActions()
                if (close.cancelWork) translateTextUseCase.cancel()
                if (close.clearComparisons) clearComparisonState()
                _state.update { it.afterQuickClose() }
            }

            MainIntent.ToggleQuickTranslateDialogPin ->
                // Use `it` from the update lambda — not _state.value — to avoid
                // a data race between the value read and the update being applied.
                _state.update { it.copy(isQuickTranslateDialogPinned = !it.isQuickTranslateDialogPinned) }

            MainIntent.RetranslateQuickTranslate -> {
                val request = supersedeTranslation(quick = true)
                scope.launch {
                    translateText(TranslationOrigin.QUICK, comparisonPolicy = quickComparisonPolicy(), request = request)
                }
            }

            MainIntent.UndoTranslation -> handleUndo()
            MainIntent.RedoTranslation -> handleRedo()
            MainIntent.CycleTargetLanguage -> handleCycleTargetLanguage()
            is MainIntent.RestoreHistoryEntry -> handleRestoreHistoryEntry(intent)
            MainIntent.ClearHistory -> scope.launch { handleClearHistory() }

            // ---- Async operations — launched on scope ----

            MainIntent.SwapLanguages -> scope.launch { swapLanguages() }
            MainIntent.CheckForUpdates -> checkForUpdates()
            is MainIntent.TranslateDocument -> startDocumentTranslation(intent)
            MainIntent.CancelDocumentTranslation -> cancelDocumentTranslation()
            MainIntent.PerformSpellCheck -> scope.launch {
                handleSpellCheck(SpellCheckInput.from(_state.value, true), checkSetting = false)
            }

            is MainIntent.Translate -> {
                val request = supersedeTranslation()
                scope.launch {
                    translateText(TranslationOrigin.MAIN, intent.text, comparisonPolicy = mainComparisonPolicy(), request = request)
                }
            }

            is MainIntent.RefreshExtraOutput -> scope.launch {
                refreshExtraOutput(intent.extraOutputRequest)
            }

            MainIntent.CancelTranslation -> {
                supersedeTranslation()
                scope.launch {
                    updateStatusBar(StatusCode.TranslationCancelled, NotificationType.INFO, true)
                }
            }

            MainIntent.NotifyTextCopied -> scope.launch {
                updateStatusBar(StatusCode.TextCopied, NotificationType.SUCCESS, true)
            }

            MainIntent.StopTTS -> handleTextToSpeechUseCase.stop()

            is MainIntent.ReplaceWithTranslation -> {
                if (intent.selectedText.isBlank()) return
                val request = supersedeTranslation()
                scope.launch { handleReplaceWithTranslation(intent.selectedText, request) }
            }

            is MainIntent.ListenToText -> scope.launch {
                handleListen(intent.textSource, intent.text, intent.language)
            }

            is MainIntent.OcrAndTranslateImage -> {
                clearComparisonState()
                scope.launch { handleOcrAndTranslate(intent) }
            }

            is MainIntent.OcrAndCopyText -> scope.launch {
                handleOcrAndCopyText(intent)
            }

            is MainIntent.ShowQuickTranslate -> {
                if (intent.selectedText.isBlank()) return
                val request = supersedeTranslation(quick = true)
                scope.launch { handleShowQuickTranslate(intent, request) }
            }

            is MainIntent.LookupWord -> scope.launch { handleLookupWord(intent) }

            is MainIntent.ToggleDictionaryPanel -> _state.update { it.withDictionaryPanelToggled() }

            is MainIntent.OpenLookupDock -> _state.update { it.withLookupDockOn(intent.tool) }

            is MainIntent.SelectLookupTool -> _state.update { it.copy(lookupDockTool = intent.tool) }

            is MainIntent.CloseLookupDock -> _state.update { it.copy(isLookupDockOpen = false) }

            is MainIntent.ShowQuickDictionary -> scope.launch {
                // Pre-set dictionaryWord so the dialog's search field is already populated
                // on the very first render — before handleLookupWord emits its own update.
                _state.update {
                    it.copy(
                        isQuickDictionaryVisible = true,
                        // A pin belongs to the popup that was pinned, not to the next one.
                        isQuickDictionaryPinned =
                            if (it.isQuickDictionaryVisible) it.isQuickDictionaryPinned else false,
                        dictionaryWord   = if (intent.selectedText.isNotBlank()) intent.selectedText else it.dictionaryWord,
                        isDictionaryLoading = intent.selectedText.isNotBlank(),
                        quickDictionaryTriggerCount = it.quickDictionaryTriggerCount + 1
                    )
                }
                if (intent.selectedText.isNotBlank()) {
                    handleLookupWord(MainIntent.LookupWord(intent.selectedText, intent.language))
                }
            }

            is MainIntent.HideQuickDictionary -> _state.update {
                it.copy(isQuickDictionaryVisible = false, isQuickDictionaryPinned = false)
            }

            is MainIntent.ToggleQuickDictionaryPin -> _state.update {
                it.copy(isQuickDictionaryPinned = !it.isQuickDictionaryPinned)
            }

            is MainIntent.SearchImages -> scope.launch { handleSearchImages(intent) }

            is MainIntent.ShowImageSearch -> scope.launch {
                // Same reason as the dictionary popup: seed the term so the field is filled on
                // the first render rather than a frame later.
                _state.update {
                    it.copy(
                        isImageSearchVisible = true,
                        isImageSearchPinned =
                            if (it.isImageSearchVisible) it.isImageSearchPinned else false,
                        imageSearchTerm = intent.selectedText.ifBlank { it.imageSearchTerm },
                        isImageSearchLoading = intent.selectedText.isNotBlank(),
                        imageSearchTriggerCount = it.imageSearchTriggerCount + 1
                    )
                }
                if (intent.selectedText.isNotBlank()) {
                    handleSearchImages(MainIntent.SearchImages(intent.selectedText, intent.language))
                }
            }

            is MainIntent.HideImageSearch -> _state.update {
                it.copy(isImageSearchVisible = false, isImageSearchPinned = false)
            }

            is MainIntent.ToggleImageSearchPin -> _state.update {
                it.copy(isImageSearchPinned = !it.isImageSearchPinned)
            }

            is MainIntent.UpdateInlineDefinition ->
                if (intent.word.isBlank()) {
                    fetchInlineDefinitionUseCase.clear { transform -> _state.update(transform) }
                } else {
                    fetchInlineDefinitionUseCase(
                        word = intent.word,
                        language = intent.language,
                        alternateWord = intent.alternateWord,
                        alternateLanguage = intent.alternateLanguage,
                        updateState = { transform -> _state.update(transform) }
                    )
                }
        }
    }

    // -------------------------------------------------------------------------
    // Async handlers
    // -------------------------------------------------------------------------

    private fun startDocumentTranslation(intent: MainIntent.TranslateDocument) {
        documentTranslationJob?.cancel()
        val generation = ++documentTranslationGeneration
        documentTranslationJob = scope.launch {
            val state = _state.value
            try {
                val output = documentTranslationUseCase(
                    DocumentTranslationRequest(
                        inputFile = intent.inputFile,
                        outputFile = intent.outputFile,
                        sourceLanguage = state.sourceLanguage,
                        targetLanguage = state.targetLanguage,
                        pdfMode = intent.pdfMode
                    )
                ) { progress ->
                    if (generation == documentTranslationGeneration) {
                        _state.update { it.copy(documentTranslationProgress = progress) }
                    }
                }
                if (generation != documentTranslationGeneration) return@launch
                _state.update { it.copy(documentTranslationProgress = null) }
                _eventChannel.send(MainEvent.DocumentTranslationCompleted(output))
            } catch (error: CancellationException) {
                if (generation == documentTranslationGeneration) {
                    _state.update { it.copy(documentTranslationProgress = null) }
                }
                throw error
            } catch (error: DocumentTranslationException) {
                if (generation != documentTranslationGeneration) return@launch
                _state.update { it.copy(documentTranslationProgress = null) }
                _eventChannel.send(MainEvent.DocumentTranslationFailed(error.message))
            } catch (error: Exception) {
                if (generation != documentTranslationGeneration) return@launch
                _state.update { it.copy(documentTranslationProgress = null) }
                _eventChannel.send(
                    MainEvent.DocumentTranslationFailed(error.message ?: "Document translation failed.")
                )
            } finally {
                if (generation == documentTranslationGeneration) {
                    documentTranslationJob = null
                }
            }
        }
    }

    private fun cancelDocumentTranslation() {
        documentTranslationGeneration++
        documentTranslationJob?.cancel(CancellationException("Document translation cancelled"))
        documentTranslationJob = null
        _state.update { it.copy(documentTranslationProgress = null) }
    }

    private suspend fun handleOcrAndTranslate(intent: MainIntent.OcrAndTranslateImage) {
        val extractedText = ocrAndTranslateUseCase(
            image = intent.image,
            currentState = _state.value,
            onStatusUpdate = ::updateStatusBar
        )

        if (extractedText.isBlank()) return

        // Write extracted text into input then translate — same path as manual typing.
        clearComparisonState()
        _state.update { it.copy(inputText = extractedText) }
        translateText(TranslationOrigin.OCR, comparisonPolicy = ComparisonPolicy.DISABLED)
    }

    /**
     * OCR-only path: extracts text from [intent.image] and emits [MainEvent.CopyToClipboard]
     * so the UI layer can write it to the system clipboard.
     * Does NOT translate — the user chose "Copy Text", not "Translate".
     */
    private suspend fun handleOcrAndCopyText(intent: MainIntent.OcrAndCopyText) {
        val extractedText = ocrAndTranslateUseCase(
            image = intent.image,
            currentState = _state.value,
            onStatusUpdate = ::updateStatusBar
        )
        if (extractedText.isBlank()) return
        _eventChannel.send(MainEvent.CopyToClipboard(extractedText))
        updateStatusBar(StatusCode.OcrTextCopied, NotificationType.INFO, true)
    }

    private suspend fun handleShowQuickTranslate(
        intent: MainIntent.ShowQuickTranslate,
        request: Request
    ) {
        if (request != latest.get()) return
        val generation = request.id
        val target = quickTranslationTarget(
            intent.selectedText,
            LanguageCode(settingsState.value.preferredTargetLanguage),
            _state.value.sourceLanguage
        )

        // Replace the old result atomically, preserving a pin only on an open popup.
        _state.update {
            if (request != latest.get()) return
            it.copy(
                inputText = intent.selectedText,
                targetLanguage = target,
                detectedSourceLanguage = null,
                translatedText = "",
                extraOutputText = "",
                spellCheckCorrections = emptyList(),
                translationFailed = false,
                isLoading = true,
                isExtraOutputLoading = false,
                isQuickTranslateDialogPinned = it.isQuickTranslateDialogVisible && it.isQuickTranslateDialogPinned,
                isQuickTranslateDialogVisible = true,
                quickTranslateTriggerCount = it.quickTranslateTriggerCount + 1
            )
        }

        val readSource = settingsState.value.selectionReadSource
        if (intent.readSelectionAloud && readSource == SelectionReadSource.SOURCE) {
            val sourceLanguage = _state.value.resolvedSourceLanguage
            scope.launch {
                if (!SelectionTranslationReadGuard.shouldReadSource(
                        readRequested = true,
                        selectionGeneration = generation,
                        currentSelectionGeneration = latest.get().id,
                        selectedText = intent.selectedText
                    )
                ) return@launch

                handleListen(
                    textSource = TextSource.Input,
                    textOverride = intent.selectedText,
                    languageOverride = sourceLanguage,
                    requestStillCurrent = {
                        SelectionTranslationReadGuard.shouldReadSource(
                            readRequested = true,
                            selectionGeneration = generation,
                            currentSelectionGeneration = latest.get().id,
                            selectedText = intent.selectedText
                        )
                    }
                )
            }
        }

        val completion = translateText(TranslationOrigin.QUICK, comparisonPolicy = quickComparisonPolicy(), request = request)
        if (readSource != SelectionReadSource.TRANSLATION ||
            !SelectionTranslationReadGuard.shouldRead(
                readRequested = intent.readSelectionAloud,
                selectionGeneration = generation,
                currentSelectionGeneration = latest.get().id,
                completion = completion,
                translationStillCurrent = completion?.let { translateTextUseCase.isCurrent(it.requestId) } == true
            )) return

        val speechPlan = selectionSpeechPlan(
            readSource = readSource,
            selectedText = intent.selectedText,
            completion = completion,
            state = _state.value
        ) ?: return

        // Route through the existing TTS path. The completion token proves that a translation
        // result belongs to this request rather than a newer translation.
        handleListen(
            textSource = speechPlan.textSource,
            textOverride = speechPlan.textOverride,
            languageOverride = speechPlan.languageOverride,
            requestStillCurrent = {
                request == latest.get() &&
                    completion?.let { translateTextUseCase.isCurrent(it.requestId) } == true
            }
        )
    }

    /**
     * Runs one translation and hands a covered result to the UI as [MainEvent.CopyToClipboard].
     *
     * The decision reads the completion rather than the state, because a Quick result and a
     * main-window result land in the same field. The completion is returned unchanged; callers
     * need it to prove a result is theirs.
     */
    private suspend fun translateText(
        origin: TranslationOrigin,
        textOverride: String? = null,
        extraOutputRequest: ExtraOutputRequest? = null,
        comparisonPolicy: ComparisonPolicy = ComparisonPolicy.DISABLED,
        request: Request = latest.get(),
    ): TranslationCompletion? {
        if (request != latest.get()) return null
        val completion = translateTextUseCase(
            getState    = { _state.value },
            updateState = { transform -> _state.update { if (latest.get() == request) it.transform() else it } },
            onStatusUpdate = ::updateStatusBar,
            textOverride = textOverride,
            extraOutputRequest = extraOutputRequest,
            comparisonPolicy = comparisonPolicy,
        )

        if (request != latest.get()) return null
        val textToCopy = AutoCopyGuard.textToCopy(
            setting = settingsState.value.autoCopyTranslation,
            origin = origin,
            completion = completion,
            translationStillCurrent = completion?.let { translateTextUseCase.isCurrent(it.requestId) } == true
        )
        if (textToCopy != null) {
            _eventChannel.send(MainEvent.CopyToClipboard(textToCopy))
        }

        return completion
    }

    /**
     * Recomputes the extra panel alone, falling back to a full translation when there is no
     * translation yet to derive one from.
     */
    private suspend fun refreshExtraOutput(extraOutputRequest: ExtraOutputRequest?) {
        val refreshed = translateTextUseCase.refreshExtraOutput(
            extraOutputRequest = extraOutputRequest,
            getState = { _state.value },
            updateState = { transform -> _state.update(transform) },
            onStatusUpdate = ::updateStatusBar
        )
        if (!refreshed) {
            translateText(
                TranslationOrigin.INTERNAL,
                extraOutputRequest = extraOutputRequest,
                comparisonPolicy = ComparisonPolicy.DISABLED
            )
        }
    }

    private suspend fun handleLookupWord(intent: MainIntent.LookupWord) {
        lookupWordUseCase(
            word = intent.word,
            language = intent.language,
            // Auto lookup says which side of the pair the word is not; a manual search does not,
            // and keeps asking in the window's translation direction.
            targetLanguage = intent.targetLanguage ?: _state.value.targetLanguage,
            updateState = { transform -> _state.update(transform) },
            onStatusUpdate = ::updateStatusBar
        )
    }

    private suspend fun handleSearchImages(intent: MainIntent.SearchImages) {
        searchImagesUseCase(
            term = intent.term,
            language = intent.language,
            updateState = { transform -> _state.update(transform) },
            onStatusUpdate = ::updateStatusBar
        )
    }

    private suspend fun handleListen(
        textSource: TextSource,
        textOverride: String?,
        languageOverride: LanguageCode?,
        requestStillCurrent: () -> Boolean = { true }
    ) {
        handleTextToSpeechUseCase(
            currentState     = _state.value,
            textSource       = textSource,
            textOverride     = textOverride,
            languageOverride = languageOverride,
            onStatusUpdate   = ::updateStatusBar,
            requestStillCurrent = requestStillCurrent
        )
    }

    private suspend fun handleSpellCheck(input: SpellCheckInput, checkSetting: Boolean = true) {
        val snapshot = _state.value
        if (!input.matches(snapshot, if (checkSetting) settingsState.value.isSpellCheckingEnabled else true)) return
        val corrections = if (input.isEnabled && input.text.isNotBlank()) {
            performSpellCheckUseCase(
                currentState   = snapshot,
                text           = input.text,
                onStatusUpdate = ::updateStatusBar
            )
        } else {
            emptyList()
        }
        _state.update { current ->
            if (input.matches(current, if (checkSetting) settingsState.value.isSpellCheckingEnabled else true))
                current.copy(spellCheckCorrections = corrections)
            else current
        }
    }

    // -------------------------------------------------------------------------
    // Synchronous handlers
    // -------------------------------------------------------------------------

    private fun swapLanguages() {
        clearComparisonState()
        swapLanguagesUseCase(
            currentState     = _state.value,
            onStateUpdate    = { newState -> _state.value = newState },
            onTranslateNeeded = {
                dispatch(
                    if (_state.value.isQuickTranslateDialogVisible) MainIntent.RetranslateQuickTranslate
                    else MainIntent.Translate()
                )
            }
        )
    }

    private fun handleUndo() {
        val current = _state.value
        if (!current.canUndo) return
        val index = current.historyIndex - 1
        restoreSnapshot(current.history[index], index)
    }

    private fun handleRedo() {
        val current = _state.value
        if (!current.canRedo) return
        val index = current.historyIndex + 1
        // One position past the final entry represents the blank editor.
        restoreSnapshot(current.history.getOrNull(index), index)
    }

    private fun handleRestoreHistoryEntry(intent: MainIntent.RestoreHistoryEntry) {
        val current = _state.value
        val idx = current.history.indexOf(intent.snapshot)
        restoreSnapshot(intent.snapshot, if (idx >= 0) idx + 1 else current.historyIndex)
    }

    private fun restoreSnapshot(snapshot: HistorySnapshot?, index: Int) {
        supersedeTranslation()
        _state.update {
            it.copy(
                inputText              = snapshot?.inputText.orEmpty(),
                translatedText         = snapshot?.translatedText.orEmpty(),
                translationFailed      = false,
                sourceLanguage         = snapshot?.let { entry -> LanguageCode(entry.sourceLanguage) } ?: it.sourceLanguage,
                targetLanguage         = snapshot?.let { entry -> LanguageCode(entry.targetLanguage) } ?: it.targetLanguage,
                historyIndex           = index,
                extraOutputText        = snapshot?.extraOutputText.orEmpty(),
                detectedSourceLanguage = snapshot?.detectedSourceLanguage?.let { tag -> LanguageCode(tag) },
                spellCheckCorrections  = emptyList()
            )
        }
    }

    private suspend fun handleClearHistory() {
        historyRepository.clearHistory()
        _state.update { it.copy(history = emptyList(), historyIndex = 0) }
    }

    private suspend fun handleReplaceWithTranslation(selectedText: String, request: Request) {
        _state.update {
            if (request != latest.get()) return
            it.copy(inputText = selectedText, isReplacingSelection = true)
        }
        try {
            val result = translateTextUseCase(
                getState = { _state.value },
                updateState = { transform -> _state.update { if (latest.get() == request) it.transform() else it } },
                onStatusUpdate = ::updateStatusBar,
                textOverride = selectedText,
                comparisonPolicy = ComparisonPolicy.DISABLED
            ) ?: return
            // The shared output can belong to a different request by the time join returns.
            if (request == latest.get() && translateTextUseCase.isCurrent(result.requestId) &&
                result.translatedText.isNotBlank()
            ) _eventChannel.send(MainEvent.PasteTranslation(result.translatedText))
        } finally {
            _state.update { if (request == latest.get()) it.copy(isReplacingSelection = false) else it }
        }
    }

    private fun handleCycleTargetLanguage() {
        val languages = _state.value.availableLanguages.filter { it != LanguageCode.AUTO }
        if (languages.isEmpty()) return
        val current = _state.value.targetLanguage
        val currentIdx = languages.indexOf(current)
        val nextIdx = (currentIdx + 1) % languages.size
        clearComparisonState()
        _state.update { it.copy(targetLanguage = languages[nextIdx]) }
    }

    private fun clearComparisonState() {
        translateTextUseCase.invalidateComparisons()
        _state.update { it.copy(comparisonResults = emptyList()) }
    }

    /** Retain only editor fields in memory. No pending requests, popups or service objects. */
    fun editorSnapshot(): MainState = state.value.let { current ->
        MainState(
            inputText = current.inputText,
            translatedText = current.translatedText,
            extraOutputText = current.extraOutputText,
            sourceLanguage = current.sourceLanguage,
            targetLanguage = current.targetLanguage,
            detectedSourceLanguage = current.detectedSourceLanguage,
            isLookupDockOpen = current.isLookupDockOpen,
            lookupDockTool = current.lookupDockTool,
            isQuickDictionaryPinned = current.isQuickDictionaryPinned
        )
    }

    suspend fun onShutdown(exiting: Boolean = true) {
        // First: a normal translation or comparison request still in flight uses plugin
        // services, and application shutdown disables plugins and closes their resources
        // right after this returns.
        supersedeTranslation()
        cancelDocumentTranslation()
        if (exiting && settingsState.value.clearHistoryOnExit) {
            historyRepository.clearHistory()
        }
        handleTextToSpeechUseCase.shutdown()
    }

    private suspend fun updateStatusBar(
        code: StatusCode,
        type: NotificationType,
        isTemporary: Boolean
    ) {
        _eventChannel.send(MainEvent.UpdateStatusBar(code, type, isTemporary))
    }
}

internal fun replaceCorrectionAtRange(text: String, correction: Correction, suggestion: String): String? {
    if (correction.startIndex < 0 || correction.endIndex > text.length ||
        correction.startIndex >= correction.endIndex ||
        text.substring(correction.startIndex, correction.endIndex) != correction.original) return null
    return text.replaceRange(correction.startIndex, correction.endIndex, suggestion)
}

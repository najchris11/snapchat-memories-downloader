package com.najdev.snapvault.viewmodel

import androidx.compose.runtime.*
import com.najdev.snapvault.*
import com.najdev.snapvault.downloader.ArchiveSpace
import com.najdev.snapvault.downloader.CombineResult
import com.najdev.snapvault.downloader.Deduplicator
import com.najdev.snapvault.downloader.DownloadEngine
import com.najdev.snapvault.downloader.ExtractResult
import com.najdev.snapvault.downloader.planLowSpaceImport
import com.najdev.snapvault.downloader.ZipPipelineRunner
import com.najdev.snapvault.metadata.MediaProcessor
import com.najdev.snapvault.VaultIndex
import com.najdev.snapvault.ioDispatcher
import com.najdev.snapvault.model.FileMeta
import com.najdev.snapvault.model.MemoryItem
import com.najdev.snapvault.parser.*
import io.ktor.client.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.buffer
import okio.use
import org.jetbrains.compose.resources.getString
import snapchat_memories_downloader.composeapp.generated.resources.*
import kotlin.time.TimeSource

private class PipelineAbortException(message: String, cause: Throwable? = null) : Exception(message, cause)

internal const val CLOSE_SAVE_TIMEOUT_MS = 5_000L

internal const val EXTRACTION_SPACE_RESERVE_BYTES = 1L * 1024 * 1024 * 1024

// Only an explicit confirmation after a space refusal authorizes verified archive cleanup.
internal const val LOW_SPACE_DELETE_ENABLED = true

internal fun formatBytes(bytes: Long): String {
    val gib = bytes / (1024.0 * 1024.0 * 1024.0)
    if (gib >= 1.0) return "${(gib * 10).toLong() / 10.0} GB"
    val mib = bytes / (1024.0 * 1024.0)
    return "${(mib * 10).toLong() / 10.0} MB"
}

class DashboardViewModel(
    private val zipPipelineRunner: ZipPipelineRunner,
    private val mediaProcessor: MediaProcessor,
    private val fileSystem: FileSystem,
    private val pickers: PlatformPickers,
    // Injected rather than reached for statically so a test can drive the "another window
    // already has this library" branch without needing a second process — and so the tests
    // that run against a FakeFileSystem path never touch a real directory to lock it.
    private val outputDirectoryLocker: OutputDirectoryLocker = platformOutputDirectoryLocker,
    // A factory rather than a client, because the download phase closes what it opens. Its
    // only reason to be a parameter is that the whole phase — what gets downloaded, what
    // reaches the phases after it — was otherwise unreachable from a test.
    private val httpClientFactory: () -> HttpClient = { HttpClient() },
    // A parameter so a test can restore a folder, and watch what gets written, without
    // touching the machine's real preferences.
    private val outputFolderMemory: OutputFolderMemory = OutputFolderMemory.Platform,
    // A parameter so tests can exercise both availability and refusal independently.
    private val lowSpaceDeleteEnabled: Boolean = LOW_SPACE_DELETE_ENABLED,
    // Mobile: the library lives in the app's own storage, whose absolute path iOS changes on
    // every reinstall or update. It is selected afresh at launch, never restored from a path.
    private val usesAppOwnedLibrary: Boolean = com.najdev.snapvault.usesAppOwnedLibrary,
) {
    // ── Input selection state ────────────────────────────────────────────────
    var htmlFile by mutableStateOf<String?>(null)
        private set
    var downloadFolder by mutableStateOf<String?>(null)
        private set
    var importMode by mutableStateOf(ImportMode.Zip)
        private set
    var zipSourceMode by mutableStateOf(ZipSourceMode.Folder)
        private set
    var zipFolder by mutableStateOf<String?>(null)
        private set
    var selectedZipFiles by mutableStateOf<List<String>>(emptyList())
        private set

    // ── Pipeline run state ───────────────────────────────────────────────────
    var isRunning by mutableStateOf(false)
        private set
    val logs = mutableStateListOf<String>()

    /**
     * The choice offered when an import will not fit, but would if each ZIP were deleted as its
     * contents were imported (D20). Null at every other time, including while the mode runs:
     * it is a question, asked once, never a stored setting.
     */
    internal var lowSpaceOffer by mutableStateOf<LowSpaceOffer?>(null)
        private set

    var progress by mutableStateOf(0f)
        private set
    var progressText by mutableStateOf("")
    // Loaded when a run starts; the callbacks that move the progress line only fill in counts.
    private lateinit var progressStrings: ProgressText
        private set
    var speedText by mutableStateOf("SPEED: --")
        private set
    var etaText by mutableStateOf("ETA: --")
        private set
    var currentStep by mutableStateOf(0)
        private set
    // True once a completed (non-cancelled, non-aborted) run reported at least one
    // extraction/metadata/combine/dedupe failure — set only on the terminal success path.
    var hasWarnings by mutableStateOf(false)
        private set
    // How many failures that run reported, published alongside hasWarnings so the Dashboard
    // can say how much failed rather than only that something did.
    var failureCount by mutableStateOf(0)
        private set
    var warningCount by mutableStateOf(0)
        private set
    // True during a sub-phase that has real work in flight but no per-item signal to report
    // (the post-combine date-fallback batch, dedupe scanning) — the UI shows an animated
    // indeterminate ring instead of a progress value that would otherwise sit at a
    // misleadingly precise 0% for however long that sub-phase takes.
    var indeterminate by mutableStateOf(false)
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var syncJob: Job? = null
    private val workerCount = computeWorkerCount()

    // Accumulates failure counts across every phase of the current run so the terminal
    // state can tell "clean success" from "reported success but something failed" apart —
    // see hasWarnings. Reset per run in startSync.
    private var pipelineFailureCount = 0

    // Things that went wrong without a step failing: originals kept because their metadata did
    // not copy, an archive kept unextracted, export files skipped for an unrecognised name.
    // Counted apart from failures so the outcome can say "completed with warnings" without
    // claiming a step failed that did not (D10).
    private var pipelineWarningCount = 0

    private val logLock = SyncLock()

    // All log appends go through here: SnapshotStateList is not safe for unsynchronized
    // concurrent mutation, and lines originate from the UI thread (stopSync) as well as
    // pipeline coroutines.
    private fun log(message: String) {
        logLock.withLock { logs.add(message) }
    }

    /**
     * The log as "Copy logs" hands it out: every line through [redactForSupport], so a pasted
     * support log carries no download-link credentials or account names (D18).
     */
    fun supportLogText(): String =
        logLock.withLock { logs.toList() }.joinToString("\n") { redactForSupport(it) }

    // ── Favorites ────────────────────────────────────────────────────────────

    /**
     * Favorites the user has toggled, overlaid on whatever the last scan found.
     *
     * The Library applies these over `scanMediaFiles`'s result so the heart follows the press
     * rather than a disk round trip, and so changing one boolean does not cost a rescan of the
     * whole folder. An entry lives only until [reconcileFavorites] confirms a scan has caught
     * up with it, or until its write fails.
     */
    var favoriteOverrides by mutableStateOf(emptyMap<String, Boolean>())
        private set

    // itemId -> the generation of the newest intent for it that has not settled yet.
    //
    // A set of ids was not enough: toggle the same item twice and the first write's completion
    // removed the id while the second was still in flight, so a scan could reconcile away an
    // override the disk had not caught up with. Keyed by generation, only the newest intent
    // for an item can settle it.
    private var pendingFavorites by mutableStateOf(emptyMap<String, Long>())

    private var favoriteGeneration = 0L

    // Guards every read-modify-write of favoriteOverrides, pendingFavorites and
    // favoriteGeneration. They are written from two threads — setFavorite and
    // reconcileFavorites on the UI thread, settleFavorite on the writer coroutine — and each
    // write is a new map built from a read. Unlocked, the writer could pass its generation
    // check, a press could then record a newer generation, and the writer's
    // `pendingFavorites - id` would delete it: the newer press was never pending, so its own
    // failure was ignored and its heart stayed lit over a save that never happened. Snapshot
    // state makes each read and each write safe, not the pair.
    private val favoritesLock = SyncLock()

    private data class FavoriteIntent(
        val itemId: String,
        val favorited: Boolean,
        val generation: Long,
        val folder: String,
    )

    /**
     * Intents queued for the single writer below.
     *
     * One ordered writer rather than a coroutine per press: independent coroutines acquire
     * [VaultIndex]'s lock in whatever order the scheduler hands it to them, so toggling an item
     * twice in quick succession could persist the *older* intent last and leave the wrong value
     * on disk. A channel drained by one consumer makes write order press order.
     */
    private val favoriteIntents = Channel<FavoriteIntent>(Channel.UNLIMITED)

    // Started once, drains for the life of the view model. An init block rather than a
    // property, because nothing ever needs to refer to the job.
    init {
        startFavoriteWriter()
        restoreLastOutputFolder()
    }

    // Only if it is still a folder: an external drive that is not plugged in, or a folder since
    // deleted, would otherwise come back as a selection the Library scans and reports empty.
    private fun restoreLastOutputFolder() {
        if (usesAppOwnedLibrary) {
            // Both mobile pickers answer this synchronously with the current library path.
            pickers.pickOutputFolder { path -> if (path != null) downloadFolder = path }
            return
        }
        val saved = outputFolderMemory.load() ?: return
        if (runCatching { fileSystem.metadataOrNull(saved.toPath())?.isDirectory }.getOrNull() == true) {
            downloadFolder = saved
        }
    }

    private fun startFavoriteWriter() = scope.launch {
        for (intent in favoriteIntents) {
            val outcome = runCatching {
                withContext(ioDispatcher) {
                    VaultIndex.setFavorite(
                        fileSystem,
                        intent.folder,
                        VaultIndex.keyOf(intent.itemId),
                        intent.favorited,
                    )
                }
            }
            settleFavorite(intent, outcome)
        }
    }

    /**
     * Applies an intent's outcome, but only if it is still the newest one for that item.
     *
     * A superseded intent must not clear the pending flag, revert the override, or report a
     * failure: all three belong to the press the user made last, not to one already overtaken.
     */
    private fun settleFavorite(intent: FavoriteIntent, outcome: Result<Unit>): Unit = favoritesLock.withLock {
        if (pendingFavorites[intent.itemId] != intent.generation) return@withLock

        // Settle the outcome before clearing pending, not after: "no longer pending" is what
        // everything else treats as "this write is finished", and clearing it first exposes a
        // window where the write has failed but the heart has not yet gone out.
        outcome.onFailure { e ->
            favoriteOverrides = favoriteOverrides - intent.itemId
            log("[WARN] Could not save favorite for ${VaultIndex.keyOf(intent.itemId)}: ${e.message}")
        }
        pendingFavorites = pendingFavorites - intent.itemId
    }

    fun favoriteIsPending(itemId: String): Boolean = itemId in pendingFavorites

    /**
     * Records a favorite and queues it for persistence.
     *
     * This lives on the view model rather than in `LibraryScreen` because it outlives the
     * screen: on a `rememberCoroutineScope()`, navigating away from the Library immediately
     * after a press cancelled the write, losing the only copy of it. [scope] is tied to the
     * app, not to a composition.
     *
     * A failure reverts the overlay and says so in the log. A favorite is in no export and no
     * re-run rebuilds it, so a heart left lit over a write that never landed is the worst
     * outcome available here — the user has no way to tell, and no other copy.
     */
    fun setFavorite(itemId: String, favorited: Boolean): Unit = favoritesLock.withLock {
        favoriteOverrides = favoriteOverrides + (itemId to favorited)

        val folder = downloadFolder
        if (folder == null) {
            // Nothing to write to, so do not show a heart that claims otherwise.
            favoriteOverrides = favoriteOverrides - itemId
            return@withLock
        }

        val generation = ++favoriteGeneration
        pendingFavorites = pendingFavorites + (itemId to generation)
        favoriteIntents.trySend(FavoriteIntent(itemId, favorited, generation, folder))
    }

    /**
     * Drops the overrides a fresh scan has caught up with.
     *
     * After a scan the index on disk is the truth, and an override that outlives it masks that
     * truth — Refresh is exactly what a user presses to ask whether a favorite saved, so a
     * stale override answers the question wrongly. Ids still pending are left alone: their
     * write has not landed yet, so the scan cannot have seen it.
     */
    fun reconcileFavorites(scannedIds: Collection<String>) {
        val seen = scannedIds.toSet()
        favoritesLock.withLock {
            if (favoriteOverrides.isEmpty()) return@withLock
            favoriteOverrides = favoriteOverrides.filterKeys { it in pendingFavorites || it !in seen }
        }
    }

    // ── Picker actions ───────────────────────────────────────────────────────
    var detectedSource by mutableStateOf<ExportSource?>(null)
        private set
    // Desktop keeps the full path (files come from anywhere there); the mobile pickers label
    // sources by file name, because their paths are sandbox internals or document IDs.
    val sourceLabel: String? get() = detectedSource?.let { pickers.sourceLabel(it.path) ?: it.path }

    /** One picked ZIP in a list of several, where a full path per line would be unreadable. */
    fun displayNameOf(path: String): String = pickers.sourceLabel(path) ?: sourceDisplayName(path)
    var sourceSelectionFailed by mutableStateOf(false)
        private set

    private var exportAccessPaths = emptySet<String>()

    private var exportRequest = 0L

    fun pickExportFiles() {
        val request = ++exportRequest
        pickers.pickExportFiles { paths ->
            if (request == exportRequest) selectExportFiles(paths)
            else pickers.retainExportAccess(exportAccessPaths)
        }
    }

    private fun selectExportFiles(paths: List<String>) {
        if (paths.isEmpty()) return
        if (!isRunning) {
            val sources = paths.map(::inspectExportSource)
            val single = sources.singleOrNull()
            when {
                single is ExportSource.History -> applyExportSource(single, paths.toSet())
                sources.all { it is ExportSource.ZipFile } -> {
                    val selected = (selectedZipFiles + sources.filterIsInstance<ExportSource.ZipFile>().map { it.path }).distinct()
                    applyExportSource(ExportSource.ZipFile(selected.first()), exportAccessPathsForZipBatch() + paths.toSet())
                    selectedZipFiles = selected
                }
                else -> sourceSelectionFailed = true
            }
        }
        pickers.retainExportAccess(exportAccessPaths)
    }

    private fun exportAccessPathsForZipBatch(): Set<String> =
        if (selectedZipFiles.isEmpty()) emptySet() else exportAccessPaths

    private fun inspectExportSource(path: String): ExportSource? = try {
        pickers.inspectExportSource(path) ?: detectExportSource(fileSystem, path)
    } catch (_: Exception) {
        null
    }

    fun pickExportFile() = pickSingleExport(pickers::pickExportFile)
    fun pickExportFolder() = pickSingleExport(pickers::pickZipFolder)

    private fun pickSingleExport(pick: ((String?) -> Unit) -> Unit) {
        val request = ++exportRequest
        pick { path ->
            if (path != null && request == exportRequest) selectExportSource(path)
            else pickers.retainExportAccess(exportAccessPaths)
        }
    }

    fun selectExportSource(path: String) {
        ++exportRequest
        if (!isRunning) {
            val source = inspectExportSource(path)
            if (source == null) sourceSelectionFailed = true
            else applyExportSource(source, setOf(path))
        }
        pickers.retainExportAccess(exportAccessPaths)
    }

    private fun applyExportSource(source: ExportSource, accessPaths: Set<String>) {
        exportAccessPaths = accessPaths
        sourceSelectionFailed = false
        detectedSource = source
        htmlFile = null
        zipFolder = null
        selectedZipFiles = emptyList()
        when (source) {
            is ExportSource.History -> {
                importMode = ImportMode.Legacy
                htmlFile = source.path
            }
            is ExportSource.ZipFolder -> {
                importMode = ImportMode.Zip
                zipSourceMode = ZipSourceMode.Folder
                zipFolder = source.path
            }
            is ExportSource.ZipFile -> {
                importMode = ImportMode.Zip
                zipSourceMode = ZipSourceMode.MultipleFiles
                selectedZipFiles = listOf(source.path)
            }
        }
    }

    /** Reads ZIP directories and free space; never extracts, writes metadata, or deletes. */
    internal suspend fun estimateImportSpace(): ImportSpaceEstimate? {
        if (isRunning || importMode != ImportMode.Zip) return null
        val output = downloadFolder ?: return null
        val folder = zipFolder
        val selected = selectedZipFiles
        val mode = zipSourceMode
        return withContext(ioDispatcher) {
            try {
                val paths = when (mode) {
                    ZipSourceMode.Folder -> folder?.let(zipPipelineRunner::listZipFiles).orEmpty()
                    ZipSourceMode.MultipleFiles -> selected
                }
                if (paths.isEmpty()) return@withContext null
                val entries = paths.associateWith { ZipImportParser.parseMemoriesFromZip(it) }
                if (entries.values.all { it.isEmpty() }) return@withContext null
                zipPipelineRunner.extractionBudget(entries, output)?.let {
                    ImportSpaceEstimate(it.requiredBytes, it.availableBytes, paths.size)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }

    fun pickHtmlFile() = pickers.pickHtmlFile { it?.let { path -> htmlFile = path } }
    /**
     * Whether the output folder may change right now.
     *
     * A run captures its folder when it starts. Changing the folder mid-run from Library or
     * Settings left the run writing to one folder while the Library and every new favorite
     * followed another (D12). One guard here, shared by every screen that offers the change.
     */
    val outputFolderChangeable: Boolean get() = !isRunning

    // Checked again when the picker answers: a dialog opened before Start can close after it.
    fun pickOutputFolder() {
        if (!outputFolderChangeable) return
        pickers.pickOutputFolder { path ->
            if (path != null && outputFolderChangeable) {
                downloadFolder = path
                lastIndexReset = null
                outputFolderMemory.save(path)
            }
        }
    }
    fun pickZipFolder() = pickers.pickZipFolder {
        it?.let { path ->
            zipFolder = path
            selectedZipFiles = emptyList()
            zipSourceMode = ZipSourceMode.Folder
        }
    }
    fun pickMultipleZips() {
        val request = ++exportRequest
        pickers.pickMultipleZips { paths ->
            if (request == exportRequest && !isRunning && paths.isNotEmpty()) {
                if (paths.any { it.startsWith("content://") && pickers.inspectExportSource(it) !is ExportSource.ZipFile }) {
                    sourceSelectionFailed = true
                } else {
                    val selected = (selectedZipFiles + paths).distinct()
                    applyExportSource(ExportSource.ZipFile(selected.first()), exportAccessPathsForZipBatch() + paths.toSet())
                    selectedZipFiles = selected
                }
            }
            pickers.retainExportAccess(exportAccessPaths)
        }
    }

    fun clearExportSource() {
        if (isRunning) return
        ++exportRequest
        importMode = ImportMode.Zip
        zipSourceMode = ZipSourceMode.Folder
        htmlFile = null
        zipFolder = null
        selectedZipFiles = emptyList()
        detectedSource = null
        sourceSelectionFailed = false
        exportAccessPaths = emptySet()
        pickers.retainExportAccess(exportAccessPaths)
    }

    fun changeImportMode(mode: ImportMode) { importMode = mode }

    /** Runs the import again, deleting each ZIP as its contents are verified. */
    fun acceptLowSpaceOffer() {
        if (lowSpaceOffer == null) return
        lowSpaceOffer = null
        with(pipelineOptions) {
            startSync(runDownload, runMetadata, preciseMatching, runCombine, runDedupe, dryRun, lowSpaceMode = true, keepOriginals = keepOriginals)
        }
    }

    fun dismissLowSpaceOffer() {
        lowSpaceOffer = null
    }

    fun changeZipSourceMode(mode: ZipSourceMode) {
        zipSourceMode = mode
        zipFolder = null
        selectedZipFiles = emptyList()
    }

    // ── Pipeline control ─────────────────────────────────────────────────────

    /** The switches for the next run. See [PipelineOptions] for why they live here. */
    internal val pipelineOptions = PipelineOptions()

    /** Starts a run with the current [pipelineOptions], captured now. */
    fun startSync() = with(pipelineOptions) {
        startSync(runDownload, runMetadata, preciseMatching, runCombine, runDedupe, dryRun, keepOriginals = keepOriginals)
    }

    fun startSync(
        runDownload: Boolean,
        runMetadata: Boolean,
        experimentalMetadataMatching: Boolean,
        runCombine: Boolean,
        runDedupe: Boolean,
        dryRun: Boolean,
        // Deletes each source ZIP once its contents are verified on disk. Never a stored
        // option: it only ever arrives from a user accepting the offer below, for one run (D20).
        lowSpaceMode: Boolean = false,
        keepOriginals: Boolean = DEFAULT_KEEP_ORIGINALS,
    ) {
        // A double-click racing recomposition (before isRunning disables the button)
        // must not launch a second concurrent pipeline.
        if (syncJob?.isActive == true) return
        isRunning = true
        // logs.clear() races the previous job's still-in-flight log() calls during the
        // cancellation window (see stopSync/BUG-06) — both must go through logLock, since
        // SnapshotStateList isn't safe against an unsynchronized clear happening concurrently
        // with an append.
        logLock.withLock { logs.clear() }
        progress = 0f
        currentStep = 1
        speedText = "SPEED: --"
        etaText = "ETA: --"
        hasWarnings = false
        failureCount = 0
        warningCount = 0
        indeterminate = false
        pipelineFailureCount = 0
        pipelineWarningCount = 0
        lowSpaceOffer = null

        // Captured so the finally block below can tell whether it's still the current run —
        // job.cancel() flips isActive false immediately, well before the cancelled
        // coroutine actually unwinds to its finally block. Without this, a new run started
        // in that window would have its isRunning = true clobbered back to false by the
        // stale job's belated cleanup (BUG-06).
        lateinit var thisJob: Job
        thisJob = scope.launch {
            progressStrings = ProgressText.load()
            try {
                val outDir = downloadFolder ?: throw PipelineAbortException("No output folder selected.")
                // Claimed before any work starts, so a second window is turned away at the
                // door rather than halfway through rewriting the same files (D07). Every
                // other guard in the app — the extractor's move lock, the FFmpeg semaphore,
                // VaultIndex's mutex — only arbitrates within one process.
                val directoryLock = try {
                    withContext(ioDispatcher) { outputDirectoryLocker.lock(outDir) { log("[WARN] $it") } }
                } catch (e: OutputDirectoryInUseException) {
                    throw PipelineAbortException(e.message ?: "This library is already being updated.", e)
                }
                try {
                    if (importMode == ImportMode.Zip) {
                        runZipPipeline(
                            outDir,
                            runMetadata,
                            experimentalMetadataMatching,
                            runCombine,
                            runDedupe,
                            dryRun,
                            workerCount,
                            lowSpaceMode,
                            keepOriginals,
                        )
                    } else {
                        runLegacyPipeline(outDir, runDownload, runMetadata, runCombine, runDedupe, dryRun, workerCount, keepOriginals)
                    }
                } finally {
                    // A lock held past the end of a run is a library that can never be synced
                    // again, so this has to survive cancellation as well as failure.
                    directoryLock.release()
                }
                progress = 1.0f
                indeterminate = false
                currentStep = 4
                speedText = "SPEED: --"
                etaText = "ETA: --"
                if (pipelineFailureCount > 0 || pipelineWarningCount > 0) {
                    hasWarnings = true
                    failureCount = pipelineFailureCount
                    warningCount = pipelineWarningCount
                    progressText = progressStrings.runCompleteWithWarnings
                    log("[WARN] Run complete — ${plural(Res.plurals.count_failures, pipelineFailureCount)} and ${plural(Res.plurals.count_warnings, pipelineWarningCount)}, see above.")
                } else {
                    progressText = progressStrings.runComplete
                    log("[SUCCESS] Run complete!")
                }
            } catch (e: CancellationException) {
                log("[WARN] Run stopped.")
                progressText = progressStrings.cancelled
                progress = 0f
                indeterminate = false
                speedText = "SPEED: --"
                etaText = "ETA: --"
                currentStep = 0
                throw e
            } catch (e: PipelineAbortException) {
                log("[ERROR] ${e.message}")
                progressText = progressStrings.failed
                progress = 0f
                indeterminate = false
                speedText = "SPEED: --"
                etaText = "ETA: --"
                currentStep = 0
            } catch (e: Exception) {
                log("[ERROR] Run failed: ${e.message}")
                progressText = progressStrings.failed
                progress = 0f
                indeterminate = false
                speedText = "SPEED: --"
                etaText = "ETA: --"
                currentStep = 0
            } catch (e: Throwable) {
                // Plain `catch (e: Exception)` above doesn't match JVM Errors (e.g.
                // OutOfMemoryError) — those would otherwise skip every catch, propagate to
                // the SupervisorJob root with no installed CoroutineExceptionHandler, and
                // get silently printed to stderr while `finally` still reset the UI to idle.
                // That read as the pipeline hanging then vanishing with zero log output.
                log("[ERROR] Run crashed:${e::class.simpleName}: ${e.message}")
                progressText = progressStrings.failed
                progress = 0f
                indeterminate = false
                speedText = "SPEED: --"
                etaText = "ETA: --"
                currentStep = 0
            } finally {
                // Runs only after all pipeline children have finished cancelling — the
                // Start button must not re-enable while ffmpeg/exiftool work is in flight.
                // Only clear isRunning if this is still the current job (BUG-06) — a stale
                // job whose cancellation is still unwinding after a newer run has already
                // started must not clobber that newer run's state.
                if (syncJob === thisJob) {
                    isRunning = false
                }
            }
        }
        syncJob = thisJob
    }

    fun stopSync() {
        val job = syncJob ?: return
        if (!job.isActive) return
        log("[WARN] Stopping — cancelling in-flight work…")
        if (::progressStrings.isInitialized) progressText = progressStrings.stopping
        job.cancel()
        // isRunning flips in the pipeline's finally block once cancellation completes.
    }

    /**
     * Gives a combined output its own index entry, inherited from the pair it was built from.
     *
     * The index is keyed by file name and the Library looks entries up by the name on disk.
     * The combine step writes a new name and deletes the sources, and nothing used to move the
     * entry — so the file the user actually sees came up with no GPS, not combined, and not
     * favorited (D11). Called from combineAll's single progress consumer, so [meta] and
     * [derived] are only ever touched from one thread.
     */
    private fun recordCombinedOutput(
        result: CombineResult,
        meta: MutableMap<String, FileMeta>,
        derived: CombineDerivatives,
    ) {
        val outputName = VaultIndex.keyOf(result.outputPath)
        val mainName = result.sourcePaths.firstOrNull()?.let(VaultIndex::keyOf)
        val source = mainName?.let { meta[it] }
        meta[outputName] = FileMeta(
            // GPS describes the file's own tags; if they did not make it across, it has none.
            hasGps = result.metadataCarried && source?.hasGps == true,
            hasOverlay = true,
            combined = true,
            latitude = source?.latitude.takeIf { result.metadataCarried },
            longitude = source?.longitude.takeIf { result.metadataCarried },
        )
        if (mainName != null) derived.favoritesFrom[mainName] = outputName
        result.sourcePaths.forEach { path ->
            if (!fileSystem.exists(path.toPath())) {
                val name = VaultIndex.keyOf(path)
                meta.remove(name)
                derived.goneSources += name
            }
        }
    }

    // ── Closing ──────────────────────────────────────────────────────────────

    /**
     * Where a request to close the app has got to.
     *
     * The window used to call `exitApplication` directly. Composition disposal then closed the
     * favorites queue and cancelled the scope its writer runs in, in the same breath, so a heart
     * pressed just before closing was killed mid-write with nothing said. A favorite is in no
     * export and no re-run rebuilds it. Closing is now a conversation with the view model, and
     * the window exits only on [ReadyToExit].
     */
    sealed interface CloseState {
        data object Open : CloseState
        data object Closing : CloseState

        /** Waiting ran out with this many favorites unsaved. Nothing has been torn down. */
        data class UnsavedFavorites(val count: Int) : CloseState
        data object ReadyToExit : CloseState
    }

    var closeState by mutableStateOf<CloseState>(CloseState.Open)
        private set

    /**
     * Lets pending favorites land, then stops any run, then reports [CloseState.ReadyToExit].
     *
     * Nothing is torn down while waiting. If the wait runs out, the app is left fully working
     * and the answer is [CloseState.UnsavedFavorites] — "keep open" has to mean something, and
     * it would not if the writer had already been cancelled.
     */
    fun requestClose(timeoutMillis: Long = CLOSE_SAVE_TIMEOUT_MS) {
        if (closeState == CloseState.Closing || closeState == CloseState.ReadyToExit) return
        closeState = CloseState.Closing
        scope.launch {
            // Polled rather than observed: pendingFavorites is snapshot state, and outside a
            // composition nothing delivers its change notifications.
            val saved = withTimeoutOrNull(timeoutMillis) {
                while (pendingFavorites.isNotEmpty()) delay(20)
            } != null
            if (saved) {
                finishClosing(timeoutMillis)
            } else {
                closeState = CloseState.UnsavedFavorites(pendingFavorites.size)
            }
        }
    }

    /** The user chose to exit with favorites unsaved. */
    fun quitAnyway(timeoutMillis: Long = CLOSE_SAVE_TIMEOUT_MS) {
        if (closeState !is CloseState.UnsavedFavorites) return
        closeState = CloseState.Closing
        scope.launch { finishClosing(timeoutMillis) }
    }

    /** The user chose to stay; the unsaved favorites carry on saving. */
    fun keepOpen() {
        if (closeState is CloseState.UnsavedFavorites) closeState = CloseState.Open
    }

    // A run abandoned at exit never told its children to stop and never released its claim on
    // the library (D07). Cancelling and joining runs its finally blocks: children are killed,
    // the lock is released. Bounded, because a run that will not unwind must not make the
    // window impossible to close — the OS still drops the lock when the process ends.
    private suspend fun finishClosing(timeoutMillis: Long) {
        val job = syncJob
        if (job != null && job.isActive) {
            log("[WARN] Closing — stopping the run in progress…")
            withTimeoutOrNull(timeoutMillis) { job.cancelAndJoin() }
        }
        closeState = CloseState.ReadyToExit
    }

    fun dispose() {
        ++exportRequest
        exportAccessPaths = emptySet()
        favoriteIntents.close()
        scope.cancel()
        pickers.releaseAllSecurityAccess()
    }

    enum class IndexResetOutcome { Cleared, RunInProgress, NoFolder, Failed }

    /**
     * How the last press of Settings' Clear Badges went.
     *
     * The result used to be a Boolean that App discarded, so the button did something or
     * nothing with no way to tell which (D12). Cleared when the folder changes, since it
     * describes the previous one.
     */
    var lastIndexReset by mutableStateOf<IndexResetOutcome?>(null)
        private set

    suspend fun resetVaultIndex(): IndexResetOutcome {
        val outcome = resetVaultIndexOutcome()
        lastIndexReset = outcome
        return outcome
    }

    private suspend fun resetVaultIndexOutcome(): IndexResetOutcome {
        // A running pipeline reads/writes vault_index.json at multiple points and holds its
        // own in-memory copy — deleting the on-disk file out from under it (e.g. from
        // Settings, reachable while a sync is in progress) risks losing entries the run is
        // about to persist. Model-level guard so this is safe regardless of which screen can
        // reach it (BUG-16).
        if (isRunning) return IndexResetOutcome.RunInProgress
        val folder = downloadFolder ?: return IndexResetOutcome.NoFolder
        return runCatching {
            // Keeps favorites: they are the one thing in the index no run can rebuild, and
            // clearing badges is no reason to discard user data.
            VaultIndex.resetKeepingFavorites(fileSystem, folder)
            IndexResetOutcome.Cleared
        }.getOrElse { e ->
            log("[ERROR] Could not clear the Library's saved badges: ${e.message}")
            IndexResetOutcome.Failed
        }
    }

    private fun formatEta(seconds: Long): String = when {
        seconds < 60 -> "${seconds}s"
        seconds < 3600 -> "${seconds / 60}m ${seconds % 60}s"
        else -> "${seconds / 3600}h ${(seconds % 3600) / 60}m"
    }


    // ── D20: importing one archive at a time ─────────────────────────────────

    /**
     * Extracts each archive, and deletes it once its contents are verified on disk.
     *
     * Archives arrive smallest first, from the plan that decided this fits: the tightest moment
     * is the first one, before anything has been deleted. Every deletion is permanent, so an
     * archive goes only when the extractor confirms every file it should have produced is
     * byte-for-byte verified against the archive — and only after the deletion is recorded, since a
     * deletion nothing accounts for is the one outcome no rerun can explain.
     */
    private suspend fun importArchivesOneAtATime(
        order: List<ArchiveSpace>,
        itemsByZip: Map<String, List<HtmlMemoryEntry>>,
        outDir: String,
        workerCount: Int,
        onProgress: (ExtractResult) -> Unit,
    ) {
        var deletedCount = 0
        var freedBytes = 0L
        var keptCount = 0

        for (archive in order) {
            val zipPath = archive.path
            val entries = itemsByZip[zipPath] ?: continue
            val name = zipPath.substringAfterLast('/').substringAfterLast('\\')
            currentCoroutineContext().ensureActive()

            // The preflight's figure was true when it was taken. Anything else on the machine
            // can have taken the room since, and extracting into a disk with none left is how a
            // run ends in a folder full of half-written files.
            val free = withContext(ioDispatcher) { zipPipelineRunner.availableSpace(outDir) }
            if (free != null && archive.requiredBytes + EXTRACTION_SPACE_RESERVE_BYTES > free) {
                log(
                    "[INFO] Stopping before $name: it needs ${formatBytes(archive.requiredBytes)} plus " +
                        "${formatBytes(EXTRACTION_SPACE_RESERVE_BYTES)} to process, and only ${formatBytes(free)} " +
                        "is free. Imported so far: ${plural(Res.plurals.count_archives, deletedCount)}; the rest are untouched.",
                )
                throw PipelineAbortException(
                    "Ran out of space after importing ${plural(Res.plurals.count_archives, deletedCount)}. Free up space and run the import " +
                        "again — the archives that were not imported are still where they were.",
                )
            }

            zipPipelineRunner.extractAll(mapOf(zipPath to entries), outDir, workerCount, onProgress)

            val problems = withContext(ioDispatcher) {
                zipPipelineRunner.verifyExtraction(zipPath, entries, outDir)
            }
            val keptBecause = problems.firstOrNull()?.let { first ->
                if (problems.size > 1) "$first (and ${problems.size - 1} more)" else first
            }
            val record = ImportedArchive(
                name = name,
                sizeBytes = archive.archiveBytes,
                memories = entries.size,
                deleted = keptBecause == null,
                keptBecause = keptBecause,
            )

            if (keptBecause != null) {
                keptCount++
                pipelineWarningCount++
                log("[WARN] $name kept: $keptBecause")
                runCatching { withContext(ioDispatcher) { ImportManifest.record(fileSystem, outDir, record) } }
                continue
            }

            // Recorded first. If the record cannot be written, the archive stays: a permanent
            // deletion with nothing to show for it is worse than an archive left on disk.
            val recorded = runCatching {
                withContext(ioDispatcher) { ImportManifest.record(fileSystem, outDir, record) }
            }
            if (recorded.isFailure) {
                keptCount++
                pipelineWarningCount++
                log("[WARN] $name kept: its import could not be recorded (${recorded.exceptionOrNull()?.message})")
                continue
            }

            val deleted = runCatching { withContext(ioDispatcher) { fileSystem.delete(zipPath.toPath()) } }
            if (deleted.isSuccess) {
                deletedCount++
                freedBytes += archive.archiveBytes
                log("[INFO] $name imported and deleted, freeing ${formatBytes(archive.archiveBytes)}.")
            } else {
                keptCount++
                pipelineWarningCount++
                log("[WARN] $name was imported but could not be deleted: ${deleted.exceptionOrNull()?.message}")
                runCatching {
                    withContext(ioDispatcher) {
                        ImportManifest.record(fileSystem, outDir, record.copy(deleted = false, keptBecause = "could not be deleted"))
                    }
                }
            }
        }

        log(
            "[INFO] Low-space import: deleted ${plural(Res.plurals.count_archives, deletedCount)}, freeing ${formatBytes(freedBytes)}" +
                if (keptCount > 0) "; $keptCount kept, see the warnings above." else ".",
        )
    }

    /** Copies each archive's `memories_history.json` into the library, before any deletion. */
    private suspend fun stashExportHistory(zipFiles: List<String>, outDir: String) {
        withContext(ioDispatcher) {
            for (zipPath in zipFiles) {
                val history = runCatching { readZipEntryText(zipPath, "json/memories_history.json") }.getOrNull()
                    ?: continue
                val name = zipPath.substringAfterLast('/').substringAfterLast('\\')
                runCatching {
                    val target = "$outDir/${ImportManifest.DIR_NAME}/history/$name.json".toPath()
                    fileSystem.createDirectories(target.parent!!)
                    if (fileSystem.exists(target)) {
                        check(fileSystem.read(target) { readUtf8() } == history) { "existing history backup differs; keeping both exports" }
                    } else {
                        fileSystem.sink(target, mustCreate = true).buffer().use { it.writeUtf8(history) }
                    }
                }.onFailure { log("[WARN] Could not keep $name's memories_history.json: ${it.message}") }
            }
        }
    }

    /** The archive's export history, from the archive itself or from what was kept of it. */
    private fun readExportHistory(zipPath: String, outDir: String): String? {
        runCatching { readZipEntryText(zipPath, "json/memories_history.json") }.getOrNull()?.let { return it }
        val name = zipPath.substringAfterLast('/').substringAfterLast('\\')
        return runCatching {
            fileSystem.read("$outDir/${ImportManifest.DIR_NAME}/history/$name.json".toPath()) { readUtf8() }
        }.getOrNull()
    }

    // ── ZIP pipeline ─────────────────────────────────────────────────────────
    private suspend fun runZipPipeline(
        outDir: String,
        runMetadata: Boolean,
        experimentalMetadataMatching: Boolean,
        runCombine: Boolean,
        runDedupe: Boolean,
        dryRun: Boolean,
        workerCount: Int,
        lowSpaceMode: Boolean = false,
        keepOriginals: Boolean,
    ) {
        log("[INFO] Scanning for ZIP files…")
        val selectedFolder = zipFolder
        val zipFiles: List<String> = when {
            selectedZipFiles.isNotEmpty() -> selectedZipFiles
            selectedFolder != null -> zipPipelineRunner.listZipFiles(selectedFolder)
            else -> throw PipelineAbortException(getString(Res.string.zip_source_missing_error))
        }

        if (zipFiles.isEmpty()) throw PipelineAbortException("No ZIP files found in the selected folder.")
        log("[INFO] Found ${plural(Res.plurals.count_zip_files, zipFiles.size)}.")

        val itemsByZip = mutableMapOf<String, List<HtmlMemoryEntry>>()
        var totalMemoryCount = 0
        for (zipPath in zipFiles) {
            // Android passes document IDs, whose slashes are percent-encoded; see sourceDisplayName.
            val zipName = sourceDisplayName(zipPath)
            var unmatchedCount = 0
            val unmatchedSamples = mutableListOf<String>()
            val entries = withContext(ioDispatcher) {
                ZipImportParser.parseMemoriesFromZip(zipPath) { filePath ->
                    unmatchedCount++
                    if (unmatchedSamples.size < 5) unmatchedSamples.add(filePath.substringAfterLast('/'))
                }
            }
            itemsByZip[zipPath] = entries
            val mainCount = entries.count { !it.isStandaloneOverlay }
            totalMemoryCount += mainCount
            val parsedFileCount = entries.size + entries.count { it.overlayFileName != null }
            val dateRange = if (entries.isNotEmpty()) {
                val sorted = entries.map { it.date }.sorted()
                "${sorted.first()} – ${sorted.last()}"
            } else "no entries"
            if (entries.isEmpty()) {
                log("[INFO] $zipName: no Memories media.")
            } else {
                log("[INFO] $zipName: ${plural(Res.plurals.count_memories, mainCount)}, ${plural(Res.plurals.count_files, parsedFileCount)} parsed ($dateRange)")
            }
            if (unmatchedCount > 0) {
                log("[WARN] $zipName: skipped ${plural(Res.plurals.count_files, unmatchedCount)} in memories/ — unexpected filename format. Examples: ${unmatchedSamples.joinToString(", ")}")
                pipelineWarningCount += unmatchedCount
            }
        }
        log("[INFO] Indexed ${plural(Res.plurals.count_memories, totalMemoryCount)} across ${plural(Res.plurals.count_zip_files, itemsByZip.size)}.")

        // Stop before touching the output folder. Carrying on ran metadata, combination and
        // dedupe over whatever the folder already held, saved an empty index, and finished at
        // "Pipeline Complete" — for an import that imported nothing (D10).
        if (itemsByZip.values.all { it.isEmpty() }) {
            throw PipelineAbortException(
                "Found no Snapchat memories in the ${plural(Res.plurals.count_zip_files, zipFiles.size)} you selected, so nothing was imported. " +
                    "Choose the ZIP files from Snapchat's \"Download My Data\" export — their memories are in a memories/ folder.",
            )
        }

        if (runMetadata && experimentalMetadataMatching) {
            log(getString(Res.string.zip_precise_matching_log))
        }

        if (AppBuildConfig.IS_DEBUG) {
            log("[DEBUG] Limiting to 2500 items (debug mode)")
            var remaining = 2500
            val trimmed = mutableMapOf<String, List<HtmlMemoryEntry>>()
            for ((k, v) in itemsByZip) {
                if (remaining <= 0) break
                trimmed[k] = v.take(remaining)
                remaining -= v.size
            }
            itemsByZip.clear()
            itemsByZip.putAll(trimmed)
        }

        val downloadedMeta: MutableMap<String, FileMeta> = VaultIndex.read(fileSystem, outDir).toMutableMap()

        // Refused before a byte is written. Nothing used to check, so a large export into a
        // nearly full disk extracted until writes failed, leaving thousands of files and a
        // folder too full for the metadata and combine steps after it (D13). The reserve is
        // room for those steps: exiftool writes a temporary copy of every file it tags, and
        // combining writes whole new files.
        var archiveOrder: List<ArchiveSpace> = itemsByZip.keys.map { ArchiveSpace(it, 0, 0, false) }
        zipPipelineRunner.extractionBudget(itemsByZip, outDir)?.let { budget ->
            val plan = planLowSpaceImport(budget.archives, budget.availableBytes, EXTRACTION_SPACE_RESERVE_BYTES)
            if (plan.archives.isNotEmpty()) archiveOrder = plan.archives
            if (!lowSpaceMode && budget.requiredBytes + EXTRACTION_SPACE_RESERVE_BYTES > budget.availableBytes) {
                val shortfall = "This import needs about ${formatBytes(budget.requiredBytes)} of free space in the " +
                    "output folder, plus ${formatBytes(EXTRACTION_SPACE_RESERVE_BYTES)} to process it, and only " +
                    "${formatBytes(budget.availableBytes)} is available."
                // Refusing used to be the whole answer. Where the archives sit on the output
                // drive and the import would fit one at a time, there is something the user
                // can do about it, and only they can decide to do it (D20).
                if (lowSpaceDeleteEnabled && plan.fits) {
                    lowSpaceOffer = LowSpaceOffer(
                        archiveNames = plan.archives.map { it.path.substringAfterLast('/').substringAfterLast('\\') },
                        reclaimableBytes = plan.reclaimableBytes,
                        requiredBytes = budget.requiredBytes,
                        availableBytes = budget.availableBytes,
                    )
                    throw PipelineAbortException(
                        "$shortfall Deleting each ZIP as its contents are imported would free " +
                            "${formatBytes(plan.reclaimableBytes)} and make it fit — see the choice on the Dashboard.",
                    )
                }
                throw PipelineAbortException("$shortfall Free up space or choose another output folder.")
            }
        }

        // Before any archive is deleted: GPS matching reads memories_history.json out of the
        // archives at a step that runs after extraction, and a rerun needs it too.
        if (lowSpaceMode) stashExportHistory(zipFiles, outDir)

        log("[INFO] Extracting media files…")
        var extractedCount = 0
        var skippedCount = 0
        var extractErrorCount = 0
        val totalItems = itemsByZip.values.sumOf { list ->
            list.sumOf { entry -> if (entry.hasOverlay && entry.overlayFileName != null) 2 else 1 }
        }
        progressText = progressStrings.extractingFiles
        val extractEta = EtaEstimator()

        val onExtractProgress: (ExtractResult) -> Unit = { result ->
            if (result.error != null) {
                extractErrorCount++
                log("[ERROR] ${result.fileName}: ${result.error}")
            } else if (result.skipped) {
                skippedCount++
            } else {
                extractedCount++
            }
            // Errors count toward completion — otherwise the bar stalls short of 100%.
            val done = extractedCount + skippedCount + extractErrorCount
            extractEta.record(done)
            progress = done.toFloat() / totalItems.coerceAtLeast(1)
            progressText = progressStrings.extracting(done, totalItems)
            val rate = extractEta.ratePerSec()
            if (rate != null) {
                speedText = "${rate.toInt().coerceAtLeast(1)} files/s"
                etaText = when (val etaSec = extractEta.etaSeconds(totalItems, done)) {
                    null -> "ETA: --"
                    0L -> "ETA: done"
                    else -> "ETA: ${formatEta(etaSec)}"
                }
            }
        }

        if (lowSpaceMode) {
            importArchivesOneAtATime(archiveOrder, itemsByZip, outDir, workerCount, onExtractProgress)
        } else {
            zipPipelineRunner.extractAll(itemsByZip, outDir, workerCount, onExtractProgress)
        }

        speedText = "SPEED: --"
        etaText = "ETA: --"
        val extractSummary = buildString {
            append("[INFO] Extracted ${plural(Res.plurals.count_new_files, extractedCount)}, ${plural(Res.plurals.count_existing_files, skippedCount)}")
            if (extractErrorCount > 0) append(", ${plural(Res.plurals.count_errors, extractErrorCount)}")
            append(".")
        }
        log(extractSummary)
        pipelineFailureCount += extractErrorCount
        currentStep = 2

        var pipelineCombinedCount = 0
        var pipelineCombineSkipped = 0
        var pipelineCombineErrors = 0

        if (runMetadata) {
            if (experimentalMetadataMatching) {
                // Read every zip's copy rather than stopping at the first: if a
                // multi-zip import has more than one archive carrying its own
                // memories_history.json (identical or not), silently using only one
                // and applying it to every zip's media would risk a cross-archive
                // timestamp collision misattributing GPS. Merging + deduping is safe —
                // identical copies collapse to one record, and any genuinely
                // conflicting record just becomes a same-key collision that
                // buildExperimentalZipMetadataPlan already resolves by omitting GPS
                // rather than guessing.
                val memoryJsonSources = withContext(ioDispatcher) {
                    zipFiles.mapNotNull { zipPath -> readExportHistory(zipPath, outDir) }
                }

                val records = memoryJsonSources.flatMap { parseZipMemoryRecords(it) }.distinct()
                if (memoryJsonSources.size > 1) {
                    log("[INFO] Precise matching found memories_history.json in ${plural(Res.plurals.count_zip_files, memoryJsonSources.size)}; merged into ${plural(Res.plurals.count_records, records.size)}.")
                }
                val plan = buildExperimentalZipMetadataPlan(itemsByZip.values.flatten(), records)
                plan.matchSummary?.let { summary ->
                    val total = plural(Res.plurals.count_memories, summary.total)
                    val message = getString(Res.string.zip_match_summary, summary.matched, total)
                    val fallback = if (summary.matched < summary.total) {
                        " " + getString(Res.string.zip_match_fallback)
                    } else ""
                    log("[INFO] $message$fallback")
                }
                plan.warnings.forEach { log("[WARN] $it") }
                if (plan.targets.isEmpty()) {
                    log("[WARN] Precise matching found no files to tag; writing dates only.")
                    writeZipDateMetadata(itemsByZip, outDir, workerCount, downloadedMeta)
                } else {
                    writeZipExperimentalMetadata(plan.targets, outDir, workerCount, downloadedMeta, runCombine)
                }
            } else {
                writeZipDateMetadata(itemsByZip, outDir, workerCount, downloadedMeta)
            }
        }

        val derived = CombineDerivatives()
        if (runCombine) {
            val (combined, skipped, errors) = runCombinePhase(outDir, downloadedMeta, derived, keepOriginals)
            pipelineCombinedCount = combined
            pipelineCombineSkipped = skipped
            pipelineCombineErrors = errors
        }

        if (runDedupe) runDeduplication(outDir, dryRun)

        runCatching {
            // writeMerging, not write: the FileMeta(…) entries above are built from scratch by
            // this run and carry `favorited = false`, and a favorite toggled *during* the run
            // exists only on disk. Writing the run's own map would wipe both.
            VaultIndex.writeMerging(fileSystem, outDir, downloadedMeta, derived.favoritesFrom, derived.goneSources)
            log("[INFO] Library badges saved (${plural(Res.plurals.count_files, downloadedMeta.size)}).")
        }.onFailure { e ->
            // Every badge and favorite this run carried lives in that file; failing to save it
            // is a failed step, not a footnote under "Run complete!" (D10).
            log("[ERROR] Could not save the Library's badges: ${e.message}")
            pipelineFailureCount++
        }

        val summary = buildString {
            append("[SUCCESS] Done — ${plural(Res.plurals.count_memories, totalMemoryCount)}")
            append(", ${plural(Res.plurals.count_files, extractedCount + skippedCount)} on disk")
            if (runCombine && pipelineCombinedCount > 0) {
                append(", ${plural(Res.plurals.count_overlays, pipelineCombinedCount)} combined")
                if (pipelineCombineSkipped > 0) append(" (${plural(Res.plurals.count_overlay_pairs, pipelineCombineSkipped)} skipped)")
            }
            if (pipelineCombineErrors > 0) append(", ${plural(Res.plurals.count_combine_errors, pipelineCombineErrors)}")
            append(".")
        }
        log(summary)
    }

    // ── Legacy pipeline ──────────────────────────────────────────────────────
    private suspend fun runLegacyPipeline(
        outDir: String,
        runDownload: Boolean,
        runMetadata: Boolean,
        runCombine: Boolean,
        runDedupe: Boolean,
        dryRun: Boolean,
        workerCount: Int,
        keepOriginals: Boolean,
    ) {
        progressText = progressStrings.readingMemories
        log("[INFO] Starting run…")

        val htmlPath = htmlFile ?: throw PipelineAbortException("No HTML/JSON file selected.")
        val fileContent = fileSystem.read(htmlPath.toPath()) { readUtf8() }
        val isJson = htmlPath.endsWith(".json", ignoreCase = true)
        log("[INFO] Parsing memories history (${if (isJson) "JSON" else "HTML"})…")

        val parsed = if (isJson) HistoryParser.parseJson(fileContent) else HistoryParser.parse(fileContent)
        log("[INFO] File size: ${fileContent.length / 1024}KB — parsed ${plural(Res.plurals.count_items, parsed.size)}")
        if (parsed.isEmpty() && isJson)
            log("[DEBUG] JSON parsed but 0 items — verify the file contains a 'Saved Media' array")
        if (parsed.isEmpty() && !isJson) log("[DEBUG] ${HistoryParser.diagnose(fileContent)}")
        if (AppBuildConfig.IS_DEBUG) log("[DEBUG] Limiting to 2500 items (debug mode)")

        val items = if (AppBuildConfig.IS_DEBUG) parsed.take(2500) else parsed
        if (items.isEmpty()) throw PipelineAbortException("No items found. Use memories_history.json from your Snapchat export (accounts.snapchat.com/v2/download-my-data).")

        val downloadedMeta: MutableMap<String, FileMeta> = VaultIndex.read(fileSystem, outDir).toMutableMap()

        // Items with a file on disk after the download phase; used by the metadata pass.
        val presentItems = mutableListOf<MemoryItem>()

        if (runDownload) {
            log("[INFO] Downloading files in parallel…")
            val httpClient = httpClientFactory()
            var downloadedCount = 0
            var skippedCount = 0
            var errorCount = 0
            var done = 0
            val totalCount = items.size
            val dlEta = EtaEstimator()
            val downloadingText = progressStrings.downloading(totalCount)

            try {
                val downloader = DownloadEngine(httpClient, fileSystem)
                // onProgress is serialized by DownloadEngine's single consumer coroutine.
                val results = downloader.downloadAll(items, outDir, workerCount) { result ->
                    done++
                    dlEta.record(done)
                    progress = done.toFloat() / totalCount
                    progressText = downloadingText(done, totalCount)
                    val rate = dlEta.ratePerSec()
                    if (rate != null) {
                        speedText = "${rate.toInt().coerceAtLeast(1)} files/s"
                        etaText = when (val etaSec = dlEta.etaSeconds(totalCount, done)) {
                            null -> "ETA: --"
                            0L -> "ETA: done"
                            else -> "ETA: ${formatEta(etaSec)}"
                        }
                    }
                    val name = result.item.downloadedPath?.let { path ->
                        val lastSlash = path.lastIndexOfAny(charArrayOf('/', '\\'))
                        if (lastSlash != -1) path.substring(lastSlash + 1) else path
                    } ?: downloader.buildFilename(result.item, null)
                    when {
                        result.status == "downloaded" -> {
                            downloadedCount++
                            log("[DOWNLOADED] $name")
                            downloadedMeta[name] = FileMeta(hasGps = false, hasOverlay = false)
                        }
                        result.status == "skipped" -> {
                            skippedCount++
                            log("[SKIPPED] $name (already exists)")
                        }
                        else -> {
                            errorCount++
                            pipelineFailureCount++
                            log("[ERROR] Failed $name: ${result.status}")
                        }
                    }
                }
                // By path, not by row: a repeated export row resolves to the file its twin
                // downloaded (D08), and every phase after this one is per *file*. A duplicate
                // here hands the same archive to the extractor twice — which reports the
                // second as missing, having deleted it — and makes the metadata pass re-run
                // exiftool over it against an inflated total.
                presentItems.addAll(
                    results.map { it.item }
                        .filter { it.downloadedPath != null }
                        .distinctBy { it.downloadedPath },
                )
            } finally {
                httpClient.close()
            }
            speedText = "SPEED: --"
            etaText = "ETA: --"
            log("[INFO] Downloads: ${plural(Res.plurals.count_new_files, downloadedCount)}, ${plural(Res.plurals.count_existing_files, skippedCount)}${if (errorCount > 0) ", ${plural(Res.plurals.count_errors, errorCount)}" else ""}.")
        }

        currentStep = 2

        // Memories with overlays arrive as small .zip archives; extract them flat as
        // -main/-overlay pairs (legacy Python parity) so the combine phase can find them.
        //
        // Only the archives this run put on disk are eligible. presentItems covers both
        // fresh downloads and ones already present from an interrupted run, so resume
        // still works — but a ZIP the user keeps in the destination for their own reasons
        // is never opened, flattened, or deleted (D01).
        progressText = progressStrings.extractingArchives
        val ownedArchives = presentItems.mapNotNull { it.downloadedPath }
            .filter { it.substringAfterLast('.', "").lowercase() == "zip" }
        val extractedFiles = zipPipelineRunner.extractDownloadedArchives(outDir, ownedArchives) { msg ->
            log("[WARN] [archive] $msg")
            pipelineWarningCount++
        }
        if (extractedFiles.isNotEmpty()) {
            log("[INFO] Extracted ${plural(Res.plurals.count_files, extractedFiles.size)} from downloaded overlay archives.")
        }

        if (runMetadata) {
            legacyMetadataPass(presentItems, extractedFiles, downloadedMeta)
        }

        val derived = CombineDerivatives()
        if (runCombine) {
            runCombinePhase(outDir, downloadedMeta, derived, keepOriginals)
        }

        if (runDedupe) runDeduplication(outDir, dryRun)

        runCatching {
            // writeMerging, not write: the FileMeta(…) entries above are built from scratch by
            // this run and carry `favorited = false`, and a favorite toggled *during* the run
            // exists only on disk. Writing the run's own map would wipe both.
            VaultIndex.writeMerging(fileSystem, outDir, downloadedMeta, derived.favoritesFrom, derived.goneSources)
            log("[INFO] Library badges saved (${plural(Res.plurals.count_files, downloadedMeta.size)}).")
        }.onFailure { e ->
            // Every badge and favorite this run carried lives in that file; failing to save it
            // is a failed step, not a footnote under "Run complete!" (D10).
            log("[ERROR] Could not save the Library's badges: ${e.message}")
            pipelineFailureCount++
        }
    }

    private suspend fun writeZipDateMetadata(
        itemsByZip: Map<String, List<HtmlMemoryEntry>>,
        outDir: String,
        workerCount: Int,
        downloadedMeta: MutableMap<String, FileMeta>,
    ) {
        val metaEntries = itemsByZip.values.flatten()
        val metaTotal = metaEntries.size
        val byDate = metaEntries.groupBy { it.date }
        log("[INFO] Writing date metadata — ${plural(Res.plurals.count_files, metaTotal)} across ${plural(Res.plurals.count_date_groups, byDate.size)}…")

        var metaCount = 0
        var metaDone = 0
        var metaFailCount = 0
        val metaEta = EtaEstimator()

        data class BatchResult(val tagged: Int, val entries: List<HtmlMemoryEntry>, val warnings: List<String>)

        val metaChannel = Channel<BatchResult>(Channel.UNLIMITED)
        val metaSemaphore = Semaphore(workerCount)

        coroutineScope {
            launch {
                for (r in metaChannel) {
                    r.warnings.forEach { log("[WARN] $it") }
                    metaCount += r.tagged
                    metaFailCount += (r.entries.size - r.tagged)
                    r.entries.forEach { entry ->
                        downloadedMeta[entry.fileName] = FileMeta(hasGps = false, hasOverlay = entry.hasOverlay)
                    }
                    metaDone += r.entries.size
                    metaEta.record(metaDone)
                    progress = metaDone.toFloat() / metaTotal.coerceAtLeast(1)
                    progressText = progressStrings.metadata(metaDone, metaTotal)
                    val rate = metaEta.ratePerSec()
                    if (rate != null) {
                        speedText = "${rate.toInt().coerceAtLeast(1)} files/s"
                        etaText = when (val etaSec = metaEta.etaSeconds(metaTotal, metaDone)) {
                            null -> "ETA: --"
                            0L -> "ETA: done"
                            else -> "ETA: ${formatEta(etaSec)}"
                        }
                    }
                }
            }

            byDate.entries.map { (date, entries) ->
                async(ioDispatcher) {
                    currentCoroutineContext().ensureActive()
                    metaSemaphore.withPermit {
                        val paths = entries.map { "$outDir/${it.fileName}" }
                        val warnings = mutableListOf<String>()
                        val tagged = runInterruptibleCompat {
                            mediaProcessor.writeDateMetadataBatch(paths, date) { msg ->
                                warnings.add(msg)
                            }
                        }
                        metaChannel.send(BatchResult(tagged, entries, warnings))
                    }
                }
            }.awaitAll()

            metaChannel.close()
        }

        speedText = "SPEED: --"
        etaText = "ETA: --"
        log("[INFO] Metadata: ${plural(Res.plurals.count_files, metaCount)} tagged${if (metaFailCount > 0) ", ${plural(Res.plurals.count_files, metaFailCount)} could not be tagged (see [WARN] lines above)" else ""}.")
        pipelineFailureCount += metaFailCount
    }

    // Snapchat sometimes stores overlay images as WebP but names them ".png"; exiftool
    // rejects them ("looks more like a RIFF") and the write fails. Checked by magic bytes,
    // not extension — matches the guard writeDateMetadataBatch.runGroup already applies on
    // the date-only path, so both metadata paths skip these before spawning exiftool.
    // internal (not private) so DashboardViewModelTest can verify it directly.
    internal fun isRiffMislabeledAsPng(path: String): Boolean {
        if (!path.endsWith(".png", ignoreCase = true)) return false
        return try {
            fileSystem.source(path.toPath()).buffer().use { source ->
                val header = source.readByteArray(4L)
                header[0] == 'R'.code.toByte() && header[1] == 'I'.code.toByte() &&
                    header[2] == 'F'.code.toByte() && header[3] == 'F'.code.toByte()
            }
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun writeZipExperimentalMetadata(
        targets: List<ZipMetadataTarget>,
        outDir: String,
        workerCount: Int,
        downloadedMeta: MutableMap<String, FileMeta>,
        combineRuns: Boolean,
    ) {
        log("[INFO] Writing metadata — ${plural(Res.plurals.count_files, targets.size)} (date, plus GPS where matched)…")
        progress = 0f
        progressText = progressStrings.metadata(0, targets.size)

        var gpsCount = 0
        var dateCount = 0
        var failCount = 0
        var riffSkippedCount = 0
        val failSamples = mutableListOf<String>()
        val riffSkippedSamples = mutableListOf<String>()
        var done = 0
        val metaEta = EtaEstimator()

        data class Result(val target: ZipMetadataTarget, val outcome: String)

        val channel = Channel<Result>(Channel.UNLIMITED)
        val semaphore = Semaphore(workerCount)

        coroutineScope {
            launch {
                for (result in channel) {
                    when (result.outcome) {
                        "gps" -> {
                            gpsCount++
                            downloadedMeta[result.target.fileName] = FileMeta(hasGps = true, hasOverlay = result.target.hasOverlay, latitude = result.target.latitude, longitude = result.target.longitude)
                        }
                        "date" -> {
                            dateCount++
                            downloadedMeta[result.target.fileName] = FileMeta(hasGps = false, hasOverlay = result.target.hasOverlay)
                        }
                        "skipped_riff" -> {
                            riffSkippedCount++
                            if (riffSkippedSamples.size < 5) riffSkippedSamples.add(result.target.fileName)
                        }
                        else -> {
                            failCount++
                            if (failSamples.size < 5) failSamples.add(result.target.fileName)
                        }
                    }
                    done++
                    metaEta.record(done)
                    progress = done.toFloat() / targets.size.coerceAtLeast(1)
                    progressText = progressStrings.metadata(done, targets.size)
                    val rate = metaEta.ratePerSec()
                    if (rate != null) {
                        speedText = "${rate.toInt().coerceAtLeast(1)} files/s"
                        etaText = when (val etaSec = metaEta.etaSeconds(targets.size, done)) {
                            null -> "ETA: --"
                            0L -> "ETA: done"
                            else -> "ETA: ${formatEta(etaSec)}"
                        }
                    }
                }
            }

            targets.map { target ->
                async(ioDispatcher) {
                    currentCoroutineContext().ensureActive()
                    semaphore.withPermit {
                        val path = "$outDir/${target.fileName}"
                        val outcome = if (isRiffMislabeledAsPng(path)) {
                            "skipped_riff"
                        } else {
                            runInterruptibleCompat {
                                if (target.latitude != null && target.longitude != null) {
                                    if (mediaProcessor.writeGpsMetadata(path, target.latitude, target.longitude, target.dateStr)) "gps" else "fail"
                                } else {
                                    if (mediaProcessor.writeDateMetadata(path, target.dateStr)) "date" else "fail"
                                }
                            }
                        }
                        channel.send(Result(target, outcome))
                    }
                }
            }.awaitAll()

            channel.close()
        }

        speedText = "SPEED: --"
        etaText = "ETA: --"
        if (riffSkippedCount > 0) {
            log(riffSkipLogLine(riffSkippedCount, riffSkippedSamples, combineRuns))
        }
        if (failCount > 0) {
            log("[WARN] Metadata: failed to tag ${plural(Res.plurals.count_files, failCount)}. Examples: ${failSamples.joinToString(", ")}")
        }
        log(
            "[INFO] Metadata: ${gpsCount + dateCount} tagged ($gpsCount with GPS)" +
                (if (riffSkippedCount > 0) ", $riffSkippedCount skipped (mislabeled)" else "") +
                (if (failCount > 0) ", $failCount failed" else "") +
                "."
        )
        pipelineFailureCount += failCount
    }

    /** What the index write needs to know about files the combine step derived. */
    private class CombineDerivatives {
        val favoritesFrom = mutableMapOf<String, String>()
        val goneSources = mutableSetOf<String>()
    }

    // Shared by both pipelines: combines every -main/-overlay pair in outDir.
    // Returns (combined, skipped, errors).
    private suspend fun runCombinePhase(
        outDir: String,
        meta: MutableMap<String, FileMeta>,
        derived: CombineDerivatives,
        keepOriginals: Boolean,
    ): Triple<Int, Int, Int> {
        var combinedCount = 0
        var combineErrorCount = 0
        var combineSkippedCount = 0
        var combineDone = 0
        var combineTotal = 1
        var summaryLogged = false
        val combineEta = EtaEstimator()
        var combineEncoder: String? = null
        progress = 0f
        indeterminate = false
        progressText = progressStrings.combiningOverlays

        // The per-pair combine summary used to be logged after the whole combine phase
        // returned — which is after the date-fallback sub-phase below, so it read as
        // describing work that had finished several minutes earlier (BUG-14). Logging it
        // the moment the per-pair loop itself finishes keeps the log chronological.
        fun logCombineSummaryOnce() {
            if (summaryLogged) return
            summaryLogged = true
            val combineSummary = buildString {
                append("[INFO] Combined ${progressStrings.overlayPairs(combinedCount)}")
                if (combineSkippedCount > 0) append(", ${progressStrings.overlayPairs(combineSkippedCount)} skipped (see warnings above)")
                if (combineErrorCount > 0) append(", ${progressStrings.errors(combineErrorCount)}")
                append(".")
            }
            log(combineSummary)
            pipelineFailureCount += combineErrorCount
            mediaProcessor.videoEncodeStats()?.let { stats ->
                if (stats.hardware + stats.software > 0) {
                    log("[INFO] Video encodes: ${stats.hardware} hardware, ${stats.software} software.")
                    // A hardware encoder was active at start but some files still went software.
                    if (combineEncoder != null && stats.software > 0) {
                        log("[WARN] ${progressStrings.videoEncodes(stats.software)} fell back to software encoding.")
                    }
                }
            }
        }

        zipPipelineRunner.combineAll(
            outDir,
            deleteOriginals = !keepOriginals,
            workerCount = workerCount,
            onMetaError = { msg ->
                // A combined file left without its date — a failed write, not a remark.
                log("[ERROR] $msg")
                pipelineFailureCount++
            },
            onStart = { actual ->
                combineTotal = actual.coerceAtLeast(1)
                mediaProcessor.resetVideoEncodeStats()
                // Probe-backed: names an encoder only if a real test encode succeeded.
                combineEncoder = mediaProcessor.activeVideoEncoder()
                val encoderLabel = combineEncoder?.let { "hardware ($it)" } ?: "software (libx264)"
                log("[INFO] Found ${progressStrings.overlayPairs(actual)}. Combining… [video encoder: $encoderLabel]")
                progressText = progressStrings.combining(0, actual)
                // Nothing to combine — no onProgress callback will ever fire to close this out.
                if (actual == 0) {
                    progress = 1f
                    logCombineSummaryOnce()
                }
            },
            onMetaStart = { total ->
                // The batch below reports no per-file progress; show that honestly instead
                // of a precise-looking 0% (BUG-04) — and reset stale combine-phase metrics
                // (BUG-04's "stale ETA/pairs-per-sec" complaint) the moment this sub-phase
                // starts, not whenever the whole combine phase eventually returns.
                log("[INFO] Tagging combined ${progressStrings.files(total)} with date metadata…")
                progressText = progressStrings.taggingCombined
                progress = 0f
                indeterminate = true
                speedText = "SPEED: --"
                etaText = "ETA: --"
            }
        ) { result ->
            result.warnings.forEach { log("[WARN] $it") }
            pipelineWarningCount += result.warnings.size
            when {
                result.status == "combined" -> {
                    combinedCount++
                    recordCombinedOutput(result, meta, derived)
                }
                result.status.startsWith("skipped:") -> {
                    combineSkippedCount++
                    // The summary sends the reader to the warnings for why. A skip that brought
                    // none of its own (FFmpeg missing) would otherwise go unexplained.
                    if (result.warnings.isEmpty()) {
                        log("[WARN] ${combineSubject(result)}: ${result.status.removePrefix("skipped:").trim()}")
                        pipelineWarningCount++
                    }
                }
                result.status.startsWith("error") -> {
                    combineErrorCount++
                    // Named by file: the truncated UUID this used to print matched nothing the
                    // user could find on disk.
                    log("[ERROR] Could not combine ${combineSubject(result)}: ${result.status.removePrefix("error:").trim()}")
                }
            }
            combineDone++
            combineEta.record(combineDone)
            progress = combineDone.toFloat() / combineTotal
            progressText = progressStrings.combining(combineDone, combineTotal)
            val rate = combineEta.ratePerSec()
            if (rate != null) {
                speedText = "${rate.toInt().coerceAtLeast(1)} pairs/s"
                etaText = when (val etaSec = combineEta.etaSeconds(combineTotal, combineDone)) {
                    null -> "ETA: --"
                    0L -> "ETA: done"
                    else -> "ETA: ${formatEta(etaSec)}"
                }
            }
            if (combineDone == combineTotal) {
                speedText = "SPEED: --"
                etaText = "ETA: --"
                logCombineSummaryOnce()
            }
        }
        // Phase completion write (BUG-04): whether or not the date-fallback sub-phase ran,
        // the combine phase as a whole is done here — don't leave the ring parked at 0%.
        indeterminate = false
        progress = 1f
        speedText = "SPEED: --"
        etaText = "ETA: --"
        return Triple(combinedCount, combineSkippedCount, combineErrorCount)
    }


    //META legacy metadata pass: full date+TIME from the history file's dateStr, plus GPS
    //META when the history file provided coordinates — richer than the ZIP path's date-only tags.
    //META Overlay files are skipped (combine consumes them; the combined output inherits the
    //META main file's tags via exiftool copy) — matches the legacy Python behavior.
    private suspend fun legacyMetadataPass(
        presentItems: List<MemoryItem>,
        extractedFiles: List<String>,
        downloadedMeta: MutableMap<String, FileMeta>,
    ) {
        data class MetaTarget(val path: String, val dateStr: String?, val lat: Double?, val lon: Double?)

        fun leafName(path: String): String {
            val lastSlash = path.lastIndexOfAny(charArrayOf('/', '\\'))
            return if (lastSlash != -1) path.substring(lastSlash + 1) else path
        }

        // Owner lookup for extracted archive contents: "<base>-main.jpg" came from "<base>.zip".
        val itemByArchiveBase = presentItems
            .filter { it.downloadedPath?.endsWith(".zip", ignoreCase = true) == true }
            .associateBy { leafName(it.downloadedPath!!).removeSuffix(".zip") }

        val targets = mutableListOf<MetaTarget>()
        presentItems
            .filter { it.downloadedPath != null && !it.downloadedPath.endsWith(".zip", ignoreCase = true) }
            .forEach { targets.add(MetaTarget(it.downloadedPath!!, it.dateStr, it.latitude, it.longitude)) }
        for (path in extractedFiles) {
            val name = leafName(path)
            if ("-overlay." in name) continue
            val base = name.substringBefore("-main.").takeIf { it != name }
            val owner = base?.let { itemByArchiveBase[it] }
            targets.add(MetaTarget(path, owner?.dateStr, owner?.latitude, owner?.longitude))
        }

        if (targets.isEmpty()) return
        log("[INFO] Writing metadata (date + GPS where available) to ${plural(Res.plurals.count_files, targets.size)}…")
        progress = 0f
        progressText = progressStrings.metadata(0, targets.size)

        var gpsCount = 0
        var dateCount = 0
        var failCount = 0
        var noDateCount = 0
        var done = 0
        val metaEta = EtaEstimator()

        // outcome: "gps", "date", "fail", "nodate"
        val channel = Channel<Pair<MetaTarget, String>>(Channel.UNLIMITED)
        val semaphore = Semaphore(workerCount)

        coroutineScope {
            // Single consumer — serializes counters, UI state, and vault index updates.
            launch {
                for ((target, outcome) in channel) {
                    when (outcome) {
                        "gps" -> {
                            gpsCount++
                            downloadedMeta[leafName(target.path)] = FileMeta(hasGps = true, hasOverlay = false, latitude = target.lat, longitude = target.lon)
                        }
                        "date" -> dateCount++
                        "fail" -> failCount++
                        "nodate" -> noDateCount++
                    }
                    done++
                    metaEta.record(done)
                    progress = done.toFloat() / targets.size
                    progressText = progressStrings.metadata(done, targets.size)
                    val rate = metaEta.ratePerSec()
                    if (rate != null) {
                        speedText = "${rate.toInt().coerceAtLeast(1)} files/s"
                        etaText = when (val etaSec = metaEta.etaSeconds(targets.size, done)) {
                            null -> "ETA: --"
                            0L -> "ETA: done"
                            else -> "ETA: ${formatEta(etaSec)}"
                        }
                    }
                }
            }

            targets.map { target ->
                async(ioDispatcher) {
                    semaphore.withPermit {
                        val outcome = runInterruptibleCompat {
                            when {
                                target.lat != null && target.lon != null ->
                                    //META GPS + full datetime in one exiftool call
                                    if (mediaProcessor.writeGpsMetadata(target.path, target.lat, target.lon, target.dateStr)) "gps" else "fail"
                                target.dateStr != null ->
                                    if (mediaProcessor.writeDateMetadata(target.path, target.dateStr)) "date" else "fail"
                                else -> "nodate"
                            }
                        }
                        channel.send(target to outcome)
                    }
                }
            }.awaitAll()

            channel.close()
        }

        speedText = "SPEED: --"
        etaText = "ETA: --"
        val summary = buildString {
            append("[INFO] Metadata: ${gpsCount + dateCount} tagged ($gpsCount with GPS)")
            if (noDateCount > 0) append(", $noDateCount had no date in the history file")
            if (failCount > 0) append(", $failCount failed")
            append(".")
        }
        log(summary)
        pipelineFailureCount += failCount
    }

    private suspend fun runDeduplication(outDir: String, dryRun: Boolean) {
        log("[INFO] Scanning for duplicate files…${if (dryRun) " (preview — nothing will be deleted)" else ""}")
        progressText = progressStrings.dedupeScanning
        speedText = "SPEED: --"
        etaText = "ETA: --"
        // Hashing/deletion runs as one blocking call with no per-file callback — show that
        // honestly (BUG-04) instead of parking the ring at whatever value the prior phase
        // left it on.
        indeterminate = true
        val deduplicator = Deduplicator(fileSystem)
        val results = withContext(ioDispatcher) {
            // Read now, not from the run's copy: a heart pressed while this run was in flight
            // exists only on disk, and it is exactly the copy that must survive (D04).
            val favorites = VaultIndex.read(fileSystem, outDir).filterValues { it.favorited }.keys
            deduplicator.deduplicateFolder(outDir.toPath(), dryRun, favorites)
        }
        indeterminate = false
        progress = 1f
        if (results.isEmpty()) {
            log("[INFO] No duplicate files found.")
        } else {
            val totalDeleted = results.sumOf { it.deletedFiles.size }
            val totalFailed = results.sumOf { it.failedFiles.size }
            progressText = progressStrings.duplicates(totalDeleted, preview = dryRun)
            results.forEach { res ->
                if (dryRun) {
                    log("[WARN] Preview — would keep ${res.keptFile} and delete: ${res.deletedFiles.joinToString()}")
                } else {
                    if (res.deletedFiles.isNotEmpty()) {
                        log("[DELETED DUPES] Kept ${res.keptFile}, deleted: ${res.deletedFiles.joinToString()}")
                    }
                    if (res.failedFiles.isNotEmpty()) {
                        log("[WARN] Kept ${res.keptFile}, but could not delete (still on disk): ${res.failedFiles.joinToString()}")
                    }
                }
            }
            if (dryRun) {
                // Named after the switch. Nothing in the UI is called a dry run.
                log("[INFO] Preview complete — ${plural(Res.plurals.count_duplicate_files, totalDeleted)} would be deleted. Turn off Preview duplicate removal to delete them.")
            } else if (totalFailed > 0) {
                pipelineFailureCount += totalFailed
                log("[WARN] Deduplication: deleted ${plural(Res.plurals.count_files, totalDeleted)}; ${plural(Res.plurals.count_files, totalFailed)} could not be deleted.")
            }
        }
    }
}

/**
 * The log line for overlays the metadata step skipped because they are WebP named .png.
 *
 * It called them "harmless, they're consumed by the combine phase" whether or not that phase
 * was going to run. With combining off they stay in the library untagged.
 */
internal suspend fun riffSkipLogLine(count: Int, samples: List<String>, combineRuns: Boolean): String {
    val consequence = if (combineRuns) "harmless, they're consumed by the combine phase" else "they stay untagged"
    return "[INFO] Skipped ${plural(Res.plurals.count_overlays, count)} stored as WebP but named .png — exiftool would reject them; " +
        "$consequence. Examples: ${samples.joinToString(", ")}"
}

/** The main file of a combine result's pair, by name — what the user can find on disk. */
private fun combineSubject(result: CombineResult): String =
    result.sourcePaths.firstOrNull()?.substringAfterLast('/')?.substringAfterLast('\\')
        ?: result.outputPath.substringAfterLast('/').substringAfterLast('\\').ifEmpty { result.uuid }

private class EtaEstimator(private val windowMs: Long = 30_000L) {
    private data class Sample(val elapsedMs: Long, val done: Int)
    private val samples = ArrayDeque<Sample>()
    private val start = TimeSource.Monotonic.markNow()

    fun record(done: Int) {
        val now = start.elapsedNow().inWholeMilliseconds
        samples.addLast(Sample(now, done))
        val cutoff = now - windowMs
        while (samples.size > 2 && samples.first().elapsedMs < cutoff) samples.removeFirst()
    }

    fun ratePerSec(): Double? {
        if (samples.size < 2) return null
        val oldest = samples.first()
        val newest = samples.last()
        val windowDurationMs = (newest.elapsedMs - oldest.elapsedMs).coerceAtLeast(1)
        val delta = newest.done - oldest.done
        if (delta <= 0) return null
        return delta.toDouble() / windowDurationMs * 1000.0
    }

    fun etaSeconds(total: Int, done: Int): Long? {
        val rate = ratePerSec() ?: return null
        val remaining = (total - done).coerceAtLeast(0)
        if (remaining == 0) return 0L
        return (remaining / rate).toLong()
    }
}

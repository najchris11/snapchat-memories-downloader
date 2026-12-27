package com.najdev.snapvault.viewmodel

import com.najdev.snapvault.ImportManifest
import com.najdev.snapvault.ImportMode
import com.najdev.snapvault.OutputFolderMemory
import com.najdev.snapvault.PlatformPickers
import com.najdev.snapvault.ZipSourceMode
import com.najdev.snapvault.UnenforcedOutputDirectoryLocker
import com.najdev.snapvault.downloader.ArchiveSpace
import com.najdev.snapvault.downloader.DesktopZipPipelineRunner
import com.najdev.snapvault.downloader.ExtractionBudget
import com.najdev.snapvault.downloader.ZipPipelineRunner
import com.najdev.snapvault.metadata.DesktopMediaProcessor
import com.najdev.snapvault.parser.HtmlMemoryEntry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.FileSystem
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * D20: importing one archive at a time and deleting each as its contents land, for a user who
 * does not have room for every archive and all their contents at once.
 *
 * These run the real extractor over real ZIP files in a temporary directory: deleting the
 * user's only copy of their memories is what this mode does when it goes wrong, so the parts
 * that decide to delete are not faked.
 */
class LowSpaceImportTest {

    private lateinit var workDir: File
    private lateinit var zipDir: File
    private lateinit var outDir: File

    @BeforeTest
    fun setUp() {
        workDir = File.createTempFile("low-space-import", "").apply { delete(); mkdirs() }
        zipDir = File(workDir, "zips").apply { mkdirs() }
        outDir = File(workDir, "library").apply { mkdirs() }
    }

    @AfterTest
    fun tearDown() {
        workDir.deleteRecursively()
    }

    private fun exportZip(name: String, memories: List<String>, historyJson: String? = null): File {
        val zip = File(zipDir, name)
        ZipOutputStream(zip.outputStream()).use { zos ->
            memories.forEach { fileName ->
                zos.putNextEntry(ZipEntry("memories/$fileName"))
                zos.write(ByteArray(2048) { fileName.length.toByte() })
                zos.closeEntry()
            }
            if (historyJson != null) {
                zos.putNextEntry(ZipEntry("json/memories_history.json"))
                zos.write(historyJson.toByteArray())
                zos.closeEntry()
            }
        }
        return zip
    }

    private inner class Pickers(private val zips: List<String>) : PlatformPickers {
        override fun pickHtmlFile(onResult: (String?) -> Unit) = onResult(null)
        override fun pickOutputFolder(onResult: (String?) -> Unit) = onResult(null)
        override fun pickZipFolder(onResult: (String?) -> Unit) = onResult(zipDir.path)
        override fun pickMultipleZips(onResult: (List<String>) -> Unit) = onResult(zips)
    }

    private fun viewModel(
        zips: List<File>,
        runner: ZipPipelineRunner? = null,
        // Availability is injected explicitly here; tests that exercise
        // the offer itself (rather than the deletion mechanics via lowSpaceMode = true directly)
        // opt in explicitly.
        lowSpaceDeleteEnabled: Boolean = false,
    ): DashboardViewModel {
        val real = DesktopZipPipelineRunner(DesktopMediaProcessor())
        return DashboardViewModel(
            zipPipelineRunner = runner ?: real,
            mediaProcessor = DesktopMediaProcessor(),
            fileSystem = FileSystem.SYSTEM,
            pickers = Pickers(zips.map { it.path }),
            outputDirectoryLocker = UnenforcedOutputDirectoryLocker,
            outputFolderMemory = object : OutputFolderMemory {
                override fun load() = outDir.path
                override fun save(path: String?) = Unit
            },
            lowSpaceDeleteEnabled = lowSpaceDeleteEnabled,
        ).apply {
            changeZipSourceMode(ZipSourceMode.MultipleFiles)
            pickMultipleZips()
        }
    }

    // Extraction only: metadata and combining need real tools and are not what this is about.
    private fun DashboardViewModel.startImport(lowSpaceMode: Boolean) = startSync(
        runDownload = false,
        runMetadata = false,
        experimentalMetadataMatching = false,
        runCombine = false,
        runDedupe = false,
        dryRun = true,
        lowSpaceMode = lowSpaceMode,
    )

    private fun await(viewModel: DashboardViewModel) = runBlocking {
        withTimeout(20_000) { while (viewModel.isRunning) delay(10) }
    }

    @Test
    fun diskSpaceCanBeEstimatedWithoutStartingOrWritingAnImport() = runBlocking {
        val zip = exportZip("part1.zip", listOf("2024-01-01_aaa-main.jpg"))
        val viewModel = viewModel(listOf(zip))
        val estimate = viewModel.estimateImportSpace()
        assertNotNull(estimate)
        assertEquals(2048L, estimate.requiredBytes)
        assertTrue(estimate.availableBytes >= 0)
        assertEquals(1, estimate.archiveCount)
        assertFalse(viewModel.isRunning)
        assertTrue(zip.exists())
        assertTrue(outDir.listFiles()!!.isEmpty(), "planning must not create library files")
        viewModel.dispose()
    }

    @Test
    fun conflictingHistoryBackupsAreNeverOverwrittenToAuthorizeDeletion() {
        val zip = exportZip("part1.zip", listOf("2024-01-01_aaa-main.jpg"), "new history")
        val backup = File(outDir, "${ImportManifest.DIR_NAME}/history/part1.zip.json")
        backup.parentFile.mkdirs()
        backup.writeText("previous export history")
        val viewModel = viewModel(listOf(zip))
        viewModel.startImport(lowSpaceMode = true)
        await(viewModel)
        assertEquals("previous export history", backup.readText())
        assertTrue(zip.exists(), "the new history must remain recoverable in its archive")
        viewModel.dispose()
    }

    @Test
    fun eachArchiveIsDeletedOnceItsContentsAreOnDisk() {
        val first = exportZip("part1.zip", listOf("2024-01-01_aaa-main.jpg"))
        val second = exportZip("part2.zip", listOf("2024-01-02_bbb-main.jpg", "2024-01-02_bbb-overlay.png"))
        val viewModel = viewModel(listOf(first, second))

        viewModel.startImport(lowSpaceMode = true)
        await(viewModel)

        assertFalse(first.exists(), "part1.zip was imported and should be gone")
        assertFalse(second.exists(), "part2.zip was imported and should be gone")
        listOf("2024-01-01_aaa-main.jpg", "2024-01-02_bbb-main.jpg", "2024-01-02_bbb-overlay.png").forEach {
            assertTrue(File(outDir, it).isFile, "$it should have been extracted")
        }
        val manifest = ImportManifest.read(FileSystem.SYSTEM, outDir.path).associateBy { it.name }
        assertTrue(manifest.getValue("part1.zip").deleted)
        assertTrue(manifest.getValue("part2.zip").deleted)
        viewModel.dispose()
    }

    // The ordinary import must not delete anything, however tight the disk is.
    @Test
    fun anOrdinaryImportLeavesEveryArchiveWhereItIs() {
        val zip = exportZip("part1.zip", listOf("2024-01-01_aaa-main.jpg"))
        val viewModel = viewModel(listOf(zip))

        viewModel.startImport(lowSpaceMode = false)
        await(viewModel)

        assertTrue(zip.exists(), "an ordinary import deletes no archives")
        assertEquals(emptyList(), ImportManifest.read(FileSystem.SYSTEM, outDir.path).filter { it.deleted })
        viewModel.dispose()
    }

    // A file of the same name already in the library is skipped by extraction, so this
    // archive's own bytes are not the ones on disk. Deleting it would destroy the only copy.
    @Test
    fun anArchiveWhoseContentsDidNotLandIsKept() {
        val zip = exportZip("part1.zip", listOf("2024-01-01_aaa-main.jpg"))
        File(outDir, "2024-01-01_aaa-main.jpg").writeBytes(ByteArray(11) { 9 })
        val viewModel = viewModel(listOf(zip))

        viewModel.startImport(lowSpaceMode = true)
        await(viewModel)

        assertTrue(zip.exists(), "an unverified archive must survive")
        val record = ImportManifest.read(FileSystem.SYSTEM, outDir.path).single { it.name == "part1.zip" }
        assertFalse(record.deleted)
        assertNotNull(record.keptBecause)
        assertTrue(viewModel.logs.any { "part1.zip" in it && "kept" in it.lowercase() }, viewModel.logs.toString())
        viewModel.dispose()
    }

    // GPS matching reads memories_history.json out of the archives, at a step that runs after
    // extraction. Deleting the archives without keeping it would quietly cost every later run
    // its location data.
    @Test
    fun theExportsHistoryIsKeptBeforeItsArchiveIsDeleted() {
        val history = """{"Saved Media":[{"Date":"2024-01-01 00:00:00 UTC","Media Type":"Image"}]}"""
        val zip = exportZip("part1.zip", listOf("2024-01-01_aaa-main.jpg"), historyJson = history)
        val viewModel = viewModel(listOf(zip))

        viewModel.startImport(lowSpaceMode = true)
        await(viewModel)

        assertFalse(zip.exists())
        val stashed = File(outDir, "${ImportManifest.DIR_NAME}/history/part1.zip.json")
        assertEquals(history, stashed.readText(), "the export's history must outlive its archive")
        viewModel.dispose()
    }

    private fun budgetOverriding(real: ZipPipelineRunner, budget: (List<ArchiveSpace>) -> ExtractionBudget) =
        object : ZipPipelineRunner by real {
            override fun extractionBudget(itemsByZip: Map<String, List<HtmlMemoryEntry>>, outputDir: String) =
                budget(real.extractionBudget(itemsByZip, outputDir)!!.archives)
        }

    @Test
    fun animportThatWillNotFitIsOfferedTheModeRatherThanOnlyRefused() {
        val zips = listOf(exportZip("part1.zip", listOf("2024-01-01_aaa-main.jpg")))
        val gb = 1024L * 1024 * 1024
        // Four archives' worth of contents, one archive's worth of room, and the archives are
        // on the output drive: does not fit as it stands, fits one at a time.
        val runner = budgetOverriding(DesktopZipPipelineRunner(DesktopMediaProcessor())) { archives ->
            ExtractionBudget(
                requiredBytes = 8 * gb,
                availableBytes = 3 * gb,
                archives = archives.map { it.copy(requiredBytes = 2 * gb, archiveBytes = 2 * gb, onOutputVolume = true) },
            )
        }
        val viewModel = viewModel(zips, runner, lowSpaceDeleteEnabled = true)

        viewModel.startImport(lowSpaceMode = false)
        await(viewModel)

        val offer = assertNotNull(viewModel.lowSpaceOffer, "the user was refused with no way forward")
        assertEquals(listOf("part1.zip"), offer.archiveNames)
        assertEquals(2 * gb, offer.reclaimableBytes)
        assertTrue(zips.single().exists(), "an offer deletes nothing on its own")
        viewModel.dispose()
    }

    /** Runs an import that does not fit, leaving the view model holding an offer for part1.zip. */
    private fun offeredPart1(choose: DashboardViewModel.() -> Unit): DashboardViewModel {
        val gb = 1024L * 1024 * 1024
        val refusing = budgetOverriding(DesktopZipPipelineRunner(DesktopMediaProcessor())) { archives ->
            ExtractionBudget(
                requiredBytes = 8 * gb,
                availableBytes = 3 * gb,
                archives = archives.map { it.copy(requiredBytes = gb, archiveBytes = gb, onOutputVolume = true) },
            )
        }
        // The accepted import measures free space again; this machine's real figure must not decide.
        val runner = object : ZipPipelineRunner by refusing {
            override fun availableSpace(outputDir: String): Long = 10 * gb
        }
        val viewModel = viewModel(emptyList(), runner, lowSpaceDeleteEnabled = true).apply {
            pipelineOptions.runMetadata = false
            pipelineOptions.runCombine = false
            pipelineOptions.runDedupe = false
            choose()
        }
        viewModel.startSync()
        await(viewModel)
        assertEquals(listOf("part1.zip"), assertNotNull(viewModel.lowSpaceOffer).archiveNames)
        return viewModel
    }

    private fun DashboardViewModel.acceptAndAwait() {
        acceptLowSpaceOffer()
        await(this)
        assertTrue(logs.any { "Low-space import" in it }, logs.toString())
    }

    // Accepting re-listed the source folder, so a ZIP that arrived while the dialog was open was
    // imported and then permanently deleted, though the dialog had never named it (#76).
    @Test
    fun acceptingTheOfferLeavesAZipAddedToTheFolderSinceAlone() {
        val offered = exportZip("part1.zip", listOf("2024-01-01_aaa-main.jpg"))
        val viewModel = offeredPart1 { pickExportFolder() }

        val added = exportZip("part2.zip", listOf("2024-01-02_bbb-main.jpg"))
        viewModel.acceptAndAwait()

        assertTrue(added.exists(), "part2.zip was deleted without ever being offered")
        assertFalse(File(outDir, "2024-01-02_bbb-main.jpg").exists(), "only the listed ZIPs were agreed to")
        assertFalse(offered.exists(), "the ZIP that was offered is imported and deleted")
        assertTrue(File(outDir, "2024-01-01_aaa-main.jpg").isFile)
        viewModel.dispose()
    }

    // Accepting ran whatever was selected by then. A picker opened before the refusal can answer
    // after it, so consent for one ZIP deleted another (#76).
    @Test
    fun acceptingTheOfferIgnoresASelectionMadeAfterIt() {
        val offered = exportZip("part1.zip", listOf("2024-01-01_aaa-main.jpg"))
        val other = File(workDir, "other").apply { mkdirs() }
            .let { exportZip("other.zip", listOf("2024-01-02_bbb-main.jpg")).copyTo(File(it, "other.zip")) }
        File(zipDir, "other.zip").delete()
        val viewModel = offeredPart1 { selectExportSource(offered.path) }

        viewModel.selectExportSource(other.path)
        assertEquals(listOf(other.path), viewModel.selectedZipFiles, "the selection has to have changed")
        viewModel.acceptAndAwait()

        assertTrue(other.exists(), "other.zip was deleted without ever being offered")
        assertFalse(File(outDir, "2024-01-02_bbb-main.jpg").exists(), "only the listed ZIPs were agreed to")
        assertTrue(File(outDir, "2024-01-01_aaa-main.jpg").isFile)
        assertFalse(offered.exists(), "the ZIP that was offered is imported and deleted")
        viewModel.dispose()
    }

    // The same late answer can be a history file, which would have sent the accepted import down
    // the download pipeline instead.
    @Test
    fun acceptingTheOfferStillImportsTheZipsWhenAHistoryFileWasPickedSince() {
        val offered = exportZip("part1.zip", listOf("2024-01-01_aaa-main.jpg"))
        val history = File(workDir, "memories_history.json").apply { writeText("""{"Saved Media":[]}""") }
        val viewModel = offeredPart1 { selectExportSource(offered.path) }

        viewModel.selectExportSource(history.path)
        assertEquals(ImportMode.Legacy, viewModel.importMode, "the selection has to have changed")
        viewModel.acceptAndAwait()

        assertFalse(offered.exists())
        assertTrue(File(outDir, "2024-01-01_aaa-main.jpg").isFile)
        viewModel.dispose()
    }

    @Test
    fun anImportThatWillNotFitEvenOneArchiveAtATimeIsNotOfferedTheMode() {
        val zips = listOf(exportZip("part1.zip", listOf("2024-01-01_aaa-main.jpg")))
        val gb = 1024L * 1024 * 1024
        val runner = budgetOverriding(DesktopZipPipelineRunner(DesktopMediaProcessor())) { archives ->
            ExtractionBudget(
                requiredBytes = 40 * gb,
                availableBytes = 3 * gb,
                archives = archives.map { it.copy(requiredBytes = 40 * gb, archiveBytes = 40 * gb, onOutputVolume = true) },
            )
        }
        val viewModel = viewModel(zips, runner)

        viewModel.startImport(lowSpaceMode = false)
        await(viewModel)

        assertNull(viewModel.lowSpaceOffer, "deleting these archives would not make the import fit")
        assertTrue(viewModel.logs.any { "free space" in it.lowercase() }, viewModel.logs.toString())
        viewModel.dispose()
    }

    @Test
    fun archivesOnAnotherDriveAreNotOfferedTheMode() {
        val zips = listOf(exportZip("part1.zip", listOf("2024-01-01_aaa-main.jpg")))
        val gb = 1024L * 1024 * 1024
        val runner = budgetOverriding(DesktopZipPipelineRunner(DesktopMediaProcessor())) { archives ->
            ExtractionBudget(
                requiredBytes = 8 * gb,
                availableBytes = 3 * gb,
                archives = archives.map { it.copy(requiredBytes = 2 * gb, archiveBytes = 2 * gb, onOutputVolume = false) },
            )
        }
        val viewModel = viewModel(zips, runner)

        viewModel.startImport(lowSpaceMode = false)
        await(viewModel)

        assertNull(viewModel.lowSpaceOffer, "deleting archives on another drive frees nothing here")
        viewModel.dispose()
    }

    // Space the preflight counted on can be taken by anything else on the machine while the
    // import runs. Carrying on fills the disk and leaves a folder of half-written files.
    @Test
    fun anImportStopsCleanlyWhenTheDiskFillsUpPartWay() {
        val first = exportZip("part1.zip", listOf("2024-01-01_aaa-main.jpg"))
        val second = exportZip("part2.zip", listOf("2024-01-02_bbb-main.jpg"))
        val gb = 1024L * 1024 * 1024
        val real = DesktopZipPipelineRunner(DesktopMediaProcessor())
        var calls = 0
        val runner = object : ZipPipelineRunner by real {
            // Room for the first archive, none by the time the second is due.
            override fun availableSpace(outputDir: String): Long = if (calls++ == 0) 10 * gb else 1024
        }
        val viewModel = viewModel(listOf(first, second), runner)

        viewModel.startImport(lowSpaceMode = true)
        await(viewModel)

        assertFalse(first.exists(), "the archive that did fit was imported")
        assertTrue(second.exists(), "the one that did not must be left alone")
        assertTrue(File(outDir, "2024-01-01_aaa-main.jpg").isFile)
        assertFalse(File(outDir, "2024-01-02_bbb-main.jpg").exists(), "nothing half-written")
        assertTrue(
            viewModel.logs.any { "Stopping before part2.zip" in it },
            viewModel.logs.toString(),
        )
        viewModel.dispose()
    }
}

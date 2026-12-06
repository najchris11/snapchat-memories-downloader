package com.najdev.snapvault

import java.io.File
import javax.swing.JFileChooser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopPickersTest {
    // AWT's FileDialog is the native GTK chooser on Linux. On a desktop whose system FreeType
    // differs from the one the JDK bundles it logs "drawing failure for widget ... error occurred
    // in libfreetype" for every widget and the dialog cannot be used, so the ZIP files button was
    // dead there. Swing draws its own chooser and is unaffected.
    @Test
    fun linuxAvoidsTheNativeFileDialog() {
        assertFalse(usesNativeFileDialog("Linux"))
    }

    @Test
    fun macAndWindowsKeepTheirNativeFileDialog() {
        assertTrue(usesNativeFileDialog("Mac OS X"))
        assertTrue(usesNativeFileDialog("Windows 11"))
    }

    // The Dashboard files route needs multi-select for ZIPs without losing history file support.
    @Test
    fun linuxDashboardPickerAcceptsExportsAndReportsCancellation() {
        val titles = PickerTitles("Export", "History", "Output", "ZIP folder", "ZIP files", "ZIP archives")
        val exports = listOf(File("memories-1.zip"), File("memories-2.zip"))
        var approve = true
        val picker = DesktopPickers(titles, "Linux") { chooser ->
            assertTrue(chooser.isMultiSelectionEnabled)
            assertTrue(exports.all(chooser.fileFilter::accept))
            assertTrue(chooser.fileFilter.accept(File("memories_history.json")))
            assertTrue(chooser.fileFilter.accept(File("memories_history.html")))
            assertFalse(chooser.fileFilter.accept(File("unrelated.txt")))
            chooser.selectedFiles = exports.toTypedArray()
            if (approve) JFileChooser.APPROVE_OPTION else JFileChooser.CANCEL_OPTION
        }
        val results = mutableListOf<List<String>>()
        picker.pickExportFiles { results += it }
        approve = false
        picker.pickExportFiles { results += it }
        assertEquals(listOf(exports.map { it.absolutePath }, emptyList()), results)
    }

    @Test
    fun zipChooserSelectsSeveralFilesAndOnlyOffersZips() {
        val chooser = zipFilesChooser("Choose your Snapchat ZIP files", "ZIP archives")

        assertEquals("Choose your Snapchat ZIP files", chooser.dialogTitle)
        assertTrue(chooser.isMultiSelectionEnabled)
        assertEquals(JFileChooser.FILES_ONLY, chooser.fileSelectionMode)
        assertFalse(chooser.isAcceptAllFileFilterUsed)
        assertTrue(chooser.fileFilter.accept(File("memories-1.zip")))
        assertTrue(chooser.fileFilter.accept(File("MEMORIES-2.ZIP")))
        assertFalse(chooser.fileFilter.accept(File("memories_history.json")))
    }

    @Test
    fun historyChooserOffersJsonAndHtmlButNotArchives() {
        val chooser = historyFileChooser("Choose memories_history.json or .html", "Snapchat history")

        assertFalse(chooser.isMultiSelectionEnabled)
        assertTrue(chooser.fileFilter.accept(File("memories_history.json")))
        assertTrue(chooser.fileFilter.accept(File("memories_history.HTML")))
        assertFalse(chooser.fileFilter.accept(File("memories-1.zip")))
    }
}

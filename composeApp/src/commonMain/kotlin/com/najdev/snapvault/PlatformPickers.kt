package com.najdev.snapvault

import androidx.compose.runtime.Composable

interface PlatformPickers {
    fun sourceLabel(path: String): String? = null
    fun inspectExportSource(path: String): ExportSource? = null
    fun pickExportFile(onResult: (String?) -> Unit) = pickHtmlFile(onResult)
    fun pickExportFiles(onResult: (List<String>) -> Unit) =
        pickExportFile { onResult(listOfNotNull(it)) }
    fun pickHtmlFile(onResult: (String?) -> Unit)
    fun pickFolder(onResult: (String?) -> Unit) {
        pickOutputFolder(onResult)
    }
    fun pickOutputFolder(onResult: (String?) -> Unit)
    fun pickZipFolder(onResult: (String?) -> Unit)
    fun pickMultipleZips(onResult: (List<String>) -> Unit)
    // Paths here are picker results, including a folder if detection found a history file inside it.
    fun retainExportAccess(paths: Set<String>) {}
    fun releaseAllSecurityAccess() {}
}

@Composable
expect fun rememberPlatformPickers(): PlatformPickers

package com.najdev.snapvault

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
actual fun rememberPlatformPickers(): PlatformPickers {
    val context = LocalContext.current.applicationContext
    val access = remember(context) { AndroidDocumentAccess(context) }
    val scope = rememberCoroutineScope()
    val inspected = remember { mutableStateMapOf<String, AndroidExportDocument>() }
    var onFile by remember { mutableStateOf<((String?) -> Unit)?>(null) }
    var onFolder by remember { mutableStateOf<((String?) -> Unit)?>(null) }
    var acceptHistoryInBatch by remember { mutableStateOf(false) }
    var onFiles by remember { mutableStateOf<((List<String>) -> Unit)?>(null) }
    var unreadablePaths by remember { mutableStateOf(emptySet<String>()) }

    fun discard(document: AndroidExportDocument?) {
        val history = document?.source as? ExportSource.History
        if (history != null) File(history.path).delete()
    }

    suspend fun deliver(
        uris: List<Uri>,
        tree: Boolean,
        allowHistory: Boolean,
        callback: (List<String>) -> Unit,
    ) {
        val prepared = mutableListOf<AndroidExportDocument?>()
        try {
            withContext(Dispatchers.IO) {
                for (uri in uris) {
                    prepared += runCatching { access.prepare(uri, tree, allowHistory) }.getOrNull()
                }
            }
            unreadablePaths = uris.zip(prepared).filter { (_, document) -> document == null }
                .map { (uri, _) -> uri.toString() }.toSet()
            val paths = uris.zip(prepared) { uri, document ->
                if (document == null) uri.toString()
                else document.source.path.also { inspected[it] = document }
            }
            callback(paths)
        } finally {
            unreadablePaths = emptySet()
            // Cancellation during preparation can discard its result before it reaches the UI.
            // Remove any completed copy that was never registered with the current selection.
            prepared.filterNotNull()
                .filterNot { inspected[it.source.path] === it }
                .forEach(::discard)
        }
    }

    val fileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        val callback = onFile
        if (uri != null && callback != null) scope.launch {
            deliver(listOf(uri), tree = false, allowHistory = true) { callback(it.single()) }
        }
    }
    val folderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        val callback = onFolder
        if (uri != null && callback != null) scope.launch {
            deliver(listOf(uri), tree = true, allowHistory = true) { callback(it.single()) }
        }
    }
    val filesLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val callback = onFiles
        val allowHistory = acceptHistoryInBatch && uris.size == 1
        if (uris.isNotEmpty() && callback != null) scope.launch {
            deliver(uris, tree = false, allowHistory = allowHistory, callback)
        }
    }
    return remember {
        object : PlatformPickers {
            override fun inspectExportSource(path: String): ExportSource? =
                if (path in unreadablePaths) null else inspected[path]?.source
            override fun sourceLabel(path: String): String? = inspected[path]?.label
            override fun pickExportFile(onResult: (String?) -> Unit) { onFile = onResult; fileLauncher.launch(arrayOf("*/*")) }
            override fun pickHtmlFile(onResult: (String?) -> Unit) = pickExportFile(onResult)
            override fun pickFolder(onResult: (String?) -> Unit) = pickOutputFolder(onResult)
            override fun pickOutputFolder(onResult: (String?) -> Unit) = onResult(androidWorkingLibrary(context))
            override fun pickZipFolder(onResult: (String?) -> Unit) { onFolder = onResult; folderLauncher.launch(null) }
            override fun retainExportAccess(paths: Set<String>) {
                // Keep the established read-only grant for accepted archives, including SAF
                // trees that must still be readable by a fresh process.
                paths.mapNotNull(inspected::get).forEach { access.persistArchiveReadAccess(it.source) }
                for (path in inspected.keys - paths) {
                    discard(inspected.remove(path))
                }
            }
            override fun releaseAllSecurityAccess() = retainExportAccess(emptySet())
            override fun pickExportFiles(onResult: (List<String>) -> Unit) {
                acceptHistoryInBatch = true
                onFiles = onResult
                filesLauncher.launch(arrayOf("*/*"))
            }
            override fun pickMultipleZips(onResult: (List<String>) -> Unit) {
                acceptHistoryInBatch = false
                onFiles = onResult
                filesLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
            }
        }
    }
}

package com.najdev.snapvault

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import platform.Foundation.NSURL
import platform.UIKit.UIApplication
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerMode
import platform.UIKit.UIDocumentPickerViewController
import platform.UIKit.UISceneActivationStateForegroundActive
import platform.UIKit.UIViewController
import platform.UIKit.UIWindow
import platform.UIKit.UIWindowScene
import platform.darwin.NSObject

class IosPickers : PlatformPickers {
    // Retain a strong reference to the active delegate while the picker is presented.
    // UIDocumentPickerViewController.delegate is a weak reference in UIKit.
    private var activeDelegate: PickerDelegate? = null

    // Keep only one successful start per path, including paths selected in earlier batches.
    private val accessedUrls = mutableMapOf<String, NSURL>()

    // The picked path is a sandbox location (".../CoreSimulator/Devices/<id>/.../Documents/x.zip"
    // on a simulator), which the Dashboard used to show in full.
    override fun sourceLabel(path: String): String = sourceDisplayName(path)

    override fun pickExportFile(onResult: (String?) -> Unit) {
        presentPicker(types = listOf("public.zip-archive", "public.json", "public.html", "public.plain-text"), multiple = false) { urls ->
            onResult(urls.firstOrNull()?.path)
        }
    }

    override fun pickExportFiles(onResult: (List<String>) -> Unit) {
        presentPicker(
            types = listOf("public.zip-archive", "com.pkware.zip-archive", "public.json", "public.html", "public.plain-text"),
            multiple = true,
        ) { urls -> onResult(urls.mapNotNull { it.path }) }
    }

    override fun pickHtmlFile(onResult: (String?) -> Unit) {
        presentPicker(types = listOf("public.html", "public.plain-text"), multiple = false) { urls ->
            onResult(urls.firstOrNull()?.path)
        }
    }

    override fun pickFolder(onResult: (String?) -> Unit) {
        pickOutputFolder(onResult)
    }

    // No picker: a Files folder chosen here was never bookmarked, so it stopped being readable
    // after a relaunch. The app-owned library in Documents is always reachable, and the Files
    // app shows it under On My iPhone > SnapVault.
    override fun pickOutputFolder(onResult: (String?) -> Unit) {
        onResult(iosWorkingLibrary())
    }

    override fun pickZipFolder(onResult: (String?) -> Unit) {
        presentPicker(types = listOf("public.folder"), multiple = false) { urls ->
            onResult(urls.firstOrNull()?.path)
        }
    }

    override fun pickMultipleZips(onResult: (List<String>) -> Unit) {
        presentPicker(types = listOf("public.zip-archive", "com.pkware.zip-archive"), multiple = true) { urls ->
            onResult(urls.mapNotNull { it.path })
        }
    }

    override fun releaseAllSecurityAccess() = retainExportAccess(emptySet())

    override fun retainExportAccess(paths: Set<String>) {
        val obsoletePaths = accessedUrls.keys - paths
        for (path in obsoletePaths) {
            accessedUrls.remove(path)?.stopAccessingSecurityScopedResource()
        }
    }

    private fun presentPicker(
        types: List<String>,
        multiple: Boolean,
        onPicked: (List<NSURL>) -> Unit,
    ) {
        val rootVc = topViewController() ?: run {
            onPicked(emptyList())
            return
        }

        val delegate = PickerDelegate { urls, startedUrls ->
            activeDelegate = null
            for (url in startedUrls) {
                val path = url.path
                if (path == null || path in accessedUrls) url.stopAccessingSecurityScopedResource()
                else accessedUrls[path] = url
            }
            onPicked(urls)
        }
        activeDelegate = delegate

        val picker = UIDocumentPickerViewController(
            documentTypes = types,
            inMode = UIDocumentPickerMode.UIDocumentPickerModeOpen
        ).apply {
            allowsMultipleSelection = multiple
            this.delegate = delegate
        }
        rootVc.presentViewController(picker, animated = true, completion = null)
    }

    private fun topViewController(): UIViewController? {
        val scenes = UIApplication.sharedApplication.connectedScenes
        val windowScene = scenes.filterIsInstance<UIWindowScene>().firstOrNull { it.activationState == UISceneActivationStateForegroundActive }
            ?: scenes.filterIsInstance<UIWindowScene>().firstOrNull()
        val keyWindow = windowScene?.windows?.filterIsInstance<UIWindow>()?.firstOrNull { it.isKeyWindow() }
            ?: UIApplication.sharedApplication.keyWindow
        var top = keyWindow?.rootViewController
        while (top?.presentedViewController != null) {
            top = top.presentedViewController
        }
        return top
    }
}

private class PickerDelegate(
    private val onPicked: (urls: List<NSURL>, startedUrls: List<NSURL>) -> Unit
) : NSObject(), UIDocumentPickerDelegateProtocol {

    override fun documentPicker(
        controller: UIDocumentPickerViewController,
        didPickDocumentsAtURLs: List<*>
    ) {
        val urls = didPickDocumentsAtURLs.filterIsInstance<NSURL>()
        val startedUrls = mutableListOf<NSURL>()
        urls.forEach { url ->
            if (url.startAccessingSecurityScopedResource()) {
                startedUrls.add(url)
            }
        }
        onPicked(urls, startedUrls)
    }

    override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) {
        onPicked(emptyList(), emptyList())
    }
}

@Composable
actual fun rememberPlatformPickers(): PlatformPickers = remember { IosPickers() }

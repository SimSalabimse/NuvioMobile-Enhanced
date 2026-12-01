package com.nuvio.app.features.downloads

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.URI

internal actual object DownloadsPlatformDownloader {
    // Transfers stream into a .part file and resume with a Range request.
    actual val restartKeepsProgress: Boolean = true

    private var appContext: Context? = null
    private var downloadScheduler: AndroidDownloadScheduler? = null
    private val observerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    fun initialize(context: Context) {
        scheduler(context)
    }

    @Synchronized
    internal fun scheduler(context: Context): AndroidDownloadScheduler {
        val applicationContext = context.applicationContext
        appContext = applicationContext
        val existing = downloadScheduler
        // A new files directory means the previous scheduler would delete the wrong folder.
        if (existing != null && existing.context.filesDir.absolutePath == applicationContext.filesDir.absolutePath) {
            return existing
        }
        return AndroidDownloadScheduler(applicationContext).also { downloadScheduler = it }
    }

    internal fun managedTransfers(): List<AndroidDownloadTransfer> =
        downloadScheduler?.store?.transfers?.value?.values?.toList().orEmpty()

    actual fun pauseRunningTransfer(item: DownloadItem) {
        downloadScheduler?.pause(item.fileName)
    }

    actual fun restoreItem(item: DownloadItem): DownloadItem {
        val scheduler = downloadScheduler
        val restored = scheduler?.restore(item)
            ?: if (item.status == DownloadStatus.Downloading) item.copy(status = DownloadStatus.Paused) else item
        if (scheduler == null || restored.status != DownloadStatus.Completed) return restored
        val renamed = AndroidDeferredPartialRename.recoverIfUnwatched(
            downloadId = restored.id,
            directory = scheduler.directory,
            fileName = restored.fileName,
        )
        if (!renamed) return restored
        return restored.copy(
            localFileUri = File(scheduler.directory, restored.fileName).toURI().toString(),
        )
    }

    actual fun pauseRestoredItem(item: DownloadItem) { downloadScheduler?.pause(item.fileName) }

    actual fun clearUnfinishedTransfers() { downloadScheduler?.clearUnfinishedTransfers() }

    actual fun start(
        request: DownloadPlatformRequest,
        onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
        onSuccess: (localFileUri: String, totalBytes: Long?) -> Unit,
        onFailure: (message: String) -> Unit,
        onPaused: () -> Unit,
        onQueued: () -> Unit,
    ): DownloadsTaskHandle {
        val scheduler = checkNotNull(downloadScheduler) { "Downloads are not initialized" }
        val transfer = scheduler.enqueue(request.item)
        val observer = observerScope.launch {
            scheduler.store.transfers.map { it[request.destinationFileName] }
                .distinctUntilChanged()
                .takeWhile { current ->
                    if (current == null || current.generation != transfer.generation) return@takeWhile false
                    val item = current.item
                    when (item.status) {
                        DownloadStatus.Downloading -> onProgress(item.downloadedBytes, item.totalBytes)
                        DownloadStatus.Completed -> onSuccess(checkNotNull(item.localFileUri), item.totalBytes)
                        DownloadStatus.Failed -> onFailure(item.errorMessage ?: "Download failed")
                        DownloadStatus.Paused -> onPaused()
                        DownloadStatus.Queued -> onQueued()
                    }
                    item.status == DownloadStatus.Downloading
                }.collect()
        }
        return object : DownloadsTaskHandle {
            override fun cancel() {
                observer.cancel()
                if (scheduler.store.get(request.destinationFileName)?.generation == transfer.generation) {
                    scheduler.pause(request.destinationFileName)
                }
            }
        }
    }

    actual fun removeFile(localFileUri: String?): Boolean {
        if (localFileUri.isNullOrBlank()) return false
        if (AndroidDownloadExport.isContentUri(localFileUri)) {
            DownloadSubtitleStorage(localFileUri).remove()
            return AndroidDownloadExport.delete(localFileUri)
        }
        val file = localFileUri.toLocalFileOrNull() ?: return false
        return runCatching { file.delete() }.getOrDefault(false)
    }

    actual fun removeFileVerified(candidates: List<String?>, fileName: String): FileDeleteOutcome {
        val uris = candidates.filterNotNull().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("http") }
            .distinct()
        val present = uris.filter { resolveLocalFileUri(it, fileName) != null }
        present.forEach { removeFile(resolveLocalFileUri(it, fileName) ?: it) }
        return when {
            present.any { resolveLocalFileUri(it, fileName) != null } -> FileDeleteOutcome.StillThere
            present.isNotEmpty() -> FileDeleteOutcome.Deleted
            else -> FileDeleteOutcome.NotFound
        }
    }

    actual fun discardTransfer(downloadId: String) = Unit

    actual fun removePartialFile(destinationFileName: String): Boolean {
        AndroidDeferredPartialRename.clearFileName(destinationFileName)
        val scheduler = downloadScheduler ?: return false
        scheduler.remove(destinationFileName)
        return true
    }

    actual fun resolveLocalFileUri(localFileUri: String?, destinationFileName: String): String? {
        if (localFileUri != null && AndroidDownloadExport.isContentUri(localFileUri)) {
            if (appContext != null && AndroidDownloadExport.exists(localFileUri)) return localFileUri
        }
        localFileUri
            ?.toLocalFileOrNull()
            ?.takeIf { it.exists() }
            ?.let { return it.toURI().toString() }

        val context = appContext ?: return null
        val fileName = destinationFileName.trim().takeIf { it.isNotBlank() }
            ?: localFileUri
                ?.toLocalFileOrNull()
                ?.name
                ?.takeIf { it.isNotBlank() }
            ?: return null
        val downloadsDir = File(context.filesDir, "downloads")
        val localFile = File(downloadsDir, fileName)
        return localFile.takeIf { it.exists() }?.toURI()?.toString()
    }

    actual fun openDownloadsDirectory(): Boolean {
        val context = appContext ?: return false
        val treeUri = DownloadsSettingsRepository.run {
            ensureLoaded()
            downloadLocationUri.value
        }
        val customUri = treeUri
            ?.takeIf { AndroidDownloadExport.writableFolder(it) != null }
            ?.let(AndroidDownloadExport::treeDocumentUri)
        val downloadsDir = File(context.filesDir, "downloads").apply { mkdirs() }
        val uri = customUri ?: runCatching {
            FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                downloadsDir,
            )
        }.getOrNull() ?: return false

        val intents = listOf(
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "resource/folder")
            },
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "vnd.android.document/directory")
            },
            Intent(Intent.ACTION_VIEW).apply {
                data = uri
            },
        )

        return intents.any { intent ->
            intent.addCategory(Intent.CATEGORY_DEFAULT)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            intent.addFlags(Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)

            runCatching {
                context.startActivity(intent)
                true
            }.getOrDefault(false)
        }
    }

    actual fun readPartialPrefix(destinationFileName: String, maxBytes: Int): ByteArray {
        val directory = downloadScheduler?.directory ?: return ByteArray(0)
        return readDownloadPrefix(directory, destinationFileName, maxBytes)
    }

    actual fun updatePartialTarget(
        downloadId: String,
        fileName: String,
        totalBytes: Long?,
        downloadRunning: Boolean,
    ) {
        val directory = downloadScheduler?.directory ?: return
        AndroidPartialPlaybackServer.update(
            downloadId = downloadId,
            fileName = fileName,
            directory = directory,
            totalBytes = totalBytes,
            running = downloadRunning,
        )
    }

    /** Android writes the destination in place, so the reported bytes are the bytes on disk. */
    actual fun playableBytesOnDisk(destinationFileName: String): Long? = null

    actual fun partialPlaybackUrl(downloadId: String): String? =
        AndroidPartialPlaybackServer.url(downloadId)

    actual fun retryCount(downloadId: String): Int =
        managedTransfers().firstOrNull { it.item.id == downloadId }?.retryCount ?: 0

    /** The transfer sets [AndroidDownloadTransfer.retryCount] back to 0 when bytes increase. */
    actual fun bytesAtLastFailure(downloadId: String): Long? = null

    actual fun finishPartialPlayback(downloadId: String): String? {
        val finished = finishAndroidPartialFile(downloadId) ?: return null
        val tree = finished.exportTreeUri?.takeIf { it.isNotBlank() }
            ?: return finished.file.toURI().toString()
        val folder = runCatching { AndroidDownloadExport.writableFolder(tree) }.getOrNull()
            ?: return finished.file.toURI().toString()
        return runCatching {
            runBlocking(Dispatchers.IO) {
                val exported = AndroidDownloadExport.copyInto(folder, finished.file).toString()
                AndroidDownloadExport.moveSubtitles(finished.file, exported)
                finished.file.delete()
                exported
            }
        }.getOrElse { finished.file.toURI().toString() }
    }
}

private fun String.toLocalFileOrNull(): File? {
    return runCatching {
        if (startsWith("file:")) {
            File(URI(this))
        } else {
            File(this)
        }
    }.getOrNull()
}

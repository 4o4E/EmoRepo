package top.e404.emorepo.overlay

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import java.io.File
import java.util.concurrent.Executors
import top.e404.emorepo.diagnostics.DiagnosticLogger

/**
 * 微信无障碍发送专用的临时图片库中转管理：
 * 微信拒收第三方 FileProvider 拖放链接，且需通过 Pictures/ 媒体库让微信可读原图与相册首位。
 * 每次发送后延迟清理，失败立即清理，App 启动时扫尾清理残留文件。
 */
object MediaStoreStager {
    const val FILE_PREFIX = "EMOREPO_SEND_"
    private const val RELATIVE_PICTURES_DIR = "Pictures/EmoRepoSend"
    private const val DEFAULT_CLEANUP_DELAY_MILLIS = 5_000L

    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "EmoRepo-MediaStager").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    fun stageToPictures(context: Context, source: File, mimeType: String): Uri? {
        if (!source.isFile) return null
        val ext = source.extension.lowercase().takeIf { it.matches(Regex("[a-z0-9]{1,8}")) } ?: "png"
        val displayName = "$FILE_PREFIX${System.currentTimeMillis()}.$ext"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, mimeType)
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Images.Media.RELATIVE_PATH, RELATIVE_PICTURES_DIR)
            }
        }
        val resolver = context.applicationContext.contentResolver
        val uri = runCatching {
            resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        }.onFailure { error ->
            DiagnosticLogger.error("overlay_send", "mediastore_insert_failed", "写入微信临时图片失败", error = error)
        }.getOrNull() ?: return null

        val copied = runCatching {
            resolver.openOutputStream(uri)?.use { output ->
                source.inputStream().use { input -> input.copyTo(output, BUFFER_BYTES) }
                output.flush()
            } != null
        }.onFailure { error ->
            DiagnosticLogger.error("overlay_send", "mediastore_copy_failed", "复制微信临时图片失败", error = error)
        }.getOrDefault(false)

        if (!copied) {
            runCatching { resolver.delete(uri, null, null) }
            return null
        }
        return uri
    }

    fun deleteNow(context: Context, uri: Uri) {
        val appContext = context.applicationContext
        worker.execute {
            runCatching {
                val deleted = appContext.contentResolver.delete(uri, null, null)
                DiagnosticLogger.debug(
                    "overlay_send",
                    "mediastore_deleted",
                    fields = mapOf("deleted" to deleted),
                )
            }.onFailure { error ->
                DiagnosticLogger.warn("overlay_send", "mediastore_delete_failed", "清理微信临时图片失败", error = error)
            }
        }
    }

    fun scheduleCleanup(context: Context, uri: Uri, delayMillis: Long = DEFAULT_CLEANUP_DELAY_MILLIS) {
        mainHandler.postDelayed({ deleteNow(context, uri) }, delayMillis)
    }

    fun cleanupStaleAsync(context: Context) {
        val appContext = context.applicationContext
        worker.execute {
            runCatching {
                val deleted = appContext.contentResolver.delete(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    "${MediaStore.Images.Media.DISPLAY_NAME} LIKE ?",
                    arrayOf("$FILE_PREFIX%"),
                )
                if (deleted > 0) {
                    DiagnosticLogger.info(
                        "overlay_send",
                        "mediastore_stale_cleaned",
                        fields = mapOf("deleted" to deleted),
                    )
                }
            }.onFailure { error ->
                DiagnosticLogger.warn("overlay_send", "mediastore_stale_clean_failed", "清理残留微信临时图片失败", error = error)
            }
        }
    }

    private const val BUFFER_BYTES = 64 * 1024
}

package top.e404.emorepo.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.os.Build
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt
import top.e404.emorepo.diagnostics.DiagnosticLogger

/**
 * 无障碍发送「静图转 GIF」临时缓存：
 * - 按原文件内容 SHA-256 与编码规则版本缓存至 cache/converted-gif/，不修改 Git 仓库原图；
 * - 超大图按最长边 512px 等比过滤缩放，保留原图透明通道与 sRGB 色彩；
 * - 缓存超 64 MiB 时按最近访问时间后台清理。
 */
internal object StaticGifSendCache {
    private const val CACHE_DIR_NAME = "converted-gif"
    private const val ENCODER_VERSION = "v1"
    private const val MAX_EDGE_PX = 512
    private const val MAX_CACHE_BYTES = 64L * 1024L * 1024L

    private val fileLocks = ConcurrentHashMap<String, Any>()
    private val trimWorker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "EmoRepo-StaticGifTrim").apply { isDaemon = true }
    }
    private val trimRunning = AtomicBoolean(false)

    data class ConversionResult(
        val gifFile: File,
        val cacheHit: Boolean,
        val width: Int,
        val height: Int,
        val outputBytes: Long,
    )

    fun convertOrCached(
        context: Context,
        sourceFile: File,
        repeatFrames: Int = 1,
    ): ConversionResult {
        require(sourceFile.isFile && sourceFile.length() > 0L) { "待转换静图不存在" }
        val cacheDir = File(context.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }
        check(cacheDir.isDirectory) { "无法创建静图转 GIF 缓存目录" }

        val digest = sha256(sourceFile)
        val cacheName = "${digest}-${ENCODER_VERSION}-f${repeatFrames}.gif"
        val target = File(cacheDir, cacheName)
        val lock = fileLocks.computeIfAbsent(cacheName) { Any() }
        try {
            synchronized(lock) {
                if (target.isFile && target.length() > 0L) {
                    target.setLastModified(System.currentTimeMillis())
                    return ConversionResult(
                        gifFile = target,
                        cacheHit = true,
                        width = 0,
                        height = 0,
                        outputBytes = target.length(),
                    )
                }
                val bitmap = decodeScaledBitmap(sourceFile)
                val w = bitmap.width
                val h = bitmap.height
                val pixels = IntArray(w * h)
                try {
                    bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
                } finally {
                    bitmap.recycle()
                }
                val temp = File(cacheDir, ".${cacheName}.tmp")
                try {
                    BufferedOutputStream(FileOutputStream(temp), 32 * 1024).use { out ->
                        StaticGifEncoder.encodeArgb(
                            pixels = pixels,
                            width = w,
                            height = h,
                            output = out,
                            repeatFrames = repeatFrames,
                        )
                    }
                    check(temp.length() > 0L) { "生成的 GIF 文件为空" }
                    if (target.exists()) target.delete()
                    check(temp.renameTo(target)) { "提交 GIF 缓存文件失败" }
                    target.setLastModified(System.currentTimeMillis())
                } catch (error: Throwable) {
                    temp.delete()
                    throw error
                }
                scheduleTrim(cacheDir)
                return ConversionResult(
                    gifFile = target,
                    cacheHit = false,
                    width = w,
                    height = h,
                    outputBytes = target.length(),
                )
            }
        } finally {
            fileLocks.remove(cacheName, lock)
        }
    }

    private fun decodeScaledBitmap(file: File): Bitmap {
        val raw = if (Build.VERSION.SDK_INT >= 28) {
            val source = ImageDecoder.createSource(file)
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
                val (tw, th) = computeTargetSize(info.size.width, info.size.height, MAX_EDGE_PX)
                if (tw != info.size.width || th != info.size.height) {
                    decoder.setTargetSize(tw, th)
                }
            }
        } else {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val sample = computeInSampleSize(bounds.outWidth, bounds.outHeight, MAX_EDGE_PX)
            val decoded = requireNotNull(
                BitmapFactory.decodeFile(
                    file.absolutePath,
                    BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    },
                ),
            ) { "无法解码静图：${file.name}" }
            val (tw, th) = computeTargetSize(decoded.width, decoded.height, MAX_EDGE_PX)
            if (tw != decoded.width || th != decoded.height) {
                val scaled = Bitmap.createScaledBitmap(decoded, tw, th, true)
                if (scaled !== decoded) decoded.recycle()
                scaled
            } else {
                decoded
            }
        }
        return if (raw.config == Bitmap.Config.ARGB_8888) {
            raw
        } else {
            val copy = raw.copy(Bitmap.Config.ARGB_8888, false)
            raw.recycle()
            requireNotNull(copy) { "无法转换为 ARGB_8888 位图" }
        }
    }

    internal fun computeTargetSize(width: Int, height: Int, maxEdge: Int): Pair<Int, Int> {
        val maxSide = maxOf(width, height)
        if (maxSide <= maxEdge || maxSide <= 0) return width to height
        val scale = maxEdge.toFloat() / maxSide.toFloat()
        return (width * scale).roundToInt().coerceAtLeast(1) to (height * scale).roundToInt().coerceAtLeast(1)
    }

    private fun computeInSampleSize(width: Int, height: Int, maxEdge: Int): Int {
        var sample = 1
        var longest = maxOf(width, height)
        while (longest / 2 >= maxEdge * 2) {
            sample *= 2
            longest /= 2
        }
        return sample
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(32 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                md.update(buf, 0, read)
            }
        }
        return md.digest().joinToString("") { b -> "%02x".format(b.toInt() and 0xFF) }
    }

    private fun scheduleTrim(cacheDir: File) {
        if (!trimRunning.compareAndSet(false, true)) return
        trimWorker.execute {
            try {
                val files = cacheDir.listFiles { f -> f.isFile && f.name.endsWith(".gif") }
                    .orEmpty()
                    .sortedBy { it.lastModified() }
                var total = files.sumOf { it.length() }
                for (f in files) {
                    if (total <= MAX_CACHE_BYTES) break
                    val len = f.length()
                    if (f.delete()) total -= len
                }
            } catch (error: Throwable) {
                DiagnosticLogger.warn("overlay_send", "static_gif_cache_trim_failed", error = error)
            } finally {
                trimRunning.set(false)
            }
        }
    }
}

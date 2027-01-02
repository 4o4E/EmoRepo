package top.e404.emorepo

import android.app.Application
import android.content.Context
import android.os.Build
import androidx.emoji2.bundled.BundledEmojiCompatConfig
import androidx.emoji2.text.EmojiCompat
import java.util.concurrent.Executors
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.gif.AnimatedImageDecoder
import coil3.gif.GifDecoder
import coil3.memory.MemoryCache
import top.e404.emorepo.config.SettingsStore
import top.e404.emorepo.diagnostics.DiagnosticLogger
import top.e404.emorepo.diagnostics.ProcessExitDiagnostics
import top.e404.emorepo.diagnostics.TelemetryReporter
import top.e404.emorepo.git.GitSyncScheduler
import top.e404.emorepo.overlay.MediaStoreStager
import top.e404.emorepo.qqbot.QqBotRuntime
import top.e404.emorepo.qqbot.QqBotSettingsStore

class EmoRepoApplication : Application(), SingletonImageLoader.Factory {
    override fun onCreate() {
        super.onCreate()
        // 使用内置 Google Noto Color Emoji 并强制全量替换，避免国产 ROM 覆盖为厂商 Emoji 字体。
        EmojiCompat.init(
            BundledEmojiCompatConfig(
                this,
                Executors.newSingleThreadExecutor { runnable ->
                    Thread(runnable, "EmoRepo-EmojiInit").apply { isDaemon = true }
                },
            ).setReplaceAll(true),
        )
        DiagnosticLogger.initialize(this)
        TelemetryReporter.initialize(this)
        DiagnosticLogger.info(
            component = "application",
            event = "application_created",
            fields = mapOf("version" to BuildConfig.VERSION_NAME),
        )
        ProcessExitDiagnostics.recordPreviousExitAsync(this)
        GitSyncScheduler.updatePeriodic(this, SettingsStore(this).load())
        MediaStoreStager.cleanupStaleAsync(this)
        if (QqBotSettingsStore(this).load().enabled) {
            QqBotRuntime.onAppProcessStarted(this)
        }
    }

    override fun newImageLoader(context: Context): ImageLoader = ImageLoader.Builder(context)
        .memoryCache {
            MemoryCache.Builder()
                .maxSizeBytes(ANIMATED_MEMORY_CACHE_BYTES)
                .build()
        }
        .components {
            if (Build.VERSION.SDK_INT >= 28) {
                add(AnimatedImageDecoder.Factory())
            } else {
                add(GifDecoder.Factory())
            }
        }
        .build()

    companion object {
        private const val ANIMATED_MEMORY_CACHE_BYTES = 12L * 1024L * 1024L
    }
}

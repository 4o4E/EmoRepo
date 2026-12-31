package top.e404.emorepo.experiment.lsposed

import android.content.Context
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import top.e404.emorepo.config.QqIntegrationMode

/**
 * QQ 进程内的 LSPosed 模式门禁：
 * 只有 EmoRepo App 将 QQ 设为 LSPOSED 模式时，才允许启用长按表情面板和图片导入菜单。
 * 后台刷新失败且无缓存时默认停用，避免越权展示。
 */
internal object QqLspModeGate {
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "EmoRepo-QQ-ModeGate").apply { isDaemon = true }
    }
    private val refreshing = AtomicBoolean(false)

    @Volatile
    private var cachedMode: QqIntegrationMode? = null

    @Volatile
    private var cachedInputSuggestionEnabled: Boolean = false

    @Volatile
    private var cachedAtMillis: Long = 0L

    fun isLsposedEnabled(context: Context): Boolean {
        val now = SystemClock.elapsedRealtime()
        val cached = cachedMode
        if (cached != null) {
            if (now - cachedAtMillis >= CACHE_TTL_MILLIS) refreshAsync(context)
            return cached == QqIntegrationMode.LSPOSED
        }
        val fetched = fetchSync(context)
        return fetched?.qqIntegrationMode == QqIntegrationMode.LSPOSED
    }

    fun isInputSuggestionEnabled(context: Context): Boolean {
        val now = SystemClock.elapsedRealtime()
        val cached = cachedMode
        if (cached != null) {
            if (now - cachedAtMillis >= CACHE_TTL_MILLIS) refreshAsync(context)
            return cached == QqIntegrationMode.LSPOSED && cachedInputSuggestionEnabled
        }
        val fetched = fetchSync(context)
        return fetched?.qqIntegrationMode == QqIntegrationMode.LSPOSED &&
            fetched.qqInputSuggestionEnabled
    }

    fun refreshAsync(context: Context) {
        if (!refreshing.compareAndSet(false, true)) return
        val appContext = context.applicationContext ?: context
        worker.execute {
            try {
                fetchSync(appContext)
            } finally {
                refreshing.set(false)
            }
        }
    }

    internal fun updateCachedMode(mode: QqIntegrationMode, inputSuggestionEnabled: Boolean? = null) {
        cachedMode = mode
        if (inputSuggestionEnabled != null) {
            cachedInputSuggestionEnabled = inputSuggestionEnabled
        }
        cachedAtMillis = SystemClock.elapsedRealtime()
    }

    private fun fetchSync(context: Context): PanelConfiguration? = runCatching {
        QqPanelRepository.configuration(context)
    }.onSuccess { config ->
        updateCachedMode(config.qqIntegrationMode, config.qqInputSuggestionEnabled)
    }.onFailure { error ->
        QqPanelIntegration.log("读取 QQ 接入配置失败", error)
    }.getOrNull()

    private const val CACHE_TTL_MILLIS = 3_000L
}

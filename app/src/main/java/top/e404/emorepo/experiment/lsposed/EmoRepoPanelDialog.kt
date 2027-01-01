package top.e404.emorepo.experiment.lsposed

import android.app.Dialog
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.Window
import android.view.WindowManager
import java.util.concurrent.Executors
import top.e404.emorepo.BuildConfig
import top.e404.emorepo.MainActivityActions
import top.e404.emorepo.panel.EmoticonPanelBackend
import top.e404.emorepo.panel.PanelCacheStore
import top.e404.emorepo.panel.PanelFileLease
import top.e404.emorepo.panel.PanelFirstFrameCache
import top.e404.emorepo.panel.PanelMediaSource
import top.e404.emorepo.panel.SharedEmoticonPanelController
import top.e404.emorepo.panel.SharedPanelItem
import top.e404.emorepo.panel.SharedPanelPack
import top.e404.emorepo.panel.SharedPanelSnapshot

/** QQ 内的独立 EmoRepo 底部抽屉，复用共享表情面板核心。 */
internal class EmoRepoPanelDialog private constructor(
    private val hostContext: Context,
    private val hostClassLoader: ClassLoader,
    private val contact: QqContact,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val backend = QqPanelBackend()
    private val controller = SharedEmoticonPanelController(
        hostContext = hostContext,
        backend = backend,
        onRequestDismiss = ::dismiss,
        dimBackdrop = false,
    )
    private val dialog = PreviewTrackingDialog(hostContext, controller::dispatchTouchPreviewMotion)

    fun show() {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(controller.rootView)
        dialog.setCanceledOnTouchOutside(true)
        dialog.setOnDismissListener {
            controller.dispose()
            synchronized(companionLock) {
                if (current === this) current = null
            }
        }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setGravity(Gravity.BOTTOM)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            attributes = attributes.apply { dimAmount = 0.52f }
            setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
            )
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        }
        controller.start()
    }

    private fun dismiss() {
        if (dialog.isShowing) dialog.dismiss()
    }

    private inner class QqPanelBackend : EmoticonPanelBackend {
        override val cacheStore: PanelCacheStore = qqPanelCacheStore
        override val memoryCacheNamespace: String = "qq-panel"

        override fun loadSnapshot(): SharedPanelSnapshot {
            val configuration = QqPanelRepository.configuration(hostContext)
            QqLspModeGate.updateCachedMode(
                configuration.qqIntegrationMode,
                configuration.qqInputSuggestionEnabled,
            )
            val revision = QqPanelRepository.revision(hostContext)
            val packs = QqPanelRepository.listPacks(hostContext).map(PanelPack::toShared)
            return SharedPanelSnapshot(
                columns = configuration.columns,
                revision = revision,
                packs = packs,
                scrubWidthPercent = configuration.scrubWidthPercent,
                sortByFrequency = configuration.sortByFrequency,
            )
        }

        override fun loadItems(pack: SharedPanelPack): List<SharedPanelItem> =
            QqPanelRepository.listItems(hostContext, pack.toQq()).map(PanelItem::toShared)

        override fun acquireFile(item: SharedPanelItem): PanelFileLease {
            val lease = QqPanelFileCache.acquire(hostContext, item.packId, item.toQq())
            return PanelFileLease(lease.file, lease::close)
        }

        override fun preloadFirstFrame(item: SharedPanelItem): Boolean =
            PanelFirstFrameCache.preloadFromUri(
                hostContext,
                QqPanelRepository.itemUri(item.packId, item.id),
                item.id,
            )

        override fun coverSource(pack: SharedPanelPack): PanelMediaSource? {
            val itemId = pack.coverItemId ?: return null
            val coverPackId = pack.coverPackId ?: return null
            return PanelMediaSource.ContentUri(QqPanelRepository.itemUri(coverPackId, itemId))
        }

        override fun onItemSelected(item: SharedPanelItem, anchorView: View, dismissPanel: () -> Unit) {
            dismissPanel()
            sendWorker.execute {
                runCatching { QqPanelFileCache.acquire(hostContext, item.packId, item.toQq()) }
                    .onSuccess { lease ->
                        val previewText = QqPanelRepository.namedEmoticonPreview(hostContext, item.label)
                        mainHandler.post {
                            QqMessageSender.send(hostClassLoader, contact, lease.file, previewText) { result ->
                                try {
                                    if (result.successful) {
                                        usageWorker.execute {
                                            runCatching {
                                                QqPanelRepository.recordUse(
                                                    hostContext,
                                                    item.packId,
                                                    item.id,
                                                    System.currentTimeMillis(),
                                                )
                                            }.onSuccess {
                                                cacheStore.recordSentInCache(item)
                                            }.onFailure { error ->
                                                QqPanelIntegration.log("QQ 已发送，但最近使用记录失败", error)
                                            }
                                        }
                                    } else {
                                        QqPanelIntegration.log(
                                            "QQ 表情发送失败：code=${result.code}, message=${result.message.orEmpty()}",
                                        )
                                    }
                                } finally {
                                    lease.close()
                                }
                            }
                        }
                    }.onFailure { error ->
                        QqPanelIntegration.log("QQ 表情原图读取失败", error)
                    }
            }
        }

        override fun onOpenSettings(dismissPanel: () -> Unit) {
            runCatching {
                val intent = Intent(Intent.ACTION_MAIN)
                    .setClassName(BuildConfig.APPLICATION_ID, MainActivityActions.MAIN_ACTIVITY_CLASS)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                PendingIntent.getActivity(
                    hostContext,
                    SETTINGS_PENDING_INTENT_REQUEST_CODE,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ).send()
            }.onFailure { error ->
                QqPanelIntegration.log("打开 EmoRepo 设置失败", error)
            }
        }

        override fun log(message: String, error: Throwable?) {
            QqPanelIntegration.log(message, error)
        }
    }

    private class PreviewTrackingDialog(
        context: Context,
        private val onPreviewMotion: (MotionEvent) -> Boolean,
    ) : Dialog(context) {
        override fun dispatchTouchEvent(event: MotionEvent): Boolean =
            if (onPreviewMotion(event)) true else super.dispatchTouchEvent(event)
    }

    companion object {
        private val companionLock = Any()
        private val qqPanelCacheStore = PanelCacheStore()
        private val sendWorker = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "EmoRepo-QQ-Send").apply { isDaemon = true }
        }
        private val usageWorker = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "EmoRepo-Panel-Usage").apply { isDaemon = true }
        }
        private var current: EmoRepoPanelDialog? = null

        fun show(context: Context, hostClassLoader: ClassLoader, contact: QqContact) {
            Handler(Looper.getMainLooper()).post {
                QqInputSuggestionController.dismiss()
                synchronized(companionLock) {
                    current?.dialog?.dismiss()
                    EmoRepoPanelDialog(context, hostClassLoader, contact).also {
                        current = it
                        it.show()
                    }
                }
            }
        }

        fun dismissCurrent() {
            Handler(Looper.getMainLooper()).post {
                synchronized(companionLock) { current?.dialog?.dismiss() }
            }
        }

        private const val SETTINGS_PENDING_INTENT_REQUEST_CODE = 0xE404
    }
}

private fun PanelPack.toShared() = SharedPanelPack(
    id = id,
    displayName = displayName,
    coverItemId = coverItemId,
    coverPackId = coverPackId,
    coverAnimated = coverAnimated,
    itemCount = itemCount,
    writable = writable,
    collapsed = collapsed,
)

private fun SharedPanelPack.toQq() = PanelPack(
    id = id,
    displayName = displayName,
    coverItemId = coverItemId,
    coverPackId = coverPackId,
    coverAnimated = coverAnimated,
    itemCount = itemCount,
    writable = writable,
    collapsed = collapsed,
)

private fun PanelItem.toShared() = SharedPanelItem(
    id = id,
    fileName = fileName,
    mimeType = mimeType,
    animated = animated,
    packId = packId,
    label = label,
)

private fun SharedPanelItem.toQq() = PanelItem(
    id = id,
    fileName = fileName,
    mimeType = mimeType,
    animated = animated,
    packId = packId,
    label = label,
)

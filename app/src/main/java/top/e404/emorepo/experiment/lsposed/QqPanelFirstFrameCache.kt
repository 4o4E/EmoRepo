package top.e404.emorepo.experiment.lsposed

import android.content.Context
import android.graphics.Bitmap
import java.io.File
import top.e404.emorepo.panel.PanelFirstFrameCache

/** 兼容入口，实际逻辑已统一到共享的 PanelFirstFrameCache。 */
internal object QqPanelFirstFrameCache {
    fun get(itemId: String): Bitmap? = PanelFirstFrameCache.get(itemId)

    fun load(cacheRoot: File, source: File, itemId: String): Bitmap? =
        PanelFirstFrameCache.loadFromFile(cacheRoot, source, itemId)

    fun preload(context: Context, item: PanelItem): Boolean =
        PanelFirstFrameCache.preloadFromUri(
            context,
            QqPanelRepository.itemUri(item.packId, item.id),
            item.id,
        )
}

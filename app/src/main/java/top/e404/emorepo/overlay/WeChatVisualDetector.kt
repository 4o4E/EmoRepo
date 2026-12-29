package top.e404.emorepo.overlay

import android.graphics.Bitmap
import kotlin.math.abs

/** 轻量像素采样接口，使视觉判定算法可在 JVM 单元测试中脱离 Android Bitmap 验证。 */
interface PixelSource {
    val width: Int
    val height: Int
    fun pixelAt(x: Int, y: Int): Int
}

class BitmapPixelSource(private val bitmap: Bitmap) : PixelSource {
    override val width: Int get() = bitmap.width
    override val height: Int get() = bitmap.height
    override fun pixelAt(x: Int, y: Int): Int = bitmap.getPixel(x, y)
}

data class IntBox(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
}

sealed interface BottomActionDetection {
    data class InputNotEmpty(val greenRatio: Float) : BottomActionDetection
    data class PlusButton(val centerX: Float, val centerY: Float, val box: IntBox) : BottomActionDetection
    data class NotFound(val reason: String, val greenRatio: Float) : BottomActionDetection
}

data class GalleryQuickLayout(
    val gridTop: Int,
    val cellSize: Int,
    val checkboxX: Float,
    val checkboxY: Float,
    val sendButtonCenter: Pair<Float, Float>,
)

/**
 * 微信 8.0.x 界面纯像素局部视觉定位器（零 OCR 模型依赖）：
 * 1. 检测聊天底栏右下角是绿色「发送」按钮（输入框有草稿）还是「+」按钮；
 * 2. 检测「+」面板第 1 列首个正方形圆角卡片（「相册」）；
 * 3. 按标准 4 列相册几何比例估算第一格勾选圆圈与右下角发送按钮位置，并在兜底路径定位微信绿「发送」按钮。
 */
object WeChatVisualDetector {
    fun isWeChatGreen(argb: Int): Boolean {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return g >= 145 && (g - r) >= 55 && (g - b) >= 35
    }

    fun colorDistance(c1: Int, c2: Int): Int {
        val dr = abs(((c1 ushr 16) and 0xFF) - ((c2 ushr 16) and 0xFF))
        val dg = abs(((c1 ushr 8) and 0xFF) - ((c2 ushr 8) and 0xFF))
        val db = abs((c1 and 0xFF) - (c2 and 0xFF))
        return dr + dg + db
    }

    fun analyzeBottomRightAction(
        source: PixelSource,
        win: IntBox,
        density: Float,
    ): BottomActionDetection {
        val top = (win.bottom - (92f * density).toInt()).coerceIn(win.top, source.height - 1)
        val bottom = (win.bottom - (20f * density).toInt()).coerceIn(top + 1, source.height)
        val left = (win.right - (92f * density).toInt()).coerceIn(win.left, source.width - 1)
        val right = (win.right - (4f * density).toInt()).coerceIn(left + 1, source.width)

        var total = 0
        var green = 0
        var y = top
        while (y < bottom) {
            var x = left
            while (x < right) {
                total++
                if (isWeChatGreen(source.pixelAt(x, y))) green++
                x += 2
            }
            y += 2
        }
        val greenRatio = if (total > 0) green.toFloat() / total else 0f
        if (greenRatio >= 0.08f) {
            return BottomActionDetection.InputNotEmpty(greenRatio)
        }

        val bgX = (win.right - (4f * density).toInt()).coerceIn(0, source.width - 1)
        val bgY = (top + (4f * density).toInt()).coerceIn(0, source.height - 1)
        val bg = source.pixelAt(bgX, bgY)

        val pLeft = (win.right - (48f * density).toInt()).coerceIn(win.left, source.width - 1)
        val pRight = (win.right - (4f * density).toInt()).coerceIn(pLeft + 1, source.width)
        var minX = pRight
        var maxX = pLeft
        var minY = bottom
        var maxY = top
        var fgCount = 0
        y = top
        while (y < bottom) {
            var x = pLeft
            while (x < pRight) {
                if (colorDistance(source.pixelAt(x, y), bg) > 60) {
                    fgCount++
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
                x += 2
            }
            y += 2
        }
        if (fgCount < 20 || maxX <= minX || maxY <= minY) {
            return BottomActionDetection.NotFound("plus_fg_too_small:$fgCount", greenRatio)
        }
        val box = IntBox(minX, minY, maxX, maxY)
        val wDp = box.width / density
        val hDp = box.height / density
        return if (wDp in 18f..50f && hDp in 18f..50f) {
            BottomActionDetection.PlusButton(box.centerX, box.centerY, box)
        } else {
            BottomActionDetection.NotFound("plus_size_${wDp.toInt()}x${hDp.toInt()}", greenRatio)
        }
    }

    fun findAlbumCard(
        source: PixelSource,
        win: IntBox,
        density: Float,
    ): IntBox? {
        val colWidth = win.width / 4
        if (colWidth <= 0) return null
        val scanLeft = (win.left + (8f * density).toInt()).coerceIn(0, source.width - 1)
        val scanRight = (win.left + colWidth - (8f * density).toInt()).coerceIn(scanLeft + 1, source.width)
        val scanTop = (win.bottom - (380f * density).toInt()).coerceIn(win.top, source.height - 1)
        val scanBottom = (win.bottom - (40f * density).toInt()).coerceIn(scanTop + 1, source.height)

        val bgX = (win.left + (12f * density).toInt()).coerceIn(0, source.width - 1)
        val bgY = (win.bottom - (45f * density).toInt()).coerceIn(0, source.height - 1)
        val bg = source.pixelAt(bgX, bgY)

        var minX = scanRight
        var maxX = scanLeft
        var minY = scanBottom
        var maxY = scanTop
        var inBlock = false
        var emptyRows = 0

        var y = scanTop
        while (y < scanBottom) {
            var rowMinX = scanRight
            var rowMaxX = scanLeft
            var rowHits = 0
            var x = scanLeft
            while (x < scanRight) {
                if (colorDistance(source.pixelAt(x, y), bg) > 14) {
                    rowHits++
                    if (x < rowMinX) rowMinX = x
                    if (x > rowMaxX) rowMaxX = x
                }
                x += 2
            }
            val rowWDp = if (rowHits > 0) (rowMaxX - rowMinX) / density else 0f
            // 跳过顶部全宽输入框横条，只认独立正方形圆角图标卡片。
            val validCardRow = rowHits >= 12 && rowWDp in 28f..92f
            if (validCardRow) {
                if (!inBlock) {
                    inBlock = true
                    minX = rowMinX
                    maxX = rowMaxX
                    minY = y
                    maxY = y
                } else {
                    if (rowMinX < minX) minX = rowMinX
                    if (rowMaxX > maxX) maxX = rowMaxX
                    maxY = y
                }
                emptyRows = 0
            } else if (inBlock) {
                emptyRows++
                if (emptyRows >= 4) {
                    val candidate = IntBox(minX, minY, maxX, maxY)
                    val wDp = candidate.width / density
                    val hDp = candidate.height / density
                    if (wDp in 38f..90f && hDp in 38f..90f) return candidate
                    inBlock = false
                    emptyRows = 0
                }
            }
            y += 2
        }
        if (inBlock) {
            val candidate = IntBox(minX, minY, maxX, maxY)
            val wDp = candidate.width / density
            val hDp = candidate.height / density
            if (wDp in 38f..90f && hDp in 38f..90f) return candidate
        }
        return null
    }

    /**
     * 按微信 4 列相册标准布局与系统真实状态栏/导航栏高度估算第一格勾选圆圈与右下角发送按钮中心；
     * 若已有实测校准后的 gridTop，则直接使用校准值。
     */
    fun estimateGalleryQuickLayout(
        win: IntBox,
        density: Float,
        statusBarTopPx: Int = 0,
        navigationBarBottomPx: Int = 0,
        calibratedGridTopPx: Int? = null,
    ): GalleryQuickLayout {
        val cellSize = win.width / 4
        val topInset = effectiveTopInset(win.top, statusBarTopPx, density)
        val estimatedGridTop = win.top + topInset + (52f * density).toInt()
        val gridTop = calibratedGridTopPx ?: estimatedGridTop
        val bottomInset = if (navigationBarBottomPx > 0) navigationBarBottomPx else (32f * density).toInt()
        val sendY = (win.bottom - bottomInset - 28f * density).coerceIn(
            win.top + cellSize.toFloat(),
            win.bottom - 16f * density,
        )
        return GalleryQuickLayout(
            gridTop = gridTop,
            cellSize = cellSize,
            checkboxX = win.left + cellSize * 0.88f,
            checkboxY = gridTop + cellSize * 0.12f,
            sendButtonCenter = (win.right - 58f * density) to sendY,
        )
    }

    /** 兜底截屏时从相册画面像素中实测 4 列图片网格真实顶边（避开标题栏左右按钮与居中标题胶囊），用于特殊 ROM/挖孔屏自校准。 */
    fun detectGalleryGridTop(
        source: PixelSource,
        win: IntBox,
        density: Float,
        statusBarTopPx: Int = 0,
    ): Int? {
        val cellSize = win.width / 4
        if (cellSize <= 0) return null
        val topInset = effectiveTopInset(win.top, statusBarTopPx, density)
        val bgX = (win.left + (win.width * 0.20f).toInt()).coerceIn(0, source.width - 1)
        val bgY = (win.top + topInset + (6f * density).toInt()).coerceIn(0, source.height - 1)
        val topBarBg = source.pixelAt(bgX, bgY)

        val scanStart = (win.top + topInset + (38f * density).toInt()).coerceIn(win.top, source.height - 1)
        val scanEnd = (win.top + topInset + (120f * density).toInt()).coerceIn(scanStart, source.height - 1)
        val leftBandStart = (win.left + (win.width * 0.18f).toInt()).coerceIn(0, source.width - 1)
        val leftBandEnd = (win.left + (win.width * 0.30f).toInt()).coerceIn(leftBandStart, source.width)
        val rightBandStart = (win.left + (win.width * 0.70f).toInt()).coerceIn(0, source.width - 1)
        val rightBandEnd = (win.left + (win.width * 0.84f).toInt()).coerceIn(rightBandStart, source.width)

        var y = scanStart
        while (y <= scanEnd) {
            var totalSamples = 0
            var diffCount = 0
            var x = leftBandStart
            while (x < leftBandEnd) {
                totalSamples++
                if (colorDistance(source.pixelAt(x, y), topBarBg) > 22) diffCount++
                x += 4
            }
            x = rightBandStart
            while (x < rightBandEnd) {
                totalSamples++
                if (colorDistance(source.pixelAt(x, y), topBarBg) > 22) diffCount++
                x += 4
            }
            if (totalSamples > 0 && diffCount * 4 >= totalSamples) return y
            y += 2
        }
        return null
    }

    private fun effectiveTopInset(winTop: Int, statusBarTopPx: Int, density: Float): Int = when {
        statusBarTopPx > 0 -> (statusBarTopPx - winTop).coerceAtLeast(0)
        winTop == 0 -> (28f * density).toInt()
        else -> 0
    }

    fun findGreenSendButton(
        source: PixelSource,
        win: IntBox,
        density: Float,
        navigationBarBottomPx: Int = 0,
    ): IntBox? {
        val bottomInset = if (navigationBarBottomPx > 0) navigationBarBottomPx else (32f * density).toInt()
        val top = (win.bottom - bottomInset - (76f * density).toInt()).coerceIn(win.top, source.height - 1)
        val bottom = (win.bottom - (bottomInset - (8f * density).toInt()).coerceAtLeast(0))
            .coerceIn(top + 1, source.height)
        val left = (win.right - (140f * density).toInt()).coerceIn(win.left, source.width - 1)
        val right = (win.right - (4f * density).toInt()).coerceIn(left + 1, source.width)
        var minX = right
        var maxX = left
        var minY = bottom
        var maxY = top
        var count = 0
        var y = top
        while (y < bottom) {
            var x = left
            while (x < right) {
                if (isWeChatGreen(source.pixelAt(x, y))) {
                    count++
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
                x += 2
            }
            y += 2
        }
        if (count < 80 || maxX <= minX || maxY <= minY) return null
        val box = IntBox(minX, minY, maxX, maxY)
        val wDp = box.width / density
        val hDp = box.height / density
        return box.takeIf { wDp >= 35f && hDp >= 20f }
    }
}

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

    /** 识别手机新版微信相册底部弹层 Activity（顶部留有半透明聊天遮罩，而非全屏 AlbumPreviewUI）。 */
    fun isBottomSheetPickerClass(className: String): Boolean {
        return className.contains("mediapickerui", ignoreCase = true)
    }

    /**
     * 按微信 4 列相册标准布局与系统真实状态栏/导航栏高度估算第一格勾选圆圈与右下角发送按钮中心；
     * 兼容全屏 AlbumPreviewUI 与手机新版 75% 高度底部弹层 LocalMediaPickerUI，若已有实测校准后的 gridTop 则直接使用。
     */
    fun estimateGalleryQuickLayout(
        win: IntBox,
        density: Float,
        statusBarTopPx: Int = 0,
        navigationBarBottomPx: Int = 0,
        calibratedGridTopPx: Int? = null,
        isBottomSheetPicker: Boolean = false,
    ): GalleryQuickLayout {
        val cellSize = win.width / 4
        val estimatedGridTop = if (isBottomSheetPicker) {
            // LocalMediaPickerUI 顶部 25% 为半透明聊天遮罩，弹层内标题栏约 58dp。
            val sheetTop = win.top + (win.height * 0.25f).toInt()
            sheetTop + (58f * density).toInt()
        } else {
            val topInset = effectiveTopInset(win.top, statusBarTopPx, density)
            win.top + topInset + (52f * density).toInt()
        }
        val gridTop = calibratedGridTopPx ?: estimatedGridTop
        val bottomInset = if (navigationBarBottomPx > 0) navigationBarBottomPx else (32f * density).toInt()
        val sendY = (win.bottom - bottomInset - 28f * density).coerceIn(
            win.top + cellSize.toFloat(),
            win.bottom - 16f * density,
        )
        val checkboxRatioX = if (isBottomSheetPicker) 0.80f else 0.88f
        val checkboxRatioY = if (isBottomSheetPicker) 0.20f else 0.12f
        val sendRightOffsetDp = if (isBottomSheetPicker) 48f else 58f
        return GalleryQuickLayout(
            gridTop = gridTop,
            cellSize = cellSize,
            checkboxX = win.left + cellSize * checkboxRatioX,
            checkboxY = gridTop + cellSize * checkboxRatioY,
            sendButtonCenter = (win.right - sendRightOffsetDp * density) to sendY,
        )
    }

    /**
     * 兜底截屏时从相册画面像素中实测 4 列图片网格真实顶边：
     * - 底部弹层页优先定位弹层纯色标题栏下沿（避开顶部半透明聊天遮罩与标题栏图标行）；
     * - 全屏相册页避开标题栏左右按钮与居中标题胶囊，用于特殊 ROM/挖孔屏自校准。
     */
    fun detectGalleryGridTop(
        source: PixelSource,
        win: IntBox,
        density: Float,
        statusBarTopPx: Int = 0,
        isBottomSheetPicker: Boolean = false,
    ): Int? {
        val cellSize = win.width / 4
        if (cellSize <= 0) return null
        if (isBottomSheetPicker) {
            detectBottomSheetGridTop(source, win, density)?.let { return it }
        }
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

    private fun detectBottomSheetGridTop(
        source: PixelSource,
        win: IntBox,
        density: Float,
    ): Int? {
        if (win.width <= 0 || win.height <= 0) return null
        val scanStart = (win.top + (win.height * 0.16f).toInt()).coerceIn(win.top, source.height - 1)
        val scanEnd = (win.top + (win.height * 0.44f).toInt()).coerceIn(scanStart, source.height - 1)
        val sampleXs = buildList {
            fun addSpan(startRatio: Float, endRatio: Float) {
                var x = (win.left + (win.width * startRatio).toInt()).coerceIn(0, source.width - 1)
                val end = (win.left + (win.width * endRatio).toInt()).coerceIn(x, source.width)
                while (x < end) {
                    add(x)
                    x += 8
                }
            }
            addSpan(0.18f, 0.30f)
            addSpan(0.44f, 0.56f)
            addSpan(0.70f, 0.84f)
        }
        if (sampleXs.size < 4) return null

        // 定位弹层标题栏的最后一条纯色水平留白带（至少 6dp 高），其正下方即为 4 列缩略图网格顶边。
        val minBandSteps = ((6f * density).toInt() / 2).coerceAtLeast(3)
        var lastBandEnd = -1
        var lastBandColor = 0
        var curStart = -1
        var curColor = 0
        var curSteps = 0

        var y = scanStart
        while (y <= scanEnd) {
            val firstPixel = source.pixelAt(sampleXs[0], y)
            var uniform = true
            for (i in 1 until sampleXs.size) {
                if (colorDistance(source.pixelAt(sampleXs[i], y), firstPixel) > 12) {
                    uniform = false
                    break
                }
            }
            if (uniform) {
                if (curStart >= 0 && colorDistance(firstPixel, curColor) <= 12) {
                    curSteps++
                } else {
                    if (curStart >= 0 && curSteps >= minBandSteps) {
                        lastBandEnd = y - 2
                        lastBandColor = curColor
                    }
                    curStart = y
                    curColor = firstPixel
                    curSteps = 1
                }
            } else {
                if (curStart >= 0 && curSteps >= minBandSteps) {
                    lastBandEnd = y - 2
                    lastBandColor = curColor
                }
                curStart = -1
                curSteps = 0
            }
            y += 2
        }
        if (curStart >= 0 && curSteps >= minBandSteps) {
            lastBandEnd = scanEnd
            lastBandColor = curColor
        }
        if (lastBandEnd < 0) return null

        val gridScanEnd = (lastBandEnd + (24f * density).toInt()).coerceAtMost(source.height - 1)
        var gy = lastBandEnd
        while (gy <= gridScanEnd) {
            var diffCount = 0
            for (x in sampleXs) {
                if (colorDistance(source.pixelAt(x, gy), lastBandColor) > 22) diffCount++
            }
            if (diffCount * 4 >= sampleXs.size) return gy
            gy += 2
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

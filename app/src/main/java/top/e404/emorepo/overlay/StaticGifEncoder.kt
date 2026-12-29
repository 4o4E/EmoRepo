package top.e404.emorepo.overlay

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.PriorityQueue

/**
 * 纯 Kotlin GIF89a 编码器：
 * - 基于 5-bit 颜色直方图的 Median-Cut 255/256 色调色板量化，兼顾色彩还原与编码速度；
 * - 完整保留 Alpha 透明通道（半透明像素按阈值二值化为独立透明索引，避免透明表情在深浅底色下出现黑/白底块）；
 * - 纯 JVM 实现，不依赖 java.awt 或老旧原生 .so，可直接通过 JVM 单元测试验证。
 */
internal object StaticGifEncoder {
    private const val ALPHA_OPAQUE_THRESHOLD = 128
    private const val COLOR_TABLE_SIZE = 256
    private const val HIST_BITS = 5
    private const val HIST_SIZE = 1 shl (HIST_BITS * 3) // 32768

    /**
     * 将 ARGB 像素数组编码为标准 GIF89a 字节流。
     * @param repeatFrames 帧数（默认 1 帧；若目标宿主仅将多帧 GIF 渲染为表情，可传 2 帧）。
     */
    fun encodeArgb(
        pixels: IntArray,
        width: Int,
        height: Int,
        output: OutputStream,
        repeatFrames: Int = 1,
        frameDelayCentis: Int = 100,
    ) {
        require(width in 1..65535 && height in 1..65535) { "GIF 尺寸非法：${width}x$height" }
        require(pixels.size == width * height) { "像素数量与尺寸不匹配" }
        require(repeatFrames >= 1) { "帧数必须至少为 1" }

        val quantized = quantize(pixels)
        val lzwData = encodeLzw(quantized.indices)

        // 1. GIF89a Header
        output.write(byteArrayOf('G'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), '8'.code.toByte(), '9'.code.toByte(), 'a'.code.toByte()))

        // 2. Logical Screen Descriptor (256-color Global Color Table)
        writeShortLe(output, width)
        writeShortLe(output, height)
        // GCT flag (1) | color res (7) | sort (0) | GCT size (7 => 2^(7+1)=256)
        output.write(0xF7)
        output.write(if (quantized.hasTransparency) 0 else 0)
        output.write(0)

        // 3. Global Color Table (768 bytes)
        output.write(quantized.paletteRgb)

        // 4. Netscape 2.0 looping extension (infinite loop)
        output.write(
            byteArrayOf(
                0x21, 0xFF.toByte(), 0x0B,
                'N'.code.toByte(), 'E'.code.toByte(), 'T'.code.toByte(), 'S'.code.toByte(),
                'C'.code.toByte(), 'A'.code.toByte(), 'P'.code.toByte(), 'E'.code.toByte(),
                '2'.code.toByte(), '.'.code.toByte(), '0'.code.toByte(),
                0x03, 0x01, 0x00, 0x00, 0x00,
            ),
        )

        val delay = frameDelayCentis.coerceIn(2, 65535)
        repeat(repeatFrames) {
            // 5. Graphic Control Extension
            output.write(0x21)
            output.write(0xF9)
            output.write(0x04)
            // disposal = 2 (restore to background) when transparent, else 1 (do not dispose)
            val packedGce = if (quantized.hasTransparency) 0x09 else 0x04
            output.write(packedGce)
            writeShortLe(output, delay)
            output.write(0) // transparent color index = 0
            output.write(0) // block terminator

            // 6. Image Descriptor
            output.write(0x2C)
            writeShortLe(output, 0)
            writeShortLe(output, 0)
            writeShortLe(output, width)
            writeShortLe(output, height)
            output.write(0) // no local color table, not interlaced

            // 7. Image Data (LZW)
            output.write(8) // LZW minimum code size = 8
            output.write(lzwData)
            output.write(0) // block terminator
        }

        // 8. GIF Trailer
        output.write(0x3B)
    }

    private data class QuantizedImage(
        val paletteRgb: ByteArray,
        val indices: ByteArray,
        val hasTransparency: Boolean,
    )

    private data class ColorBucket(
        val key: Int,
        val count: Int,
        val r: Int,
        val g: Int,
        val b: Int,
    )

    private class ColorBox(
        val buckets: Array<ColorBucket>,
        val start: Int,
        val end: Int, // exclusive
    ) {
        var minR = 255
        var maxR = 0
        var minG = 255
        var maxG = 0
        var minB = 255
        var maxB = 0
        var pixelCount = 0L

        init {
            for (i in start until end) {
                val c = buckets[i]
                if (c.r < minR) minR = c.r
                if (c.r > maxR) maxR = c.r
                if (c.g < minG) minG = c.g
                if (c.g > maxG) maxG = c.g
                if (c.b < minB) minB = c.b
                if (c.b > maxB) maxB = c.b
                pixelCount += c.count
            }
        }

        val bucketCount: Int get() = end - start
        val longestSpan: Int get() = maxOf(maxR - minR, maxG - minG, maxB - minB)
        val priorityScore: Long get() = longestSpan.toLong() * pixelCount

        fun averageRgb(): Int {
            var sumR = 0L
            var sumG = 0L
            var sumB = 0L
            var total = 0L
            for (i in start until end) {
                val c = buckets[i]
                val w = c.count.toLong()
                sumR += c.r * w
                sumG += c.g * w
                sumB += c.b * w
                total += w
            }
            if (total == 0L) return 0
            val r = (sumR / total).toInt().coerceIn(0, 255)
            val g = (sumG / total).toInt().coerceIn(0, 255)
            val b = (sumB / total).toInt().coerceIn(0, 255)
            return (r shl 16) or (g shl 8) or b
        }

        fun split(): Pair<ColorBox, ColorBox>? {
            if (bucketCount < 2) return null
            val rSpan = maxR - minR
            val gSpan = maxG - minG
            val bSpan = maxB - minB
            val comparator = when {
                rSpan >= gSpan && rSpan >= bSpan -> compareBy<ColorBucket> { it.r }.thenBy { it.g }.thenBy { it.b }
                gSpan >= rSpan && gSpan >= bSpan -> compareBy<ColorBucket> { it.g }.thenBy { it.r }.thenBy { it.b }
                else -> compareBy<ColorBucket> { it.b }.thenBy { it.g }.thenBy { it.r }
            }
            java.util.Arrays.sort(buckets, start, end, comparator)
            val half = pixelCount / 2L
            var acc = 0L
            var mid = start + 1
            for (i in start until end - 1) {
                acc += buckets[i].count
                mid = i + 1
                if (acc >= half) break
            }
            return ColorBox(buckets, start, mid) to ColorBox(buckets, mid, end)
        }
    }

    private fun quantize(pixels: IntArray): QuantizedImage {
        val counts = IntArray(HIST_SIZE)
        val sumR = LongArray(HIST_SIZE)
        val sumG = LongArray(HIST_SIZE)
        val sumB = LongArray(HIST_SIZE)
        var hasTransparency = false
        var distinctCount = 0

        for (argb in pixels) {
            val alpha = (argb ushr 24) and 0xFF
            if (alpha < ALPHA_OPAQUE_THRESHOLD) {
                hasTransparency = true
                continue
            }
            val r = (argb ushr 16) and 0xFF
            val g = (argb ushr 8) and 0xFF
            val b = argb and 0xFF
            val key = ((r ushr 3) shl 10) or ((g ushr 3) shl 5) or (b ushr 3)
            if (counts[key] == 0) distinctCount++
            counts[key]++
            sumR[key] += r
            sumG[key] += g
            sumB[key] += b
        }

        val paletteRgb = ByteArray(COLOR_TABLE_SIZE * 3)
        val indices = ByteArray(pixels.size)
        if (distinctCount == 0) {
            // 全透明图片：索引 0 即透明色
            return QuantizedImage(paletteRgb, indices, hasTransparency = true)
        }

        val buckets = ArrayList<ColorBucket>(distinctCount)
        for (key in 0 until HIST_SIZE) {
            val c = counts[key]
            if (c > 0) {
                buckets += ColorBucket(
                    key = key,
                    count = c,
                    r = (sumR[key] / c).toInt(),
                    g = (sumG[key] / c).toInt(),
                    b = (sumB[key] / c).toInt(),
                )
            }
        }

        val firstColorIndex = if (hasTransparency) 1 else 0
        val maxColors = COLOR_TABLE_SIZE - firstColorIndex
        val bucketArray = buckets.toTypedArray()

        val boxes = PriorityQueue<ColorBox>(compareByDescending { it.priorityScore })
        boxes.add(ColorBox(bucketArray, 0, bucketArray.size))
        while (boxes.size < maxColors) {
            val largest = boxes.poll() ?: break
            if (largest.bucketCount < 2 || largest.longestSpan == 0) {
                boxes.add(largest)
                break
            }
            val split = largest.split()
            if (split == null) {
                boxes.add(largest)
                break
            }
            boxes.add(split.first)
            boxes.add(split.second)
        }

        val paletteCount = boxes.size
        val paletteInts = IntArray(firstColorIndex + paletteCount)
        val boxList = boxes.toList()
        boxList.forEachIndexed { idx, box ->
            val colorIndex = firstColorIndex + idx
            val rgb = box.averageRgb()
            paletteInts[colorIndex] = rgb
            val offset = colorIndex * 3
            paletteRgb[offset] = ((rgb ushr 16) and 0xFF).toByte()
            paletteRgb[offset + 1] = ((rgb ushr 8) and 0xFF).toByte()
            paletteRgb[offset + 2] = (rgb and 0xFF).toByte()
        }

        // 建立 5-bit 桶 -> 最近调色板索引的 O(1) 查找表
        val lut = IntArray(HIST_SIZE) { -1 }
        for (bucket in buckets) {
            var bestIndex = firstColorIndex
            var bestDist = Int.MAX_VALUE
            for (ci in firstColorIndex until firstColorIndex + paletteCount) {
                val p = paletteInts[ci]
                val dr = bucket.r - ((p ushr 16) and 0xFF)
                val dg = bucket.g - ((p ushr 8) and 0xFF)
                val db = bucket.b - (p and 0xFF)
                val dist = dr * dr + dg * dg + db * db
                if (dist < bestDist) {
                    bestDist = dist
                    bestIndex = ci
                    if (dist == 0) break
                }
            }
            lut[bucket.key] = bestIndex
        }

        for (i in pixels.indices) {
            val argb = pixels[i]
            val alpha = (argb ushr 24) and 0xFF
            if (alpha < ALPHA_OPAQUE_THRESHOLD) {
                indices[i] = 0
            } else {
                val r = (argb ushr 16) and 0xFF
                val g = (argb ushr 8) and 0xFF
                val b = argb and 0xFF
                val key = ((r ushr 3) shl 10) or ((g ushr 3) shl 5) or (b ushr 3)
                indices[i] = lut[key].toByte()
            }
        }
        return QuantizedImage(paletteRgb, indices, hasTransparency)
    }

    private fun encodeLzw(indices: ByteArray): ByteArray {
        val clearCode = 256
        val eoiCode = 257
        val maxCodeLimit = 4096
        val hashSize = 5003

        val hashKeys = IntArray(hashSize) { -1 }
        val hashValues = IntArray(hashSize)

        val out = ByteArrayOutputStream(indices.size / 2 + 64)
        val block = ByteArray(255)
        var blockLen = 0
        var bitBuffer = 0
        var bitCount = 0

        fun flushBlock() {
            if (blockLen > 0) {
                out.write(blockLen)
                out.write(block, 0, blockLen)
                blockLen = 0
            }
        }

        fun emitCode(code: Int, codeSize: Int) {
            bitBuffer = bitBuffer or (code shl bitCount)
            bitCount += codeSize
            while (bitCount >= 8) {
                block[blockLen++] = (bitBuffer and 0xFF).toByte()
                if (blockLen == 255) flushBlock()
                bitBuffer = bitBuffer ushr 8
                bitCount -= 8
            }
        }

        fun clearTable() {
            hashKeys.fill(-1)
        }

        var codeSize = 9
        var nextCode = eoiCode + 1
        emitCode(clearCode, codeSize)

        if (indices.isNotEmpty()) {
            var prefix = indices[0].toInt() and 0xFF
            for (i in 1 until indices.size) {
                val suffix = indices[i].toInt() and 0xFF
                val combined = (prefix shl 8) or suffix
                var slot = ((suffix shl 4) xor prefix) % hashSize
                if (slot < 0) slot += hashSize
                val step = if (slot == 0) 1 else hashSize - slot

                var found = -1
                while (hashKeys[slot] != -1) {
                    if (hashKeys[slot] == combined) {
                        found = hashValues[slot]
                        break
                    }
                    slot -= step
                    if (slot < 0) slot += hashSize
                }

                if (found != -1) {
                    prefix = found
                } else {
                    emitCode(prefix, codeSize)
                    if (nextCode < maxCodeLimit) {
                        hashKeys[slot] = combined
                        hashValues[slot] = nextCode++
                        if (nextCode > (1 shl codeSize) && codeSize < 12) {
                            codeSize++
                        }
                    } else {
                        emitCode(clearCode, codeSize)
                        clearTable()
                        codeSize = 9
                        nextCode = eoiCode + 1
                    }
                    prefix = suffix
                }
            }
            emitCode(prefix, codeSize)
        }

        emitCode(eoiCode, codeSize)
        if (bitCount > 0) {
            block[blockLen++] = (bitBuffer and 0xFF).toByte()
        }
        flushBlock()
        return out.toByteArray()
    }

    private fun writeShortLe(output: OutputStream, value: Int) {
        output.write(value and 0xFF)
        output.write((value ushr 8) and 0xFF)
    }
}

package com.example.indexcam

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream

/** [tones] are used from dark to light according to brightness, not matched by hue. */
enum class PaletteMode(val title: String, val tones: List<Int>? = null) {
    OPTIMUM("ОПТИМАЛЬНАЯ"),
    PHOTO("ИЗ ФОТО"),
    WEB("WEB"),
    BW("Ч/Б 1 БИТ", listOf(0x000000, 0xFFFFFF)),
    PUNK("ПАНК"),
    GAMEBOY("GAME BOY", listOf(0x0F380F, 0x306230, 0x8BAC0F, 0x9BBC0F)),
    SEPIA("СЕПИЯ", listOf(0x2B1B0E, 0x6B4A2B, 0xB08D5F, 0xF2E3C2)),
    NEON("НЕОН", listOf(0x0D0221, 0x541388, 0xFF2A6D, 0x05D9E8, 0xF9F871)),
    XEROX("КСЕРОКС", listOf(0x111111, 0x555555, 0xAAAAAA, 0xEEEEE6)),
}

enum class Dither(val title: String) { NONE("НЕТ"), FLOYD("ФЛОЙД"), BAYER("РАСТР") }

data class Settings(
    val mode: PaletteMode = PaletteMode.OPTIMUM,
    val colors: Int = 4,
    val dither: Dither = Dither.NONE,
    val width: Int = 240,
    val photoPalette: List<Int> = emptyList(),
)

/** Picture stored as palette numbers, like "Image > Mode > Indexed" in GIMP. Colors are ARGB. */
class IndexedImage(val width: Int, val height: Int, val indices: ByteArray, val palette: IntArray) {
    fun toArgb() = IntArray(indices.size) { palette[indices[it].toInt() and 255] }
}

private fun r(c: Int) = c shr 16 and 255
private fun g(c: Int) = c shr 8 and 255
private fun b(c: Int) = c and 255
private fun rgb(r: Int, g: Int, b: Int) = (255 shl 24) or (r shl 16) or (g shl 8) or b
private fun gray(c: Int): Int {
    val y = (r(c) * 299 + g(c) * 587 + b(c) * 114) / 1000
    return rgb(y, y, y)
}

/** Median cut: repeatedly splits the most varied group of colors in two. */
fun optimumPalette(pixels: IntArray, count: Int): IntArray {
    val step = maxOf(1, pixels.size / 12000)
    val boxes = mutableListOf(IntArray((pixels.size + step - 1) / step) { pixels[it * step] })
    val channels = listOf<(Int) -> Int>(::r, ::g, ::b)

    fun range(box: IntArray, channel: (Int) -> Int): Int {
        var lo = 255
        var hi = 0
        for (c in box) {
            val v = channel(c)
            if (v < lo) lo = v
            if (v > hi) hi = v
        }
        return hi - lo
    }

    while (boxes.size < count) {
        var best = -1
        var bestScore = 0L
        var bestChannel = channels[0]
        for ((i, box) in boxes.withIndex()) {
            for (channel in channels) {
                val score = range(box, channel).toLong() * box.size
                if (score > bestScore) {
                    best = i
                    bestScore = score
                    bestChannel = channel
                }
            }
        }
        if (best < 0) break // fewer different colors than requested
        val sorted = boxes[best].sortedBy(bestChannel).toIntArray()
        // cut at the median, but never between two equal values
        var cut = sorted.size / 2
        val median = bestChannel(sorted[cut])
        while (cut > 0 && bestChannel(sorted[cut - 1]) == median) cut--
        if (cut == 0) while (bestChannel(sorted[cut]) == median) cut++
        boxes[best] = sorted.copyOfRange(0, cut)
        boxes.add(sorted.copyOfRange(cut, sorted.size))
    }
    return IntArray(boxes.size) { i ->
        val box = boxes[i]
        rgb(box.sumOf { r(it) } / box.size, box.sumOf { g(it) } / box.size, box.sumOf { b(it) } / box.size)
    }
}

private fun grayRamp(count: Int) = IntArray(count) {
    val v = it * 255 / (count - 1)
    rgb(v, v, v)
}

private fun paletteFor(pixels: IntArray, s: Settings): IntArray = when (s.mode) {
    PaletteMode.OPTIMUM -> optimumPalette(pixels, s.colors)
    PaletteMode.WEB -> IntArray(216) { rgb(it / 36 * 51, it / 6 % 6 * 51, it % 6 * 51) }
    PaletteMode.PUNK -> intArrayOf(rgb(0, 0, 0), rgb(255, 255, 255), rgb(225, 6, 0))
    PaletteMode.PHOTO ->
        if (s.photoPalette.isEmpty()) optimumPalette(pixels, s.colors) else s.photoPalette.toIntArray()
    else -> grayRamp(s.mode.tones!!.size) // matching by brightness
}

private val bayer = intArrayOf(0, 8, 2, 10, 12, 4, 14, 6, 3, 11, 1, 9, 15, 7, 13, 5)

fun toIndexed(source: IntArray, width: Int, height: Int, s: Settings): IndexedImage {
    val tones = s.mode.tones
    val pixels = if (tones != null) IntArray(source.size) { gray(source[it]) } else source
    val palette = paletteFor(pixels, s)
    val cache = IntArray(32768) { -1 }

    fun nearest(red: Int, green: Int, blue: Int): Int {
        val key = (red shr 3 shl 10) or (green shr 3 shl 5) or (blue shr 3)
        if (cache[key] >= 0) return cache[key]
        var best = 0
        var bestDistance = Int.MAX_VALUE
        for ((i, p) in palette.withIndex()) {
            val dr = red - r(p)
            val dg = green - g(p)
            val db = blue - b(p)
            val d = 2 * dr * dr + 4 * dg * dg + 3 * db * db
            if (d < bestDistance) {
                best = i
                bestDistance = d
            }
        }
        cache[key] = best
        return best
    }

    val out = ByteArray(pixels.size)
    val spread = when {
        tones != null -> 255 / (tones.size - 1)
        s.mode == PaletteMode.WEB -> 51
        s.mode == PaletteMode.PUNK -> 160
        else -> (255 / Math.cbrt(palette.size.toDouble())).toInt()
    }
    // Floyd-Steinberg: errors (x16) carried to this row and the next one
    var current = IntArray((width + 2) * 3)
    var next = IntArray((width + 2) * 3)

    for (y in 0 until height) {
        for (x in 0 until width) {
            val i = y * width + x
            val c = pixels[i]
            var red = r(c)
            var green = g(c)
            var blue = b(c)
            val e = (x + 1) * 3
            when (s.dither) {
                Dither.NONE -> {}
                Dither.BAYER -> {
                    val shift = (bayer[(y and 3) * 4 + (x and 3)] * 2 - 15) * spread / 32
                    red += shift
                    green += shift
                    blue += shift
                }
                Dither.FLOYD -> {
                    red += current[e] / 16
                    green += current[e + 1] / 16
                    blue += current[e + 2] / 16
                }
            }
            red = red.coerceIn(0, 255)
            green = green.coerceIn(0, 255)
            blue = blue.coerceIn(0, 255)
            val index = nearest(red, green, blue)
            out[i] = index.toByte()
            if (s.dither == Dither.FLOYD) {
                val p = palette[index]
                val errors = intArrayOf(red - r(p), green - g(p), blue - b(p))
                for (k in 0..2) {
                    current[e + 3 + k] += errors[k] * 7
                    next[e - 3 + k] += errors[k] * 3
                    next[e + k] += errors[k] * 5
                    next[e + 3 + k] += errors[k]
                }
            }
        }
        current = next
        next = IntArray((width + 2) * 3)
    }
    val colors = tones?.let { list -> IntArray(list.size) { list[it] or (255 shl 24) } } ?: palette
    return IndexedImage(width, height, out, colors)
}

/** Writes a real palette PNG, enlarged without smoothing so pixels stay square. */
fun writeIndexedPng(image: IndexedImage, scale: Int, output: OutputStream) {
    val out = DataOutputStream(output)
    out.write(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10))

    fun chunk(type: String, data: ByteArray) {
        val name = type.toByteArray(Charsets.US_ASCII)
        val crc = CRC32().apply { update(name); update(data) }
        out.writeInt(data.size)
        out.write(name)
        out.write(data)
        out.writeInt(crc.value.toInt())
    }

    val width = image.width * scale
    val header = ByteArrayOutputStream()
    DataOutputStream(header).apply {
        writeInt(width)
        writeInt(image.height * scale)
        write(byteArrayOf(8, 3, 0, 0, 0)) // 8 bit, indexed color
    }
    chunk("IHDR", header.toByteArray())
    chunk("PLTE", ByteArray(image.palette.size * 3) {
        (image.palette[it / 3] shr (16 - it % 3 * 8)).toByte()
    })
    val data = ByteArrayOutputStream()
    DeflaterOutputStream(data).use { zip ->
        val row = ByteArray(width + 1) // first byte: no filter
        for (y in 0 until image.height) {
            for (x in 0 until width) row[x + 1] = image.indices[y * image.width + x / scale]
            repeat(scale) { zip.write(row) }
        }
    }
    chunk("IDAT", data.toByteArray())
    chunk("IEND", ByteArray(0))
    out.flush()
}

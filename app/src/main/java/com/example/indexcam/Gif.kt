package com.example.indexcam

import java.io.ByteArrayOutputStream
import java.io.OutputStream

/** Looping GIF from frames of equal size that share one palette. Delays are in 1/100 s. */
fun writeGif(frames: List<IndexedImage>, delays: List<Int>, scale: Int, out: OutputStream) {
    val first = frames.first()
    val palette = first.palette
    var bits = 1
    while ((1 shl bits) < palette.size) bits++
    val width = first.width * scale
    val height = first.height * scale

    fun short(v: Int) {
        out.write(v and 255)
        out.write(v shr 8 and 255)
    }

    out.write("GIF89a".toByteArray(Charsets.US_ASCII))
    short(width)
    short(height)
    out.write(byteArrayOf((0xF0 or (bits - 1)).toByte(), 0, 0))
    for (i in 0 until (1 shl bits)) {
        val c = if (i < palette.size) palette[i] else 0
        out.write(c shr 16 and 255)
        out.write(c shr 8 and 255)
        out.write(c and 255)
    }
    out.write(byteArrayOf(0x21, -1, 11)) // loop forever
    out.write("NETSCAPE2.0".toByteArray(Charsets.US_ASCII))
    out.write(byteArrayOf(3, 1, 0, 0, 0))

    for ((n, frame) in frames.withIndex()) {
        out.write(byteArrayOf(0x21, -7, 4, 0))
        short(delays[n])
        out.write(byteArrayOf(0, 0, 0x2C))
        short(0)
        short(0)
        short(width)
        short(height)
        out.write(0)
        val pixels = ByteArray(width * height) {
            frame.indices[it / width / scale * frame.width + it % width / scale]
        }
        val minSize = maxOf(2, bits)
        out.write(minSize)
        val data = lzw(pixels, minSize)
        var at = 0
        while (at < data.size) {
            val length = minOf(255, data.size - at)
            out.write(length)
            out.write(data, at, length)
            at += length
        }
        out.write(0)
    }
    out.write(0x3B)
    out.flush()
}

private fun lzw(pixels: ByteArray, minSize: Int): ByteArray {
    val clear = 1 shl minSize
    val end = clear + 1
    val out = ByteArrayOutputStream()
    var buffer = 0
    var filled = 0
    var size = minSize + 1
    var next = end + 1
    val dictionary = HashMap<Int, Int>()

    fun emit(code: Int) {
        buffer = buffer or (code shl filled)
        filled += size
        while (filled >= 8) {
            out.write(buffer and 255)
            buffer = buffer ushr 8
            filled -= 8
        }
    }

    emit(clear)
    var prefix = pixels[0].toInt() and 255
    for (i in 1 until pixels.size) {
        val value = pixels[i].toInt() and 255
        val key = (prefix shl 8) or value
        val known = dictionary[key]
        if (known != null) {
            prefix = known
            continue
        }
        emit(prefix)
        if (next < 4096) {
            dictionary[key] = next
            if (next == (1 shl size) && size < 12) size++
            next++
        } else {
            emit(clear)
            dictionary.clear()
            size = minSize + 1
            next = end + 1
        }
        prefix = value
    }
    emit(prefix)
    emit(end)
    if (filled > 0) out.write(buffer and 255)
    return out.toByteArray()
}

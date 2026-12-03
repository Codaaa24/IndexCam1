package com.example.indexcam

import android.app.Application
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.net.Uri
import android.provider.MediaStore
import androidx.camera.core.ImageProxy
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.OutputStream

class Frame(val image: IndexedImage) {
    val bitmap: Bitmap =
        Bitmap.createBitmap(image.toArgb(), image.width, image.height, Bitmap.Config.ARGB_8888)
}

private const val MAX_FRAMES = 50
private const val FRAME_MS = 120L

private class Recording(val settings: Settings) {
    val frames = mutableListOf<IndexedImage>()
    val times = mutableListOf<Long>()
}

private fun process(source: Bitmap, s: Settings): Frame {
    val width = minOf(s.width, source.width)
    val height = maxOf(1, source.height * width / source.width)
    val small = Bitmap.createScaledBitmap(source, width, height, true)
    val pixels = IntArray(width * height)
    small.getPixels(pixels, 0, width, 0, 0, width, height)
    return Frame(toIndexed(pixels, width, height, s))
}

class CamViewModel(app: Application) : AndroidViewModel(app) {
    var settings by mutableStateOf(Settings())
        private set
    var live by mutableStateOf<Frame?>(null)
        private set
    var still by mutableStateOf<Frame?>(null)
        private set
    var front by mutableStateOf(false)
    var message by mutableStateOf("")
        private set

    var recordedFrames by mutableStateOf<Int?>(null) // null: not recording
        private set

    @Volatile private var stillSource: Bitmap? = null
    @Volatile private var recording: Recording? = null
    private var photoSample = IntArray(0)
    private var job: Job? = null

    fun change(new: Settings) {
        settings = if (new.colors != settings.colors && photoSample.isNotEmpty()) {
            new.copy(photoPalette = optimumPalette(photoSample, new.colors).toList())
        } else new
        message = ""
        renderStill()
    }

    /** Called on the camera thread for every frame. */
    fun analyze(proxy: ImageProxy, mirror: Boolean) = proxy.use {
        if (stillSource != null) return@use
        val raw = it.toBitmap()
        val matrix = Matrix().apply {
            postRotate(it.imageInfo.rotationDegrees.toFloat())
            if (mirror) postScale(-1f, 1f)
        }
        val upright = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
        val rec = recording
        val frame = process(upright, rec?.settings ?: settings)
        live = frame
        if (rec != null) record(rec, frame.image)
    }

    private fun record(rec: Recording, image: IndexedImage) {
        val now = System.currentTimeMillis()
        synchronized(rec) {
            if (recording !== rec || rec.frames.size >= MAX_FRAMES) return
            if (rec.times.isNotEmpty() && now - rec.times.last() < FRAME_MS) return
            val first = rec.frames.firstOrNull()
            if (first != null && (first.width != image.width || first.height != image.height)) return
            rec.frames.add(image)
            rec.times.add(now)
            val count = rec.frames.size
            viewModelScope.launch {
                if (recording === rec) {
                    recordedFrames = count
                    if (count >= MAX_FRAMES) stopRecording()
                }
            }
        }
    }

    fun startRecording() {
        val image = live?.image ?: return
        // A GIF here has one palette, so the automatic palette is frozen while recording.
        val fixed = if (settings.mode == PaletteMode.OPTIMUM ||
            (settings.mode == PaletteMode.PHOTO && settings.photoPalette.isEmpty())
        ) {
            settings.copy(mode = PaletteMode.PHOTO, photoPalette = image.palette.toList())
        } else settings
        message = ""
        recordedFrames = 0
        recording = Recording(fixed)
    }

    fun stopRecording() {
        val rec = recording ?: return
        recording = null
        recordedFrames = null
        val (frames, times) = synchronized(rec) { rec.frames.toList() to rec.times.toList() }
        if (frames.size < 2) {
            message = "Слишком короткая запись"
            return
        }
        val delays = List(frames.size) {
            val ms = if (it < frames.lastIndex) times[it + 1] - times[it] else FRAME_MS
            (ms / 10).toInt().coerceIn(2, 100)
        }
        message = "Сохраняю GIF..."
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    store("gif", "image/gif") {
                        writeGif(frames, delays, maxOf(1, 480 / frames[0].width), it)
                    }
                }.isSuccess
            }
            message = if (ok) "GIF сохранён в Pictures/IndexCam" else "Не удалось сохранить GIF"
        }
    }

    /** Takes the palette from any picture. */
    fun paletteFrom(uri: Uri) {
        viewModelScope.launch {
            val pixels = withContext(Dispatchers.IO) {
                runCatching {
                    val bitmap = decode(uri, 400)
                    IntArray(bitmap.width * bitmap.height).also {
                        bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                    }
                }.getOrNull()
            }
            if (pixels == null) {
                message = "Не удалось открыть фото"
            } else {
                photoSample = pixels
                val palette = optimumPalette(pixels, settings.colors).toList()
                change(settings.copy(mode = PaletteMode.PHOTO, photoPalette = palette))
            }
        }
    }

    fun resetPalette() {
        photoSample = IntArray(0)
        val default = Settings()
        change(settings.copy(mode = default.mode, colors = default.colors, photoPalette = emptyList()))
    }

    private fun decode(uri: Uri, maxSide: Int): Bitmap {
        val source = ImageDecoder.createSource(getApplication<Application>().contentResolver, uri)
        return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val side = maxOf(info.size.width, info.size.height)
            decoder.setTargetSampleSize(maxOf(1, side / maxSide))
        }
    }

    fun open(uri: Uri) {
        viewModelScope.launch {
            val bitmap = withContext(Dispatchers.IO) { runCatching { decode(uri, 1200) }.getOrNull() }
            if (bitmap == null) {
                message = "Не удалось открыть фото"
            } else {
                stillSource = bitmap
                message = ""
                renderStill()
            }
        }
    }

    fun backToCamera() {
        job?.cancel()
        stillSource = null
        still = null
        message = ""
    }

    private fun renderStill() {
        val source = stillSource ?: return
        val wanted = settings
        job?.cancel()
        job = viewModelScope.launch {
            still = withContext(Dispatchers.Default) { process(source, wanted) }
        }
    }

    fun save() {
        val image = (still ?: live)?.image ?: return
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching { write(image) }.isSuccess }
            message = if (ok) "Сохранено в Pictures/IndexCam" else "Не удалось сохранить"
        }
    }

    private fun write(image: IndexedImage) = store("png", "image/png") {
        writeIndexedPng(image, maxOf(1, 1440 / image.width), it)
    }

    private fun store(extension: String, mime: String, content: (OutputStream) -> Unit) {
        val resolver = getApplication<Application>().contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "index_${System.currentTimeMillis()}.$extension")
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/IndexCam")
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
        try {
            resolver.openOutputStream(uri)!!.buffered().use(content)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }
}

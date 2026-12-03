package com.example.indexcam

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.concurrent.Executors

private val Red = Color(0xFFE10600)

class MainActivity : ComponentActivity() {
    private val viewModel: CamViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        setContent { Screen(viewModel) }
    }
}

@Composable
private fun Screen(vm: CamViewModel) {
    val context = LocalContext.current
    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
    }
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) {
        if (it != null) vm.open(it)
    }
    val paletteGallery = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) {
        if (it != null) vm.paletteFrom(it)
    }
    fun pickPalette() =
        paletteGallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    LaunchedEffect(Unit) { if (!granted) permission.launch(Manifest.permission.CAMERA) }
    if (granted) CameraFeed(vm)

    val s = vm.settings
    val frame = vm.still ?: vm.live
    BackHandler(enabled = vm.still != null) { vm.backToCamera() }

    Column(
        Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.weight(1f).fillMaxWidth().border(2.dp, Color.White).padding(2.dp), Alignment.Center) {
            when {
                frame != null -> Image(
                    frame.bitmap.asImageBitmap(), null, Modifier.fillMaxSize(),
                    contentScale = ContentScale.Fit, filterQuality = FilterQuality.None,
                )
                granted -> Label("ЗАПУСК КАМЕРЫ...")
                else -> Button("РАЗРЕШИТЬ КАМЕРУ") { permission.launch(Manifest.permission.CAMERA) }
            }
        }
        if (frame != null) {
            Row(Modifier.fillMaxWidth().height(14.dp)) {
                for (c in frame.image.palette.take(64)) {
                    Box(Modifier.weight(1f).fillMaxHeight().background(Color(c)))
                }
            }
        }
        val recorded = vm.recordedFrames
        if (recorded != null) {
            Label("ИДЁТ ЗАПИСЬ: $recorded / 50")
            Button("СТОП И СОХРАНИТЬ", Modifier.fillMaxWidth(), selected = true, onClick = vm::stopRecording)
        } else {
            Label("ПАЛИТРА (листайте вбок)")
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                for (mode in PaletteMode.entries) {
                    Button(mode.title, Modifier.width(128.dp), mode == s.mode) {
                        if (mode == PaletteMode.PHOTO && s.photoPalette.isEmpty()) pickPalette()
                        else vm.change(s.copy(mode = mode))
                    }
                }
            }
            Row {
                Button("ПАЛИТРА ИЗ ФОТО", Modifier.weight(2f)) { pickPalette() }
                Button("СБРОС", Modifier.weight(1f), onClick = vm::resetPalette)
            }
            if (s.mode == PaletteMode.OPTIMUM || s.mode == PaletteMode.PHOTO) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Label("ЦВЕТОВ: ${s.colors}", Modifier.weight(1f))
                    Button("−", Modifier.width(64.dp)) { vm.change(s.copy(colors = maxOf(2, s.colors - 1))) }
                    Button("+", Modifier.width(64.dp)) { vm.change(s.copy(colors = minOf(32, s.colors + 1))) }
                }
            }
            Label("ШУМ")
            Choices(Dither.entries, s.dither, { it.title }) { vm.change(s.copy(dither = it)) }
            Label("ШИРИНА В ПИКСЕЛЯХ")
            Choices(listOf(120, 240, 480), s.width, { it.toString() }) { vm.change(s.copy(width = it)) }
            if (vm.message.isNotEmpty()) Label(vm.message)
            Row {
                Button("ГАЛЕРЕЯ", Modifier.weight(1f)) {
                    gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                }
                if (vm.still == null) {
                    Button("СНЯТЬ", Modifier.weight(1f), selected = true, onClick = vm::save)
                    Button("ГИФ", Modifier.weight(1f), onClick = vm::startRecording)
                    Button("ПОВОРОТ", Modifier.weight(1.3f)) { vm.front = !vm.front }
                } else {
                    Button("СОХРАНИТЬ", Modifier.weight(1.5f), selected = true, onClick = vm::save)
                    Button("КАМЕРА", Modifier.weight(1f), onClick = vm::backToCamera)
                }
            }
        }
    }
}

@Composable
private fun CameraFeed(vm: CamViewModel) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val front = vm.front
    DisposableEffect(owner, front) {
        val executor = Executors.newSingleThreadExecutor()
        val analysis = ImageAnalysis.Builder()
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        analysis.setAnalyzer(executor) { vm.analyze(it, front) }
        val future = ProcessCameraProvider.getInstance(context)
        var disposed = false
        future.addListener({
            if (!disposed) {
                runCatching {
                    val provider = future.get()
                    provider.unbindAll()
                    val selector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA
                    else CameraSelector.DEFAULT_BACK_CAMERA
                    provider.bindToLifecycle(owner, selector, analysis)
                }
            }
        }, ContextCompat.getMainExecutor(context))
        onDispose {
            disposed = true
            analysis.clearAnalyzer()
            if (future.isDone) future.get().unbind(analysis)
            executor.shutdown()
        }
    }
}

@Composable
private fun Label(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier, color = Color.White, fontFamily = FontFamily.Monospace, fontSize = 14.sp)

@Composable
private fun Button(text: String, modifier: Modifier = Modifier, selected: Boolean = false, onClick: () -> Unit) {
    Box(
        modifier.background(if (selected) Red else Color.Black).border(1.dp, Color.White)
            .clickable(onClick = onClick).padding(horizontal = 6.dp, vertical = 12.dp),
        Alignment.Center,
    ) {
        Text(
            text, color = Color.White, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold,
            fontSize = 13.sp, textAlign = TextAlign.Center, maxLines = 1,
        )
    }
}

@Composable
private fun <T> Choices(options: List<T>, selected: T, title: (T) -> String, onPick: (T) -> Unit) {
    Row(Modifier.fillMaxWidth()) {
        for (option in options) {
            Button(title(option), Modifier.weight(1f), option == selected) { onPick(option) }
        }
    }
}

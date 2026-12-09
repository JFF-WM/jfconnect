package app.jfconnect

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlin.math.abs

private const val GAME_MAX_W = 1920
private const val GAME_MAX_H = 1080
private const val GAME_FPS = 60
private const val GAME_BITRATE_KBPS = 10_000
private const val TAP_MS = 200L
private const val MOVE_INTERVAL_MS = 16L
private const val SCROLL_PX_PER_NOTCH = 80f

@Composable
fun ViewModeScreen(app: JfconnectApp, windowId: Int, onBack: () -> Unit) {
    val context = LocalContext.current
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val game by app.game.state.collectAsState()
    val windows by app.windows.windows.collectAsState()

    val window = windows.firstOrNull { it.id == windowId }

    DisposableEffect(windowId) {
        val activity = context as? Activity
        val prevOrientation = activity?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        activity?.window?.let { win ->
            WindowCompat.getInsetsController(win, view).apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.systemBars())
            }
        }
        onDispose {
            app.game.stop()
            activity?.requestedOrientation = prevOrientation
            activity?.window?.let { win ->
                WindowCompat.getInsetsController(win, view).show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    DisposableEffect(Unit) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }

    LaunchedEffect(windowId) {
        runCatching { app.api.focusWindow(windowId) }
    }

    var keyboardOn by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val ime = LocalSoftwareKeyboardController.current

    LaunchedEffect(keyboardOn) {
        if (keyboardOn) { focus.requestFocus(); ime?.show() } else ime?.hide()
    }

    // --- voice input ---
    var isListening by remember { mutableStateOf(false) }
    var speechRecognizer by remember { mutableStateOf<SpeechRecognizer?>(null) }
    var micPermissionGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
        )
    }
    var micDeniedPermanently by remember { mutableStateOf(false) }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        micPermissionGranted = granted
        if (!granted) {
            val activity = context as? Activity
            if (activity != null && !activity.shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
                micDeniedPermanently = true
            }
        }
    }

    // Recheck permission after coming back from system settings
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val granted = ContextCompat.checkSelfPermission(
                    context, Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (granted) {
                    micPermissionGranted = true
                    micDeniedPermanently = false
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    DisposableEffect(Unit) {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            onDispose { }
        } else {
            val recognizer = SpeechRecognizer.createSpeechRecognizer(context)
            val listener = object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) { isListening = true }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() { isListening = false }
                override fun onError(error: Int) { isListening = false }
                override fun onResults(results: Bundle?) {
                    isListening = false
                    val result = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                    if (!result.isNullOrBlank()) {
                        result.forEach { c ->
                            Keys.forChar(c)?.let { app.client.send("press_key", it) }
                                ?: run {
                                    app.client.send("set_clipboard", c.toString())
                                    app.client.send("press_key", "S-KEY_INSERT")
                                }
                        }
                    }
                }
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            }
            recognizer.setRecognitionListener(listener)
            speechRecognizer = recognizer
            onDispose {
                recognizer.destroy()
                speechRecognizer = null
            }
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        val playing = game as? GameState.Playing
        AndroidView(
            modifier = Modifier
                .align(Alignment.Center)
                .then(
                    if (playing != null && playing.height > 0) {
                        Modifier.aspectRatio(playing.width.toFloat() / playing.height)
                    } else {
                        Modifier.fillMaxSize()
                    },
                ),
            factory = { ctx ->
                SurfaceView(ctx).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            val metrics = ctx.resources.displayMetrics
                            val w = maxOf(metrics.widthPixels, metrics.heightPixels).coerceAtMost(GAME_MAX_W)
                            val h = minOf(metrics.widthPixels, metrics.heightPixels).coerceAtMost(GAME_MAX_H)
                            app.game.start(windowId, holder.surface, w, h, GAME_FPS, GAME_BITRATE_KBPS)
                        }

                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            app.game.stop()
                        }
                    })
                }
            },
        )

        when (val state = game) {
            is GameState.Failed -> Text(
                text = state.reason,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier
                    .align(Alignment.Center)
                    .background(Color.Black.copy(alpha = 0.7f))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
            is GameState.Playing -> {}
            else -> Text(
                text = "Waiting for window stream...",
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.align(Alignment.Center),
            )
        }

        PointerLayer(
            client = app.client,
            windowId = windowId,
            modifier = Modifier.fillMaxSize(),
        )

        Row(
            Modifier.align(Alignment.TopCenter)
                .padding(top = 8.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(Color.Black.copy(alpha = 0.55f))
                .padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TextButton(onClick = {
                when {
                    !micPermissionGranted && !micDeniedPermanently -> {
                        micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                    !micPermissionGranted && micDeniedPermanently -> {
                        val intent = Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:${context.packageName}"),
                        ).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(intent)
                    }
                    isListening -> {
                        speechRecognizer?.stopListening()
                    }
                    else -> {
                        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                            putExtra(
                                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
                            )
                            putExtra(RecognizerIntent.EXTRA_LANGUAGE, java.util.Locale.getDefault())
                        }
                        speechRecognizer?.startListening(intent)
                    }
                }
            }) {
                Text(
                    when {
                        !micPermissionGranted && !micDeniedPermanently -> "Allow mic"
                        !micPermissionGranted && micDeniedPermanently -> "Open mic settings"
                        isListening -> "Listening…"
                        else -> "Voice"
                    },
                    color = if (isListening) MaterialTheme.colorScheme.error else Color.White,
                )
            }
            TextButton(onClick = { keyboardOn = !keyboardOn }) {
                Text(if (keyboardOn) "Hide keyboard" else "Keyboard", color = Color.White)
            }
            TextButton(onClick = { app.client.send("press_key", "KEY_ESC") }) {
                Text("Esc", color = Color.White)
            }
            TextButton(onClick = onBack) { Text("Exit", color = Color.White) }
        }

        if (keyboardOn) {
            Column(
                Modifier.align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Color.Black.copy(alpha = 0.75f))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                BasicTextField(
                    value = text,
                    onValueChange = { newText ->
                        if (newText.length > text.length) {
                            newText.substring(text.length).forEach { c ->
                                Keys.forChar(c)?.let { app.client.send("press_key", it) }
                                    ?: run {
                                        app.client.send("set_clipboard", c.toString())
                                        app.client.send("press_key", "S-KEY_INSERT")
                                    }
                            }
                        } else if (newText.length < text.length) {
                            repeat(text.length - newText.length) { app.client.send("press_key", "KEY_BACKSPACE") }
                        }
                        text = newText
                    },
                    textStyle = TextStyle(color = Color.White, fontSize = 16.sp),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Text,
                        imeAction = ImeAction.Send,
                    ),
                    keyboardActions = KeyboardActions(onSend = {
                        app.client.send("press_key", "KEY_ENTER")
                        text = ""
                    }),
                    modifier = Modifier.fillMaxWidth().focusRequester(focus)
                        .background(Color(0x33FFFFFF), RoundedCornerShape(8.dp))
                        .padding(12.dp),
                )
            }
        }
    }
}

@Composable
private fun PointerLayer(
    client: RemoteClient,
    windowId: Int,
    modifier: Modifier = Modifier,
) {
    val idState by rememberUpdatedState(windowId)

    Box(
        modifier.pointerInput(Unit) {
            val slop = viewConfiguration.touchSlop

            fun norm(at: Offset): Pair<Double, Double> {
                val w = size.width.toFloat().coerceAtLeast(1f)
                val h = size.height.toFloat().coerceAtLeast(1f)
                return (at.x / w).coerceIn(0f, 1f).toDouble() to
                        (at.y / h).coerceIn(0f, 1f).toDouble()
            }

            awaitEachGesture {
                val first = awaitFirstDown(requireUnconsumed = false)
                val startTime = first.uptimeMillis
                var endTime = startTime
                var maxFingers = 1
                var travelled = 0f

                var dragging = false
                var lastMove = 0L
                var scrollPx = 0f

                norm(first.position).let { (fx, fy) -> client.send("window_pointer", idState, fx, fy) }

                do {
                    val event = awaitPointerEvent()
                    val down = event.changes.filter { it.pressed }
                    endTime = event.changes.maxOf { it.uptimeMillis }
                    if (down.size > maxFingers) maxFingers = down.size

                    when {
                        down.size >= 2 -> {
                            val dy = down.sumOf { (it.position.y - it.previousPosition.y).toDouble() }
                                .toFloat() / down.size
                            travelled += abs(dy)
                            scrollPx += dy

                            val notches = (scrollPx / SCROLL_PX_PER_NOTCH).toInt()
                            if (notches != 0) {
                                client.send(
                                    "scroll",
                                    if (notches < 0) "up" else "down",
                                    abs(notches),
                                )
                                scrollPx -= notches * SCROLL_PX_PER_NOTCH
                            }
                        }
                        down.size == 1 && maxFingers == 1 -> {
                            val c = down[0]
                            travelled += (c.position - c.previousPosition).getDistance()

                            if (!dragging && endTime - startTime >= TAP_MS && travelled < slop) {
                                dragging = true
                                val (fx, fy) = norm(c.position)
                                client.send("window_pointer_drag", idState, fx, fy, "start")
                                lastMove = endTime
                            } else if (dragging) {
                                if (endTime - lastMove >= MOVE_INTERVAL_MS) {
                                    val (fx, fy) = norm(c.position)
                                    client.send("window_pointer_drag", idState, fx, fy, "move")
                                    lastMove = endTime
                                }
                            } else if (endTime - lastMove >= MOVE_INTERVAL_MS) {
                                val (fx, fy) = norm(c.position)
                                client.send("window_pointer", idState, fx, fy)
                                lastMove = endTime
                            }
                        }
                    }
                    event.changes.forEach { it.consume() }
                } while (event.changes.any { it.pressed })

                when {
                    dragging -> client.send("window_pointer_drag", idState, 0.0, 0.0, "end")
                    maxFingers == 2 && endTime - startTime < TAP_MS && travelled < slop ->
                        client.send("click_button", "BTN_RIGHT", "full")
                    maxFingers == 1 && endTime - startTime < TAP_MS && travelled < slop ->
                        client.send("click_button", "BTN_LEFT", "full")
                }
            }
        },
    )
}
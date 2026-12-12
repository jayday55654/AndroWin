package com.jayday.androwin

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.min

/**
 * Full-screen interactive RFB display with a floating toolbar.
 *
 * Coordinates: the frame is drawn with aspect-ratio fit, so the guest pixel is
 * ((touch - letterboxOffset) / scale). That keeps 1:1 mapping with the guest
 * framebuffer even in portrait with side bars.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun VncDisplayScreen(
    title: String,
    port: Int,
    onClose: () -> Unit,
    onOpenExternal: () -> Unit
) {
    val client = remember(port) { VncClient(port) }
    val frame by client.frame.collectAsState()
    val status by client.status.collectAsState()
    val message by client.message.collectAsState()
    val resolution by client.resolution.collectAsState()

    DisposableEffect(client) {
        client.connect()
        onDispose { client.release() }
    }

    var trackpad by remember { mutableStateOf(false) }
    var toolbarOpen by remember { mutableStateOf(true) }
    var keyboardVisible by remember { mutableStateOf(false) }
    var keyField by remember { mutableStateOf("x") }
    var cursor by remember { mutableStateOf(Offset.Zero) }

    val keyboard = LocalSoftwareKeyboardController.current
    val focusRequester = remember { FocusRequester() }

    val image = remember(frame) { frame?.bitmap?.asImageBitmap() }
    val frameWidth = frame?.bitmap?.width ?: resolution.first
    val frameHeight = frame?.bitmap?.height ?: resolution.second

    LaunchedEffect(keyboardVisible) {
        if (keyboardVisible) {
            focusRequester.requestFocus()
            keyboard?.show()
        } else {
            keyboard?.hide()
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {

        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(trackpad, frameWidth, frameHeight) {
                    val viewSize = size
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val startTime = System.currentTimeMillis()
                        var maxPointers = 1
                        var leftButtonDown = false
                        var scrolled = false
                        var twoFingerTravel = 0f
                        var scrollAccumulator = 0f
                        var lastTwoFingerY = 0f
                        var haveTwoFingerY = false
                        var singleTravel = 0f
                        var lastGuest = toGuest(down.position, viewSize, frameWidth, frameHeight)
                        var localCursor = cursor

                        if (!trackpad) {
                            lastGuest = toGuest(down.position, viewSize, frameWidth, frameHeight)
                            client.sendPointerEvent(
                                VncClient.BUTTON_LEFT,
                                lastGuest.x.toInt(),
                                lastGuest.y.toInt()
                            )
                            leftButtonDown = true
                        }

                        while (true) {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }
                            maxPointers = maxOf(maxPointers, pressed.size)

                            if (pressed.size >= 2) {
                                if (leftButtonDown) {
                                    client.sendPointerEvent(
                                        0,
                                        lastGuest.x.toInt(),
                                        lastGuest.y.toInt()
                                    )
                                    leftButtonDown = false
                                }
                                val averageY = pressed.map { it.position.y }.average().toFloat()
                                if (haveTwoFingerY) {
                                    val deltaY = averageY - lastTwoFingerY
                                    twoFingerTravel += abs(deltaY)
                                    scrollAccumulator += deltaY
                                    val point = if (trackpad) localCursor else lastGuest
                                    while (scrollAccumulator <= -SCROLL_STEP) {
                                        client.sendPointerEvent(
                                            VncClient.BUTTON_SCROLL_UP,
                                            point.x.toInt(),
                                            point.y.toInt()
                                        )
                                        scrollAccumulator += SCROLL_STEP
                                        scrolled = true
                                    }
                                    while (scrollAccumulator >= SCROLL_STEP) {
                                        client.sendPointerEvent(
                                            VncClient.BUTTON_SCROLL_DOWN,
                                            point.x.toInt(),
                                            point.y.toInt()
                                        )
                                        scrollAccumulator -= SCROLL_STEP
                                        scrolled = true
                                    }
                                }
                                lastTwoFingerY = averageY
                                haveTwoFingerY = true
                            } else if (pressed.size == 1) {
                                val change = pressed.first()
                                if (maxPointers == 1) {
                                    if (trackpad) {
                                        val delta = change.position - change.previousPosition
                                        singleTravel += delta.getDistance()
                                        val next = Offset(
                                            (localCursor.x + delta.x * TRACKPAD_GAIN)
                                                .coerceIn(0f, (frameWidth - 1).toFloat()),
                                            (localCursor.y + delta.y * TRACKPAD_GAIN)
                                                .coerceIn(0f, (frameHeight - 1).toFloat())
                                        )
                                        localCursor = next
                                        cursor = next
                                        client.sendPointerEvent(
                                            0,
                                            next.x.toInt(),
                                            next.y.toInt()
                                        )
                                    } else {
                                        val guest =
                                            toGuest(change.position, viewSize, frameWidth, frameHeight)
                                        singleTravel += (guest - lastGuest).getDistance()
                                        lastGuest = guest
                                        client.sendPointerEvent(
                                            VncClient.BUTTON_LEFT,
                                            guest.x.toInt(),
                                            guest.y.toInt()
                                        )
                                        leftButtonDown = true
                                    }
                                }
                                change.consume()
                            }

                            if (pressed.isEmpty()) {
                                if (leftButtonDown) {
                                    client.sendPointerEvent(
                                        0,
                                        lastGuest.x.toInt(),
                                        lastGuest.y.toInt()
                                    )
                                }
                                val duration = System.currentTimeMillis() - startTime
                                if (maxPointers >= 2 && !scrolled && twoFingerTravel < 40f) {
                                    val point = if (trackpad) localCursor else lastGuest
                                    client.sendPointerEvent(
                                        VncClient.BUTTON_RIGHT,
                                        point.x.toInt(),
                                        point.y.toInt()
                                    )
                                    client.sendPointerEvent(0, point.x.toInt(), point.y.toInt())
                                } else if (trackpad && maxPointers == 1 && duration < 400L &&
                                    singleTravel < 24f
                                ) {
                                    client.sendPointerEvent(
                                        VncClient.BUTTON_LEFT,
                                        localCursor.x.toInt(),
                                        localCursor.y.toInt()
                                    )
                                    client.sendPointerEvent(
                                        0,
                                        localCursor.x.toInt(),
                                        localCursor.y.toInt()
                                    )
                                }
                                break
                            }
                        }
                    }
                }
        ) {
            val currentImage = image
            if (currentImage != null && frameWidth > 0 && frameHeight > 0) {
                val scale = min(size.width / frameWidth, size.height / frameHeight)
                val drawWidth = frameWidth * scale
                val drawHeight = frameHeight * scale
                val left = (size.width - drawWidth) / 2f
                val top = (size.height - drawHeight) / 2f
                drawImage(
                    image = currentImage,
                    dstOffset = IntOffset(left.toInt(), top.toInt()),
                    dstSize = IntSize(drawWidth.toInt(), drawHeight.toInt())
                )
                if (trackpad) {
                    drawCircle(
                        color = Color(0xCCFFD54F),
                        radius = 6f,
                        center = Offset(
                            left + (cursor.x + 0.5f) * scale,
                            top + (cursor.y + 0.5f) * scale
                        )
                    )
                }
            }
        }

        // Hidden text field that feeds the Android IME into the guest.
        BasicTextField(
            value = keyField,
            onValueChange = { updated ->
                if (updated.length > 1) {
                    updated.substring(1).forEach { client.sendCharacter(it) }
                } else if (updated.isEmpty()) {
                    client.tapKey(VncClient.KEY_BACKSPACE)
                }
                keyField = "x"
            },
            modifier = Modifier
                .size(1.dp)
                .alpha(0f)
                .focusRequester(focusRequester),
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Default),
            cursorBrush = SolidColor(Color.Transparent)
        )

        // Status line.
        Row(
            modifier = Modifier
                .align(Alignment.TopStart)
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                color = Color.White,
                fontSize = 13.sp
            )
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = if (frameWidth > 0) "$frameWidth x $frameHeight" else "",
                color = Color(0xFFB0BEC5),
                fontSize = 11.sp
            )
        }

        if (status != VncClient.Status.CONNECTED) {
            Card(modifier = Modifier.align(Alignment.Center).padding(24.dp)) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = when (status) {
                            VncClient.Status.CONNECTING -> "Connecting..."
                            VncClient.Status.ERROR -> "Display error"
                            VncClient.Status.DISCONNECTED -> "Disconnected"
                            else -> "Waiting for the engine"
                        },
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedButton(onClick = { client.connect() }) {
                        Text(if (status == VncClient.Status.ERROR) "Retry" else "Connect")
                    }
                }
            }
        }

        // Floating toolbar.
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (toolbarOpen) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        ToolButton("Keyboard") {
                            keyboardVisible = !keyboardVisible
                        }
                        ToolButton("Right Click") {
                            client.sendPointerEvent(
                                VncClient.BUTTON_RIGHT,
                                cursor.x.toInt(),
                                cursor.y.toInt()
                            )
                            client.sendPointerEvent(0, cursor.x.toInt(), cursor.y.toInt())
                        }
                        ToolButton("Win Key") { client.sendWindowsKey() }
                        ToolButton("Ctrl+Alt+Del") { client.sendCtrlAltDel() }
                        ToolButton(if (trackpad) "Trackpad" else "Touch") {
                            trackpad = !trackpad
                        }
                        ToolButton("External") { onOpenExternal() }
                        ToolButton("Close") { onClose() }
                        ToolButton("Hide") { toolbarOpen = false }
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = { toolbarOpen = true }) {
                        Text("Show Tools")
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolButton(label: String, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick) {
        Text(text = label, fontSize = 12.sp, maxLines = 1)
    }
}

/** Guest framebuffer coordinate for a screen touch, with letterbox removed. */
private fun toGuest(position: Offset, viewSize: IntSize, frameWidth: Int, frameHeight: Int): Offset {
    if (frameWidth <= 0 || frameHeight <= 0 || viewSize.width <= 0 || viewSize.height <= 0) {
        return Offset.Zero
    }
    val scale = min(
        viewSize.width.toFloat() / frameWidth,
        viewSize.height.toFloat() / frameHeight
    )
    if (scale <= 0f) return Offset.Zero
    val left = (viewSize.width - frameWidth * scale) / 2f
    val top = (viewSize.height - frameHeight * scale) / 2f
    val guestX = ((position.x - left) / scale).coerceIn(0f, (frameWidth - 1).toFloat())
    val guestY = ((position.y - top) / scale).coerceIn(0f, (frameHeight - 1).toFloat())
    return Offset(guestX, guestY)
}

private const val SCROLL_STEP = 40f
private const val TRACKPAD_GAIN = 1.8f

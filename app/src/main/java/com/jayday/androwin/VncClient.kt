package com.jayday.androwin

import android.graphics.Bitmap
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** One decoded frame. The sequence number changes even when the Bitmap object does not. */
data class VncFrame(val bitmap: Bitmap, val sequence: Long)

/**
 * Minimal RFB 3.8 client. No native code, no third-party library.
 *
 * Supported: Security type None (QEMU `-vnc`, `x11vnc -nopw`), Raw encoding,
 * DesktopSize pseudo-encoding, pointer and key events.
 *
 * Every network call runs on Dispatchers.IO. The UI only reads the state flows.
 */
class VncClient(
    private val port: Int,
    private val host: String = "127.0.0.1"
) {

    enum class Status { IDLE, CONNECTING, CONNECTED, DISCONNECTED, ERROR }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeLock = Any()

    private var socket: Socket? = null
    private var input: DataInputStream? = null
    private var output: DataOutputStream? = null
    private var sessionJob: Job? = null

    private var bitmap: Bitmap? = null
    private var rawBuffer: ByteArray = ByteArray(0)
    private var pixelBuffer: IntArray = IntArray(0)
    private var sequence = 0L
    private var forceFullUpdate = true

    @Volatile private var framebufferWidth = 0
    @Volatile private var framebufferHeight = 0

    private val _frame = MutableStateFlow<VncFrame?>(null)
    val frame: StateFlow<VncFrame?> = _frame.asStateFlow()

    private val _status = MutableStateFlow(Status.IDLE)
    val status: StateFlow<Status> = _status.asStateFlow()

    private val _message = MutableStateFlow("")
    val message: StateFlow<String> = _message.asStateFlow()

    private val _resolution = MutableStateFlow(0 to 0)
    val resolution: StateFlow<Pair<Int, Int>> = _resolution.asStateFlow()

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    fun connect() {
        if (sessionJob?.isActive == true) return
        _status.value = Status.CONNECTING
        _message.value = "Connecting to $host:$port ..."
        sessionJob = scope.launch {
            try {
                runSession()
            } catch (t: Throwable) {
                _status.value = Status.ERROR
                _message.value = friendlyError(t)
            } finally {
                closeSocket()
                if (_status.value != Status.ERROR) _status.value = Status.DISCONNECTED
            }
        }
    }

    fun disconnect() {
        sessionJob?.cancel()
        sessionJob = null
        closeSocket()
        _status.value = Status.DISCONNECTED
        _message.value = "Display closed"
        _frame.value = null
    }

    /** Call from onDispose. Frees the coroutine scope for good. */
    fun release() {
        disconnect()
        scope.cancel()
    }

    private fun closeSocket() {
        try {
            input?.close()
        } catch (_: Throwable) {
        }
        try {
            output?.close()
        } catch (_: Throwable) {
        }
        try {
            socket?.close()
        } catch (_: Throwable) {
        }
        input = null
        output = null
        socket = null
    }

    private fun friendlyError(t: Throwable): String = when (t) {
        is ConnectException -> "No VNC server on $host:$port. Start the engine first."
        is SocketTimeoutException -> "Timed out while waiting for $host:$port."
        is EOFException -> "The VNC server closed the connection."
        else -> t.message ?: t.javaClass.simpleName
    }

    // ------------------------------------------------------------------
    // Session
    // ------------------------------------------------------------------

    private fun runSession() {
        val newSocket = Socket()
        newSocket.tcpNoDelay = true
        newSocket.soTimeout = 20000
        newSocket.connect(InetSocketAddress(host, port), 8000)
        socket = newSocket

        val din = DataInputStream(newSocket.getInputStream().buffered())
        val dout = DataOutputStream(newSocket.getOutputStream().buffered())
        input = din
        output = dout

        handshake(din, dout)

        _status.value = Status.CONNECTED
        _message.value = "Connected, $framebufferWidth x $framebufferHeight"
        newSocket.soTimeout = 0

        requestLoop(din, dout)
    }

    private fun handshake(din: DataInputStream, dout: DataOutputStream) {
        val versionBytes = ByteArray(12)
        din.readFully(versionBytes)
        val banner = String(versionBytes, Charsets.US_ASCII).trim()
        if (!banner.startsWith("RFB ")) throw IOException("Not a VNC server: '$banner'")
        val minor = banner.substringAfter('.').toIntOrNull() ?: 8
        if (minor < 8) {
            throw IOException("Server speaks RFB 3.$minor. AndroWin needs RFB 3.8.")
        }

        dout.write("RFB 003.008\n".toByteArray(Charsets.US_ASCII))
        dout.flush()

        val securityCount = din.readUnsignedByte()
        if (securityCount == 0) {
            throw IOException("Server refused the connection: ${readReason(din)}")
        }
        val securityTypes = ByteArray(securityCount)
        din.readFully(securityTypes)
        if (securityTypes.none { (it.toInt() and 0xFF) == SECURITY_NONE }) {
            throw IOException("Server needs a password. Use QEMU -vnc 127.0.0.1:0 or x11vnc -nopw.")
        }

        dout.writeByte(SECURITY_NONE)
        dout.flush()

        val securityResult = din.readInt()
        if (securityResult != 0) {
            throw IOException("Security handshake failed: ${readReason(din)}")
        }

        // ClientInit: shared flag.
        dout.writeByte(1)
        dout.flush()

        // ServerInit.
        framebufferWidth = din.readUnsignedShort()
        framebufferHeight = din.readUnsignedShort()
        val pixelFormat = ByteArray(16)
        din.readFully(pixelFormat)
        readReason(din) // desktop name

        if (framebufferWidth <= 0 || framebufferHeight <= 0) {
            throw IOException("The server sent an empty framebuffer.")
        }
        _resolution.value = framebufferWidth to framebufferHeight
        createBitmap(framebufferWidth, framebufferHeight)

        sendSetPixelFormat(dout)
        sendSetEncodings(dout)
    }

    private fun requestLoop(din: DataInputStream, dout: DataOutputStream) {
        while (true) {
            val incremental = if (forceFullUpdate) 0 else 1
            forceFullUpdate = false
            sendUpdateRequest(dout, incremental)
            readServerMessage(din)
        }
    }

    // ------------------------------------------------------------------
    // Client to server messages
    // ------------------------------------------------------------------

    private fun sendSetPixelFormat(dout: DataOutputStream) {
        synchronized(writeLock) {
            dout.writeByte(0) // SetPixelFormat
            dout.writeByte(0)
            dout.writeByte(0)
            dout.writeByte(0)
            dout.writeByte(32) // bits per pixel
            dout.writeByte(24) // depth
            dout.writeByte(0)  // big endian flag
            dout.writeByte(1)  // true colour flag
            dout.writeShort(255) // red max
            dout.writeShort(255) // green max
            dout.writeShort(255) // blue max
            dout.writeByte(16) // red shift
            dout.writeByte(8)  // green shift
            dout.writeByte(0)  // blue shift
            dout.writeByte(0)
            dout.writeByte(0)
            dout.writeByte(0)
            dout.flush()
        }
    }

    private fun sendSetEncodings(dout: DataOutputStream) {
        synchronized(writeLock) {
            dout.writeByte(2) // SetEncodings
            dout.writeByte(0)
            dout.writeShort(2)
            dout.writeInt(ENCODING_RAW)
            dout.writeInt(ENCODING_DESKTOP_SIZE)
            dout.flush()
        }
    }

    private fun sendUpdateRequest(dout: DataOutputStream, incremental: Int) {
        synchronized(writeLock) {
            dout.writeByte(3) // FramebufferUpdateRequest
            dout.writeByte(incremental)
            dout.writeShort(0)
            dout.writeShort(0)
            dout.writeShort(framebufferWidth)
            dout.writeShort(framebufferHeight)
            dout.flush()
        }
    }

    /** RFB message type 5. */
    fun sendPointerEvent(buttonMask: Int, x: Int, y: Int) {
        val dout = output ?: return
        if (framebufferWidth <= 0 || framebufferHeight <= 0) return
        val px = x.coerceIn(0, framebufferWidth - 1)
        val py = y.coerceIn(0, framebufferHeight - 1)
        try {
            synchronized(writeLock) {
                dout.writeByte(5)
                dout.writeByte(buttonMask and 0xFF)
                dout.writeShort(px)
                dout.writeShort(py)
                dout.flush()
            }
        } catch (_: Throwable) {
        }
    }

    /** RFB message type 4. */
    fun sendKeyEvent(down: Boolean, keySym: Int) {
        val dout = output ?: return
        try {
            synchronized(writeLock) {
                dout.writeByte(4)
                dout.writeByte(if (down) 1 else 0)
                dout.writeShort(0)
                dout.writeInt(keySym)
                dout.flush()
            }
        } catch (_: Throwable) {
        }
    }

    fun tapKey(keySym: Int) {
        sendKeyEvent(true, keySym)
        sendKeyEvent(false, keySym)
    }

    fun sendCtrlAltDel() {
        scope.launch {
            val keys = listOf(KEY_CONTROL_L, KEY_ALT_L, KEY_DELETE)
            for (key in keys) {
                sendKeyEvent(true, key)
                delay(45L)
            }
            for (key in keys.reversed()) {
                sendKeyEvent(false, key)
                delay(45L)
            }
        }
    }

    fun sendWindowsKey() {
        scope.launch {
            sendKeyEvent(true, KEY_SUPER_L)
            delay(60L)
            sendKeyEvent(false, KEY_SUPER_L)
        }
    }

    /** Maps one typed character to the matching X11 KeySym. */
    fun sendCharacter(character: Char) {
        when {
            character == '\n' -> tapKey(KEY_RETURN)
            character == '\b' -> tapKey(KEY_BACKSPACE)
            character == '\t' -> tapKey(KEY_TAB)
            character.code < 0x20 -> Unit
            character.isUpperCase() -> {
                sendKeyEvent(true, KEY_SHIFT_L)
                sendKeyEvent(true, character.lowercaseChar().code)
                sendKeyEvent(false, character.lowercaseChar().code)
                sendKeyEvent(false, KEY_SHIFT_L)
            }
            else -> tapKey(character.code)
        }
    }

    // ------------------------------------------------------------------
    // Server to client messages
    // ------------------------------------------------------------------

    private fun readServerMessage(din: DataInputStream) {
        val messageType = din.readUnsignedByte()
        when (messageType) {
            0 -> readFramebufferUpdate(din)
            1 -> Unit // SetColourMapEntries: not used in true colour
            2 -> Unit // Bell
            3 -> readServerCutText(din)
            else -> throw IOException("Unexpected server message type $messageType")
        }
    }

    private fun readFramebufferUpdate(din: DataInputStream) {
        din.readUnsignedByte() // padding
        val rectangleCount = din.readUnsignedShort()
        for (index in 0 until rectangleCount) {
            val x = din.readUnsignedShort()
            val y = din.readUnsignedShort()
            val width = din.readUnsignedShort()
            val height = din.readUnsignedShort()
            val encoding = din.readInt()
            when (encoding) {
                ENCODING_RAW -> readRawRectangle(din, x, y, width, height)
                ENCODING_DESKTOP_SIZE -> resize(width, height)
                else -> throw IOException("Server used unsupported encoding $encoding")
            }
        }
    }

    private fun readRawRectangle(din: DataInputStream, x: Int, y: Int, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val needed = width * height * 4
        if (rawBuffer.size < needed) rawBuffer = ByteArray(needed)
        if (pixelBuffer.size < width * height) pixelBuffer = IntArray(width * height)
        din.readFully(rawBuffer, 0, needed)

        var byteIndex = 0
        val pixelCount = width * height
        for (pixel in 0 until pixelCount) {
            val blue = rawBuffer[byteIndex].toInt() and 0xFF
            val green = rawBuffer[byteIndex + 1].toInt() and 0xFF
            val red = rawBuffer[byteIndex + 2].toInt() and 0xFF
            pixelBuffer[pixel] = (0xFF shl 24) or (red shl 16) or (green shl 8) or blue
            byteIndex += 4
        }

        val target = bitmap ?: return
        val clipWidth = minOf(width, target.width - x)
        val clipHeight = minOf(height, target.height - y)
        if (clipWidth <= 0 || clipHeight <= 0) return

        try {
            synchronized(target) {
                if (clipWidth == width) {
                    target.setPixels(pixelBuffer, 0, width, x, y, clipWidth, clipHeight)
                } else {
                    for (row in 0 until clipHeight) {
                        target.setPixels(pixelBuffer, row * width, width, x, y + row, clipWidth, 1)
                    }
                }
            }
        } catch (_: Throwable) {
            return
        }

        sequence += 1
        _frame.value = VncFrame(target, sequence)
    }

    private fun readServerCutText(din: DataInputStream) {
        din.readUnsignedByte()
        din.readUnsignedByte()
        din.readUnsignedByte()
        val length = din.readInt()
        if (length > 0) {
            val skip = ByteArray(minOf(length, 1 shl 16))
            var remaining = length
            while (remaining > 0) {
                val chunk = minOf(remaining, skip.size)
                din.readFully(skip, 0, chunk)
                remaining -= chunk
            }
        }
    }

    private fun resize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        framebufferWidth = width
        framebufferHeight = height
        _resolution.value = width to height
        createBitmap(width, height)
        forceFullUpdate = true
        _message.value = "Desktop resized to $width x $height"
    }

    private fun createBitmap(width: Int, height: Int) {
        val fresh = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        fresh.eraseColor(android.graphics.Color.BLACK)
        bitmap = fresh
        sequence += 1
        _frame.value = VncFrame(fresh, sequence)
    }

    private fun readReason(din: DataInputStream): String {
        val length = din.readInt()
        if (length <= 0) return ""
        val bytes = ByteArray(minOf(length, 4096))
        din.readFully(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    companion object {
        private const val SECURITY_NONE = 1
        private const val ENCODING_RAW = 0
        private const val ENCODING_DESKTOP_SIZE = -223

        // RFB button masks.
        const val BUTTON_LEFT = 1
        const val BUTTON_RIGHT = 4
        const val BUTTON_SCROLL_UP = 8
        const val BUTTON_SCROLL_DOWN = 16

        // X11 KeySyms.
        const val KEY_BACKSPACE = 0xFF08
        const val KEY_TAB = 0xFF09
        const val KEY_RETURN = 0xFF0D
        const val KEY_ESCAPE = 0xFF1B
        const val KEY_SHIFT_L = 0xFFE1
        const val KEY_CONTROL_L = 0xFFE3
        const val KEY_ALT_L = 0xFFE9
        const val KEY_SUPER_L = 0xFFEB
        const val KEY_DELETE = 0xFFFF
    }
}

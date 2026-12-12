package com.jayday.androwin

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import java.io.File
import java.nio.file.Files
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** GPU driver choices for the Wine engine. */
enum class GpuDriver(val label: String) {
    AUTO("Auto (Recommended)"),
    TURNIP("Turnip"),
    VORTEK_SYSTEM("Vortek"),
    VIRGL_ANGLE("VirGL/ANGLE")
}

/** Graphics translation layer for the game. */
enum class GraphicsApi(val label: String) {
    AUTO("Auto (Recommended)"),
    DXVK("DXVK"),
    VKD3D("VKD3D"),
    RETRO_DDRAW("Retro DDRAW"),
    WINED3D("WineD3D")
}

/** Box64 dynarec safety level. */
enum class Box64Preset(val label: String) {
    AUTO("Auto (Recommended)"),
    PERFORMANCE("Performance"),
    BALANCED("Balanced"),
    STRICT("Strict")
}

/** Shared state between the Wine engine and the UI. */
object WineBridge {
    const val VNC_URL = "vnc://127.0.0.1:5901"
    const val VNC_HOST = "127.0.0.1:5901"

    val running = MutableStateFlow(false)
    val status = MutableStateFlow("Wine engine idle")
    val logs = MutableStateFlow<List<String>>(emptyList())
    val gpuDriver = MutableStateFlow(GpuDriver.AUTO)
    val graphicsApi = MutableStateFlow(GraphicsApi.AUTO)
    val box64Preset = MutableStateFlow(Box64Preset.AUTO)
    val gameExe = MutableStateFlow("")
}

/**
 * Game engine 2: Wine on arm64 through Box64, inside PRoot.
 *
 * Layout:
 *   workDir/Games/            imported .exe files
 *   workDir/wine_prefix/      WINEPREFIX (drive_c, dosdevices)
 *   workDir/wine_prefix/dosdevices/z:  -> workDir/SharedStorage (symlink)
 *
 * Display: Xvfb on :1, x11vnc on 127.0.0.1:5901. Both are optional; without them
 * the game still starts if the phone offers a VNC-capable display.
 */
class WineGameService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val logBuffer = ArrayDeque<String>(MAX_LOG_LINES)
    private val logLock = Any()

    private var wakeLock: PowerManager.WakeLock? = null
    private var gameProcess: Process? = null
    private var xvfbProcess: Process? = null
    private var vncProcess: Process? = null
    private var readerJob: Job? = null
    private var pumpJob: Job? = null

    private lateinit var workDir: File
    private lateinit var gamesDir: File
    private lateinit var sharedDir: File
    private lateinit var prefixDir: File

    private var requestedExe: String = ""
    private var hardwareProfile: HardwareProfile? = null
    private var thermalJob: Job? = null
    private var lastThermalStatus: Int = -1

    /** Android calls this before it kills the app for memory. */
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    private val trimCallback = object : ComponentCallbacks2 {
        override fun onConfigurationChanged(newConfig: Configuration) {
        }

        override fun onLowMemory() {
            onMemoryPressure("onLowMemory")
        }

        override fun onTrimMemory(level: Int) {
            if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
                onMemoryPressure("TRIM_MEMORY_RUNNING_CRITICAL")
            } else if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
                appendLog("[wine] Android reports low memory. Close other apps.")
                WineBridge.status.value = "Low phone memory. Close other apps."
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()

        workDir = AndroWinPaths.workDir(this)
        gamesDir = File(workDir, "Games").apply { mkdirs() }
        sharedDir = AndroWinPaths.sharedDir(this)
        prefixDir = File(workDir, "wine_prefix").apply { mkdirs() }

        WineBridge.status.value = "Wine engine ready"
        appendLog("[wine] Engine ready.")
        appendLog("[wine] Prefix: ${prefixDir.absolutePath}")
        registerComponentCallbacks(trimCallback)
        startLogPump()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            serviceScope.launch {
                shutdownGame()
                stopForegroundCompat()
                stopSelf()
            }
            return START_NOT_STICKY
        }

        if (!EngineLock.tryAcquire(ENGINE_NAME)) {
            appendLog("[wine] Start ignored: ${EngineLock.label()} is already running.")
            WineBridge.status.value = "Blocked: ${EngineLock.label()} is running"
            return START_NOT_STICKY
        }

        requestedExe = intent?.getStringExtra(EXTRA_EXE) ?: WineBridge.gameExe.value
        WineBridge.running.value = true
        WineBridge.status.value = "Starting Wine..."
        startForegroundCompat()
        acquireWakeLock()

        serviceScope.launch {
            try {
                runGame()
            } catch (t: Throwable) {
                appendLog("[wine] FATAL: ${t.message}")
                WineBridge.status.value = "Stopped: ${t.message}"
            } finally {
                cleanupAfterExit()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        try {
            unregisterComponentCallbacks(trimCallback)
        } catch (_: Throwable) {
        }
        thermalJob?.cancel()
        thermalJob = null
        gameProcess?.let { if (it.isAlive) it.destroy() }
        gameProcess = null
        stopAuxiliary()
        readerJob?.cancel()
        pumpJob?.cancel()
        serviceScope.cancel()
        releaseWakeLock()
        EngineLock.release(ENGINE_NAME)
        WineBridge.running.value = false
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Game start
    // ------------------------------------------------------------------

    private suspend fun runGame() = withContext(Dispatchers.IO) {
        val nativeLibDir = applicationInfo.nativeLibraryDir
            ?: throw IllegalStateException("applicationInfo.nativeLibraryDir is not available.")

        val exePath = requestedExe.ifBlank { WineBridge.gameExe.value }
        if (exePath.isBlank() || !File(exePath).isFile) {
            throw IllegalStateException("No game file. Import an .exe in the Turbo Games tab.")
        }

        val hardware = DeviceCompatibilityProfiler.detect(this@WineGameService)
        hardwareProfile = hardware
        val thermal = DeviceCompatibilityProfiler.thermalStatus(this@WineGameService)
        appendLog("[wine] Hardware: ${hardware.summary()}")
        if (thermal >= DeviceCompatibilityProfiler.THERMAL_SEVERE) {
            appendLog(
                "[wine] Thermal status ${DeviceCompatibilityProfiler.thermalLabel(thermal)}: " +
                    "Box64 is capped to ${hardware.box64MaxCpu.coerceAtMost(2)} CPUs."
            )
        }

        ensurePrefix()
        appendLog("[wine] Game: $exePath")
        appendLog("[wine] GPU driver: ${WineBridge.gpuDriver.value.label}, API: ${WineBridge.graphicsApi.value.label}, Box64: ${WineBridge.box64Preset.value.label}")

        startDisplay(nativeLibDir, hardware)

        val rootfs = File(workDir, "rootfs")
        val proot = findExecutableOrNull("proot", nativeLibDir)
        val wineInRootfs = File(rootfs, "usr/bin/wine")
        val box64 = findExecutableOrNull("box64", nativeLibDir)
        val wineDirect = findExecutableOrNull("wine", nativeLibDir)

        val command = ArrayList<String>()
        if (proot != null && wineInRootfs.isFile) {
            command.add(proot.absolutePath)
            command.add("--link2symlink")
            command.add("-0")
            command.add("-r")
            command.add(rootfs.absolutePath)
            command.add("-b")
            command.add("/dev")
            command.add("-b")
            command.add("/proc")
            command.add("-b")
            command.add("/sys")
            command.add("-b")
            command.add("${sharedDir.absolutePath}:/root/SharedStorage")
            command.add("-w")
            command.add("/root")
            if (box64 != null) command.add(box64.absolutePath)
            command.add("/usr/bin/wine")
            appendLog("[wine] Launcher: PRoot rootfs at ${rootfs.absolutePath}")
        } else if (wineDirect != null) {
            if (box64 != null) command.add(box64.absolutePath)
            command.add(wineDirect.absolutePath)
            appendLog("[wine] Launcher: Wine directly from nativeLibraryDir (no rootfs staged).")
        } else {
            throw IllegalStateException("Wine was not found. Stage libwine.so, libbox64.so and libproot.so.")
        }
        command.add(exePath)

        appendLog("[wine] ${command.joinToString(" ")}")

        val builder = ProcessBuilder(command)
        builder.directory(prefixDir)
        builder.redirectErrorStream(true)
        applyWineEnvironment(builder.environment(), nativeLibDir)

        val process = builder.start()
        gameProcess = process
        WineBridge.status.value = "Game running (${WineBridge.box64Preset.value.label})"
        updateNotification("Windows game is running")
        appendLog("[wine] Process started.")
        startThermalWatch()

        readerJob = serviceScope.launch { pumpProcessOutput(process) }
        val exitCode = process.waitFor()
        appendLog("[wine] Game exited with code $exitCode")
    }

    /** WINEPREFIX skeleton and the z: link to Android's shared folder. */
    private fun ensurePrefix() {
        File(prefixDir, "drive_c").mkdirs()
        File(prefixDir, "drive_c/windows").mkdirs()
        val dosdevices = File(prefixDir, "dosdevices").apply { mkdirs() }

        val zLink = File(dosdevices, "z:")
        if (!zLink.exists()) {
            try {
                Files.createSymbolicLink(zLink.toPath(), sharedDir.toPath())
                appendLog("[wine] dosdevices/z: -> ${sharedDir.absolutePath}")
            } catch (t: Throwable) {
                appendLog("[wine] Cannot link z: (${t.message}). The shared folder stays Android-only.")
            }
        }
        try {
            val cLink = File(dosdevices, "c:")
            if (!cLink.exists()) {
                Files.createSymbolicLink(cLink.toPath(), File(prefixDir, "drive_c").toPath())
            }
        } catch (_: Throwable) {
        }
    }

    private fun startDisplay(nativeLibDir: String, hardware: HardwareProfile) {
        val xvfb = findExecutableOrNull("Xvfb", nativeLibDir)
        if (xvfb == null) {
            appendLog("[wine] Xvfb not bundled. DISPLAY=:1 is used as-is.")
            return
        }
        try {
            val builder = ProcessBuilder(
                xvfb.absolutePath, ":1",
                "-screen", "0", "${hardware.displayWidth}x${hardware.displayHeight}x24",
                "-nolisten", "tcp"
            )
            builder.redirectErrorStream(true)
            builder.environment()["LD_LIBRARY_PATH"] = nativeLibDir
            xvfbProcess = builder.start()
            appendLog("[wine] Xvfb started on :1 (${hardware.display})")
            Thread.sleep(700L)
        } catch (t: Throwable) {
            appendLog("[wine] Xvfb failed: ${t.message}")
            return
        }

        val vnc = findExecutableOrNull("x11vnc", nativeLibDir)
        if (vnc == null) {
            appendLog("[wine] x11vnc not bundled. Screen is not streamed.")
            return
        }
        try {
            val builder = ProcessBuilder(
                vnc.absolutePath,
                "-display", ":1",
                "-rfbport", "5901",
                "-forever",
                "-shared",
                "-nopw",
                "-quiet"
            )
            builder.redirectErrorStream(true)
            builder.environment()["LD_LIBRARY_PATH"] = nativeLibDir
            vncProcess = builder.start()
            appendLog("[wine] x11vnc on 127.0.0.1:5901")
        } catch (t: Throwable) {
            appendLog("[wine] x11vnc failed: ${t.message}")
        }
    }

    /** Vulkan ICD for Turnip. Prefers assets/, then a bundled copy next to the libs. */
    private fun icdPath(nativeLibDir: String): String {
        val target = File(workDir, "icd/turnip_icd.aarch64.json")
        if (target.isFile && target.length() > 0L) return target.absolutePath
        target.parentFile?.mkdirs()
        try {
            assets.open("turnip_icd.aarch64.json").use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            if (target.isFile && target.length() > 0L) {
                appendLog("[wine] Turnip ICD: ${'$'}{target.absolutePath}")
                return target.absolutePath
            }
        } catch (_: Throwable) {
        }
        val bundled = File(nativeLibDir, "libturnip_icd.aarch64.json.so")
        if (bundled.isFile) return bundled.absolutePath
        return File(nativeLibDir, "turnip_icd.aarch64.json").absolutePath
    }

    /** GPU, graphics API and Box64 settings, translated to the matching env vars. */
    private fun applyWineEnvironment(env: MutableMap<String, String>, nativeLibDir: String) {
        env["LD_LIBRARY_PATH"] = nativeLibDir
        env["BOX64_LD_LIBRARY_PATH"] = nativeLibDir
        env["BOX86_LD_LIBRARY_PATH"] = nativeLibDir
        env["DISPLAY"] = ":1"
        env["WINEPREFIX"] = prefixDir.absolutePath
        env["WINEDEBUG"] = "-all"
        env["WINEESYNC"] = "1"
        env["WINEFSYNC"] = "1"
        env["WINEARCH"] = "win64"
        env["PROOT_NO_SECCOMP"] = "1"
        env["LD_PRELOAD"] = ""
        env["MESA_NO_ERROR"] = "1"
        env["DXVK_ASYNC"] = "1"

        val hardware = hardwareProfile ?: DeviceCompatibilityProfiler.detect(this)
        hardwareProfile = hardware
        val thermal = DeviceCompatibilityProfiler.thermalStatus(this)

        env["MESA_GL_VERSION_OVERRIDE"] = hardware.mesaGlVersion
        env["MESA_GLSL_VERSION_OVERRIDE"] = hardware.mesaGlslVersion
        if (hardware.shaderCache) {
            env["DXVK_STATE_CACHE_PATH"] =
                File(workDir, "dxvk_cache").apply { mkdirs() }.absolutePath
            env["DXVK_STATE_CACHE"] = "1"
        } else {
            env.remove("DXVK_STATE_CACHE_PATH")
            env["DXVK_STATE_CACHE"] = "0"
            appendLog("[wine] Shader pre-caching off for this GPU and RAM tier.")
        }

        val driver = if (WineBridge.gpuDriver.value == GpuDriver.AUTO) {
            hardware.wineDriver()
        } else {
            WineBridge.gpuDriver.value
        }
        val api = if (WineBridge.graphicsApi.value == GraphicsApi.AUTO) {
            hardware.wineApi()
        } else {
            WineBridge.graphicsApi.value
        }
        val preset = if (WineBridge.box64Preset.value == Box64Preset.AUTO) {
            Box64Preset.BALANCED
        } else {
            WineBridge.box64Preset.value
        }

        when (driver) {
            GpuDriver.TURNIP -> {
                env["VK_ICD_FILENAMES"] = icdPath(nativeLibDir)
                env["GALLIUM_DRIVER"] = "zink"
                env["MESA_LOADER_DRIVER_OVERRIDE"] = "zink"
                env.remove("VORTEK_SYSTEM")
            }
            GpuDriver.VORTEK_SYSTEM -> {
                // Mali and Xclipse: the Qualcomm Turnip ICD must never load.
                env.remove("VK_ICD_FILENAMES")
                env["GALLIUM_DRIVER"] = "zink"
                env["VORTEK_SYSTEM"] = "1"
                env["MESA_VK_WSI_PRESENT_MODE"] = "immediate"
            }
            GpuDriver.VIRGL_ANGLE -> {
                env.remove("VK_ICD_FILENAMES")
                env["GALLIUM_DRIVER"] = "virpipe"
                env["ANGLE_DEFAULT_PLATFORM"] = "vulkan"
                env["EGL_PLATFORM"] = "surfaceless"
            }
            GpuDriver.AUTO -> Unit // resolved above
        }
        appendLog(
            "[wine] Driver: ${driver.label} for ${hardware.gpuFamily.label}, " +
                "API: ${api.label}, Box64: ${preset.label}, GL ${hardware.mesaGlVersion}"
        )

        env["WINEDLLOVERRIDES"] = when (api) {
            GraphicsApi.DXVK -> "d3d9,d3d10core,d3d11,dxgi=n,b"
            GraphicsApi.VKD3D -> "d3d9,d3d10core,d3d11,d3d12,dxgi=n,b"
            GraphicsApi.RETRO_DDRAW -> "ddraw,ddrawex=n,b"
            GraphicsApi.WINED3D, GraphicsApi.AUTO -> ""
        }

        env["BOX64_DYNAREC"] = "1"
        env["BOX64_NOBANNER"] = "1"
        env["BOX64_MMAP32"] = "1"
        env["BOX86_NOBANNER"] = "1"
        when (preset) {
            Box64Preset.PERFORMANCE -> {
                env["BOX64_DYNAREC_BIGBLOCK"] = "3"
                env["BOX64_DYNAREC_SAFEFLAGS"] = "0"
                env["BOX64_DYNAREC_STRONGMEM"] = "0"
                env["BOX64_DYNAREC_CALLRET"] = "1"
                env["BOX64_DYNAREC_FASTNAN"] = "1"
            }
            Box64Preset.BALANCED, Box64Preset.AUTO -> {
                env["BOX64_DYNAREC_BIGBLOCK"] = "2"
                env["BOX64_DYNAREC_SAFEFLAGS"] = "1"
                env["BOX64_DYNAREC_STRONGMEM"] = "1"
                env["BOX64_DYNAREC_CALLRET"] = "1"
                env["BOX64_DYNAREC_FASTNAN"] = "0"
            }
            Box64Preset.STRICT -> {
                env["BOX64_DYNAREC_BIGBLOCK"] = "0"
                env["BOX64_DYNAREC_SAFEFLAGS"] = "2"
                env["BOX64_DYNAREC_STRONGMEM"] = "2"
                env["BOX64_DYNAREC_CALLRET"] = "0"
                env["BOX64_DYNAREC_FASTNAN"] = "0"
            }
        }

        // The RAM tier and the thermal status win over the preset.
        hardware.box64Environment(preset, thermal).forEach { (key, value) ->
            env[key] = value
        }
    }

    /** TRIM_MEMORY_RUNNING_CRITICAL: warn before Android kills the game. */
    private fun onMemoryPressure(reason: String) {
        if (gameProcess?.isAlive != true) {
            appendLog("[wine] $reason, but no game is running.")
            return
        }
        appendLog("[wine] $reason: Android is short of memory. Close other apps now.")
        WineBridge.status.value = "Low memory: close other apps or the game will be killed"
        onThermal(true)
    }

    /** Polls the thermal status. On a hot phone Box64 is capped on the next start. */
    private fun startThermalWatch() {
        thermalJob?.cancel()
        lastThermalStatus = -1
        thermalJob = serviceScope.launch {
            while (isActive) {
                delay(20_000L)
                if (gameProcess?.isAlive != true) return@launch
                val status = DeviceCompatibilityProfiler.thermalStatus(this@WineGameService)
                if (status != lastThermalStatus) {
                    lastThermalStatus = status
                    val label = DeviceCompatibilityProfiler.thermalLabel(status)
                    appendLog("[wine] Thermal status: $label")
                    if (status >= DeviceCompatibilityProfiler.THERMAL_SEVERE) {
                        appendLog(
                            "[wine] Phone is hot ($label). Cap Box64 to two CPUs on the next start; " +
                                "the running game keeps its threads."
                        )
                        WineBridge.status.value = "Hot phone ($label): lower the graphics settings"
                    }
                }
            }
        }
    }

    /** Logs the current thermal and battery-saver state once. */
    private fun onThermal(force: Boolean) {
        if (!force && lastThermalStatus >= 0) return
        val status = DeviceCompatibilityProfiler.thermalStatus(this)
        lastThermalStatus = status
        val saving = DeviceCompatibilityProfiler.isPowerSave(this)
        appendLog(
            "[wine] Thermal: ${DeviceCompatibilityProfiler.thermalLabel(status)}, " +
                "battery saver: ${if (saving) "on" else "off"}"
        )
    }

    // ------------------------------------------------------------------
    // Stop
    // ------------------------------------------------------------------

    private suspend fun shutdownGame() = withContext(Dispatchers.IO) {
        val process = gameProcess
        if (process == null) {
            appendLog("[wine] No game process to stop.")
            return@withContext
        }
        WineBridge.status.value = "Closing the game..."
        process.destroy()
        if (!process.waitFor(8, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            appendLog("[wine] Game process killed.")
        }
        stopAuxiliary()
    }

    private fun stopAuxiliary() {
        vncProcess?.let { p ->
            if (p.isAlive) p.destroy()
        }
        vncProcess = null
        xvfbProcess?.let { p ->
            if (p.isAlive) p.destroy()
        }
        xvfbProcess = null
    }

    private fun cleanupAfterExit() {
        gameProcess = null
        stopAuxiliary()
        readerJob?.cancel()
        readerJob = null
        EngineLock.release(ENGINE_NAME)
        WineBridge.running.value = false
        WineBridge.status.value = "Stopped"
        releaseWakeLock()
        updateNotification("Wine engine stopped")
        stopForegroundCompat()
        stopSelf()
    }

    // ------------------------------------------------------------------
    // Logs
    // ------------------------------------------------------------------

    private fun appendLog(line: String) {
        val clean = line.trimEnd()
        synchronized(logLock) {
            while (logBuffer.size >= MAX_LOG_LINES) logBuffer.removeFirst()
            logBuffer.addLast(clean)
        }
    }

    private fun startLogPump() {
        pumpJob = serviceScope.launch {
            while (isActive) {
                delay(500L)
                WineBridge.logs.value = synchronized(logLock) { logBuffer.toList() }
            }
        }
    }

    private suspend fun pumpProcessOutput(process: Process) = withContext(Dispatchers.IO) {
        try {
            process.inputStream.bufferedReader().use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    appendLog("[game] $line")
                    line = reader.readLine()
                }
            }
        } catch (t: Throwable) {
            appendLog("[wine] Log reader stopped: ${t.message}")
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun findExecutableOrNull(name: String, nativeLibDir: String): File? {
        val names = listOf("lib$name.so", name)
        val dirs = listOf(File(nativeLibDir), File(filesDir, "qemu"), File(workDir, "wine"))
        for (dir in dirs) {
            for (candidate in names) {
                val file = File(dir, candidate)
                if (file.isFile) {
                    file.setExecutable(true)
                    return file
                }
            }
        }
        return null
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Wine Game Engine",
                NotificationManager.IMPORTANCE_LOW
            )
            channel.description = "Keeps the local Wine game session alive."
            channel.setShowBadge(false)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val launch = Intent(this, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            this,
            1,
            launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("AndroWin Turbo Games")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(pending)
            .build()
    }

    private fun startForegroundCompat() {
        val notification = buildNotification("Preparing Wine...")
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
    }

    private fun updateNotification(text: String) {
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIFICATION_ID, buildNotification(text))
        } catch (_: Throwable) {
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val manager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AndroWin::WineWakeLock").apply {
            setReferenceCounted(false)
            acquire()
        }
        appendLog("[wine] PARTIAL_WAKE_LOCK acquired.")
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {
        }
        wakeLock = null
    }

    companion object {
        const val ACTION_START = "com.jayday.androwin.action.START_WINE"
        const val ACTION_STOP = "com.jayday.androwin.action.STOP_WINE"
        const val EXTRA_EXE = "extra_exe"

        private const val ENGINE_NAME = "wine"
        private const val CHANNEL_ID = "androwin_wine"
        private const val NOTIFICATION_ID = 4102
        private const val MAX_LOG_LINES = 60
    }
}

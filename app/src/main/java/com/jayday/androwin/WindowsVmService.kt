package com.jayday.androwin

import android.app.ActivityManager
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
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.StatFs
import java.io.File
import java.io.RandomAccessFile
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
import org.json.JSONArray

/** Hardware class that decides the VM size. */
enum class DeviceTier(val label: String) {
    ULTRA_LOW("Ultra Low"),
    LOW_END("Low-End"),
    MID_RANGE("Mid-Range"),
    FLAGSHIP("Flagship")
}

/** Everything the engine derives from the phone at start time. */
data class VmProfile(
    val tier: DeviceTier,
    val totalRamMb: Int,
    val vmRamMb: Int,
    val cores: Int,
    val tbSizeMb: Int,
    val diskCache: String,
    val adreno: Boolean,
    val gpuProfile: String,
    val gpuFamily: GpuFamily = GpuFamily.UNISOC_POWERVR_GENERIC,
    val ramTier: RamTier = RamTier.MID,
    val displayWidth: Int = 1280,
    val displayHeight: Int = 720,
    val mesaGlVersion: String = "3.3",
    val mesaGlslVersion: String = "330",
    val auto: Boolean = true,
    val thermalLabel: String = "Normal"
) {
    val display: String
        get() = "${displayWidth}x$displayHeight"
}

/** One Windows application shown in the app grid. */
data class WinAppEntry(val name: String, val exe: String)

/** Tiny HTTP client for the in-guest PowerShell agent on :7148. */
object GuestAgent {

    fun httpGet(url: String, timeoutMs: Int = 2000): String? {
        var conn: java.net.HttpURLConnection? = null
        return try {
            val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            conn = c
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            c.requestMethod = "GET"
            if (c.responseCode != 200) {
                null
            } else {
                c.inputStream.bufferedReader().use { it.readText() }
            }
        } catch (t: Throwable) {
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    fun isOnline(): Boolean =
        httpGet("${VmBridge.AGENT_URL}/health", 1200)?.contains("\"ok\"") == true

    fun fetchApps(): List<WinAppEntry> {
        val raw = httpGet("${VmBridge.AGENT_URL}/apps", 2500) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<WinAppEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("name", "").trim()
                val exe = o.optString("exe", "").trim()
                if (name.isNotEmpty() && exe.isNotEmpty()) out.add(WinAppEntry(name, exe))
            }
            out
        } catch (t: Throwable) {
            emptyList()
        }
    }
}

/** Shared state between the service and the Compose UI. */
object VmBridge {
    const val VNC_URL = "vnc://127.0.0.1:5900"
    const val VNC_HOST = "127.0.0.1:5900"
    const val RDP_HOST = "127.0.0.1:3389"
    const val AGENT_URL = "http://127.0.0.1:7148"

    val running = MutableStateFlow(false)
    val status = MutableStateFlow("Engine idle")
    val gpuMode = MutableStateFlow(false)
    val profile = MutableStateFlow<VmProfile?>(null)
    val logs = MutableStateFlow<List<String>>(emptyList())
    val guestAgentOnline = MutableStateFlow(false)

    /** True = DeviceCompatibilityProfiler picks every setting. */
    val autoProfile = MutableStateFlow(true)

    /** Manual overrides, used only when [autoProfile] is false. */
    val manualRamTier = MutableStateFlow<RamTier?>(null)
    val manualGpuFamily = MutableStateFlow<GpuFamily?>(null)
}

/** All file locations used by the app. */
object AndroWinPaths {

    fun base(context: Context): File {
        val external = context.getExternalFilesDir(null)
        val root = external ?: context.filesDir
        val dir = File(root, "AndroWin")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun workDir(context: Context): File = base(context)

    fun isoDir(context: Context): File = File(base(context), "iso").ensureDir()

    fun sharedDir(context: Context): File = File(base(context), "SharedStorage").ensureDir()

    fun oemDir(context: Context): File = File(base(context), "unattend_oem").ensureDir()

    fun windowsIso(context: Context): File? {
        val dir = isoDir(context)
        val preferred = File(dir, "windows11_arm64.iso")
        if (preferred.isFile && preferred.length() > 0L) return preferred
        return dir.listFiles()
            ?.filter { it.isFile && it.length() > 0L }
            ?.filter { it.name.lowercase().endsWith(".iso") }
            ?.filter { !it.name.lowercase().contains("virtio") }
            ?.sortedByDescending { it.length() }
            ?.firstOrNull()
    }

    fun virtioIso(context: Context): File? {
        val dir = isoDir(context)
        val preferred = File(dir, "virtio-win.iso")
        if (preferred.isFile && preferred.length() > 0L) return preferred
        return dir.listFiles()?.firstOrNull {
            it.isFile && it.length() > 0L &&
                it.name.lowercase().startsWith("virtio") &&
                it.name.lowercase().endsWith(".iso")
        }
    }

    fun freeBytes(dir: File): Long = try {
        StatFs(dir.absolutePath).availableBytes
    } catch (t: Throwable) {
        0L
    }

    private fun File.ensureDir(): File {
        if (!exists()) mkdirs()
        return this
    }
}

/**
 * Foreground service that owns the QEMU process.
 *
 * Design rules:
 *  - One start at a time, guarded by an AtomicBoolean.
 *  - PARTIAL_WAKE_LOCK for the whole run.
 *  - QEMU binaries come from applicationInfo.nativeLibraryDir (extractNativeLibs).
 *  - ACPI shutdown through the QMP unix socket, then a hard kill after 12 s.
 */
class WindowsVmService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val logBuffer = ArrayDeque<String>(MAX_LOG_LINES)
    private val logLock = Any()

    private var wakeLock: PowerManager.WakeLock? = null
    private var qemuProcess: Process? = null
    private var swtpmProcess: Process? = null
    private var readerJob: Job? = null
    private var pumpJob: Job? = null
    private var watchJob: Job? = null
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
                appendLog("[host] Android reports low memory (running low).")
                VmBridge.status.value = "Low phone memory. Close other apps."
            }
        }
    }

    private lateinit var workDir: File
    private lateinit var isoDir: File
    private lateinit var sharedDir: File

    private var currentProfile: VmProfile? = null
    private var gpuMode: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()

        workDir = AndroWinPaths.workDir(this)
        isoDir = AndroWinPaths.isoDir(this)
        sharedDir = AndroWinPaths.sharedDir(this)

        currentProfile = computeProfile(this, VmBridge.gpuMode.value)
        VmBridge.profile.value = currentProfile
        VmBridge.status.value = "Engine ready"
        appendLog("[host] AndroWin engine ready.")
        appendLog("[host] Work dir: ${workDir.absolutePath}")
        registerComponentCallbacks(trimCallback)
        startLogPump()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_SHUTDOWN) {
            serviceScope.launch {
                shutdownVm()
                stopForegroundCompat()
                stopSelf()
            }
            return START_NOT_STICKY
        }

        if (!EngineLock.tryAcquire(ENGINE_NAME)) {
            appendLog("[host] Start ignored: ${EngineLock.label()} is already running.")
            VmBridge.status.value = "Blocked: ${EngineLock.label()} is running"
            return START_NOT_STICKY
        }

        gpuMode = intent?.getBooleanExtra(EXTRA_GPU_MODE, VmBridge.gpuMode.value)
            ?: VmBridge.gpuMode.value
        VmBridge.gpuMode.value = gpuMode
        VmBridge.guestAgentOnline.value = false
        VmBridge.running.value = true
        VmBridge.status.value = "Starting engine..."

        startForegroundCompat()
        acquireWakeLock()

        serviceScope.launch {
            try {
                runVm()
            } catch (t: Throwable) {
                appendLog("[host] FATAL: ${t.message}")
                VmBridge.status.value = "Stopped: ${t.message}"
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
        try {
            stopSwtpm()
        } catch (_: Throwable) {
        }
        qemuProcess?.let { p ->
            if (p.isAlive) p.destroy()
        }
        qemuProcess = null
        readerJob?.cancel()
        pumpJob?.cancel()
        watchJob?.cancel()
        serviceScope.cancel()
        releaseWakeLock()
        EngineLock.release(ENGINE_NAME)
        VmBridge.running.value = false
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Startup
    // ------------------------------------------------------------------

    private suspend fun runVm() = withContext(Dispatchers.IO) {
        if (Build.SUPPORTED_64_BIT_ABIS.isEmpty() ||
            !Build.SUPPORTED_64_BIT_ABIS.contains("arm64-v8a")
        ) {
            throw IllegalStateException("This phone has no 64-bit ARM ABI. AndroWin needs arm64-v8a.")
        }

        val profile = computeProfile(this@WindowsVmService, gpuMode)
        currentProfile = profile
        VmBridge.profile.value = profile
        appendLog("[host] Tier=${profile.tier.label} phone RAM=${profile.totalRamMb} MB")
        appendLog("[host] VM: ${profile.vmRamMb} MB RAM, ${profile.cores} vCPU, tb-size=${profile.tbSizeMb}, cache=${profile.diskCache}")
        appendLog("[host] GPU: ${profile.gpuProfile} (GPU mode ${if (gpuMode) "ON" else "OFF"})")

        workDir.mkdirs()
        isoDir.mkdirs()
        sharedDir.mkdirs()

        val nativeLibDir = applicationInfo.nativeLibraryDir
            ?: throw IllegalStateException("applicationInfo.nativeLibraryDir is not available.")

        val qemu = findExecutable("qemu-system-aarch64", nativeLibDir)
        appendLog("[host] QEMU: ${qemu.absolutePath}")

        val (codeFd, varsFd) = ensurePflash(nativeLibDir)

        // Free space for the sparse disk.
        val freeBytes = AndroWinPaths.freeBytes(workDir)
        if (freeBytes < MIN_DISK_FREE) {
            throw IllegalStateException(
                "Not enough space for the 40 GB virtual disk. " +
                    "Need ${MIN_DISK_FREE / GB} GB free, found ${freeBytes / GB} GB."
            )
        }
        appendLog("[host] Free space: ${freeBytes / GB} GB (need ${MIN_DISK_FREE / GB} GB)")

        val disk = File(workDir, "windows11.qcow2")
        if (!disk.isFile || disk.length() == 0L) {
            val qemuImg = findExecutableOrNull("qemu-img", nativeLibDir)
                ?: throw IllegalStateException("qemu-img is missing. Stage the QEMU binaries with scripts/pack_jni_libs.py.")
            createDisk(qemuImg, disk, nativeLibDir)
        } else {
            appendLog("[host] Reusing disk ${disk.name} (${disk.length() / MB} MB)")
        }

        val windowsIso = AndroWinPaths.windowsIso(this@WindowsVmService)
        val virtioIso = AndroWinPaths.virtioIso(this@WindowsVmService)
        val installed = WinBoatProvisioner.isWindowsInstalled(workDir)
        val installMode = windowsIso != null && !installed

        if (windowsIso == null) {
            appendLog("[host] No Windows ISO found. Boot continues from the existing disk.")
        }
        appendLog("[host] Install mode: ${if (installMode) "ON (unattended)" else "OFF (boot from disk)"}")

        var oemDir: File? = null
        if (installMode) {
            oemDir = WinBoatProvisioner.prepareOemFolder(workDir)
            appendLog("[host] Unattended OEM drive: ${oemDir.absolutePath}")
        }

        val qmpSock = File(cacheDir, "qmp.sock")
        if (qmpSock.exists()) qmpSock.delete()

        val tpmSock = startSwtpmIfAvailable(nativeLibDir)

        val args = buildQemuArgs(
            profile = profile,
            codeFd = codeFd,
            varsFd = varsFd,
            disk = disk,
            windowsIso = windowsIso,
            virtioIso = virtioIso,
            oemDir = oemDir,
            installMode = installMode,
            qmpSock = qmpSock,
            tpmSock = tpmSock,
            gpu = gpuMode
        )

        appendLog("[host] qemu-system-aarch64 ${args.joinToString(" ")}")

        val builder = ProcessBuilder(listOf(qemu.absolutePath) + args)
        builder.directory(workDir)
        builder.redirectErrorStream(true)

        val env = builder.environment()
        env["LD_LIBRARY_PATH"] = nativeLibDir
        env["QEMU_MODULE_DIR"] = nativeLibDir
        env["TMPDIR"] = cacheDir.absolutePath
        env["HOME"] = workDir.absolutePath
        if (gpuMode) {
            env["GALLIUM_DRIVER"] = "virpipe"
            env["ANGLE_DEFAULT_PLATFORM"] = "vulkan"
            env["EGL_PLATFORM"] = "surfaceless"
            env["MESA_GL_VERSION_OVERRIDE"] = profile.mesaGlVersion
            env["MESA_GLSL_VERSION_OVERRIDE"] = profile.mesaGlslVersion
            if (profile.gpuFamily == GpuFamily.MALI_DIMENSITY_TENSOR ||
                profile.gpuFamily == GpuFamily.XCLIPSE_EXYNOS
            ) {
                // Never hand a Mali or Xclipse GPU the Qualcomm Turnip ICD.
                env["VK_ICD_FILENAMES"] = ""
                env["VORTEK_SYSTEM"] = "1"
            }
            appendLog(
                "[host] GPU env: virpipe + ANGLE/vulkan + surfaceless EGL, " +
                    "${profile.gpuFamily.label}, GL ${profile.mesaGlVersion}"
            )
        }

        val process = builder.start()
        qemuProcess = process
        appendLog("[host] QEMU started, pid=${safePid(process)}")
        VmBridge.status.value = "Windows 11 ARM64 running (${profile.tier.label})"
        updateNotification("Windows 11 ARM64 is running")

        if (installMode) startInstallWatch()
        startThermalWatch()

        readerJob = serviceScope.launch { pumpProcessOutput(process) }
        val exitCode = process.waitFor()
        appendLog("[host] QEMU exited with code $exitCode")
    }

    private fun buildQemuArgs(
        profile: VmProfile,
        codeFd: File,
        varsFd: File,
        disk: File,
        windowsIso: File?,
        virtioIso: File?,
        oemDir: File?,
        installMode: Boolean,
        qmpSock: File,
        tpmSock: File?,
        gpu: Boolean
    ): List<String> {
        val args = ArrayList<String>(96)
        val diskBootIndex = if (installMode) 1 else 0

        // 1) Accelerator FIRST. It must come before -M and -cpu.
        args.add("-accel")
        args.add("tcg,thread=multi,tb-size=${profile.tbSizeMb}")

        // 2) Machine, CPU and memory.
        args.add("-M")
        args.add("virt,gic-version=3")
        args.add("-cpu")
        args.add("max")
        args.add("-smp")
        args.add("${profile.cores},sockets=1,cores=${profile.cores},threads=1")
        args.add("-m")
        args.add(profile.vmRamMb.toString())

        // 3) UEFI firmware: two pflash drives, both padded to 64 MB.
        args.add("-drive")
        args.add("file=${codeFd.absolutePath},if=pflash,format=raw,readonly=on")
        args.add("-drive")
        args.add("file=${varsFd.absolutePath},if=pflash,format=raw")

        // 4) Display and network adapter. The display size follows the RAM tier.
        val screen = "xres=${profile.displayWidth},yres=${profile.displayHeight}"
        if (gpu) {
            args.add("-device")
            args.add("virtio-ramfb-gl,$screen")
            args.add("-device")
            args.add("virtio-net-pci,netdev=net0")
            args.add("-display")
            args.add("egl-headless,gl=on")
        } else {
            args.add("-device")
            args.add("virtio-gpu-pci,$screen")
            args.add("-device")
            args.add("e1000e,netdev=net0")
            args.add("-display")
            args.add("none")
        }

        // VNC comes after -display.
        args.add("-vnc")
        args.add("127.0.0.1:0")

        // 5) Storage and core devices.
        args.add("-drive")
        args.add("file=${disk.absolutePath},if=none,id=hd0,format=qcow2,cache=${profile.diskCache},aio=threads")
        args.add("-device")
        args.add("virtio-blk-pci,drive=hd0,bootindex=$diskBootIndex")
        args.add("-device")
        args.add("virtio-balloon-pci")
        args.add("-device")
        args.add("virtio-scsi-pci,id=scsi0")
        args.add("-device")
        args.add("qemu-xhci,id=xhci")
        args.add("-device")
        args.add("usb-tablet,bus=xhci.0")

        // 6) Network. No smb= : Android has no /usr/sbin/smbd, so the SMB
        //    backend would crash. The shared folder is a virtual FAT disk below.
        args.add("-netdev")
        args.add("user,id=net0,hostfwd=tcp::3389-:3389,hostfwd=tcp::7148-:7148")

        // 7) Shared Android folder as a virtual FAT USB drive (drive E:/F: in Windows).
        args.add("-drive")
        args.add("file=fat:rw:${sharedDir.absolutePath},if=none,id=share0")
        args.add("-device")
        args.add("usb-storage,drive=share0")

        // 8) QMP for ACPI shutdown.
        args.add("-qmp")
        args.add("unix:${qmpSock.absolutePath},server,nowait")

        // 9) Installation media.
        if (windowsIso != null) {
            args.add("-drive")
            args.add("file=${windowsIso.absolutePath},if=none,id=cd0,format=raw,readonly=on")
            args.add("-device")
            args.add("scsi-cd,bus=scsi0.0,drive=cd0,bootindex=${if (installMode) 0 else 2}")
        }
        if (virtioIso != null) {
            args.add("-drive")
            args.add("file=${virtioIso.absolutePath},if=none,id=cd1,format=raw,readonly=on")
            args.add("-device")
            args.add("scsi-cd,bus=scsi0.0,scsi-id=1,drive=cd1")
        }

        // 10) Unattended answer files on a read-only FAT USB drive.
        if (oemDir != null) {
            args.add("-drive")
            args.add("file=fat:ro:${oemDir.absolutePath},if=none,id=oem0")
            args.add("-device")
            args.add("usb-storage,drive=oem0")
        }

        // 11) Optional emulated TPM 2.0.
        if (tpmSock != null) {
            args.add("-chardev")
            args.add("socket,id=chrtpm,path=${tpmSock.absolutePath}")
            args.add("-tpmdev")
            args.add("emulator,id=tpm0,chardev=chrtpm")
            args.add("-device")
            args.add("tpm-tis-device,tpmdev=tpm0")
        }

        return args
    }

    // ------------------------------------------------------------------
    // Disk, firmware and TPM helpers
    // ------------------------------------------------------------------

    private fun createDisk(qemuImg: File, disk: File, nativeLibDir: String) {
        appendLog("[host] Creating sparse 40 GB qcow2 disk...")
        val builder = ProcessBuilder(
            qemuImg.absolutePath, "create", "-f", "qcow2", disk.absolutePath, "40G"
        )
        builder.directory(workDir)
        builder.redirectErrorStream(true)
        builder.environment()["LD_LIBRARY_PATH"] = nativeLibDir
        val process = builder.start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val code = process.waitFor()
        output.trim().lines().filter { it.isNotBlank() }.forEach { appendLog("[qemu-img] $it") }
        if (code != 0 || !disk.isFile) {
            throw IllegalStateException("qemu-img could not create the disk (exit $code).")
        }
        appendLog("[host] Disk ready: ${disk.name} (${disk.length() / MB} MB allocated)")
    }

    private fun findExecutable(name: String, nativeLibDir: String): File =
        findExecutableOrNull(name, nativeLibDir)
            ?: throw IllegalStateException(
                "$name was not found in nativeLibraryDir. Run scripts/pack_jni_libs.py and rebuild."
            )

    private fun findExecutableOrNull(name: String, nativeLibDir: String): File? {
        val names = listOf("lib$name.so", name)
        val dirs = listOf(File(nativeLibDir), File(filesDir, "qemu"), File(workDir, "qemu"))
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

    /**
     * UEFI firmware for the two pflash drives.
     *
     * Preferred source: assets/edk2-aarch64-code.fd and assets/edk2-arm-vars.fd.
     * Fallback: the staged binaries in nativeLibraryDir (packed as lib*.fd.so).
     * Both files are padded to exactly 64 MB, which pflash requires.
     */
    private fun ensurePflash(nativeLibDir: String): Pair<File, File> {
        val firmwareDir = File(workDir, "firmware").apply { mkdirs() }
        val code = File(firmwareDir, "edk2-aarch64-code.fd")
        val vars = File(firmwareDir, "edk2-arm-vars.fd")

        val codeFromAssets = copyAssetIfNeeded("edk2-aarch64-code.fd", code)
        val varsFromAssets = copyAssetIfNeeded("edk2-arm-vars.fd", vars)

        if (codeFromAssets && varsFromAssets) {
            appendLog("[host] Firmware staged from assets/.")
            padPflash(code)
            padPflash(vars)
            return code to vars
        }

        appendLog("[host] assets/ holds no firmware. Falling back to the staged binaries.")
        val sourceDir = findFirmwareDir(nativeLibDir)
        val stagedCode = stagePflash(
            sourceDir,
            listOf("edk2-aarch64-code.fd", "libedk2-aarch64-code.fd.so"),
            code,
            keepExisting = false
        )
        val stagedVars = stagePflash(
            sourceDir,
            listOf("edk2-arm-vars.fd", "libedk2-arm-vars.fd.so"),
            vars,
            keepExisting = true
        )
        return stagedCode to stagedVars
    }

    private fun copyAssetIfNeeded(name: String, destination: File): Boolean {
        if (destination.isFile && destination.length() > 0L) return true
        return try {
            assets.open(name).use { input ->
                destination.outputStream().use { output -> input.copyTo(output) }
            }
            true
        } catch (t: Throwable) {
            false
        }
    }

    private fun padPflash(file: File) {
        RandomAccessFile(file, "rw").use { raf ->
            if (raf.length() < PFLASH_SIZE) raf.setLength(PFLASH_SIZE)
        }
        appendLog("[host] ${file.name} padded to ${file.length() / MB} MB")
    }

    private fun findFirmwareDir(nativeLibDir: String): File {
        val candidates = listOf(
            File(nativeLibDir),
            File(filesDir, "qemu"),
            File(workDir, "qemu"),
            File(workDir, "firmware")
        )
        for (dir in candidates) {
            if (File(dir, "edk2-aarch64-code.fd").isFile ||
                File(dir, "libedk2-aarch64-code.fd.so").isFile
            ) {
                return dir
            }
        }
        throw IllegalStateException(
            "edk2-aarch64-code.fd was not found. Stage the edk2 firmware with scripts/pack_jni_libs.py."
        )
    }

    private fun stagePflash(
        sourceDir: File,
        sourceNames: List<String>,
        destination: File,
        keepExisting: Boolean
    ): File {
        destination.parentFile?.mkdirs()
        val source = sourceNames
            .map { File(sourceDir, it) }
            .firstOrNull { it.isFile }
            ?: throw IllegalStateException(
                "${sourceNames.first()} is missing in ${sourceDir.absolutePath}."
            )

        if (!keepExisting || !destination.isFile || destination.length() == 0L) {
            source.copyTo(destination, overwrite = true)
            appendLog("[host] Staged ${source.name} -> ${destination.name}")
        }
        RandomAccessFile(destination, "rw").use { raf ->
            if (raf.length() < PFLASH_SIZE) raf.setLength(PFLASH_SIZE)
        }
        appendLog("[host] ${destination.name} padded to ${destination.length() / MB} MB")
        return destination
    }

    private fun startSwtpmIfAvailable(nativeLibDir: String): File? {
        val swtpm = findExecutableOrNull("swtpm", nativeLibDir)
        if (swtpm == null) {
            appendLog("[host] swtpm not bundled. TPM 2.0 is emulated as absent.")
            return null
        }
        val stateDir = File(workDir, "tpm").apply { mkdirs() }
        val config = File(cacheDir, "swtpm.conf")
        val sock = File(cacheDir, "swtpm.sock")
        if (sock.exists()) sock.delete()

        config.writeText(
            buildString {
                appendLine("# AndroWin swtpm socket configuration")
                appendLine("--tpm2")
                appendLine("--tpmstate dir=${stateDir.absolutePath}")
                appendLine("--ctrl type=unixio,path=${sock.absolutePath}")
                appendLine("--flags not-need-init,startup-clear")
            }
        )

        findExecutableOrNull("swtpm_setup", nativeLibDir)?.let { setup ->
            try {
                val builder = ProcessBuilder(
                    setup.absolutePath, "swtpm_setup",
                    "--tpm2", "--tpm-state", stateDir.absolutePath,
                    "--config", config.absolutePath,
                    "--create-ek-cert", "--create-platform-cert", "--lock-owner-on-start"
                )
                builder.environment()["LD_LIBRARY_PATH"] = nativeLibDir
                builder.redirectErrorStream(true)
                val p = builder.start()
                val text = p.inputStream.bufferedReader().use { it.readText() }
                p.waitFor()
                text.trim().lines().filter { it.isNotBlank() }.take(6)
                    .forEach { appendLog("[swtpm_setup] $it") }
            } catch (t: Throwable) {
                appendLog("[host] swtpm_setup skipped: ${t.message}")
            }
        }

        return try {
            val builder = ProcessBuilder(
                swtpm.absolutePath, "socket",
                "--config", config.absolutePath,
                "--daemon"
            )
            builder.environment()["LD_LIBRARY_PATH"] = nativeLibDir
            builder.redirectErrorStream(true)
            val p = builder.start()
            swtpmProcess = p
            appendLog("[host] swtpm socket started: ${sock.absolutePath}")
            sock
        } catch (t: Throwable) {
            appendLog("[host] swtpm did not start: ${t.message}")
            null
        }
    }

    private fun stopSwtpm() {
        swtpmProcess?.let { p ->
            if (p.isAlive) {
                p.destroy()
                if (!p.waitFor(3, TimeUnit.SECONDS)) p.destroyForcibly()
            }
        }
        swtpmProcess = null
    }

    // ------------------------------------------------------------------
    // Logs (bounded to 60 lines, published every 500 ms)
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
                val snapshot = synchronized(logLock) { logBuffer.toList() }
                VmBridge.logs.value = snapshot
            }
        }
    }

    private suspend fun pumpProcessOutput(process: Process) = withContext(Dispatchers.IO) {
        try {
            process.inputStream.bufferedReader().use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    appendLog("[qemu] $line")
                    line = reader.readLine()
                }
            }
        } catch (t: Throwable) {
            appendLog("[host] Log reader stopped: ${t.message}")
        }
    }

    // ------------------------------------------------------------------
    // Shutdown
    // ------------------------------------------------------------------

    private suspend fun shutdownVm() = withContext(Dispatchers.IO) {
        val process = qemuProcess
        if (process == null) {
            appendLog("[host] No VM process to stop.")
            return@withContext
        }
        VmBridge.status.value = "Sending ACPI shutdown..."
        sendQmpShutdown(File(cacheDir, "qmp.sock"))

        val exited = process.waitFor(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS)
        if (exited) {
            appendLog("[host] Windows shut down cleanly.")
        } else {
            appendLog("[host] No clean exit in ${SHUTDOWN_WAIT_SECONDS}s. Sending SIGTERM.")
            process.destroy()
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                appendLog("[host] QEMU was killed.")
            }
        }
    }

    private fun sendQmpShutdown(socketFile: File) {
        val sent = sendQmpCommands(socketFile, listOf("""{"execute":"system_powerdown"}"""))
        appendLog(if (sent) "[host] QMP system_powerdown sent." else "[host] QMP shutdown failed.")
    }

    /** QEMU memory balloon: a smaller value gives RAM back to Android. */
    private fun sendQmpBalloon(targetRamMb: Int) {
        val bytes = targetRamMb.toLong() * MB
        val command = """{"execute":"balloon","arguments":{"value":$bytes}}"""
        val sent = sendQmpCommands(File(cacheDir, "qmp.sock"), listOf(command))
        appendLog(
            if (sent) "[host] QMP balloon set to $targetRamMb MB."
            else "[host] QMP balloon failed."
        )
    }

    /** One QMP connection: capabilities, then every command in order. */
    private fun sendQmpCommands(socketFile: File, commands: List<String>): Boolean {
        var socket: LocalSocket? = null
        return try {
            socket = LocalSocket()
            socket.connect(
                LocalSocketAddress(socketFile.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM)
            )
            val out = socket.outputStream
            try {
                val input = socket.inputStream
                if (input.available() > 0) {
                    val greeting = ByteArray(4096)
                    input.read(greeting)
                }
            } catch (_: Throwable) {
            }
            out.write("""{"execute":"qmp_capabilities"}""".toByteArray(Charsets.UTF_8))
            out.flush()
            Thread.sleep(200L)
            for (command in commands) {
                out.write(command.toByteArray(Charsets.UTF_8))
                out.flush()
                Thread.sleep(150L)
            }
            true
        } catch (t: Throwable) {
            appendLog("[host] QMP error: ${t.message}")
            false
        } finally {
            try {
                socket?.close()
            } catch (_: Throwable) {
            }
        }
    }

    /** TRIM_MEMORY_RUNNING_CRITICAL: shrink the guest before Android kills us. */
    private fun onMemoryPressure(reason: String) {
        val profile = currentProfile
        if (qemuProcess?.isAlive != true) {
            appendLog("[host] $reason, but QEMU is not running.")
            return
        }
        val vmRam = profile?.vmRamMb ?: 2048
        val target = ((vmRam * 3) / 4).coerceIn(768, vmRam)
        appendLog("[host] $reason: Android is short of memory. Balloon -> $target MB.")
        VmBridge.status.value = "Low memory: guest RAM capped to $target MB"
        sendQmpBalloon(target)
    }

    /** Polls the thermal status and Caps the guest when the phone gets hot. */
    private fun startThermalWatch() {
        thermalJob?.cancel()
        lastThermalStatus = -1
        thermalJob = serviceScope.launch {
            while (isActive) {
                delay(20_000L)
                if (qemuProcess?.isAlive != true) return@launch

                val status = DeviceCompatibilityProfiler.thermalStatus(this@WindowsVmService)
                if (status != lastThermalStatus) {
                    lastThermalStatus = status
                    val label = DeviceCompatibilityProfiler.thermalLabel(status)
                    appendLog("[host] Thermal status: $label")
                    if (status >= DeviceCompatibilityProfiler.THERMAL_SEVERE) {
                        val vmRam = currentProfile?.vmRamMb ?: 2048
                        val target = ((vmRam * 3) / 4).coerceIn(768, vmRam)
                        appendLog(
                            "[host] Phone is hot ($label). Lowering the guest RAM target " +
                                "to $target MB so the phone does not shut down."
                        )
                        VmBridge.status.value = "Hot phone ($label): guest capped to $target MB"
                        sendQmpBalloon(target)
                    }
                }

                if (DeviceCompatibilityProfiler.isPowerSave(this@WindowsVmService) &&
                    lastThermalStatus < DeviceCompatibilityProfiler.THERMAL_SEVERE
                ) {
                    appendLog("[host] Battery saver is on. Android limits the CPU speed.")
                }
            }
        }
    }

    private fun cleanupAfterExit() {
        qemuProcess = null
        stopSwtpm()
        readerJob?.cancel()
        readerJob = null
        watchJob?.cancel()
        watchJob = null
        EngineLock.release(ENGINE_NAME)
        VmBridge.running.value = false
        VmBridge.status.value = "Stopped"
        releaseWakeLock()
        updateNotification("Windows VM stopped")
        stopForegroundCompat()
        stopSelf()
    }

    private fun startInstallWatch() {
        watchJob = serviceScope.launch {
            var waited = 0L
            while (isActive && waited < INSTALL_WATCH_MS) {
                delay(5000L)
                waited += 5000L
                val process = qemuProcess
                if (process == null || !process.isAlive) return@launch
                if (GuestAgent.isOnline()) {
                    WinBoatProvisioner.markInstalled(workDir)
                    VmBridge.guestAgentOnline.value = true
                    appendLog("[host] Guest agent is online. Windows is installed and configured.")
                    appendLog("[host] The install ISO is detached on the next start.")
                    return@launch
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Notifications, wake lock, foreground
    // ------------------------------------------------------------------

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Windows VM Engine",
                NotificationManager.IMPORTANCE_LOW
            )
            channel.description = "Keeps the local Windows 11 ARM64 virtual machine alive."
            channel.setShowBadge(false)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val launch = Intent(this, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            this,
            0,
            launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("AndroWin")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(pending)
            .build()
    }

    private fun startForegroundCompat() {
        val notification = buildNotification("Preparing Windows 11 ARM64...")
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
        wakeLock = manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AndroWin::VmWakeLock").apply {
            setReferenceCounted(false)
            acquire()
        }
        appendLog("[host] PARTIAL_WAKE_LOCK acquired.")
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {
        }
        wakeLock = null
    }

    private fun safePid(process: Process): String = try {
        process.javaClass.getMethod("pid").invoke(process)?.toString() ?: "n/a"
    } catch (_: Throwable) {
        "n/a"
    }

    companion object {
        const val ACTION_START = "com.jayday.androwin.action.START_VM"
        const val ACTION_SHUTDOWN = "com.jayday.androwin.action.SHUTDOWN_VM"
        const val EXTRA_GPU_MODE = "extra_gpu_mode"

        /** An ISO import needs at least 7 GB free. */
        const val MIN_ISO_FREE = 7L * 1024L * 1024L * 1024L

        private const val ENGINE_NAME = "qemu"
        private const val CHANNEL_ID = "androwin_vm"
        private const val NOTIFICATION_ID = 4101
        private const val MAX_LOG_LINES = 60
        private const val PFLASH_SIZE = 67108864L
        private const val MIN_DISK_FREE = 10L * 1024L * 1024L * 1024L
        private const val SHUTDOWN_WAIT_SECONDS = 12L
        private const val INSTALL_WATCH_MS = 60L * 60L * 1000L
        private const val MB = 1024L * 1024L
        private const val GB = 1024L * 1024L * 1024L

        /**
         * The whole profile comes from DeviceCompatibilityProfiler. In auto mode
         * every value is detected. With auto off, the manual tier and GPU family
         * from VmBridge replace the detected ones.
         */
        fun computeProfile(context: Context, gpuMode: Boolean): VmProfile {
            val detected = DeviceCompatibilityProfiler.detect(context)
            val hardware = if (VmBridge.autoProfile.value) {
                detected
            } else {
                DeviceCompatibilityProfiler.applyOverrides(
                    detected, VmBridge.manualRamTier.value, VmBridge.manualGpuFamily.value
                )
            }

            val thermal = DeviceCompatibilityProfiler.thermalStatus(context)
            val cores = DeviceCompatibilityProfiler.capCores(hardware.cores, thermal)

            val tier = when (hardware.ramTier) {
                RamTier.ULTRA_LOW -> DeviceTier.ULTRA_LOW
                RamTier.LOW -> DeviceTier.LOW_END
                RamTier.MID -> DeviceTier.MID_RANGE
                RamTier.FLAGSHIP -> DeviceTier.FLAGSHIP
            }

            val gpuProfile = "${hardware.gpuFamily.label} - GL ${hardware.mesaGlVersion} (${hardware.display})"

            return VmProfile(
                tier = tier,
                totalRamMb = hardware.totalRamMb,
                vmRamMb = hardware.vmRamMb,
                cores = cores,
                tbSizeMb = hardware.tbSizeMb,
                diskCache = hardware.diskCache,
                adreno = hardware.adreno,
                gpuProfile = if (gpuMode) gpuProfile else "$gpuProfile (GPU mode off)",
                gpuFamily = hardware.gpuFamily,
                ramTier = hardware.ramTier,
                displayWidth = hardware.displayWidth,
                displayHeight = hardware.displayHeight,
                mesaGlVersion = hardware.mesaGlVersion,
                mesaGlslVersion = hardware.mesaGlslVersion,
                auto = VmBridge.autoProfile.value,
                thermalLabel = DeviceCompatibilityProfiler.thermalLabel(thermal)
            )
        }
    }
}

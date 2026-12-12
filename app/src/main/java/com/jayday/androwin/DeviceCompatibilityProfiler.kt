package com.jayday.androwin

import android.app.ActivityManager
import android.content.Context
import android.opengl.GLES20
import android.os.Build
import android.os.PowerManager
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLContext
import javax.microedition.khronos.egl.EGLDisplay
import javax.microedition.khronos.egl.EGLSurface

/** GPU family of the phone. Decides the Vulkan driver and the GL version. */
enum class GpuFamily(val label: String) {
    ADRENO_MODERN("Adreno modern (Snapdragon 7/8, Adreno 6xx-8xx)"),
    ADRENO_LEGACY("Adreno legacy (Snapdragon 4/6, Adreno 5xx/610)"),
    MALI_DIMENSITY_TENSOR("Mali (MediaTek Dimensity/Helio, Google Tensor)"),
    XCLIPSE_EXYNOS("Samsung Xclipse (Exynos RDNA)"),
    UNISOC_POWERVR_GENERIC("Unisoc / PowerVR / generic")
}

/** RAM class of the phone. Decides VM RAM, cores, translation block size and cache. */
enum class RamTier(val label: String) {
    ULTRA_LOW("Ultra low (3 GB class)"),
    LOW("Low (4 GB class)"),
    MID("Mid (6-8 GB class)"),
    FLAGSHIP("Flagship (12 GB and more)")
}

/**
 * One hardware profile for one phone: GPU family, RAM tier, display size, GL
 * version, Vulkan choice and Box64 limits.
 */
data class HardwareProfile(
    val gpuFamily: GpuFamily,
    val renderer: String,
    val soc: String,
    val ramTier: RamTier,
    val totalRamMb: Int,
    val vmRamMb: Int,
    val cores: Int,
    val tbSizeMb: Int,
    val diskCache: String,
    val displayWidth: Int,
    val displayHeight: Int,
    val mesaGlVersion: String,
    val mesaGlslVersion: String,
    val box64MaxCpu: Int,
    val box64BigBlock: Int,
    val shaderCache: Boolean
) {
    /** Qualcomm Turnip must never load on a Mali, Xclipse or PowerVR phone. */
    val usesTurnip: Boolean
        get() = gpuFamily == GpuFamily.ADRENO_MODERN || gpuFamily == GpuFamily.ADRENO_LEGACY

    val usesSystemVulkan: Boolean
        get() = gpuFamily == GpuFamily.MALI_DIMENSITY_TENSOR || gpuFamily == GpuFamily.XCLIPSE_EXYNOS

    val usesAngle: Boolean
        get() = gpuFamily == GpuFamily.UNISOC_POWERVR_GENERIC

    val adreno: Boolean
        get() = usesTurnip

    val display: String
        get() = "${displayWidth}x$displayHeight"

    /** Wine driver for this GPU. */
    fun wineDriver(): GpuDriver = when (gpuFamily) {
        GpuFamily.ADRENO_MODERN, GpuFamily.ADRENO_LEGACY -> GpuDriver.TURNIP
        GpuFamily.MALI_DIMENSITY_TENSOR, GpuFamily.XCLIPSE_EXYNOS -> GpuDriver.VORTEK_SYSTEM
        GpuFamily.UNISOC_POWERVR_GENERIC -> GpuDriver.VIRGL_ANGLE
    }

    /** Graphics API for this GPU. VKD3D (DX12) only on a big Snapdragon. */
    fun wineApi(): GraphicsApi = when {
        gpuFamily == GpuFamily.UNISOC_POWERVR_GENERIC -> GraphicsApi.WINED3D
        gpuFamily == GpuFamily.ADRENO_MODERN && totalRamMb >= 8192 -> GraphicsApi.VKD3D
        else -> GraphicsApi.DXVK
    }

    /** Box64 dynarec limits. A small phone keeps two big blocks and two CPUs. */
    fun box64Environment(preset: Box64Preset, thermalStatus: Int = 0): Map<String, String> {
        val bigBlock = when (preset) {
            Box64Preset.STRICT -> 1
            Box64Preset.BALANCED, Box64Preset.AUTO -> box64BigBlock.coerceAtLeast(1)
            Box64Preset.PERFORMANCE -> (box64BigBlock + 1).coerceAtMost(3)
        }
        val cpus = when {
            thermalStatus >= DeviceCompatibilityProfiler.THERMAL_SEVERE -> minOf(2, box64MaxCpu)
            else -> box64MaxCpu
        }
        return mapOf(
            "BOX64_DYNAREC_BIGBLOCK" to bigBlock.toString(),
            "BOX64_MAXCPU" to cpus.coerceAtLeast(1).toString(),
            "BOX64_DYNAREC_SAFEFLAGS" to if (preset == Box64Preset.STRICT) "2" else "1"
        )
    }

    /** One line for the log and the UI. */
    fun summary(): String =
        "$gpuFamily.label | RAM ${totalRamMb} MB -> VM ${vmRamMb} MB, ${cores} vCPU, " +
            "tb-size $tbSizeMb, $diskCache, display $display, GL $mesaGlVersion"
}

/**
 * Reads the phone once and turns it into a [HardwareProfile].
 *
 * Order of detection:
 *  1. `GLES20.glGetString(GL_RENDERER)` from a small EGL context;
 *  2. `Build.SOC_MANUFACTURER`, `Build.SOC_MODEL`, `Build.HARDWARE`, `Build.BOARD`,
 *     `Build.MANUFACTURER` as the fallback.
 *
 * The RAM tier only depends on `ActivityManager.MemoryInfo.totalMem`.
 */
object DeviceCompatibilityProfiler {

    const val THERMAL_SEVERE = 3
    const val THERMAL_CRITICAL = 4

    private const val GB_MB = 1024

    /** ULTRA_LOW upper limit: 3584 MB. */
    private const val ULTRA_LOW_MAX_MB = 3584

    /** LOW upper limit: 4608 MB. */
    private const val LOW_MAX_MB = 4608

    /** MID upper limit: 8192 MB. */
    private const val MID_MAX_MB = 8192

    private val cache = HashMap<String, HardwareProfile>()

    fun detect(context: Context): HardwareProfile {
        val renderer = rendererString()
        val soc = socString()
        val key = renderer.lowercase() + "|" + soc.lowercase() + "|" + totalRamMb(context)
        synchronized(cache) {
            cache[key]?.let { return it }
        }
        val profile = build(context, renderer, soc)
        synchronized(cache) { cache[key] = profile }
        return profile
    }

    /** Applies a manual tier or GPU choice on top of the detected profile. */
    fun applyOverrides(
        detected: HardwareProfile,
        ramTier: RamTier?,
        gpuFamily: GpuFamily?
    ): HardwareProfile {
        val tier = ramTier ?: detected.ramTier
        val gpu = gpuFamily ?: detected.gpuFamily
        val base = detected.copy(gpuFamily = gpu)
        return withTier(base, tier)
    }

    /** Current thermal status. 0 on API 28 and older. */
    fun thermalStatus(context: Context): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0
        return try {
            val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            power?.currentThermalStatus ?: 0
        } catch (t: Throwable) {
            0
        }
    }

    fun thermalLabel(status: Int): String = when (status) {
        0 -> "Normal"
        1 -> "Light"
        2 -> "Moderate"
        THERMAL_SEVERE -> "Severe"
        THERMAL_CRITICAL -> "Critical"
        5 -> "Emergency"
        else -> "Shutdown"
    }

    fun isPowerSave(context: Context): Boolean = try {
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        power?.isPowerSaveMode == true
    } catch (t: Throwable) {
        false
    }

    /** Cleans the core count during heavy thermal load. */
    fun capCores(cores: Int, thermalStatus: Int): Int = when {
        thermalStatus >= 5 -> 1
        thermalStatus >= THERMAL_CRITICAL -> 1
        thermalStatus >= THERMAL_SEVERE -> minOf(2, cores)
        else -> cores
    }

    // -----------------------------------------------------------------------
    // Build helpers
    // -----------------------------------------------------------------------

    private fun build(context: Context, renderer: String, soc: String): HardwareProfile {
        val totalMb = totalRamMb(context)
        val gpu = classify(renderer, soc)
        val tier = tierFor(totalMb)
        val base = HardwareProfile(
            gpuFamily = gpu,
            renderer = renderer.ifBlank { "unknown" },
            soc = soc.ifBlank { "unknown" },
            ramTier = tier,
            totalRamMb = totalMb,
            vmRamMb = 0,
            cores = 1,
            tbSizeMb = 0,
            diskCache = "writethrough",
            displayWidth = 1280,
            displayHeight = 720,
            mesaGlVersion = "3.3",
            mesaGlslVersion = "330",
            box64MaxCpu = 2,
            box64BigBlock = 1,
            shaderCache = true
        )
        return withTier(base, tier)
    }

    private fun withTier(base: HardwareProfile, tier: RamTier): HardwareProfile {
        val totalMb = base.totalRamMb
        val availableCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)

        val vmRam: Int
        val cores: Int
        val tbSize: Int
        val cacheMode: String
        val width: Int
        val height: Int
        val bigBlock: Int

        when (tier) {
            RamTier.ULTRA_LOW -> {
                vmRam = 1280
                cores = 2
                tbSize = 96
                cacheMode = "writethrough"
                width = 960
                height = 540
                bigBlock = 1
            }
            RamTier.LOW -> {
                vmRam = 1536
                cores = 2
                tbSize = 128
                cacheMode = "writethrough"
                width = 1024
                height = 576
                bigBlock = 1
            }
            RamTier.MID -> {
                vmRam = ((totalMb * 45) / 100).coerceIn(2048, 3680)
                cores = 4
                tbSize = 512
                cacheMode = "writeback"
                width = 1280
                height = 720
                bigBlock = 2
            }
            RamTier.FLAGSHIP -> {
                vmRam = minOf((totalMb * 50) / 100, 6144)
                cores = 6
                tbSize = 1024
                cacheMode = "writeback"
                width = if (totalMb >= 12 * GB_MB) 1600 else 1280
                height = if (totalMb >= 12 * GB_MB) 900 else 720
                bigBlock = 3
            }
        }

        val safeRam = vmRam.coerceAtMost((totalMb - 1024).coerceAtLeast(1024))
        val gl = mesaGlFor(base.gpuFamily)
        val maxCpu = if (tier == RamTier.ULTRA_LOW || tier == RamTier.LOW) {
            2
        } else {
            minOf(cores, availableCores).coerceAtLeast(1)
        }

        return base.copy(
            ramTier = tier,
            vmRamMb = safeRam,
            cores = minOf(cores, availableCores).coerceAtLeast(1),
            tbSizeMb = tbSize,
            diskCache = cacheMode,
            displayWidth = width,
            displayHeight = height,
            mesaGlVersion = gl,
            mesaGlslVersion = gl.replace(".", "") + "0",
            box64MaxCpu = maxCpu,
            box64BigBlock = bigBlock,
            shaderCache = base.gpuFamily != GpuFamily.ADRENO_LEGACY && tier != RamTier.ULTRA_LOW
        )
    }

    private fun mesaGlFor(family: GpuFamily): String = when (family) {
        GpuFamily.ADRENO_MODERN -> "4.3"
        GpuFamily.XCLIPSE_EXYNOS -> "4.1"
        GpuFamily.ADRENO_LEGACY,
        GpuFamily.MALI_DIMENSITY_TENSOR,
        GpuFamily.UNISOC_POWERVR_GENERIC -> "3.3"
    }

    private fun tierFor(totalMb: Int): RamTier = when {
        totalMb <= ULTRA_LOW_MAX_MB -> RamTier.ULTRA_LOW
        totalMb <= LOW_MAX_MB -> RamTier.LOW
        totalMb <= MID_MAX_MB -> RamTier.MID
        else -> RamTier.FLAGSHIP
    }

    fun totalRamMb(context: Context): Int {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val info = ActivityManager.MemoryInfo()
        manager?.getMemoryInfo(info)
        return ((info.totalMem / (1024L * 1024L)).toInt()).coerceAtLeast(512)
    }

    private fun socString(): String = buildString {
        append(Build.HARDWARE).append(' ')
        append(Build.BOARD).append(' ')
        append(Build.MANUFACTURER).append(' ')
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            append(Build.SOC_MODEL).append(' ')
            append(Build.SOC_MANUFACTURER)
        }
    }.trim()

    /** GL_RENDERER from a 1x1 pbuffer. Empty string when EGL is not usable. */
    private fun rendererString(): String {
        var egl: EGL10? = null
        var display: EGLDisplay? = null
        var surface: EGLSurface? = null
        var context: EGLContext? = null
        try {
            val localEgl = EGLContext.getEGL() as? EGL10 ?: return ""
            egl = localEgl
            val localDisplay = localEgl.eglGetDisplay(EGL10.EGL_DEFAULT_DISPLAY)
            if (localDisplay == null || localDisplay == EGL10.EGL_NO_DISPLAY) return ""
            display = localDisplay
            if (!localEgl.eglInitialize(localDisplay, IntArray(2))) return ""

            val configAttribs = intArrayOf(
                EGL10.EGL_RENDERABLE_TYPE, 0x0004, // EGL_OPENGL_ES2_BIT
                EGL10.EGL_SURFACE_TYPE, EGL10.EGL_PBUFFER_BIT,
                EGL10.EGL_RED_SIZE, 8,
                EGL10.EGL_GREEN_SIZE, 8,
                EGL10.EGL_BLUE_SIZE, 8,
                EGL10.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            if (!localEgl.eglChooseConfig(localDisplay, configAttribs, configs, 1, count)) return ""
            if (count[0] <= 0) return ""
            val config = configs[0] ?: return ""

            val localContext = localEgl.eglCreateContext(
                localDisplay, config, EGL10.EGL_NO_CONTEXT, intArrayOf(0x3098, 2, EGL10.EGL_NONE)
            )
            if (localContext == null || localContext == EGL10.EGL_NO_CONTEXT) return ""
            context = localContext

            val localSurface = localEgl.eglCreatePbufferSurface(
                localDisplay, config,
                intArrayOf(EGL10.EGL_WIDTH, 1, EGL10.EGL_HEIGHT, 1, EGL10.EGL_NONE)
            )
            if (localSurface == null || localSurface == EGL10.EGL_NO_SURFACE) return ""
            surface = localSurface

            if (!localEgl.eglMakeCurrent(localDisplay, localSurface, localSurface, localContext)) {
                return ""
            }
            return GLES20.glGetString(GLES20.GL_RENDERER) ?: ""
        } catch (t: Throwable) {
            return ""
        } finally {
            try {
                egl?.eglMakeCurrent(
                    display, EGL10.EGL_NO_SURFACE, EGL10.EGL_NO_SURFACE, EGL10.EGL_NO_CONTEXT
                )
                if (surface != null && surface != EGL10.EGL_NO_SURFACE) {
                    egl?.eglDestroySurface(display, surface)
                }
                if (context != null && context != EGL10.EGL_NO_CONTEXT) {
                    egl?.eglDestroyContext(display, context)
                }
                egl?.eglTerminate(display)
            } catch (_: Throwable) {
            }
        }
    }

    private fun classify(renderer: String, soc: String): GpuFamily {
        val text = (renderer + " " + soc).lowercase()

        val exynos = text.contains("exynos") || text.contains("samsung") && text.contains("xclipse")
        if (text.contains("xclipse") || (exynos && (text.contains("amd") || text.contains("rdna")))) {
            return GpuFamily.XCLIPSE_EXYNOS
        }

        if (text.contains("powervr") || text.contains("unisoc") ||
            text.contains("spreadtrum") || text.contains("sprd")
        ) {
            return GpuFamily.UNISOC_POWERVR_GENERIC
        }

        if (text.contains("adreno")) {
            return if (adrenoIsModern(renderer, soc)) GpuFamily.ADRENO_MODERN
            else GpuFamily.ADRENO_LEGACY
        }
        if (text.contains("qualcomm") || text.contains("qcom") || text.contains("snapdragon")) {
            return if (adrenoIsModern(renderer, soc)) GpuFamily.ADRENO_MODERN
            else GpuFamily.ADRENO_LEGACY
        }

        if (text.contains("mali") || text.contains("mediatek") || text.contains("dimensity") ||
            text.contains("helio") || text.contains("tensor") || text.contains("exynos") ||
            Regex("\\bmt[0-9]{4}\\b").containsMatchIn(text)
        ) {
            return GpuFamily.MALI_DIMENSITY_TENSOR
        }

        return GpuFamily.UNISOC_POWERVR_GENERIC
    }

    /** Adreno 6xx (620+), 7xx and 8xx are modern; 5xx, 610 and older are legacy. */
    private fun adrenoIsModern(renderer: String, soc: String): Boolean {
        val number = Regex("adreno\\D*([0-9]{3})").find(renderer.lowercase())?.groupValues?.get(1)
            ?: Regex("adreno\\D*([0-9]{3})").find(soc.lowercase())?.groupValues?.get(1)
        if (number != null) {
            return number.toIntOrNull()?.let { it >= 620 } ?: false
        }
        val model = soc.lowercase()
        if (model.contains("sm7") || model.contains("sm8") || model.contains("sm9")) return true
        if (model.contains("sm4") || model.contains("sm6") || model.contains("sm3")) return false
        return true
    }
}

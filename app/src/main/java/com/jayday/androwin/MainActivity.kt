package com.jayday.androwin

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Cards that always exist, even before the guest agent answers. */
private val BUILTIN_APPS = listOf(
    WinAppEntry("Full Desktop", ""),
    WinAppEntry("File Explorer", "C:\\Windows\\explorer.exe"),
    WinAppEntry("Command Prompt", "C:\\Windows\\System32\\cmd.exe"),
    WinAppEntry("Notepad", "C:\\Windows\\System32\\notepad.exe")
)

private const val GB = 1024L * 1024L * 1024L
private const val MB = 1024L * 1024L

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                AndroWinApp()
            }
        }
    }
}

@Composable
private fun AndroWinApp() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val vmRunning by VmBridge.running.collectAsState()
    val wineRunning by WineBridge.running.collectAsState()
    val vmStatus by VmBridge.status.collectAsState()
    val wineStatus by WineBridge.status.collectAsState()
    val gpuOn by VmBridge.gpuMode.collectAsState()
    val profile by VmBridge.profile.collectAsState()
    val autoProfile by VmBridge.autoProfile.collectAsState()
    val manualTier by VmBridge.manualRamTier.collectAsState()
    val manualGpu by VmBridge.manualGpuFamily.collectAsState()
    val vmLogs by VmBridge.logs.collectAsState()
    val wineLogs by WineBridge.logs.collectAsState()
    val activeEngine by EngineLock.activeEngine.collectAsState()

    var tab by remember { mutableStateOf(0) }
    var notice by remember { mutableStateOf("") }
    var refresh by remember { mutableStateOf(0) }
    var importTarget by remember { mutableStateOf("") }
    var vncPort by remember { mutableStateOf(0) }
    var vncTitle by remember { mutableStateOf("") }
    var showIsoBrowser by remember { mutableStateOf(false) }
    val isoProgress by IsoDownloadManager.progress.collectAsState()
    val isoStatus by IsoDownloadManager.status.collectAsState()

    LaunchedEffect(Unit) {
        VmBridge.profile.value = WindowsVmService.computeProfile(context, VmBridge.gpuMode.value)
    }

    BackHandler(enabled = vncPort != 0) { vncPort = 0 }
    BackHandler(enabled = showIsoBrowser) { showIsoBrowser = false }

    val windowsIso = remember(refresh) { AndroWinPaths.windowsIso(context) }
    val virtioIso = remember(refresh) { AndroWinPaths.virtioIso(context) }

    val isoPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val target = importTarget
        if (uri == null) {
            notice = "ISO import cancelled."
        } else if (target.isNotEmpty()) {
            val destName = if (target == "virtio") "virtio-win.iso" else "windows11_arm64.iso"
            scope.launch {
                notice = "Copying $destName. Keep the app open."
                notice = importIso(context, uri, File(AndroWinPaths.isoDir(context), destName))
                refresh += 1
            }
        }
    }

    val running = vmRunning || wineRunning
    val status = when {
        wineRunning -> wineStatus
        vmRunning -> vmStatus
        activeEngine.isNotEmpty() -> "Busy: ${EngineLock.label()}"
        else -> vmStatus
    }

    Scaffold(
        bottomBar = {
            if (vncPort == 0 && !showIsoBrowser) NavigationBar {
                NavigationBarItem(
                    selected = tab == 0,
                    onClick = { tab = 0 },
                    icon = { Icon(Icons.Filled.Star, contentDescription = "Turbo Games") },
                    label = { Text("Games") }
                )
                NavigationBarItem(
                    selected = tab == 1,
                    onClick = { tab = 1 },
                    icon = { Icon(Icons.Filled.Home, contentDescription = "Desktop Apps") },
                    label = { Text("Apps") }
                )
                NavigationBarItem(
                    selected = tab == 2,
                    onClick = { tab = 2 },
                    icon = { Icon(Icons.Filled.Settings, contentDescription = "VM Setup") },
                    label = { Text("VM") }
                )
                NavigationBarItem(
                    selected = tab == 3,
                    onClick = { tab = 3 },
                    icon = { Icon(Icons.AutoMirrored.Filled.List, contentDescription = "Logs") },
                    label = { Text("Logs") }
                )
            }
        }
    ) { innerPadding ->
        if (vncPort != 0) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .systemBarsPadding()
            ) {
                VncDisplayScreen(
                    title = vncTitle,
                    port = vncPort,
                    onClose = { vncPort = 0 },
                    onOpenExternal = {
                        notice = openVnc(context, "vnc://127.0.0.1:$vncPort", vncPort.toString())
                    }
                )
            }
        } else if (showIsoBrowser) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .systemBarsPadding()
            ) {
                MicrosoftIsoWebView(
                    onClose = { showIsoBrowser = false },
                    onCaptured = { message ->
                        notice = message
                        showIsoBrowser = false
                        refresh += 1
                    }
                )
            }
        } else {
            Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .systemBarsPadding()
        ) {
            Header(status = status, running = running)
            if (notice.isNotEmpty()) {
                Text(
                    text = notice,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            when (tab) {
                0 -> GamesTab(
                    onNotice = { notice = it },
                    onOpenDisplay = {
                        vncTitle = "Wine Game Display"
                        vncPort = 5901
                    }
                )
                1 -> AppsTab(running = vmRunning, onNotice = { notice = it })
                2 -> VmSetupTab(
                    profile = profile,
                    running = vmRunning,
                    gpuOn = gpuOn,
                    autoProfile = autoProfile,
                    selectedTier = manualTier ?: profile?.ramTier,
                    selectedGpu = manualGpu ?: profile?.gpuFamily,
                    windowsIso = windowsIso,
                    virtioIso = virtioIso,
                    onToggleGpu = { enabled ->
                        VmBridge.gpuMode.value = enabled
                        VmBridge.profile.value = WindowsVmService.computeProfile(context, enabled)
                    },
                    onToggleAuto = { enabled ->
                        VmBridge.autoProfile.value = enabled
                        if (enabled) {
                            VmBridge.manualRamTier.value = null
                            VmBridge.manualGpuFamily.value = null
                        }
                        VmBridge.profile.value = WindowsVmService.computeProfile(context, gpuOn)
                    },
                    onSelectTier = { tier ->
                        VmBridge.manualRamTier.value = tier
                        VmBridge.autoProfile.value = false
                        VmBridge.profile.value = WindowsVmService.computeProfile(context, gpuOn)
                    },
                    onSelectGpu = { gpu ->
                        VmBridge.manualGpuFamily.value = gpu
                        VmBridge.autoProfile.value = false
                        VmBridge.profile.value = WindowsVmService.computeProfile(context, gpuOn)
                    },
                    onImport = { target ->
                        importTarget = target
                        isoPicker.launch(
                            arrayOf(
                                "application/octet-stream",
                                "application/x-iso9660-image",
                                "*/*"
                            )
                        )
                    },
                    downloadProgress = isoProgress,
                    downloadMessage = if (isoStatus.active) isoStatus.message else "",
                    downloadBusy = isoStatus.active,
                    onDownloadWindowsIso = {
                        showIsoBrowser = true
                        notice = "Pick Windows 11 (multi-edition ISO for Arm64) in the Microsoft page."
                    },
                    onDownloadVirtioIso = {
                        scope.launch {
                            notice = "Downloading the VirtIO drivers. Keep the app open."
                            val saved = IsoDownloadManager.downloadVirtioIso(
                                context, AndroWinPaths.isoDir(context)
                            )
                            val message = IsoDownloadManager.status.value.message
                            notice = message.ifBlank {
                                if (saved) "VirtIO drivers downloaded." else "VirtIO download failed."
                            }
                            if (saved) refresh += 1
                        }
                    },
                    onStart = {
                        val service = Intent(context, WindowsVmService::class.java)
                            .setAction(WindowsVmService.ACTION_START)
                            .putExtra(WindowsVmService.EXTRA_GPU_MODE, gpuOn)
                        ContextCompat.startForegroundService(context, service)
                        notice = "Starting Windows 11 ARM64. This can take several minutes."
                    },
                    onStop = {
                        val service = Intent(context, WindowsVmService::class.java)
                            .setAction(WindowsVmService.ACTION_SHUTDOWN)
                        context.startService(service)
                        notice = "Sending ACPI shutdown to Windows."
                    },
                    onOpenDisplay = {
                        vncTitle = "Windows 11 ARM64"
                        vncPort = 5900
                    },
                    onNotice = { notice = it }
                )
                else -> LogsTab(
                    logs = if (wineRunning) wineLogs else vmLogs,
                    sharedPath = AndroWinPaths.sharedDir(context).absolutePath,
                    engineLabel = when {
                        wineRunning -> "Wine game runner"
                        vmRunning -> "QEMU desktop VM"
                        else -> "No engine running"
                    }
                )
            }
        }
        }
    }
}

@Composable
private fun Header(status: String, running: Boolean) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        Text(
            text = "AndroWin",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = status,
            style = MaterialTheme.typography.bodySmall,
            color = if (running) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

// ---------------------------------------------------------------------------
// Tab 1: Turbo Games (Wine + Box64)
// ---------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GamesTab(onNotice: (String) -> Unit, onOpenDisplay: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val running by WineBridge.running.collectAsState()
    val status by WineBridge.status.collectAsState()
    val gpuDriver by WineBridge.gpuDriver.collectAsState()
    val graphicsApi by WineBridge.graphicsApi.collectAsState()
    val preset by WineBridge.box64Preset.collectAsState()
    val gameExe by WineBridge.gameExe.collectAsState()

    val exePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) {
            onNotice("Game import cancelled.")
        } else {
            scope.launch {
                onNotice("Copying the game file...")
                onNotice(importExe(context, uri))
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = if (running) status else "Wine 11 on Box64. Good for older Windows games.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Card(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = "Game file (.exe)", style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = if (gameExe.isBlank()) "No game imported." else File(gameExe).name,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                OutlinedButton(onClick = { exePicker.launch(arrayOf("*/*")) }) {
                    Text("Import")
                }
            }
        }

        ChipRow(
            title = "GPU driver",
            values = GpuDriver.values().toList(),
            selected = gpuDriver,
            label = { it.label },
            onSelect = { WineBridge.gpuDriver.value = it }
        )
        ChipRow(
            title = "Graphics API",
            values = GraphicsApi.values().toList(),
            selected = graphicsApi,
            label = { it.label },
            onSelect = { WineBridge.graphicsApi.value = it }
        )
        ChipRow(
            title = "Box64 dynarec",
            values = Box64Preset.values().toList(),
            selected = preset,
            label = { it.label },
            onSelect = { WineBridge.box64Preset.value = it }
        )

        Button(
            onClick = {
                if (running) {
                    context.startService(
                        Intent(context, WineGameService::class.java)
                            .setAction(WineGameService.ACTION_STOP)
                    )
                } else if (gameExe.isBlank()) {
                    onNotice("Import an .exe file first.")
                } else {
                    val service = Intent(context, WineGameService::class.java)
                        .setAction(WineGameService.ACTION_START)
                        .putExtra(WineGameService.EXTRA_EXE, gameExe)
                    ContextCompat.startForegroundService(context, service)
                    onNotice("Starting the Wine game engine.")
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (running) "Stop game" else "Start game")
        }

        Button(
            onClick = onOpenDisplay,
            modifier = Modifier.fillMaxWidth(),
            enabled = running
        ) {
            Text("Open Display")
        }

        OutlinedButton(
            onClick = { onNotice(openVnc(context, WineBridge.VNC_URL, "5901")) },
            modifier = Modifier.fillMaxWidth(),
            enabled = running
        ) {
            Text("Open in External App")
        }

        Text(
            text = "One engine at a time. Stop the desktop VM before you start a game.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

// ---------------------------------------------------------------------------
// Tab 2: Desktop Apps (QEMU guest agent)
// ---------------------------------------------------------------------------

@Composable
private fun AppsTab(running: Boolean, onNotice: (String) -> Unit) {
    val context = LocalContext.current
    var remoteApps by remember { mutableStateOf(emptyList<WinAppEntry>()) }
    var lastPoll by remember { mutableStateOf("not yet") }
    var agentOnline by remember { mutableStateOf(false) }

    LaunchedEffect(running) {
        if (!running) {
            agentOnline = false
            return@LaunchedEffect
        }
        while (true) {
            val fetched = GuestAgent.fetchApps()
            agentOnline = fetched.isNotEmpty() || GuestAgent.isOnline()
            if (fetched.isNotEmpty()) {
                remoteApps = fetched
                lastPoll = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            }
            delay(4000L)
        }
    }

    val extraApps = remember(remoteApps) {
        remoteApps.filter { remote -> BUILTIN_APPS.none { it.exe.equals(remote.exe, true) } }
    }

    val stateText = when {
        !running -> "Start the Windows VM in the VM tab to list desktop apps."
        agentOnline -> "Guest agent online. ${extraApps.size} apps found. Last poll $lastPoll."
        else -> "Waiting for the guest agent on 127.0.0.1:7148 ..."
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Text(
            text = stateText,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(BUILTIN_APPS) { app ->
                AppCard(app = app, onClick = { onNotice(launchRdp(context, app)) })
            }
            items(extraApps) { app ->
                AppCard(app = app, onClick = { onNotice(launchRdp(context, app)) })
            }
        }
    }
}

@Composable
private fun AppCard(app: WinAppEntry, onClick: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth().height(96.dp)) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .clickable { onClick() }
                .padding(10.dp),
            verticalArrangement = Arrangement.Center
        ) {
            Text(text = app.name, style = MaterialTheme.typography.titleSmall)
            if (app.exe.isNotBlank()) {
                Text(
                    text = app.exe,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Tab 3: VM Setup (QEMU desktop)
// ---------------------------------------------------------------------------

@Composable
private fun VmSetupTab(
    profile: VmProfile?,
    running: Boolean,
    gpuOn: Boolean,
    autoProfile: Boolean,
    selectedTier: RamTier?,
    selectedGpu: GpuFamily?,
    windowsIso: File?,
    virtioIso: File?,
    onToggleGpu: (Boolean) -> Unit,
    onToggleAuto: (Boolean) -> Unit,
    onSelectTier: (RamTier) -> Unit,
    onSelectGpu: (GpuFamily) -> Unit,
    onImport: (String) -> Unit,
    downloadProgress: Float?,
    downloadMessage: String,
    downloadBusy: Boolean,
    onDownloadWindowsIso: () -> Unit,
    onDownloadVirtioIso: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onOpenDisplay: () -> Unit,
    onNotice: (String) -> Unit
) {
    val context = LocalContext.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "Device tier: ${profile?.tier?.label ?: "Detecting"}",
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    text = "Phone RAM: ${profile?.totalRamMb ?: 0} MB, Windows RAM: ${profile?.vmRamMb ?: 0} MB",
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    text = "vCPU: ${profile?.cores ?: 0} cores, tb-size: ${profile?.tbSizeMb ?: 0} MB, disk cache: ${profile?.diskCache ?: "-"}",
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    text = "GPU profile: ${profile?.gpuProfile ?: "-"}",
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    text = "Display: ${profile?.display ?: "-"}, GL ${profile?.mesaGlVersion ?: "-"}, " +
                        "thermal ${profile?.thermalLabel ?: "-"}",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = "Auto (Recommended)", style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = if (autoProfile) {
                            "Every flag is set for this phone: GPU, RAM, cores and display."
                        } else {
                            "Manual mode. Pick the RAM profile and GPU family below."
                        },
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Switch(checked = autoProfile, onCheckedChange = onToggleAuto, enabled = !running)
            }
        }

        if (!autoProfile) {
            ChipRow(
                title = "RAM profile",
                values = RamTier.values().toList(),
                selected = selectedTier ?: RamTier.MID,
                label = { it.label },
                onSelect = onSelectTier
            )
            ChipRow(
                title = "GPU family",
                values = GpuFamily.values().toList(),
                selected = selectedGpu ?: GpuFamily.UNISOC_POWERVR_GENERIC,
                label = { it.label.substringBefore(" (") },
                onSelect = onSelectGpu
            )
        }

        IsoRow(
            label = "Windows 11 ARM64 ISO",
            file = windowsIso,
            onImport = { onImport("windows") }
        )
        IsoRow(
            label = "VirtIO driver ISO",
            file = virtioIso,
            onImport = { onImport("virtio") }
        )

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(text = "Download from the internet", style = MaterialTheme.typography.titleSmall)
                OutlinedButton(
                    onClick = onDownloadWindowsIso,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !running && !downloadBusy
                ) {
                    Text("Download Win11 ARM64 ISO")
                }
                OutlinedButton(
                    onClick = onDownloadVirtioIso,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !running && !downloadBusy
                ) {
                    Text("Download VirtIO Drivers")
                }
                if (downloadProgress != null) {
                    LinearProgressIndicator(
                        progress = { downloadProgress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                if (downloadMessage.isNotBlank()) {
                    Text(
                        text = downloadMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    text = "The VirtIO ISO needs 1.5 GB free. The Windows 11 ARM64 ISO needs 8 GB free.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = "GPU acceleration", style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = if (gpuOn) "virtio-ramfb-gl with egl-headless" else "Setup mode: virtio-gpu-pci",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Switch(checked = gpuOn, onCheckedChange = onToggleGpu, enabled = !running)
            }
        }

        Button(
            onClick = { if (running) onStop() else onStart() },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (running) "Stop Windows VM" else "Start Windows VM")
        }

        Button(
            onClick = onOpenDisplay,
            modifier = Modifier.fillMaxWidth(),
            enabled = running
        ) {
            Text("Open Display")
        }

        OutlinedButton(
            onClick = { onNotice(openVnc(context, VmBridge.VNC_URL, "5900")) },
            modifier = Modifier.fillMaxWidth(),
            enabled = running
        ) {
            Text("Open in External App")
        }

        OutlinedButton(
            onClick = { onNotice(requestBatteryExemption(context)) },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Keep VM alive (ignore battery optimization)")
        }
    }
}

@Composable
private fun IsoRow(label: String, file: File?, onImport: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = label, style = MaterialTheme.typography.titleSmall)
                Text(
                    text = if (file == null) {
                        "Missing. Import a file of 7 GB or more."
                    } else {
                        "${file.name} - ${file.length() / MB} MB"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (file == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            OutlinedButton(onClick = onImport) {
                Text("Import")
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Tab 4: Logs and shared folder
// ---------------------------------------------------------------------------

@Composable
private fun LogsTab(logs: List<String>, sharedPath: String, engineLabel: String) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(text = "Shared folder", style = MaterialTheme.typography.titleSmall)
        Text(
            text = "$sharedPath\nWindows sees this as Z: (Wine) or a USB drive (VM).",
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace
        )
        Text(
            text = "$engineLabel - console (last ${logs.size} lines)",
            style = MaterialTheme.typography.titleSmall
        )
        Surface(modifier = Modifier.fillMaxSize(), color = Color.Black) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(8.dp)
            ) {
                if (logs.isEmpty()) {
                    Text(
                        text = "No output yet.",
                        color = Color(0xFF7CFC9E),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp
                    )
                }
                logs.forEach { line ->
                    Text(
                        text = line,
                        color = Color(0xFF7CFC9E),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Small shared pieces
// ---------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun <T> ChipRow(
    title: String,
    values: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(text = title, style = MaterialTheme.typography.titleSmall)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            values.forEach { value ->
                FilterChip(
                    selected = value == selected,
                    onClick = { onSelect(value) },
                    label = { Text(label(value)) }
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

/** Writes an .rdp file and opens it through the FileProvider. Returns a user notice. */
private fun launchRdp(context: Context, app: WinAppEntry): String {
    return try {
        val dir = File(context.cacheDir, "rdp")
        if (!dir.exists()) dir.mkdirs()
        val safeName = app.name.replace(Regex("[^A-Za-z0-9]+"), "_").trim('_').ifEmpty { "app" }
        val file = File(dir, "$safeName.rdp")
        file.writeText(rdpBody(app))

        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
        var started = false
        var lastError: Throwable? = null
        for (mime in listOf("application/rdp", "application/x-rdp")) {
            try {
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mime)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                started = true
                break
            } catch (t: Throwable) {
                lastError = t
            }
        }
        if (started) {
            "Opening ${app.name}..."
        } else {
            "No Remote Desktop client found. Install aFreeRDP or Microsoft Windows App. (${lastError?.message})"
        }
    } catch (t: Throwable) {
        "Could not launch ${app.name}: ${t.message}"
    }
}

private fun rdpBody(app: WinAppEntry): String = buildString {
    append("full address:s:").append(VmBridge.RDP_HOST).append("\r\n")
    append("username:s:").append(WinBoatProvisioner.GUEST_USER).append("\r\n")
    append("prompt for credentials:i:0\r\n")
    append("authentication level:i:0\r\n")
    append("enablecredsspsupport:i:0\r\n")
    append("negotiate security layer:i:0\r\n")
    append("desktopwidth:i:1280\r\n")
    append("desktopheight:i:800\r\n")
    append("session bpp:i:32\r\n")
    append("audiomode:i:0\r\n")
    append("redirectclipboard:i:1\r\n")
    append("smart sizing:i:1\r\n")
    if (app.exe.isNotBlank()) {
        append("remoteapplicationmode:i:1\r\n")
        append("remoteapplicationprogram:s:").append(app.exe).append("\r\n")
        append("remoteapplicationname:s:").append(app.name).append("\r\n")
        append("remoteapplicationcmdline:s:\r\n")
        append("disableremoteappcapscheck:i:1\r\n")
        append("alternate shell:s:rdpinit.exe\r\n")
        append("shell working directory:s:C:\\\r\n")
    } else {
        append("remoteapplicationmode:i:0\r\n")
        append("screen mode id:i:2\r\n")
    }
}

/** Copies a picked ISO next to the VM. Checks free space first, then renames atomically. */
private suspend fun importIso(context: Context, uri: Uri, destination: File): String =
    withContext(Dispatchers.IO) {
        val folder = destination.parentFile ?: return@withContext "Bad destination path."
        if (!folder.exists()) folder.mkdirs()

        val free = AndroWinPaths.freeBytes(folder)
        if (free < WindowsVmService.MIN_ISO_FREE) {
            return@withContext "Not enough space. Need 7 GB free, found ${free / GB} GB."
        }

        val temp = File(folder, destination.name + ".tmp")
        if (temp.exists()) temp.delete()

        val copied: Long = try {
            val input = context.contentResolver.openInputStream(uri)
                ?: return@withContext "Cannot open the selected file. Pick it again."
            input.use { source ->
                FileOutputStream(temp).use { output ->
                    source.copyTo(output, 1 shl 20)
                }
            }
        } catch (t: Throwable) {
            temp.delete()
            return@withContext "Import failed: ${t.message}"
        }

        if (copied <= 0L) {
            temp.delete()
            return@withContext "Import failed: the file is empty or not readable."
        }

        if (destination.exists()) destination.delete()
        if (!temp.renameTo(destination)) {
            try {
                temp.copyTo(destination, overwrite = true)
                temp.delete()
            } catch (t: Throwable) {
                temp.delete()
                return@withContext "Import failed while renaming: ${t.message}"
            }
        }
        "Imported ${destination.name} (${copied / MB} MB)."
    }

/** Copies a picked .exe into workDir/Games and selects it for the Wine engine. */
private suspend fun importExe(context: Context, uri: Uri): String = withContext(Dispatchers.IO) {
    val folder = File(AndroWinPaths.workDir(context), "Games")
    if (!folder.exists()) folder.mkdirs()

    val free = AndroWinPaths.freeBytes(folder)
    if (free < 512L * 1024L * 1024L) {
        return@withContext "Not enough space. Need 512 MB free, found ${free / MB} MB."
    }

    var name = displayName(context, uri)
    if (!name.lowercase().endsWith(".exe")) name = "$name.exe"
    val destination = File(folder, name)
    val temp = File(folder, "$name.tmp")
    if (temp.exists()) temp.delete()

    val copied: Long = try {
        val input = context.contentResolver.openInputStream(uri)
            ?: return@withContext "Cannot open the selected file."
        input.use { source ->
            FileOutputStream(temp).use { output ->
                source.copyTo(output, 1 shl 20)
            }
        }
    } catch (t: Throwable) {
        temp.delete()
        return@withContext "Game import failed: ${t.message}"
    }

    if (copied <= 0L) {
        temp.delete()
        return@withContext "Game import failed: the file is empty."
    }

    if (destination.exists()) destination.delete()
    if (!temp.renameTo(destination)) {
        try {
            temp.copyTo(destination, overwrite = true)
            temp.delete()
        } catch (t: Throwable) {
            temp.delete()
            return@withContext "Game import failed while renaming: ${t.message}"
        }
    }

    WineBridge.gameExe.value = destination.absolutePath
    "Imported ${destination.name} (${copied / MB} MB)."
}

private fun displayName(context: Context, uri: Uri): String {
    return try {
        val cursor = context.contentResolver.query(uri, null, null, null, null)
        cursor?.use {
            val index = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && it.moveToFirst()) {
                val value = it.getString(index)
                if (!value.isNullOrBlank()) return value
            }
        }
        uri.lastPathSegment ?: "game.exe"
    } catch (t: Throwable) {
        uri.lastPathSegment ?: "game.exe"
    }
}

private fun openVnc(context: Context, url: String, port: String): String {
    return try {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        "Opening the VNC client for 127.0.0.1:$port."
    } catch (t: Throwable) {
        "No VNC app found. Install AVNC or bVNC, then connect to 127.0.0.1:$port."
    }
}

private fun requestBatteryExemption(context: Context): String {
    return try {
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (power?.isIgnoringBatteryOptimizations(context.packageName) == true) {
            return "Battery optimization is already off for AndroWin."
        }
        val intent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:" + context.packageName)
        )
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        "Confirm the dialog so Android does not stop the engine."
    } catch (t: Throwable) {
        try {
            val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(fallback)
            "Select AndroWin in the list and allow it to run in the background."
        } catch (e: Throwable) {
            "Open Settings > Battery > AndroWin and turn off optimization."
        }
    }
}

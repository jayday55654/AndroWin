# AndroWin

AndroWin gives an unrooted Android ARM64 phone two local Windows engines:

1. **QEMU desktop VM** - a full Windows 11 ARM64 desktop (WinBoat style), with
   unattended setup, a guest agent, an app grid and a shared folder.
2. **Wine game runner** - one Windows `.exe` game through Wine, Box64 and PRoot,
   with a virtual screen on port 5901.

Everything runs on the phone. There is no PC, no server and no root.

> **Read this first.** Android gives apps no hardware virtualization, so the QEMU
> engine uses software emulation (TCG). Windows 11 ARM64 is slow: light tasks on a
> flagship, hours to install on a 4 GB phone. The Wine engine is much faster but
> only runs games that Wine supports. Android cannot run x86 Windows at a usable
> speed.

## Tabs

| Tab | What it does |
| --- | --- |
| **Games** | Import an `.exe`, pick GPU driver, graphics API and Box64 preset, start or stop the Wine engine, open the built-in display (VNC 5901) |
| **Apps** | Windows app grid: 2-column cards, built-in cards plus apps from the guest agent on `127.0.0.1:7148/apps`, each opens as a RemoteApp `.rdp` |
| **VM** | Hardware tier, ISO importers, GPU switch, start/stop the Windows VM, built-in display (VNC 5900), battery exemption |
| **Logs** | Live console of the running engine and the `SharedStorage` path |

Both engines ask `EngineLock` before they start, so only one runs at a time. That
keeps a 4 GB phone from dying when both try to claim RAM.

## Requirements

- Android 8.0 (API 26) or newer, `arm64-v8a`, 4 GB RAM minimum.
- About 12 GB free storage for the VM (7 GB ISO + sparse 40 GB disk).
- Windows 11 ARM64 ISO from Microsoft, and optionally `virtio-win.iso`.
- aFreeRDP or Microsoft Windows App for the app grid.
- No VNC app is needed: AndroWin has a built-in RFB 3.8 viewer with touch input.
  AVNC or bVNC is optional, for the "Open in External App" button.

## Install the APK

1. Download `AndroWin-Full-arm64-debug.apk` from the
   [latest release](https://github.com/jayday55654/AndroWin/releases/latest).
2. Install it on an arm64 phone with Android 8.0 or newer. A 32-bit phone cannot
   install it.
3. Android 14 and newer show "built for an older version of Android". Tap
   **Install anyway**. The app targets Android 9 on purpose.
4. Allow notifications when the app asks. The VM and the game engine show their
   progress in the notification.
5. Free at least 8 GB before you download the Windows 11 ARM64 ISO.

## Build

```bash
# 0. Nothing to fetch: gradlew and gradle/wrapper/gradle-wrapper.jar are committed

# 1. Stage the native payload
python3 scripts/pack_jni_libs.py --source /path/to/arm64-payload

# 2. Build
./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

CI: `.github/workflows/build-apk.yml` runs `scripts/fetch_and_pack_cloud.py`, then
builds with Gradle 8.9 and JDK 17, and uploads `AndroWin-Full-arm64-debug`. The
APK from CI already holds the payload, so the phone needs no Termux setup.

The release tag sets the app version: `v1.0.3` builds an APK that reports
version `1.0.3`. CI passes `-PappVersionName=<tag>`; a local build without it
keeps `1.0.0`.

### Cloud payload

```bash
# On any Linux x86_64 machine, or in GitHub Actions
python3 scripts/fetch_and_pack_cloud.py
```

This script reads the Termux APT indexes (main, x11, tur), resolves the packages
and their dependencies, extracts the `.deb` files, pads both firmware files to
64 MB, patches every binary with `patchelf`, and writes the result to
`app/src/main/jniLibs/arm64-v8a/` and `app/src/main/assets/`. It needs `patchelf`
and `readelf`.

`box64` is not published in the Termux APT repositories, so the script skips it
with a warning. Wine then runs without the box64 layer.

### Payload

| Payload file | Packed as | Engine |
| --- | --- | --- |
| `qemu-system-aarch64` | `libqemu-system-aarch64.so` | QEMU |
| `qemu-img` | `libqemu-img.so` | QEMU |
| `edk2-aarch64-code.fd`, `edk2-arm-vars.fd` | `libedk2-*.fd.so` or `assets/` | QEMU |
| `libvirglrenderer.so`, `libepoxy.so` | same | QEMU GPU mode |
| `libEGL_angle.so`, `libGLESv2_angle.so` | `libEGL.so`, `libGLESv2.so` | QEMU GPU mode |
| `swtpm`, `swtpm_setup`, `libtpms.so` | `libswtpm.so` and so on | QEMU (optional TPM) |
| `wine`, `box64`, `box86`, `proot` | `libwine.so`, `libbox64.so`, ... | Wine |
| `Xvfb`, `x11vnc` | `libXvfb.so`, `libx11vnc.so` | Wine (screen) |
| `turnip_icd.aarch64.json` | `assets/` | Wine (Turnip) |
| `plugins/libqemu-*-plugin.so` | same | QEMU (optional) |

`pack_jni_libs.py` needs `patchelf` and `readelf`. It runs
`patchelf --remove-rpath --set-soname --replace-needed` and then checks every
`DT_NEEDED` entry. A missing dependency fails the run.

## How the QEMU engine works

1. Checks the ABI, then reads `ActivityManager.MemoryInfo`.
2. Picks a tier, creates the sparse `qcow2` disk when missing, and pads both
   pflash files to 64 MB.
3. Writes `unattend_oem/` on a fresh install and attaches it read-only.
4. Starts QEMU: `-accel tcg,thread=multi,tb-size=<MB>` before `-M` and `-cpu`,
   then the disks, the shared FAT folder, the install media and the QMP socket.
5. Polls `http://127.0.0.1:7148/health`. The first success marks Windows as
   installed, so the next start boots from disk only.
6. Stop sends `system_powerdown` on `cacheDir/qmp.sock`, waits 12 seconds, then
   ends the process.

### Tier scaling

| Tier | Phone RAM | Windows RAM | vCPU | tb-size | Disk cache |
| --- | --- | --- | --- | --- | --- |
| Low-End | 4096 MB or less | 1536 MB | 2 | 128 | `writethrough` |
| Mid-Range | 4097-8192 MB | 45% (2048-3680 MB) | 4 | 512 | `writethrough` under 6 GB, else `writeback` |
| Flagship | above 8192 MB | 50%, max 6144 MB | 6 | 1024 | `writeback` |

## How the Wine engine works

1. Takes `EngineLock` with the name `wine`.
2. Creates `workDir/wine_prefix` (`drive_c`, `dosdevices`) and links
   `dosdevices/z:` to `workDir/SharedStorage`.
3. Starts `Xvfb :1` and `x11vnc -rfbport 5901` when those binaries are staged.
4. Builds the environment: `DISPLAY=:1`, `WINEPREFIX`, `WINEDLLOVERRIDES` for the
   chosen graphics API, Box64 dynarec flags for the chosen preset, and the GPU
   driver variables (`Turnip`/`Zink`, `Vortek`, or `VirGL/ANGLE`).
5. Runs `proot -r workDir/rootfs ... wine <game.exe>` when a rootfs exists, else
   runs `wine` from `nativeLibraryDir` directly.
6. Stop destroys the game process, then Xvfb and x11vnc.

The shared folder is a symlink, not SMB. QEMU never uses `smb=` either, because
Android has no `/usr/sbin/smbd`; both engines hand the folder over as a mounted
drive or a symlink.

## First run

1. **VM tab**: import `windows11_arm64.iso`, keep GPU acceleration off, tap
   **Start Windows VM**, watch the **Logs** tab.
2. Watch the install on the VNC screen, or wait for the Apps tab to find the
   guest agent. TCG setup takes 30 minutes to several hours.
3. **Apps tab**: tap a card. Install aFreeRDP when Android asks for an app.
4. **Games tab**: import an `.exe`, leave `Auto` + `DXVK` + `Balanced`, tap
   **Start game**, then open the game screen on VNC 5901.

## Known limits

- TCG only: no KVM, no GPU passthrough.
- `targetSdk` is 28 on purpose. Android 10+ `untrusted_app` rules allow
  `execve()` on `nativeLibraryDir` only for legacy targets. The app uses the
  Storage Access Framework and asks for no storage permission.
- The guest agent serves localhost only; the port forward binds to `127.0.0.1`.
- OEM battery savers can still kill background work. Allow AndroWin in the OEM
  battery settings too.

## Layout

```
app/src/main/java/com/jayday/androwin/
  EngineLock.kt           one engine at a time
  WinBoatProvisioner.kt   autounattend.xml, setup.ps1, agent.ps1
  WindowsVmService.kt     QEMU desktop VM
  WineGameService.kt      Wine + Box64 + PRoot game runner
  MainActivity.kt         4-tab Compose UI
app/src/main/res/xml/file_paths.xml
scripts/pack_jni_libs.py
.github/workflows/build-apk.yml
```

## Licence note

Windows is a Microsoft product. Use your own licensed ISO. AndroWin only starts
the engine.

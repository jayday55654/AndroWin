AndroWin - Windows 11 ARM64 on an ARM64 Android phone, with no Termux setup.

`AndroWin-Full-arm64-debug.apk` holds QEMU, the 64 MB UEFI firmware,
VirtIO/ANGLE and the Wine game engine. The app also downloads the
Windows 11 ARM64 ISO and the VirtIO driver ISO for you.

### Install

1. This APK runs on **arm64 phones only**. A 32-bit phone cannot install it.
2. Use **Android 8.0 or newer**.
3. Android 14 and newer show "built for an older version of Android". Tap
   **Install anyway**.
4. **Allow notifications** when the app asks. The VM and the game engine show
   their progress in the notification.
5. Free at least **8 GB** before you download the Windows 11 ARM64 ISO.

### Supported phone chips

| Chip vendor | Families | GPU path |
| --- | --- | --- |
| Qualcomm Snapdragon | 4/6/7/8 series | Adreno modern or legacy: Turnip Vulkan, GL 4.3 or 3.3 |
| MediaTek | Dimensity and Helio | Mali: Vortek system Vulkan, never Turnip, GL 3.3 |
| Samsung Exynos | Xclipse (RDNA) | Vortek system Vulkan, GL 4.1 |
| Google Tensor | Tensor G1-G5 | Mali: Vortek system Vulkan, GL 3.3 |
| Unisoc | T-series and entry chips | PowerVR/ANGLE with WineD3D, GL 3.3 |

RAM tiers: 3 GB class (1280 MB VM, 960x540), 4 GB (1536 MB, 1024x576),
6-8 GB (45%, 1280x720), 12 GB and more (50% up to 6144 MB, 1600x900).

"Auto (Recommended)" reads the GPU and the RAM of the phone and sets
every engine flag. Advanced users can change the tier, the GPU family,
the graphics API and the Box64 preset by hand.

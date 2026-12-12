#!/usr/bin/env python3
"""
pack_jni_libs.py - stage the Termux ARM64 payload into app/src/main/jniLibs/arm64-v8a
so Gradle packs it and Android extracts it to applicationInfo.nativeLibraryDir.
That directory is one of the few places Android 10+ lets us call execve() from.

Covered payload:
  QEMU desktop VM : qemu-system-aarch64, qemu-img, edk2 firmware, virtio/qemu plugins
  Graphics        : libvirglrenderer, libepoxy, ANGLE (libEGL.so / libGLESv2.so)
  TPM             : swtpm, swtpm_setup, libtpms
  Wine games      : wine, wine64, box64, box86, proot, Xvfb, x11vnc, crypto/ssl libs

Android only extracts files that match lib*.so from jniLibs, so binaries are
renamed (qemu-system-aarch64 -> libqemu-system-aarch64.so). The app looks for
both names at runtime.

Usage:
    python3 scripts/pack_jni_libs.py --source /path/to/arm64-payload
    python3 scripts/pack_jni_libs.py --source ./payload --dry-run

Requirements: patchelf, readelf.
"""

import argparse
import os
import shutil
import subprocess
import sys

REQUIRED_TOOLS = ("patchelf", "readelf")

# Executables: payload basename -> packed basename
EXECUTABLES = {
    # QEMU desktop VM
    "qemu-system-aarch64": "libqemu-system-aarch64.so",
    "qemu-img": "libqemu-img.so",
    # TPM 2.0
    "swtpm": "libswtpm.so",
    "swtpm_setup": "libswtpm_setup.so",
    # Wine game runner
    "wine": "libwine.so",
    "wine64": "libwine64.so",
    "box64": "libbox64.so",
    "box86": "libbox86.so",
    "proot": "libproot.so",
    "Xvfb": "libXvfb.so",
    "x11vnc": "libx11vnc.so",
}

# Files that must exist for a given engine. Missing ones are reported.
REQUIRED_FOR_QEMU = ("qemu-system-aarch64", "qemu-img")
REQUIRED_FOR_WINE = ("wine",)

# Shared libraries shipped under their own name.
SHARED_LIBS = [
    "libvirglrenderer.so",
    "libvirglrenderer.so.1",
    "libepoxy.so",
    "libepoxy.so.0",
    "libtpms.so",
    "libtpms.so.0",
    "libcrypto.so.3",
    "libssl.so.3",
    "libvulkan_turnip.so",
    "libvulkan_wrapper.so",
]

# ANGLE builds for Android use different names; QEMU wants the plain names.
ANGLE_OVERRIDES = {
    "libEGL_angle.so": "libEGL.so",
    "libGLESv2_angle.so": "libGLESv2.so",
}

# UEFI firmware for -drive if=pflash.
FIRMWARE = {
    "edk2-aarch64-code.fd": "libedk2-aarch64-code.fd.so",
    "edk2-arm-vars.fd": "libedk2-arm-vars.fd.so",
}

# Turnip ICD goes to assets/ because the driver reads it as a JSON file.
ICD_FILES = ["turnip_icd.aarch64.json"]

# Libraries that every Android device (or the ROM) provides.
ANDROID_SYSTEM_LIBS = {
    "libc.so", "libm.so", "libdl.so", "liblog.so", "libz.so", "libz.so.1",
    "libstdc++.so", "libandroid.so", "libjnigraphics.so", "libGLESv2.so",
    "libGLESv3.so", "libEGL.so", "libvulkan.so", "libOpenSLES.so",
    "libc++_shared.so", "ld-android.so", "libnativewindow.so",
    "libsync.so", "libui.so", "libhardware.so",
}


def die(message):
    print("ERROR: " + message, file=sys.stderr)
    sys.exit(1)


def check_tools():
    missing = [tool for tool in REQUIRED_TOOLS if shutil.which(tool) is None]
    if missing:
        die("missing required tool(s): " + ", ".join(missing) +
            "\nInstall them first, e.g.: sudo apt-get install -y patchelf binutils")


def run(cmd):
    result = subprocess.run(cmd, capture_output=True, text=True)
    if result.returncode != 0:
        raise RuntimeError("command failed: %s\n%s" % (" ".join(cmd), result.stderr.strip()))
    return result.stdout


def find_file(source, name):
    for root, _dirs, files in os.walk(source):
        if name in files:
            return os.path.join(root, name)
    return None


def find_plugins(source):
    found = []
    for root, _dirs, files in os.walk(source):
        if os.path.basename(root) != "plugins":
            continue
        for name in files:
            if name.startswith("lib") and name.endswith(".so"):
                found.append(os.path.join(root, name))
    return found


def read_needed(path):
    output = run(["readelf", "-d", path])
    needed = []
    for line in output.splitlines():
        if "(NEEDED)" not in line or "[" not in line or "]" not in line:
            continue
        needed.append(line[line.index("[") + 1: line.index("]")])
    return needed


def patch(path, soname, replace, dry_run):
    if dry_run:
        print("  [dry-run] patchelf --remove-rpath --set-soname %s %s" % (soname, path))
        return
    commands = [
        ["patchelf", "--remove-rpath", path],
        ["patchelf", "--set-soname", soname, path],
    ]
    for old, new in replace.items():
        commands.append(["patchelf", "--replace-needed", old, new, path])
    for cmd in commands:
        try:
            run(cmd)
        except RuntimeError as error:
            print("  warning: " + str(error).splitlines()[0])


def main():
    parser = argparse.ArgumentParser(description="Stage the AndroWin native payload.")
    parser.add_argument("--source", default="./payload",
                        help="Directory with the arm64 build (default: ./payload)")
    parser.add_argument("--dest", default="app/src/main/jniLibs/arm64-v8a",
                        help="jniLibs destination directory")
    parser.add_argument("--assets", default="app/src/main/assets",
                        help="assets destination for the Turnip ICD json")
    parser.add_argument("--dry-run", action="store_true", help="Show the work, write nothing.")
    args = parser.parse_args()

    check_tools()

    source = os.path.abspath(args.source)
    dest = os.path.abspath(args.dest)
    assets_dir = os.path.abspath(args.assets)
    if not os.path.isdir(source):
        die("source directory does not exist: " + source)

    if not args.dry_run:
        os.makedirs(dest, exist_ok=True)

    staged = {}
    not_found = []

    for name, packed in EXECUTABLES.items():
        found = find_file(source, name)
        if found is None:
            not_found.append(name)
            continue
        staged[packed] = found

    for name in SHARED_LIBS:
        found = find_file(source, name)
        if found is not None:
            staged[name] = found

    for name, packed in ANGLE_OVERRIDES.items():
        found = find_file(source, name)
        if found is not None:
            staged[packed] = found

    for plugin in find_plugins(source):
        staged[os.path.basename(plugin)] = plugin

    for name, packed in FIRMWARE.items():
        found = find_file(source, name)
        if found is not None:
            staged[packed] = found

    missing_qemu = [n for n in REQUIRED_FOR_QEMU if n in not_found]
    if missing_qemu:
        die("QEMU engine needs: " + ", ".join(missing_qemu))
    if "wine" in not_found:
        print("note: no wine binary found. The Wine game engine stays disabled.")
    if "box64" in not_found:
        print("note: no box64 found. 32/64-bit Windows games will not run.")

    # Keep the versioned names resolvable when only one variant is present.
    replace_needed = {}
    for name in list(staged.keys()):
        if name.startswith("libcrypto.so"):
            replace_needed["libcrypto.so.3"] = name
        if name.startswith("libssl.so"):
            replace_needed["libssl.so.3"] = name

    print("Staging %d file(s) -> %s" % (len(staged), dest))

    for packed_name, src_path in sorted(staged.items()):
        target = os.path.join(dest, packed_name)
        is_firmware = src_path.endswith(".fd")
        print("  %s  <-  %s" % (packed_name, os.path.relpath(src_path, source)))
        if args.dry_run:
            continue
        shutil.copy2(src_path, target)
        os.chmod(target, 0o755)
        if is_firmware:
            continue
        if packed_name.endswith(".so"):
            patch(target, packed_name, replace_needed, dry_run=False)

    for name in ICD_FILES:
        found = find_file(source, name)
        if found is None:
            continue
        print("  assets/%s  <-  %s" % (name, os.path.relpath(found, source)))
        if args.dry_run:
            continue
        os.makedirs(assets_dir, exist_ok=True)
        shutil.copy2(found, os.path.join(assets_dir, name))

    if args.dry_run:
        print("Dry run complete.")
        return 0

    # ---- verification: every DT_NEEDED entry must resolve ----
    present = set(os.listdir(dest))
    broken = {}
    for packed_name in sorted(present):
        path = os.path.join(dest, packed_name)
        if packed_name.endswith(".fd.so") or not os.path.isfile(path):
            continue
        try:
            needed = read_needed(path)
        except RuntimeError as error:
            print("warning: readelf failed on %s (%s)" % (packed_name, error))
            continue
        for dep in needed:
            if dep in present or dep in ANDROID_SYSTEM_LIBS:
                continue
            if dep.startswith("ld-android") or dep.startswith("libc.so"):
                continue
            broken.setdefault(packed_name, []).append(dep)

    if broken:
        print("")
        print("Broken DT_NEEDED references:")
        for owner, deps in sorted(broken.items()):
            print("  %s -> %s" % (owner, ", ".join(sorted(set(deps)))))
        print("")
        print("Copy the missing libraries into the payload directory and run again.")
        return 1

    print("")
    print("OK: %d file(s) staged, zero broken DT_NEEDED references." % len(staged))
    print("Rebuild with: ./gradlew assembleDebug")
    return 0


if __name__ == "__main__":
    sys.exit(main())

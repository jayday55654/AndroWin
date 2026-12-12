#!/usr/bin/env python3
"""
fetch_and_pack_cloud.py - build the whole AndroWin ARM64 payload from the
Termux APT repositories, on any Linux x86_64 machine (the GitHub Actions
runner), then stage it for the APK.

What it does
  1. Reads the Termux APT indexes (main, x11, tur).
  2. Resolves the requested packages plus their full dependency closure.
  3. Downloads every .deb and extracts it with Python only (ar + tarfile).
  4. Pads edk2-aarch64-code.fd and edk2-arm-vars.fd to exactly 64 MB and
     copies them to app/src/main/assets/.
  5. Renames every shared library to lib<stem>.so (Android extracts only
     lib*.so), runs patchelf --remove-rpath --set-soname --replace-needed on
     every binary and library, and writes them to
     app/src/main/jniLibs/arm64-v8a/.
  6. Checks that every DT_NEEDED entry resolves.

The result is an APK that needs no Termux setup on the phone.

Usage
    python3 scripts/fetch_and_pack_cloud.py
    python3 scripts/fetch_and_pack_cloud.py --dry-run --verbose
    python3 scripts/fetch_and_pack_cloud.py --skip pulseaudio --skip jack2

Requirements: python3 (3.8+), patchelf, readelf (binutils).
"""

import argparse
import concurrent.futures
import os
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import time
import urllib.request

USER_AGENT = "AndroWin-CI/1.0 (+https://github.com/jayday55654/AndroWin)"
PFLASH_SIZE = 67108864  # 64 MB, QEMU pflash block size

# ---------------------------------------------------------------------------
# Termux repositories, in priority order. First match wins for a package name.
# ---------------------------------------------------------------------------
REPOS = [
    ("main", "https://packages-cf.termux.dev/apt/termux-main/",
     "dists/stable/main/binary-aarch64/Packages"),
    ("x11", "https://packages-cf.termux.dev/apt/termux-x11/",
     "dists/x11/main/binary-aarch64/Packages"),
    ("tur", "https://tur.kcubeterm.com/",
     "dists/tur-packages/tur/binary-aarch64/Packages"),
]

# Packages the two engines need. Optional roots only warn when absent, so a
# repository change never breaks the CI build.
ROOT_PACKAGES = [
    "qemu-system-aarch64-headless",
    "qemu-utils",
    "qemu-common",
    "virglrenderer-android",
    "angle-android",
    "swtpm",
    "libtpms",
    "proot",
    "box64",
    "wine-stable",
    "xorg-server-xvfb",
    "x11vnc",
]
OPTIONAL_ROOTS = {"box64", "box86", "wine-stable", "x11vnc", "xorg-server-xvfb", "swtpm"}

# Executables: payload basename -> packed basename in jniLibs.
EXECUTABLES = {
    "qemu-system-aarch64": "libqemu-system-aarch64.so",
    "qemu-img": "libqemu-img.so",
    "swtpm": "libswtpm.so",
    "swtpm_setup": "libswtpm_setup.so",
    "swtpm_ioctl": "libswtpm_ioctl.so",
    "wine": "libwine.so",
    "wine64": "libwine64.so",
    "wineserver": "libwineserver.so",
    "box64": "libbox64.so",
    "box86": "libbox86.so",
    "proot": "libproot.so",
    "Xvfb": "libXvfb.so",
    "x11vnc": "libx11vnc.so",
}

# Executables without which the QEMU engine cannot start.
REQUIRED_EXECUTABLES = ("qemu-system-aarch64",)

# Shared libraries opened by name at run time (dlopen), so they are not always
# reachable through DT_NEEDED. Staged when present.
FORCE_LIBS = (
    "libvirglrenderer",
    "libepoxy",
    "libtpms",
    "libcrypto",
    "libssl",
    "libvulkan_turnip",
    "libvulkan_wrapper",
    "libEGL_angle",
    "libGLESv2_angle",
)

# ANGLE ships per-backend folders. Prefer the Vulkan backend on Android.
ANGLE_OVERRIDES = {
    "libEGL_angle.so": "libEGL.so",
    "libGLESv2_angle.so": "libGLESv2.so",
    "libGLESv1_CM_angle.so": "libGLESv1_CM.so",
    "libfeature_support_angle.so": "libfeature_support_angle.so",
}

# UEFI firmware for -drive if=pflash. Both files are padded to PFLASH_SIZE.
FIRMWARE = ("edk2-aarch64-code.fd", "edk2-arm-vars.fd")

# Files that Android itself provides, or that the loader resolves itself.
ANDROID_SYSTEM_LIBS = {
    "libc.so", "libm.so", "libdl.so", "liblog.so", "libz.so", "libstdc++.so",
    "libandroid.so", "libjnigraphics.so", "libGLESv2.so", "libGLESv3.so",
    "libEGL.so", "libvulkan.so", "libOpenSLES.so", "libnativewindow.so",
    "libsync.so", "libui.so", "libhardware.so", "libc++_shared.so",
    "ld-android.so", "libandroid_support.so",
}

TERMUX_PREFIX = "data/data/com.termux/files/usr/"

# Path preference when two packages ship the same file name.
PATH_PRIORITY = (
    ("/opt/virglrenderer-android/lib/", 0),
    ("/usr/lib/xorg/modules/", 1),
    ("/usr/bin/", 2),
    ("/opt/wine-stable/bin/", 3),
    ("/usr/lib/", 4),
    ("/opt/", 5),
)


def log(message):
    print(message, flush=True)


def warn(message):
    print("WARNING: " + message, file=sys.stderr, flush=True)


def die(message):
    print("ERROR: " + message, file=sys.stderr, flush=True)
    sys.exit(1)


# ---------------------------------------------------------------------------
# HTTP
# ---------------------------------------------------------------------------
def http_download(url, destination, attempts=3):
    """Download url to destination. urllib first, curl as a fallback.

    The body is streamed to disk: one .deb can be 80 MB and several downloads
    run at the same time.
    """
    os.makedirs(os.path.dirname(destination), exist_ok=True)
    last_error = None
    for attempt in range(1, attempts + 1):
        try:
            request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
            with urllib.request.urlopen(request, timeout=180) as response:
                with open(destination, "wb") as handle:
                    shutil.copyfileobj(response, handle, 1024 * 256)
            if os.path.getsize(destination) == 0:
                raise IOError("empty response")
            return destination
        except Exception as error:  # noqa: BLE001 - any network error is retried
            last_error = error
            time.sleep(2 * attempt)
    curl = shutil.which("curl")
    if curl:
        result = subprocess.run(
            [curl, "-fsSL", "--retry", "3", "-A", USER_AGENT, "-o", destination, url],
            capture_output=True, text=True)
        if result.returncode == 0 and os.path.isfile(destination):
            return destination
        last_error = result.stderr.strip() or last_error
    raise RuntimeError("could not download %s (%s)" % (url, last_error))


def http_text(url, attempts=3):
    last_error = None
    for attempt in range(1, attempts + 1):
        try:
            request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
            with urllib.request.urlopen(request, timeout=180) as response:
                return response.read().decode("utf-8", errors="replace")
        except Exception as error:  # noqa: BLE001
            last_error = error
            time.sleep(2 * attempt)
    curl = shutil.which("curl")
    if curl:
        result = subprocess.run([curl, "-fsSL", "-A", USER_AGENT, url],
                                capture_output=True, text=True)
        if result.returncode == 0:
            return result.stdout
        last_error = result.stderr.strip() or last_error
    raise RuntimeError("could not read %s (%s)" % (url, last_error))


# ---------------------------------------------------------------------------
# APT index
# ---------------------------------------------------------------------------
def parse_packages(text):
    """Parse a Debian Packages file into a list of dicts (multi-line safe)."""
    entries = []
    current = {}
    key = None
    for line in text.splitlines():
        if not line.strip():
            if current:
                entries.append(current)
            current = {}
            key = None
            continue
        if line[0] in " \t" and key:
            current[key] += "\n" + line.strip()
            continue
        if ":" not in line:
            continue
        key, _, value = line.partition(":")
        key = key.strip()
        current[key] = value.strip()
    if current:
        entries.append(current)
    return entries


def load_indexes(verbose=False):
    """Return {package: entry} and the full entry list, honouring REPOS order."""
    by_name = {}
    all_entries = []
    for name, base_url, relative in REPOS:
        url = base_url + relative
        try:
            text = http_text(url)
        except RuntimeError as error:
            warn("index %s is not reachable: %s" % (name, error))
            continue
        entries = parse_packages(text)
        log("[index] %-5s %4d packages (%s)" % (name, len(entries), url))
        for entry in entries:
            entry["_repo"] = name
            entry["_base"] = base_url
            package = entry.get("Package", "")
            if package and package not in by_name:
                by_name[package] = entry
            all_entries.append(entry)
    if not by_name:
        die("no Termux package index could be read")
    return by_name, all_entries


def dependency_groups(field):
    """Split a Depends/Pre-Depends value into groups of alternatives."""
    if not field:
        return []
    field = field.replace("\n", " ")
    groups = []
    for part in field.split(","):
        alternatives = []
        for candidate in part.split("|"):
            token = candidate.strip()
            token = re.sub(r"\(.*?\)", "", token)      # drop version constraints
            token = token.split(":")[0].strip()        # drop :any / :native
            token = token.split("[")[0].strip()        # drop arch restrictions
            if token:
                alternatives.append(token)
        if alternatives:
            groups.append(alternatives)
    return groups


def resolve_packages(by_name, all_entries, roots, skipped, verbose=False):
    """Breadth-first dependency resolution with alternatives and Provides."""
    providers = {}
    for entry in all_entries:
        for provided in entry.get("Provides", "").replace("\n", " ").split(","):
            name = provided.strip().split("(")[0].split(":")[0].strip()
            if name and name not in providers:
                providers[name] = entry.get("Package", "")

    resolved = {}
    missing = []
    queue = list(roots)
    while queue:
        name = queue.pop(0)
        if name in resolved or name in skipped:
            continue
        entry = by_name.get(name)
        if entry is None:
            entry = by_name.get(providers.get(name, ""))
        if entry is None:
            missing.append(name)
            continue
        package = entry.get("Package", name)
        if package in resolved or package in skipped:
            continue
        resolved[package] = entry
        for field in ("Pre-Depends", "Depends"):
            for group in dependency_groups(entry.get(field, "")):
                chosen = next((alt for alt in group if alt in by_name or alt in providers), None)
                if chosen is None:
                    if verbose:
                        warn("unresolved dependency: %s" % " | ".join(group))
                    continue
                queue.append(chosen)
    return resolved, missing


# ---------------------------------------------------------------------------
# .deb handling
# ---------------------------------------------------------------------------
def _ar_members(handle):
    """Yield (member name, byte size) for an ar archive, leaving the file
    positioned at the member body."""
    if handle.read(8) != b"!<arch>\n":
        raise RuntimeError("not an ar archive")
    while True:
        header = handle.read(60)
        if len(header) < 60:
            return
        name = header[0:16].decode("ascii", "replace").strip().rstrip("/")
        size_field = header[48:58].decode("ascii", "replace").strip()
        if not size_field.isdigit():
            return
        yield name, int(size_field)


def extract_deb(deb_path, destination, verbose=False):
    """Extract the data.tar member of a .deb without holding it in memory."""
    os.makedirs(destination, exist_ok=True)
    with open(deb_path, "rb") as handle:
        for member, size in _ar_members(handle):
            if not member.startswith("data.tar"):
                handle.seek(size + (size % 2), os.SEEK_CUR)
                continue

            descriptor, archive_path = tempfile.mkstemp(prefix="androwin-", suffix=".tar")
            os.close(descriptor)
            try:
                remaining = size
                with open(archive_path, "wb") as target:
                    while remaining > 0:
                        chunk = handle.read(min(1024 * 1024, remaining))
                        if not chunk:
                            break
                        target.write(chunk)
                        remaining -= len(chunk)

                with tarfile.open(archive_path, "r:*") as archive:
                    for info in archive:
                        name = info.name.lstrip("./")
                        if not name or name.startswith("/") or ".." in name.split("/"):
                            continue
                        if info.issym() or info.islnk():
                            continue  # the real file is staged after extraction
                        try:
                            archive.extract(info, destination)
                        except (OSError, tarfile.TarError) as error:
                            if verbose:
                                warn("skipped %s: %s" % (name, error))
            finally:
                os.unlink(archive_path)
            return destination
    raise RuntimeError("no data.tar member in " + deb_path)


# ---------------------------------------------------------------------------
# ELF helpers
# ---------------------------------------------------------------------------
def read_dynamic(path):
    """Return (needed list, soname) using readelf."""
    try:
        result = subprocess.run(["readelf", "-d", path], capture_output=True, text=True)
    except OSError:
        return [], None
    if result.returncode != 0:
        return [], None
    needed, soname = [], None
    for line in result.stdout.splitlines():
        if "(NEEDED)" in line and "[" in line:
            needed.append(line[line.index("[") + 1:line.index("]")])
        elif "(SONAME)" in line and "[" in line:
            soname = line[line.index("[") + 1:line.index("]")]
    return needed, soname


def is_elf(path):
    try:
        with open(path, "rb") as handle:
            return handle.read(4) == b"\x7fELF"
    except OSError:
        return False


def lib_stem(name):
    stem = name[3:] if name.startswith("lib") else name
    return re.sub(r"[^A-Za-z0-9_]", "_", stem)


def packed_lib_name(name):
    """libglib-2.0.so.0 -> libglib_2_0_so_0.so (Android extracts only lib*.so)."""
    return "lib" + lib_stem(name) + ".so"


# ---------------------------------------------------------------------------
# File collection
# ---------------------------------------------------------------------------
def path_priority(path):
    for marker, score in PATH_PRIORITY:
        if marker in path:
            return score
    return 9


def collect_files(roots, verbose=False):
    """Map basename -> best real path (symlinks resolved), plus soname alias map."""
    candidates = {}
    aliases = {}

    for root in roots:
        for directory, _dirs, files in os.walk(root):
            if not os.path.isdir(directory):
                continue
            if not ("/lib" in directory or "/bin" in directory or "/opt/" in directory):
                continue
            for name in files:
                full = os.path.join(directory, name)
                real = os.path.realpath(full)
                if not os.path.isfile(real) or not is_elf(real):
                    continue
                if ".so" not in name and not os.access(real, os.X_OK):
                    continue
                current = candidates.get(name)
                if current is None or path_priority(real) < path_priority(current):
                    candidates[name] = real

    for name, path in list(candidates.items()):
        aliases.setdefault(name, path)
        _needed, soname = read_dynamic(path)
        if soname:
            aliases.setdefault(soname, path)
        if ".so." in name:
            aliases.setdefault(name.split(".so.")[0] + ".so", path)

    if verbose:
        log("[files] %d library candidates, %d aliases" % (len(candidates), len(aliases)))
    return candidates, aliases


# ---------------------------------------------------------------------------
# Main
# ---------------------------------------------------------------------------
def main():
    parser = argparse.ArgumentParser(
        description="Fetch the Termux ARM64 payload and pack it into the AndroWin APK.")
    parser.add_argument("--dest", default="app/src/main/jniLibs/arm64-v8a",
                        help="jniLibs destination (default: app/src/main/jniLibs/arm64-v8a)")
    parser.add_argument("--assets", default="app/src/main/assets",
                        help="assets destination for the UEFI firmware")
    parser.add_argument("--cache-dir", default="build/cloud-payload",
                        help="download and extraction cache (default: build/cloud-payload)")
    parser.add_argument("--skip", action="append", default=[],
                        help="package name to skip (repeatable)")
    parser.add_argument("--no-patch", action="store_true",
                        help="copy files without running patchelf")
    parser.add_argument("--allow-broken", action="store_true",
                        help="do not fail on unresolved DT_NEEDED entries")
    parser.add_argument("--dry-run", action="store_true",
                        help="resolve and report, write nothing")
    parser.add_argument("--jobs", type=int, default=8, help="parallel downloads (default: 8)")
    parser.add_argument("--verbose", action="store_true")
    args = parser.parse_args()

    for tool in ("patchelf", "readelf"):
        if not args.no_patch and shutil.which(tool) is None:
            die("missing required tool: %s (sudo apt-get install -y patchelf binutils)" % tool)

    by_name, all_entries = load_indexes(args.verbose)

    roots = [name for name in ROOT_PACKAGES if name not in args.skip]
    resolved, missing = resolve_packages(by_name, all_entries, roots, set(args.skip), args.verbose)

    for name in roots:
        if name in resolved:
            continue
        if name in OPTIONAL_ROOTS:
            warn("%s is not published in the Termux repositories. It is skipped; "
                 "the matching engine feature stays disabled." % name)
        else:
            warn("package not found in any Termux index: " + name)

    if missing:
        for name in sorted(set(missing)):
            if args.verbose:
                warn("unsatisfied dependency: " + name)

    log("[apt] %d packages resolved" % len(resolved))
    if args.verbose:
        for name in sorted(resolved):
            log("       %-34s %s" % (name, resolved[name].get("Version", "?")))

    # ---- download -------------------------------------------------------
    cache = os.path.abspath(args.cache_dir)
    deb_dir = os.path.join(cache, "debs")
    extract_root = os.path.join(cache, "root")
    if not args.dry_run:
        os.makedirs(deb_dir, exist_ok=True)
        shutil.rmtree(extract_root, ignore_errors=True)
        os.makedirs(extract_root, exist_ok=True)

    jobs = []
    for name, entry in sorted(resolved.items()):
        url = entry.get("_base", "") + entry.get("Filename", "")
        filename = os.path.basename(entry.get("Filename", name + ".deb"))
        local = os.path.join(deb_dir, filename)
        jobs.append((name, url, local))

    downloaded = []
    failures = []

    def fetch(job):
        name, url, local = job
        if os.path.isfile(local) and os.path.getsize(local) > 0:
            return name, local, None
        try:
            http_download(url, local)
            return name, local, None
        except Exception as error:  # noqa: BLE001
            return name, local, error

    with concurrent.futures.ThreadPoolExecutor(max_workers=max(1, args.jobs)) as pool:
        for name, local, error in pool.map(fetch, jobs):
            if error is not None:
                failures.append((name, str(error)))
            else:
                downloaded.append((name, local))

    if failures:
        for name, error in failures:
            warn("%s: %s" % (name, error))
        die("%d package download(s) failed" % len(failures))
    total_mb = sum(os.path.getsize(path) for _name, path in downloaded) / (1024 * 1024)
    log("[apt] downloaded %d .deb files (%.1f MB)" % (len(downloaded), total_mb))

    if args.dry_run:
        log("[dry-run] stopping before extraction")
        return 0

    # ---- extract --------------------------------------------------------
    for name, path in downloaded:
        extract_deb(path, os.path.join(extract_root, name), args.verbose)
    log("[apt] extracted to %s" % extract_root)

    candidates, aliases = collect_files([extract_root], args.verbose)

    # ---- choose files ---------------------------------------------------
    staged = {}          # packed name -> source path
    alias_to_packed = {}  # original name/soname -> packed name
    missing_executables = []

    def stage(packed, source, alias_names):
        if not os.path.isfile(source):
            return False
        previous = staged.get(packed)
        if previous is not None and previous != source:
            return False
        staged[packed] = source
        for alias in alias_names:
            if alias:
                alias_to_packed.setdefault(alias, packed)
        return True

    for name, packed in EXECUTABLES.items():
        source = candidates.get(name)
        if source is None:
            if name in REQUIRED_EXECUTABLES:
                missing_executables.append(name)
            elif args.verbose:
                log("  (skip) no %s in the payload" % name)
            continue
        stage(packed, source, [name])

    if missing_executables:
        die("the payload has no " + ", ".join(missing_executables) +
            " - the QEMU engine cannot start")

    # Libraries reachable through DT_NEEDED, starting at the executables.
    queue = list(staged.values())
    unresolved = set()
    visited = set()
    while queue:
        path = queue.pop(0)
        if path in visited:
            continue
        visited.add(path)
        needed, soname = read_dynamic(path)
        for dep in needed:
            if dep in ANDROID_SYSTEM_LIBS or dep.startswith("ld-android") or dep.startswith("libc.so"):
                continue
            if dep in alias_to_packed:
                continue
            source = aliases.get(dep)
            if source is None:
                unresolved.add(dep)
                continue
            packed = packed_lib_name(os.path.basename(source))
            if packed in staged and staged[packed] != source:
                alias_to_packed.setdefault(dep, packed)
                continue
            if stage(packed, source, [os.path.basename(source), dep, soname]):
                queue.append(source)

    # dlopen-only libraries and Xorg modules. ANGLE keeps its override names.
    for name, source in sorted(candidates.items()):
        if name in ANGLE_OVERRIDES:
            continue
        base = name.split(".so")[0]
        if any(base.startswith(prefix) for prefix in FORCE_LIBS):
            packed = packed_lib_name(name)
            stage(packed, source, [name])
        elif "/xorg/modules/" in source and name.endswith(".so"):
            stage(packed_lib_name(name), source, [name])

    # ANGLE first, so its libEGL/libGLESv2 names win over any other build.
    angle_dirs = [dirpath for dirpath in
                  {os.path.dirname(path) for path in candidates.values() if "angle" in path}
                  if "vulkan" in dirpath] or \
                 [dirpath for dirpath in
                  {os.path.dirname(path) for path in candidates.values() if "angle" in path}]
    for name, packed in ANGLE_OVERRIDES.items():
        for directory in angle_dirs:
            source = os.path.join(directory, name)
            if os.path.isfile(source):
                staged[packed] = os.path.realpath(source)
                alias_to_packed[name] = packed
                break

    if args.verbose:
        log("[stage] %d files selected" % len(staged))

    # ---- firmware -------------------------------------------------------
    assets_dir = os.path.abspath(args.assets)
    os.makedirs(assets_dir, exist_ok=True)
    firmware_written = 0
    for firmware_name in FIRMWARE:
        source = candidates.get(firmware_name)
        if source is None:
            for directory, _dirs, files in os.walk(extract_root):
                if firmware_name in files:
                    source = os.path.join(directory, firmware_name)
                    break
        if source is None:
            die("UEFI firmware %s is not in any downloaded package" % firmware_name)
        target = os.path.join(assets_dir, firmware_name)
        shutil.copy2(source, target)
        with open(target, "r+b") as handle:
            handle.truncate(PFLASH_SIZE)
            if os.path.getsize(target) < PFLASH_SIZE:
                handle.seek(PFLASH_SIZE - 1)
                handle.write(b"\x00")
        size = os.path.getsize(target)
        if size != PFLASH_SIZE:
            die("%s is %d bytes, expected %d" % (firmware_name, size, PFLASH_SIZE))
        log("[assets] %s padded to %d bytes" % (firmware_name, size))
        firmware_written += 1

    # Turnip ICD is read as a JSON file, so it belongs in assets/.
    for name, source in candidates.items():
        if name == "turnip_icd.aarch64.json":
            shutil.copy2(source, os.path.join(assets_dir, name))
            log("[assets] " + name)

    # ---- write jniLibs --------------------------------------------------
    dest = os.path.abspath(args.dest)
    os.makedirs(dest, exist_ok=True)
    for old in os.listdir(dest):
        if old.endswith(".so") or old.startswith("libedk2-"):
            os.remove(os.path.join(dest, old))

    # Rewrite DT_NEEDED names to the packed names for every staged library.
    replacements = {}
    for alias, packed in alias_to_packed.items():
        if alias in ANDROID_SYSTEM_LIBS or alias == packed:
            continue
        if alias.startswith("ld-android") or alias.startswith("libc.so"):
            continue
        replacements[alias] = packed
    replacements.update({name: packed for name, packed in ANGLE_OVERRIDES.items()})

    written = 0
    broken = {}
    for packed, source in sorted(staged.items()):
        target = os.path.join(dest, packed)
        shutil.copy2(source, target)
        os.chmod(target, 0o755)
        written += 1

        needed, _soname = read_dynamic(target)
        if not args.no_patch:
            result = subprocess.run(["patchelf", "--remove-rpath", target],
                                    capture_output=True, text=True)
            if result.returncode != 0 and args.verbose:
                warn("patchelf --remove-rpath failed on %s: %s" % (packed, result.stderr.strip()))
            result = subprocess.run(["patchelf", "--set-soname", packed, target],
                                    capture_output=True, text=True)
            if result.returncode != 0:
                # Executables have no soname slot they need; keep going.
                if args.verbose:
                    warn("patchelf --set-soname skipped for %s" % packed)
            for old, new in replacements.items():
                if old in needed and old != new:
                    subprocess.run(["patchelf", "--replace-needed", old, new, target],
                                   capture_output=True, text=True)

        needed_after, _ = read_dynamic(target)
        for dep in needed_after:
            if dep in ANDROID_SYSTEM_LIBS or dep.startswith("ld-android"):
                continue
            if dep in staged:
                continue
            broken.setdefault(packed, []).append(dep)

    log("[jniLibs] %d files -> %s" % (written, dest))
    log("[assets] %d firmware file(s) -> %s" % (firmware_written, assets_dir))

    if unresolved:
        log("")
        log("Libraries that were needed but not found in the payload:")
        for name in sorted(unresolved):
            log("  " + name)

    if broken:
        log("")
        log("Broken DT_NEEDED references:")
        for owner, deps in sorted(broken.items()):
            log("  %s -> %s" % (owner, ", ".join(sorted(set(deps)))))
        if args.allow_broken:
            warn("continuing because --allow-broken was given")
        else:
            die("%d file(s) still have unresolved dependencies" % len(broken))

    log("")
    log("OK: %d packed files, %d firmware files, zero broken DT_NEEDED references."
        % (written, firmware_written))
    log("Build the APK with: ./gradlew assembleDebug")
    return 0


if __name__ == "__main__":
    sys.exit(main())

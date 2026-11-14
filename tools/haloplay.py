#!/usr/bin/env python3
"""Local HaloPlay install/build/recovery helper. Never uploads data or prints secrets."""
import argparse
import hashlib
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = "com.haloplay.receiver"
CERTIFICATE_SHA256 = "91cd628357253f1b8865cc6d6e03a400428930cb5d0f3d5629b2c6b07cc0eb12"
SDK_PACKAGES = ["platform-tools", "platforms;android-37.0", "build-tools;36.0.0", "ndk;28.2.13676358"]
PRIVATE_FILES = {
    "runtime-assets/offline-mfi/identity.pk8",
    "runtime-assets/offline-mfi/certificate.p7b",
    "signing/drive-glass-development.jks",
    "signing/signing-password.txt",
}
SIGNING_ENV = ("ANDROID_KEYSTORE_PATH", "ANDROID_KEYSTORE_PASSWORD", "ANDROID_KEY_ALIAS", "ANDROID_KEY_PASSWORD")


def fail(message):
    raise SystemExit(message)


def run(command, env=None, capture=False, cwd=None):
    result = subprocess.run([str(x) for x in command], env=env, cwd=cwd,
                            text=True, capture_output=capture)
    if result.returncode:
        if capture and result.stderr:
            print(result.stderr.strip(), file=sys.stderr)
        fail("Command failed (exit %s): %s" % (result.returncode, Path(str(command[0])).name))
    return result.stdout if capture else ""


def outside_checkout(value, label):
    path = Path(value).expanduser().resolve()
    if path == ROOT or ROOT in path.parents:
        fail("%s must be outside the Git checkout. Choose a separate private folder." % label)
    return path


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def verify_checksum(path, manifest=None):
    path = path.resolve()
    candidates = [Path(manifest).expanduser().resolve()] if manifest else [ROOT / "SHA256SUMS", ROOT / "releases/SHA256SUMS"]
    manifest_path = next((p for p in candidates if p.is_file()), None)
    if not manifest_path:
        fail("SHA256SUMS was not found. Do not install or decrypt an unverified file.")
    if ROOT not in path.parents:
        fail("The APK or encrypted archive must be inside this checkout.")
    names = {path.relative_to(ROOT).as_posix(), path.name}
    if manifest_path.parent in path.parents:
        names.add(path.relative_to(manifest_path.parent).as_posix())
    matches = []
    for line in manifest_path.read_text().splitlines():
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        match = re.fullmatch(r"([0-9a-fA-F]{64})\s+\*?(.+)", line.strip())
        if not match:
            fail("Invalid SHA256SUMS format.")
        if match.group(2).removeprefix("./") in names:
            matches.append(match.group(1).lower())
    if len(matches) != 1:
        fail("Expected exactly one checksum entry for %s." % path.name)
    if not path.is_file() or sha256(path) != matches[0]:
        fail("Checksum mismatch for %s. Nothing was installed or decrypted." % path.name)
    print("Checksum verified: %s" % path.name)


def newest_apk():
    options = []
    for path in (ROOT / "releases").glob("HaloPlay-*-private.apk"):
        match = re.fullmatch(r"HaloPlay-(\d+)\.(\d+)\.(\d+)-private\.apk", path.name)
        if match:
            options.append((tuple(int(v) for v in match.groups()), path))
    if not options:
        fail("No signed APK is present under releases/. Pull the complete private repository.")
    return max(options)[1]


def sdk_roots(explicit=None):
    values = [explicit, os.environ.get("ANDROID_HOME"), os.environ.get("ANDROID_SDK_ROOT"),
              str(Path.home() / "Library/Android/sdk"), str(Path.home() / "Android/Sdk"),
              "/opt/homebrew/share/android-commandlinetools", "/usr/lib/android-sdk"]
    return [Path(value).expanduser().resolve() for value in values if value]


def find_adb(explicit=None):
    options = [explicit, os.environ.get("HALOPLAY_ADB"), shutil.which("adb")]
    options += [str(sdk / "platform-tools/adb") for sdk in sdk_roots()]
    found = next((Path(p) for p in options if p and Path(p).is_file() and os.access(p, os.X_OK)), None)
    if not found:
        fail("ADB was not found. Install Android Platform Tools, add adb to PATH, or pass --adb /path/to/adb.")
    return found


def refresh_checkout():
    if not (ROOT / ".git").exists():
        fail("This is not a Git checkout. Clone Dbongdiary/HaloPlay, or install with --no-pull.")
    top = run(["git", "-C", ROOT, "rev-parse", "--show-toplevel"], capture=True).strip()
    if Path(top).resolve() != ROOT:
        fail("Refusing to pull a different parent Git repository.")
    remote = run(["git", "-C", ROOT, "remote", "get-url", "origin"], capture=True).strip()
    allowed = [r"https://github\.com/Dbongdiary/HaloPlay(?:\.git)?", r"git@github\.com:Dbongdiary/HaloPlay(?:\.git)?", r"ssh://git@github\.com/Dbongdiary/HaloPlay(?:\.git)?"]
    if not any(re.fullmatch(pattern, remote, re.I) for pattern in allowed):
        fail("Origin is not the expected private Dbongdiary/HaloPlay repository. Review it before pulling.")
    for args in (["diff", "--quiet"], ["diff", "--cached", "--quiet"]):
        if subprocess.run(["git", "-C", str(ROOT)] + args).returncode:
            fail("Tracked files have local changes. Save them first, or use --no-pull to install the checked-out APK.")
    run(["git", "-C", ROOT, "pull", "--ff-only"])


def apksigner(sdk=None):
    for root in sdk_roots(sdk):
        candidate = root / "build-tools/36.0.0/apksigner"
        if candidate.is_file():
            return candidate
    tool = shutil.which("apksigner")
    return Path(tool) if tool else None


def verify_signature(apk, sdk=None, env=None, required=False):
    signer = apksigner(sdk)
    signature_env = env or os.environ
    java = Path(signature_env["JAVA_HOME"]) / "bin/java" if signature_env.get("JAVA_HOME") else shutil.which("java")
    try:
        java_ready = bool(java and subprocess.run([str(java), "-version"], capture_output=True).returncode == 0)
    except OSError:
        java_ready = False
    if not signer or not java_ready:
        if required:
            fail("Android build-tools 36.0.0/apksigner and a working JDK are required to verify the release.")
        print("APK checksum is verified. Android will validate its signature during installation.")
        return
    result = run([signer, "verify", "--verbose", "--print-certs", apk], capture=True, env=env)
    certificates = re.findall(r"Signer #\d+ certificate SHA-256 digest:\s*([0-9a-fA-F]{64})", result)
    if len(certificates) != 1 or certificates[0].lower() != CERTIFICATE_SHA256:
        fail("APK signing certificate does not match this private HaloPlay release line.")
    print("APK signature verified against the saved HaloPlay certificate.")


def install(args):
    if args.pull and not args.dry_run:
        refresh_checkout()
    apk = (ROOT / args.apk).resolve() if args.apk else newest_apk()
    verify_checksum(apk, args.checksums)
    if args.dry_run:
        print("Dry run: would verify the signing certificate when apksigner is available, then install this APK with adb install -r. No Git or Android changes made.")
        return
    verify_signature(apk)
    adb = find_adb(args.adb)
    output = run([adb, "devices"], capture=True)
    devices = [parts[0] for line in output.splitlines() if len(parts := line.split()) >= 2 and parts[1] == "device"]
    if args.serial:
        if args.serial not in devices:
            fail("The selected Android device is not ready. Unlock it and approve USB debugging on the device.")
        serial = args.serial
    elif len(devices) == 1:
        serial = devices[0]
    else:
        fail("Connect one unlocked Android device and approve USB debugging, or choose a ready device with --serial (see adb devices).")
    run([adb, "-s", serial, "install", "-r", apk])
    print("HaloPlay installed. Existing app data was preserved if Android accepted an update.")
    if args.launch:
        component = run([adb, "-s", serial, "shell", "cmd", "package", "resolve-activity", "--brief", PACKAGE], capture=True).splitlines()
        component = next((line.strip() for line in reversed(component) if re.fullmatch(re.escape(PACKAGE) + r"/[A-Za-z0-9_.$]+", line.strip())), None)
        if not component:
            fail("Installed successfully; open HaloPlay from the Android home screen.")
        run([adb, "-s", serial, "shell", "am", "start", "-n", component])


def find_java(explicit=None):
    homes = [explicit, os.environ.get("JAVA_HOME"), "/Applications/Android Studio.app/Contents/jbr/Contents/Home", "/opt/android-studio/jbr"]
    if sys.platform == "darwin" and Path("/usr/libexec/java_home").exists():
        probe = subprocess.run(["/usr/libexec/java_home", "-v", "25"], capture_output=True, text=True)
        if probe.returncode == 0:
            homes.append(probe.stdout.strip())
    binaries = [Path(home).expanduser() / "bin/java" for home in homes if home]
    if shutil.which("java"):
        binaries.append(Path(shutil.which("java")))
    for binary in binaries:
        if not binary.is_file():
            continue
        result = subprocess.run([str(binary), "-XshowSettings:properties", "-version"], capture_output=True, text=True)
        text = result.stdout + result.stderr
        version = re.search(r"(?:java|openjdk) version \"(\d+)", text)
        home = re.search(r"^\s*java.home\s*=\s*(.+)$", text, re.M)
        if result.returncode == 0 and version and version.group(1) == "25" and home:
            return Path(home.group(1).strip()).resolve()
    fail("JDK 25 is required by the pinned Gradle daemon. Install JDK 25 (or a compatible Android Studio JBR 25), then set JAVA_HOME or pass --java-home.")


def choose_sdk(explicit=None):
    roots = sdk_roots(explicit)
    if explicit:
        return outside_checkout(explicit, "Android SDK")
    root = next((path for path in roots if path.is_dir()), None)
    if not root:
        fail("Install Android Command-line Tools first, then pass --sdk /path/to/android-sdk or set ANDROID_HOME.")
    return outside_checkout(root, "Android SDK")


def build_env(args):
    sdk, java = choose_sdk(args.sdk), find_java(args.java_home)
    env = dict(os.environ, JAVA_HOME=str(java), ANDROID_HOME=str(sdk), ANDROID_SDK_ROOT=str(sdk))
    for name in SIGNING_ENV + ("HALOPLAY_AUTH_ASSETS_DIR",):
        env.pop(name, None)
    return sdk, env


def bootstrap(args):
    sdk, env = build_env(args)
    candidates = [sdk / "cmdline-tools/latest/bin/sdkmanager"]
    candidates += sorted(sdk.glob("cmdline-tools/*/bin/sdkmanager"), reverse=True)
    if shutil.which("sdkmanager"):
        candidates.append(Path(shutil.which("sdkmanager")))
    manager = next((path for path in candidates if path.is_file()), None)
    if not manager:
        fail("Android sdkmanager is missing. Install official Android Command-line Tools first; see README.md.")
    print("Installing pinned Android SDK/NDK packages. Review any Google licence prompts yourself; this script does not accept them automatically.")
    run([manager, "--sdk_root=" + str(sdk)] + SDK_PACKAGES, env=env)
    print("Toolchain packages are installed. The first Gradle build still needs internet access for dependencies.")


def validate_tar(archive):
    files = set()
    for member in archive.getmembers():
        path = PurePosixPath(member.name)
        name = path.as_posix().removeprefix("./")
        if path.is_absolute() or ".." in path.parts or "\\" in member.name:
            fail("Recovery archive contains an unsafe path.")
        if member.isdir():
            if name not in {".", "runtime-assets", "runtime-assets/offline-mfi", "signing"}:
                fail("Recovery archive contains an unexpected directory.")
        elif not member.isfile() or name not in PRIVATE_FILES or name in files or member.size <= 0 or member.size > 32 * 1024 * 1024:
            fail("Recovery archive has an unexpected, empty, duplicate or oversized file.")
        else:
            files.add(name)
    if files != PRIVATE_FILES:
        fail("Recovery archive is missing a required build input.")


def recover(args):
    key = outside_checkout(args.key, "Recovery key")
    destination = outside_checkout(args.destination, "Recovery destination")
    if not key.is_file():
        fail("The separate age recovery key file was not found.")
    if destination.exists():
        fail("Recovery destination already exists. Choose a new empty path; existing private inputs are never overwritten.")
    archive_path = (ROOT / args.archive).resolve()
    verify_checksum(archive_path, args.checksums)
    age = args.age or os.environ.get("HALOPLAY_AGE") or shutil.which("age")
    if not age:
        fail("Install age, or pass --age /path/to/age. The separate recovery key is required.")
    destination.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".haloplay-recovery-", dir=destination.parent) as temporary:
        temporary = Path(temporary)
        decrypted = temporary / "private-build.tar"
        run([age, "--decrypt", "--identity", key, "--output", decrypted, archive_path])
        os.chmod(decrypted, 0o600)
        output = temporary / "restored"
        output.mkdir(mode=0o700)
        with tarfile.open(decrypted, "r:") as archive:
            validate_tar(archive)
            for member in archive.getmembers():
                if not member.isfile():
                    continue
                path = output / PurePosixPath(member.name).as_posix().removeprefix("./")
                path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
                for directory in path.parents:
                    if directory == output:
                        break
                    os.chmod(directory, 0o700)
                with archive.extractfile(member) as source, path.open("wb") as target:
                    shutil.copyfileobj(source, target)
                os.chmod(path, 0o600)
        output.rename(destination)
    print("Private build inputs recovered outside the checkout. Keep this folder and the recovery key private.")


def build(args):
    if not (ROOT / "gradlew").is_file():
        fail("The repository root must contain the receiver Gradle source.")
    work = outside_checkout(args.work_dir, "Build workspace")
    if work.exists():
        fail("Build workspace already exists. Choose a new path for a clean source build.")
    sdk, env = build_env(args)
    for relative in ("platforms/android-37.0/android.jar", "build-tools/36.0.0/apksigner", "ndk/28.2.13676358/source.properties"):
        if not (sdk / relative).is_file():
            fail("A pinned Android package is missing. Run tools/bootstrap.sh first.")
    private = None
    if not args.checks:
        if not args.private_dir:
            fail("Release builds need --private-dir pointing to recovered private inputs outside this checkout.")
        private = outside_checkout(args.private_dir, "Private build inputs")
        if any(not (private / name).is_file() or (private / name).stat().st_size == 0 for name in PRIVATE_FILES):
            fail("Private build inputs are incomplete. Recover the small private-build archive first.")
    work.mkdir(parents=True, mode=0o700)
    source = work / "source"
    shutil.copytree(ROOT, source, ignore=shutil.ignore_patterns(".git", ".gradle", ".cxx", "build", "releases", "recovery", "local.properties", ".DS_Store"))
    cache = outside_checkout(args.cache_dir or work.parent / "haloplay-gradle-cache", "Gradle cache")
    cache.mkdir(parents=True, mode=0o700, exist_ok=True)
    env["GRADLE_USER_HOME"] = str(cache)
    if private:
        password = (private / "signing/signing-password.txt").read_text().strip()
        if not password:
            fail("Recovered signing password is empty.")
        env.update(HALOPLAY_AUTH_ASSETS_DIR=str(private / "runtime-assets"),
                   ANDROID_KEYSTORE_PATH=str(private / "signing/drive-glass-development.jks"),
                   ANDROID_KEYSTORE_PASSWORD=password, ANDROID_KEY_ALIAS="driveglass-development", ANDROID_KEY_PASSWORD=password)
    tasks = [":shared:testDebugUnitTest", ":common:testDebugUnitTest", ":home:testDebugUnitTest", ":mobile:lintDebug", ":home:lintDebug", ":maphost:lintDebug", ":mobile:assembleDebug", ":home:assembleDebug", ":maphost:assembleDebug", ":mobile:lintRelease"] if args.checks else [":mobile:verifyStandaloneAuthentication", ":mobile:assembleRelease"]
    command = ["sh", source / "gradlew"] + tasks + ["--no-daemon", "--no-configuration-cache", "--max-workers=2", "--console=plain"]
    if args.offline:
        command.append("--offline")
    if args.checks:
        command.append("--continue")
    print("Building in a separate workspace. Release intermediates and APKs contain private runtime assets; keep that workspace private.")
    run(command, env=env, cwd=source)
    if not args.checks:
        apk = source / "mobile/build/outputs/apk/release/mobile-release.apk"
        verify_signature(apk, sdk, env, required=True)
        print("Release APK: %s" % apk)
        print("SHA256: %s" % sha256(apk))
    else:
        print("Required unit, lint and build checks completed in the external workspace.")


def main():
    if sys.version_info < (3, 9):
        fail("Python 3.9 or newer is required.")
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    p = sub.add_parser("install", help="Verify and install the checked-in signed APK")
    p.add_argument("--pull", dest="pull", action="store_true")
    p.add_argument("--no-pull", dest="pull", action="store_false")
    p.set_defaults(pull=False, func=install)
    p.add_argument("--apk"); p.add_argument("--checksums"); p.add_argument("--adb"); p.add_argument("--serial")
    p.add_argument("--launch", action="store_true"); p.add_argument("--dry-run", action="store_true")
    p = sub.add_parser("bootstrap", help="Install the pinned SDK packages using sdkmanager")
    p.add_argument("--sdk"); p.add_argument("--java-home"); p.set_defaults(func=bootstrap)
    p = sub.add_parser("recover", help="Decrypt the small build-input archive outside the checkout")
    p.add_argument("--key", required=True); p.add_argument("--destination", required=True)
    p.add_argument("--archive", default="recovery/private-build.tar.age"); p.add_argument("--checksums"); p.add_argument("--age")
    p.set_defaults(func=recover)
    p = sub.add_parser("build", help="Build or check source in a separate private workspace")
    p.add_argument("--work-dir", required=True); p.add_argument("--private-dir"); p.add_argument("--cache-dir")
    p.add_argument("--sdk"); p.add_argument("--java-home"); p.add_argument("--offline", action="store_true")
    p.add_argument("--checks", action="store_true"); p.set_defaults(func=build)
    args = parser.parse_args()
    args.func(args)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        fail("Stopped. No secrets were printed; inspect the external workspace before removing any interrupted build files.")

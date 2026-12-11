"""``deploy/publish-apk.ps1`` manifest-logic tests (Stage A5; rule-6 fix in the
Stage B4 follow-up card).

Runs the real script with pwsh against a fake APK - no mocks, no SSH: ``-To``
mode copies locally. Proves sha256/size/file correctness, the single
``wordgames-<versionCode>.apk`` naming and replacement (D32), the
file-then-manifest ordering and the clear failure modes (missing APK, missing
gradle build file for gradle mode, missing version info), plus the gradle-mode
build path with the external build tool stubbed.

Rule-6 fix - bug class: "a server test depends on mutable live-repo state
instead of an isolated temp tree". Every test now runs a BYTE-IDENTICAL COPY of
the committed script inside a temporary project tree (``<tmp>/deploy/
publish-apk.ps1``), because the script derives its repo root from its own
location (``$root = Split-Path $PSScriptRoot``). Running the committed script
directly (cwd=REPO_ROOT) made the "android absent" tests depend on whether
``android/`` exists in the live repo: they broke the day Stage B1 landed
``android/app/build.gradle.kts`` (versionCode/versionName became resolvable, so
the gradle guard and the version error never fired). In the temp tree, android/'s
presence/absence is a test-controlled input, and the suite passes whatever the
live repo looks like. Both sides of that mutable state are covered explicitly:
android absent (guard + version-error tests) and android present (stub-build
gradle-mode test + version-fallback test).

The stub ``gradlew.bat`` mocks the EXTERNAL gradle build tool (allowed under
D26 - it is not our own code); the publish logic under test is the real,
unmodified script bytes (``shutil.copyfile``). The gradle-mode build test is
Windows-only (``sys.platform == "win32"``): publish-apk.ps1 hardcodes
``.\\gradlew.bat`` and publishing runs from a Windows build box by design
(D24/C2), so Linux pwsh cannot execute the stub wrapper. The remaining tests
exercise platform-independent publish logic and run everywhere.
"""

from __future__ import annotations

import hashlib
import json
import shutil
import subprocess
import sys
from pathlib import Path

import pytest

from app import releases

REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPT_SOURCE = REPO_ROOT / "deploy" / "publish-apk.ps1"

FAKE_APK_BYTES = b"PK\x03\x04" + b"fake apk payload for wordgames tests" * 10

# The version carried by the temp gradle file, read by the script's
# Resolve-Version fallback when -VersionCode/-VersionName are not given.
TEMP_VERSION_CODE = "7"
TEMP_VERSION_NAME = "0.7.0"

# Stub gradle wrapper (batch file). The real script invokes
# ``.\gradlew.bat :app:assembleRelease --quiet`` inside android/ and then looks
# for the APK under ``android/app/build/outputs/apk/release``; the stub exits 0
# and drops a fake APK exactly there, so the gradle-mode test needs no
# JDK/SDK/Gradle and stays fast and deterministic. CRLF line endings (cmd.exe
# convention): written via write_bytes after replacing \n.
STUB_GRADLEW = """@echo off
rem Stub gradle wrapper for the publish-script tests (external build tool).
set "OUT=%~dp0app\\build\\outputs\\apk\\release"
if not exist "%OUT%" mkdir "%OUT%"
> "%OUT%\\app-release.apk" echo stub-release-apk-payload
exit /b 0
"""

# A minimal but realistic snippet of what android/app/build.gradle.kts carries:
# the script's Resolve-Version regexes read versionCode/versionName from it.
TEMP_GRADLE_KTS = (
    "android {\n"
    "    defaultConfig {\n"
    f"        versionCode = {TEMP_VERSION_CODE}\n"
    f'        versionName = "{TEMP_VERSION_NAME}"\n'
    "    }\n"
    "}\n"
)


@pytest.fixture(scope="module")
def pwsh() -> str:
    exe = shutil.which("pwsh")
    if not exe:
        pytest.fail("pwsh is required to run the deploy/publish-apk.ps1 tests")
    return exe


def _project_tree(tmp_path: Path, *, android: bool, stub_gradle: bool = False) -> Path:
    """Build the temporary project tree the script runs against.

    ``<tmp>/deploy/publish-apk.ps1`` - a byte-identical copy of the committed
    script. The script derives ``$root`` from its own location, so the copy's
    parent tree IS its world and live-repo state cannot leak in.

    ``<tmp>/android/app/build.gradle.kts`` - only when ``android=True``: the
    gradle file whose version Resolve-Version falls back to.

    ``<tmp>/android/gradlew.bat`` - only when ``stub_gradle=True``: the stub
    external build tool (see STUB_GRADLEW).
    """
    deploy = tmp_path / "deploy"
    deploy.mkdir()
    shutil.copyfile(SCRIPT_SOURCE, deploy / "publish-apk.ps1")
    if android:
        app = tmp_path / "android" / "app"
        app.mkdir(parents=True)
        (app / "build.gradle.kts").write_text(TEMP_GRADLE_KTS, encoding="utf-8")
        if stub_gradle:
            gradlew = tmp_path / "android" / "gradlew.bat"
            gradlew.write_bytes(STUB_GRADLEW.replace("\n", "\r\n").encode("utf-8"))
    return tmp_path


def _run(pwsh: str, tree: Path, args: list[str]) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [pwsh, "-File", str(tree / "deploy" / "publish-apk.ps1"), *args],
        capture_output=True,
        text=True,
        cwd=tree,
        timeout=120,
    )


def _fake_apk(root: Path, name: str = "fake-release.apk") -> Path:
    apk = root / "src" / name
    apk.parent.mkdir(exist_ok=True)
    apk.write_bytes(FAKE_APK_BYTES)
    return apk


# --- -ApkPath mode: publish, failure modes ------------------------------------


def test_publishes_fake_apk_with_correct_manifest(tmp_path, pwsh):
    tree = _project_tree(tmp_path, android=False)
    apk = _fake_apk(tmp_path)
    dest = tmp_path / "releases"

    result = _run(
        pwsh,
        tree,
        ["-ApkPath", str(apk), "-To", str(dest),
         "-VersionCode", "7", "-VersionName", "0.7.0"],
    )
    assert result.returncode == 0, result.stdout + result.stderr

    # Both files land in the target dir; the APK is byte-identical.
    # Stored under its build number, whatever the input file was called.
    published = dest / "wordgames-7.apk"
    assert published.exists()
    assert published.read_bytes() == FAKE_APK_BYTES

    manifest = json.loads((dest / "wordgames.json").read_text(encoding="utf-8"))
    assert list(manifest) == [
        "versionCode", "versionName", "file", "sha256", "sizeBytes",
    ]
    assert manifest["versionCode"] == 7
    assert manifest["versionName"] == "0.7.0"
    assert manifest["file"] == "wordgames-7.apk"
    assert manifest["sha256"] == hashlib.sha256(FAKE_APK_BYTES).hexdigest()
    assert manifest["sizeBytes"] == len(FAKE_APK_BYTES)

    # Ordering: the APK is copied before the manifest is written (log order,
    # and the manifest timestamp is not older than the APK's).
    assert result.stdout.index("Copied") < result.stdout.index("manifest")
    assert (dest / "wordgames.json").stat().st_mtime >= published.stat().st_mtime


def test_missing_apk_fails_clearly(tmp_path, pwsh):
    tree = _project_tree(tmp_path, android=False)
    result = _run(pwsh, tree, ["-ApkPath", str(tmp_path / "nope.apk"),
                               "-To", str(tmp_path / "dest")])
    assert result.returncode != 0
    combined = (result.stdout + result.stderr).lower()
    assert "not found" in combined
    assert not (tmp_path / "dest" / "wordgames.json").exists()


def test_any_input_name_is_published_as_wordgames_code(tmp_path, pwsh):
    """The input filename is never used: odd names cannot reach the server."""
    tree = _project_tree(tmp_path, android=False)
    apk = _fake_apk(tmp_path, name="bad name!.apk")
    dest = tmp_path / "dest"
    result = _run(
        pwsh,
        tree,
        ["-ApkPath", str(apk), "-To", str(dest),
         "-VersionCode", "1", "-VersionName", "0.1.0"],
    )
    assert result.returncode == 0, result.stdout + result.stderr
    assert sorted(p.name for p in dest.iterdir()) == ["wordgames-1.apk", "wordgames.json"]


def test_republish_replaces_the_single_apk_and_server_reads_it(tmp_path, pwsh):
    """Each publish replaces the APK: one APK left, and the manifest the script
    writes is exactly what the server's reader accepts (app/releases.py)."""
    tree = _project_tree(tmp_path, android=False)
    apk = _fake_apk(tmp_path)
    dest = tmp_path / "dest"
    for code, name in (("7", "0.7.0"), ("8", "0.8.0")):
        result = _run(
            pwsh,
            tree,
            ["-ApkPath", str(apk), "-To", str(dest),
             "-VersionCode", code, "-VersionName", name],
        )
        assert result.returncode == 0, result.stdout + result.stderr

    assert sorted(p.name for p in dest.iterdir()) == ["wordgames-8.apk", "wordgames.json"]
    release = releases.read_release(dest)
    assert release is not None
    assert (release.version_code, release.version_name) == (8, "0.8.0")
    assert release.file == "wordgames-8.apk"
    assert release.sha256 == hashlib.sha256(FAKE_APK_BYTES).hexdigest()
    assert release.size_bytes == len(FAKE_APK_BYTES)


# --- gradle mode, android absent: the guard and the version error -------------


def test_gradle_mode_guard_when_android_absent(tmp_path, pwsh):
    """Gradle mode without android/app/build.gradle.kts must fail with the guard.

    The temp tree controls android/'s absence. The live repo HAS android/ since
    Stage B1 - that mutable state is exactly what broke this test before the
    rule-6 fix; running the script from the isolated tree makes the result
    independent of the live repo.
    """
    tree = _project_tree(tmp_path, android=False)
    result = _run(pwsh, tree, ["-To", str(tmp_path / "dest")])
    assert result.returncode != 0
    assert "build.gradle.kts" in result.stdout + result.stderr


def test_version_required_when_gradle_file_absent(tmp_path, pwsh):
    """-ApkPath without -VersionCode/-VersionName and no gradle file -> error.

    Same isolation as the guard test: the temp tree (not the live repo) decides
    that no gradle file exists, so Resolve-Version must throw.
    """
    tree = _project_tree(tmp_path, android=False)
    apk = _fake_apk(tmp_path)
    result = _run(pwsh, tree, ["-ApkPath", str(apk), "-To", str(tmp_path / "dest")])
    assert result.returncode != 0
    assert "versioncode" in (result.stdout + result.stderr).lower()


# --- gradle mode, android present: the build path and the version fallback ----


@pytest.mark.skipif(
    sys.platform != "win32",
    reason=(
        "gradle build mode invokes gradlew.bat (a Windows batch file); Linux "
        "pwsh cannot execute .bat (xdg-open), and publishing runs from a "
        "Windows build box by design (D24/C2)"
    ),
)
def test_gradle_mode_builds_and_publishes_when_android_present(tmp_path, pwsh):
    """Gradle mode with android/ present: build (stubbed external tool), then
    publish the APK + manifest with the version read from the gradle file.

    Proves the "current gradle mode" behaviour the two android-absent tests
    could no longer cover against the live repo: the script runs gradlew, finds
    the built APK, and publishes it correctly.

    Windows-only: the script hardcodes ``.\\gradlew.bat`` (publish-apk.ps1 is a
    Windows publishing step by design, D24/C2), and the stub build tool is a
    Windows batch file. Linux pwsh cannot execute ``.bat`` (it tries xdg-open
    and the script then throws "The Android app did not build."), so this test
    is skipped off Windows. The other publish tests (manifest logic, failure
    modes, gradle-mode guard, version fallback) do not invoke the wrapper and
    run on every platform.
    """
    tree = _project_tree(tmp_path, android=True, stub_gradle=True)
    dest = tmp_path / "dest"

    result = _run(pwsh, tree, ["-To", str(dest)])
    assert result.returncode == 0, result.stdout + result.stderr

    built = (
        tree / "android" / "app" / "build" / "outputs" / "apk" / "release"
        / "app-release.apk"
    )
    assert built.exists(), "the stub build should have produced the APK"

    manifest = json.loads((dest / "wordgames.json").read_text(encoding="utf-8"))
    assert manifest["versionCode"] == int(TEMP_VERSION_CODE)
    assert manifest["versionName"] == TEMP_VERSION_NAME
    assert manifest["file"] == f"wordgames-{TEMP_VERSION_CODE}.apk"
    assert manifest["sha256"] == hashlib.sha256(built.read_bytes()).hexdigest()
    assert manifest["sizeBytes"] == built.stat().st_size

    published = dest / f"wordgames-{TEMP_VERSION_CODE}.apk"
    assert published.exists()
    assert published.read_bytes() == built.read_bytes()
    # File-then-manifest ordering, same contract as -ApkPath mode.
    assert result.stdout.index("Copied") < result.stdout.index("manifest")


def test_version_falls_back_to_gradle_file_when_android_present(tmp_path, pwsh):
    """Resolve-Version's Stage-B fallback: with android/ present and no
    -VersionCode/-VersionName, the version is read from build.gradle.kts.
    -ApkPath mode skips the build, so no gradlew stub is needed here.
    """
    tree = _project_tree(tmp_path, android=True)
    apk = _fake_apk(tmp_path)
    dest = tmp_path / "dest"

    result = _run(pwsh, tree, ["-ApkPath", str(apk), "-To", str(dest)])
    assert result.returncode == 0, result.stdout + result.stderr

    manifest = json.loads((dest / "wordgames.json").read_text(encoding="utf-8"))
    assert manifest["versionCode"] == int(TEMP_VERSION_CODE)
    assert manifest["versionName"] == TEMP_VERSION_NAME
    assert (dest / f"wordgames-{TEMP_VERSION_CODE}.apk").read_bytes() == FAKE_APK_BYTES

"""Stage A5: deploy/publish-apk.ps1 manifest-logic tests.

Runs the real script with pwsh against a fake APK in a temp folder - no mocks,
no SSH: ``-To`` mode copies locally. Proves sha256/size/file correctness, the
file-then-manifest ordering and the clear failure modes (missing APK, missing
``android/`` for gradle mode, unsafe filename, missing version info).
"""

import hashlib
import json
import shutil
import subprocess
from pathlib import Path

import pytest

REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPT = REPO_ROOT / "deploy" / "publish-apk.ps1"

FAKE_APK_BYTES = b"PK\x03\x04" + b"fake apk payload for wordgames tests" * 10


@pytest.fixture(scope="module")
def pwsh() -> str:
    exe = shutil.which("pwsh")
    if not exe:
        pytest.fail("pwsh is required to run the deploy/publish-apk.ps1 tests")
    return exe


def _run(pwsh: str, args: list[str]) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [pwsh, "-File", str(SCRIPT), *args],
        capture_output=True,
        text=True,
        cwd=REPO_ROOT,
        timeout=120,
    )


def _fake_apk(tmp_path: Path, name: str = "fake-release.apk") -> Path:
    apk = tmp_path / "src" / name
    apk.parent.mkdir(exist_ok=True)
    apk.write_bytes(FAKE_APK_BYTES)
    return apk


def test_publishes_fake_apk_with_correct_manifest(tmp_path, pwsh):
    apk = _fake_apk(tmp_path)
    dest = tmp_path / "releases"

    result = _run(
        pwsh,
        ["-ApkPath", str(apk), "-To", str(dest),
         "-VersionCode", "7", "-VersionName", "0.7.0"],
    )
    assert result.returncode == 0, result.stdout + result.stderr

    # Both files land in the target dir; the APK is byte-identical.
    published = dest / "fake-release.apk"
    assert published.exists()
    assert published.read_bytes() == FAKE_APK_BYTES

    manifest = json.loads((dest / "wordgames.json").read_text(encoding="utf-8"))
    assert list(manifest) == [
        "versionCode", "versionName", "file", "sha256", "sizeBytes",
    ]
    assert manifest["versionCode"] == 7
    assert manifest["versionName"] == "0.7.0"
    assert manifest["file"] == "fake-release.apk"
    assert manifest["sha256"] == hashlib.sha256(FAKE_APK_BYTES).hexdigest()
    assert manifest["sizeBytes"] == len(FAKE_APK_BYTES)

    # Ordering: the APK is copied before the manifest is written (log order,
    # and the manifest timestamp is not older than the APK's).
    assert result.stdout.index("Copied") < result.stdout.index("manifest")
    assert (dest / "wordgames.json").stat().st_mtime >= published.stat().st_mtime


def test_missing_apk_fails_clearly(tmp_path, pwsh):
    result = _run(pwsh, ["-ApkPath", str(tmp_path / "nope.apk"),
                         "-To", str(tmp_path / "dest")])
    assert result.returncode != 0
    combined = (result.stdout + result.stderr).lower()
    assert "not found" in combined
    assert not (tmp_path / "dest" / "wordgames.json").exists()


def test_gradle_mode_guard_when_android_absent(tmp_path, pwsh):
    """android/ does not exist yet (Stage B); gradle mode must fail with a clear guard."""
    result = _run(pwsh, ["-To", str(tmp_path / "dest")])
    assert result.returncode != 0
    assert "build.gradle.kts" in result.stdout + result.stderr


def test_unsafe_apk_filename_is_rejected(tmp_path, pwsh):
    apk = _fake_apk(tmp_path, name="bad name!.apk")
    result = _run(
        pwsh,
        ["-ApkPath", str(apk), "-To", str(tmp_path / "dest"),
         "-VersionCode", "1", "-VersionName", "0.1.0"],
    )
    assert result.returncode != 0
    assert "unsafe" in (result.stdout + result.stderr).lower()


def test_version_required_when_gradle_file_absent(tmp_path, pwsh):
    """-ApkPath without -VersionCode/-VersionName and no android/ -> clear error."""
    apk = _fake_apk(tmp_path)
    result = _run(pwsh, ["-ApkPath", str(apk), "-To", str(tmp_path / "dest")])
    assert result.returncode != 0
    assert "versioncode" in (result.stdout + result.stderr).lower()

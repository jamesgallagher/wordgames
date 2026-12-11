"""The single published APK, described by ``wordgames.json`` (D17, D32).

Pattern from ScreenTime's release folder (pattern only, D18): the releases
directory holds **one** APK, ``wordgames-<versionCode>.apk``, plus the
manifest ``wordgames.json`` that names it::

    {"versionCode": 3, "versionName": "1.2", "file": "wordgames-3.apk",
     "sha256": "<64 hex>", "sizeBytes": 1234567}

The manifest is the only source of truth: ``/api/app/version``, ``/download``
and ``/releases/{file}`` all read it on every request, so publishing a new
version is "put the new APK in place, then swap the manifest" — no database
row, no restart. Both writers follow that order (file first, manifest last,
older APKs removed afterwards) so a reader never sees a manifest naming a file
that is not there yet:

- ``deploy/publish-apk.ps1`` (the normal path, over SSH to Unraid);
- the admin page upload (``publish_release`` below).

A manifest that is missing, not valid, or names a file that is not in the
directory means "no release": readers answer 404 / "No release yet" and the
problem is logged.
"""

from __future__ import annotations

import json
import logging
import os
import re
from dataclasses import dataclass
from pathlib import Path

logger = logging.getLogger(__name__)

MANIFEST_NAME = "wordgames.json"
APK_MEDIA_TYPE = "application/vnd.android.package-archive"

_FILE_RE = re.compile(r"^[A-Za-z0-9._-]+\.apk$")
_SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
_VERSION_NAME_MAX = 50


@dataclass(frozen=True)
class Release:
    version_code: int
    version_name: str
    file: str
    sha256: str
    size_bytes: int
    path: Path

    @property
    def download_name(self) -> str:
        """The name a browser saves it as, e.g. ``WordGames-1.2.apk``."""
        version = re.sub(r"[^A-Za-z0-9.]", "", self.version_name) or str(self.version_code)
        return f"WordGames-{version}.apk"


def apk_name(version_code: int) -> str:
    """The published APK's filename for *version_code*."""
    return f"wordgames-{version_code}.apk"


def resolve_release_file(releases_dir: str | Path, file: str) -> Path | None:
    """Resolve *file* inside *releases_dir* to a real file path, or ``None``.

    Both the root and the candidate are resolved with symlinks followed
    **before** the containment check, so a symlink inside the releases
    directory that points outside it is never served. The candidate must be a
    regular file, not the root.
    """
    root = Path(os.path.realpath(releases_dir))
    candidate = Path(os.path.realpath(Path(releases_dir) / file))
    if not candidate.is_relative_to(root) or candidate == root:
        return None
    if not candidate.is_file():
        return None
    return candidate


def _parse(data: object) -> tuple[int, str, str, str, int]:
    if not isinstance(data, dict):
        raise ValueError("manifest is not a JSON object")
    code = data.get("versionCode")
    name = data.get("versionName")
    file = data.get("file")
    sha = data.get("sha256")
    size = data.get("sizeBytes")
    if not isinstance(code, int) or isinstance(code, bool) or code < 1:
        raise ValueError("versionCode must be a positive integer")
    if not isinstance(name, str) or not name.strip() or len(name) > _VERSION_NAME_MAX:
        raise ValueError("versionName must be 1-50 characters")
    if not isinstance(file, str) or not _FILE_RE.match(file):
        raise ValueError("file must be a bare .apk filename")
    if not isinstance(sha, str) or not _SHA256_RE.match(sha):
        raise ValueError("sha256 must be 64 lowercase hex characters")
    if not isinstance(size, int) or isinstance(size, bool) or size < 1:
        raise ValueError("sizeBytes must be a positive integer")
    return code, name.strip(), file, sha, size


def read_release(releases_dir: str | Path) -> Release | None:
    """The published release, or ``None`` when there is none.

    ``None`` also when the manifest is not valid or its file is missing; both
    are logged so a broken publish is visible in the container log.
    """
    manifest = Path(releases_dir) / MANIFEST_NAME
    try:
        text = manifest.read_text(encoding="utf-8")
    except FileNotFoundError:
        return None
    except OSError:
        logger.exception("cannot read %s", manifest)
        return None
    try:
        code, name, file, sha, size = _parse(json.loads(text))
    except ValueError as exc:  # json.JSONDecodeError is a ValueError
        logger.error("%s is not valid: %s", MANIFEST_NAME, exc)
        return None
    path = resolve_release_file(releases_dir, file)
    if path is None:
        logger.error("%s names %s, which is not in the releases dir", MANIFEST_NAME, file)
        return None
    return Release(code, name, file, sha, size, path)


def _write_atomically(path: Path, data: bytes) -> None:
    tmp = path.with_name(path.name + ".new")
    tmp.write_bytes(data)
    os.replace(tmp, path)


def remove_other_apks(releases_dir: str | Path, keep: str) -> None:
    """Delete every ``*.apk`` in *releases_dir* except *keep* (one APK only)."""
    for entry in Path(releases_dir).iterdir():
        if entry.name != keep and entry.name.lower().endswith(".apk") and entry.is_file():
            entry.unlink()


def publish_release(
    releases_dir: str | Path, data: bytes, version_code: int, version_name: str, sha256: str
) -> Release:
    """Replace the published APK: file first, manifest last, then tidy up.

    *sha256* is the caller's server-side hash of *data*.
    """
    root = Path(releases_dir)
    root.mkdir(parents=True, exist_ok=True)
    file = apk_name(version_code)
    _write_atomically(root / file, data)
    manifest = {
        "versionCode": version_code,
        "versionName": version_name,
        "file": file,
        "sha256": sha256,
        "sizeBytes": len(data),
    }
    _write_atomically(root / MANIFEST_NAME, json.dumps(manifest, separators=(",", ":")).encode())
    remove_other_apks(root, keep=file)
    return Release(version_code, version_name, file, sha256, len(data), root / file)

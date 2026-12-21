"""Stage A5 deploy-artefact tests.

Static checks on the deployment artefacts this stage adds: the CI workflow
YAML, the Unraid GUI docker template, the ``.env.example`` reference, the
publish script and the Dockerfile. Nothing here imports server code - the
artefacts are parsed directly (pyyaml for the workflow, ``xml.etree`` for the
template). The Dockerfile gets a text inspection only: there is no Docker in
CI here, and a fake "build test" would prove nothing.

Repo privacy rules (AGENTS.md): committed files must not carry the home
domain, LAN IP addresses or secrets, and the privacy CI check enforces that.
These tests therefore only assert the *positive* placeholder conventions
(``example.com`` hostnames, ``192.0.2.x`` example IPs, empty env defaults) -
naming the forbidden terms here would add them to the repository.
"""

import re
import xml.etree.ElementTree as ET
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
WORKFLOW_PATH = REPO_ROOT / ".github" / "workflows" / "server-image.yml"
TEMPLATE_PATH = REPO_ROOT / "deploy" / "unraid" / "wordgames.xml"
ENV_EXAMPLE_PATH = REPO_ROOT / "deploy" / "unraid" / ".env.example"
SETUP_PERMISSIONS_PATH = REPO_ROOT / "deploy" / "unraid" / "setup-permissions.sh"
PUBLISH_SCRIPT = REPO_ROOT / "deploy" / "publish-apk.ps1"
DOCKERFILE_PATH = REPO_ROOT / "server" / "Dockerfile"

# The deployed SQLite URL: FOUR slashes -> the absolute path /data/wordgames.db.
# Three slashes would be the relative path data/wordgames.db under /app, which
# is a throwaway in-container file (D22 persistence would silently break).
DEPLOY_DATABASE_URL = "sqlite+aiosqlite:////data/wordgames.db"
DEPLOY_DATABASE_PATH = "/data/wordgames.db"

# These two must stay in step: the container's pinned non-root uid:gid and the
# uid:gid setup-permissions.sh gives the host appdata dirs.
EXPECTED_UID = 1000
EXPECTED_GID = 1000

# The 16 env vars the Unraid template must expose (card Stage A5, D15/D24;
# PUZZLE_SOURCE_URL added with the puzzle-source config move).
ENV_VARS = (
    "DATABASE_URL",
    "SMTP_HOST",
    "SMTP_PORT",
    "SMTP_USER",
    "SMTP_PASS",
    "SMTP_FROM",
    "SMTP_FROM_NAME",
    "ADMIN_EMAIL",
    "JWT_SECRET",
    "SCHEDULER_ENABLED",
    "PUZZLE_TIMEZONE",
    "PUZZLE_SOURCE_URL",
    "SCRAPE_MAX_ATTEMPTS",
    "SCRAPE_RETRY_DELAYS",
    "SCRAPE_HOUR",
    "TRUSTED_PROXIES",
)

IMAGE = "ghcr.io/jamesgallagher/wordgames-server"

# The Unraid GUI template icon (Stage B4 icon card, D23): the public raw URL of
# the committed 512px artwork. The repo is public, so a raw.githubusercontent.com
# URL is privacy-safe and resolvable by anyone installing the template.
ICON_URL = (
    "https://raw.githubusercontent.com/jamesgallagher/wordgames/main/"
    "design/icon/png/unraid-512.png"
)


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8")


# --- CI workflow ---------------------------------------------------------------


def _workflow():
    data = yaml.safe_load(_read(WORKFLOW_PATH))
    # YAML 1.1 parses the `on:` key as boolean True.
    triggers = data.get("on")
    if triggers is None:
        triggers = data.get(True)
    return data, triggers


def test_workflow_triggers_push_to_main_and_dispatch():
    _, triggers = _workflow()
    assert triggers is not None, "`on:` block missing"
    push = triggers["push"]
    assert push["branches"] == ["main"]
    assert "server/**" in push["paths"]
    assert "workflow_dispatch" in triggers


def test_workflow_permissions():
    data, _ = _workflow()
    assert data["permissions"] == {"contents": "read", "packages": "write"}


def test_workflow_has_concurrency_group():
    data, _ = _workflow()
    group = data["concurrency"]["group"]
    assert isinstance(group, str) and group


def test_workflow_builds_and_pushes_both_tags_with_gha_cache():
    data, _ = _workflow()
    steps = data["jobs"]["image"]["steps"]
    build = next(
        s for s in steps if "docker/build-push-action" in str(s.get("uses", ""))
    )
    with_ = build["with"]
    assert with_["context"] == "."
    assert with_["file"] == "server/Dockerfile"
    assert with_["push"] is True
    tags = [t.strip() for t in str(with_["tags"]).splitlines() if t.strip()]
    assert f"{IMAGE}:latest" in tags
    assert any("github.sha" in t for t in tags), "commit-sha tag missing"
    labels = [l.strip() for l in str(with_["labels"]).splitlines() if l.strip()]
    assert any(l.startswith("org.opencontainers.image.source=") for l in labels)
    assert any(l.startswith("org.opencontainers.image.revision=") for l in labels)
    assert with_["cache-from"] == "type=gha"
    assert with_["cache-to"] == "type=gha,mode=max"


def test_workflow_logs_into_ghcr_with_github_token():
    data, _ = _workflow()
    steps = data["jobs"]["image"]["steps"]
    login = next(
        s for s in steps if "docker/login-action" in str(s.get("uses", ""))
    )
    assert login["with"]["registry"] == "ghcr.io"
    assert "GITHUB_TOKEN" in str(login["with"]["password"])


# --- Unraid GUI docker template -------------------------------------------------


def _template():
    return ET.parse(TEMPLATE_PATH).getroot()


def _configs(root, type_):
    return [c for c in root.findall("Config") if c.get("Type") == type_]


def test_template_is_v2_container_with_repository_and_registry():
    root = _template()
    assert root.tag == "Container"
    assert root.get("version") == "2"
    assert root.findtext("Name") == "wordgames"
    assert root.findtext("Repository") == IMAGE
    assert root.findtext("Registry") == "https://ghcr.io"


def test_template_port_8087_to_8080_tcp():
    root = _template()
    ports = _configs(root, "Port")
    assert len(ports) == 1
    port = ports[0]
    assert port.get("Target") == "8080"  # container port
    assert port.get("Default") == "8087"  # host port
    assert port.get("Mode") == "tcp"
    assert root.findtext("WebUI") == "http://[IP]:[PORT:8087]/"


def test_template_three_volume_paths():
    root = _template()
    paths = _configs(root, "Path")
    got = {(p.get("Target"), p.get("Default"), p.get("Mode")) for p in paths}
    assert got == {
        ("/data", "/mnt/user/appdata/wordgames/data", "rw"),
        ("/images", "/mnt/user/appdata/wordgames/images", "rw"),
        ("/releases", "/mnt/user/appdata/wordgames/releases", "rw"),
    }


def test_template_env_variables_all_present_with_empty_defaults():
    root = _template()
    variables = _configs(root, "Variable")
    by_target = {v.get("Target"): v for v in variables}
    assert set(by_target) == set(ENV_VARS)
    # DATABASE_URL is the one deliberate exception: a pre-filled, non-secret
    # absolute /data path (see the DATABASE_URL tests below). Everything else,
    # secrets included, must default to empty so nothing private is committed.
    assert by_target["DATABASE_URL"].get("Default") == DEPLOY_DATABASE_URL
    for name in set(ENV_VARS) - {"DATABASE_URL"}:
        assert by_target[name].get("Default") == "", f"{name} must default to empty"
    # Secrets are masked in the Unraid GUI.
    for secret in ("SMTP_PASS", "JWT_SECRET"):
        assert by_target[secret].get("Mask") == "true"


def test_template_documents_tunnel_hostname_with_privacy_placeholder():
    root = _template()
    text = ET.tostring(root, encoding="unicode")
    assert "example.com" in text, (
        "description must document the Cloudflare-tunnel hostname pattern "
        "with the sanctioned placeholder domain"
    )


def test_template_unprivileged_bridge_with_restart_policy():
    root = _template()
    assert root.findtext("Privileged") == "false"
    assert root.findtext("Network") == "bridge"
    assert "--restart" in (root.findtext("ExtraParams") or "")


def test_template_icon_points_at_the_public_raw_artwork_url():
    """Stage B4 icon card (D23): the Unraid GUI shows the app-icon artwork.

    The <Icon> must be the public raw.githubusercontent.com URL of the
    committed 512px design (design/icon/png/unraid-512.png): the repo is
    public, so the URL is privacy-safe and resolves for anyone installing
    the template. A local path or a private host would not.
    """
    root = _template()
    assert root.findtext("Icon") == ICON_URL


# --- .env.example ---------------------------------------------------------------


def _env_example_values():
    values = {}
    for line in _read(ENV_EXAMPLE_PATH).splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        assert "=" in line, f"not a KEY=VALUE line: {line!r}"
        name, _, value = line.partition("=")
        values[name.strip()] = value.strip()
    return values


# The four pre-filled, non-secret deployment defaults in `.env.example`.
# Everything else (secrets and personal values) must stay an empty placeholder.
PUBLIC_ENV_DEFAULTS = {
    "DATABASE_URL": DEPLOY_DATABASE_URL,
    "SMTP_PORT": "587",
    "SCRAPE_MAX_ATTEMPTS": "5",
    "PUZZLE_TIMEZONE": "Australia/Melbourne",
}


def test_env_example_lists_every_variable_with_public_defaults():
    values = _env_example_values()
    assert set(values) == set(ENV_VARS)
    # The four public, non-secret defaults may be filled in...
    for name, expected in PUBLIC_ENV_DEFAULTS.items():
        assert values[name] == expected, f"{name} must carry the public default"
    # ...but every secret or personal value must stay empty.
    for name in set(ENV_VARS) - set(PUBLIC_ENV_DEFAULTS):
        assert values[name] == "", f"{name} must be an empty placeholder"


def test_env_example_has_no_inline_comments():
    """Docker only treats a line STARTING with '#' as a comment.

    An inline `#` after KEY=VALUE would be passed through as part of the
    value, silently corrupting it, so every comment must own its line.
    """
    for line in ENV_EXAMPLE_PATH.read_text(encoding="utf-8").splitlines():
        stripped = line.strip()
        if stripped and not stripped.startswith("#"):
            assert "#" not in line, f"inline comment after a value: {line!r}"


# --- Dockerfile (static inspection; no Docker in CI, no fake build test) --------


def test_dockerfile_static_inspection():
    text = _read(DOCKERFILE_PATH)
    assert "FROM python:3.12-slim" in text
    assert re.search(r"(?m)^USER\s+(?!root\b)\S+", text), "must run as a non-root USER"
    assert "EXPOSE 8080" in text
    assert "HEALTHCHECK" in text and "/health" in text
    assert "app.main:create_app" in text and "--factory" in text
    # Volume mount targets documented.
    for target in ("/data", "/images", "/releases"):
        assert target in text


# --- Deployed DATABASE_URL: absolute, on the /data volume ---------------------


def _dockerfile_env() -> dict[str, str]:
    """Parse the Dockerfile's ENV instructions (multi-line continuations too)."""
    values: dict[str, str] = {}
    lines = _read(DOCKERFILE_PATH).splitlines()
    index = 0
    while index < len(lines):
        line = lines[index].strip()
        if line.startswith("ENV "):
            block = line[len("ENV "):]
            while block.rstrip().endswith("\\"):
                block = block.rstrip()[:-1]
                index += 1
                block += " " + lines[index].strip()
            for token in block.split():
                if "=" in token:
                    name, _, value = token.partition("=")
                    values[name] = value.strip("\"'")
        index += 1
    return values


def test_four_slashes_resolve_to_the_absolute_data_path():
    """The whole point of the fix: SQLAlchemy's slash count decides the path."""
    from sqlalchemy.engine import make_url

    assert make_url(DEPLOY_DATABASE_URL).database == DEPLOY_DATABASE_PATH
    assert make_url(DEPLOY_DATABASE_URL).database.startswith("/")
    # Regression guard: the three-slash form is relative to the /app workdir.
    assert make_url("sqlite+aiosqlite:///data/wordgames.db").database == (
        "data/wordgames.db"
    )


def test_dockerfile_env_sets_the_absolute_database_url():
    env = _dockerfile_env()
    assert env["DATABASE_URL"] == DEPLOY_DATABASE_URL
    # The volume dirs stay absolute so the bind mounts are used.
    assert env["DATA_DIR"] == "/data"
    assert env["IMAGES_DIR"] == "/images"
    assert env["RELEASES_DIR"] == "/releases"


def test_template_database_url_is_the_absolute_form():
    root = _template()
    var = next(
        c for c in _configs(root, "Variable") if c.get("Target") == "DATABASE_URL"
    )
    assert var.get("Default") == DEPLOY_DATABASE_URL
    assert DEPLOY_DATABASE_URL in (var.get("Description") or "")


def test_env_example_documents_the_absolute_form():
    text = _read(ENV_EXAMPLE_PATH)
    assert DEPLOY_DATABASE_URL in text
    # Pre-filled as a public, non-secret deployment default (Stage A5 fix):
    # a blank DATABASE_URL would make a Docker env file override the image
    # default with an empty string, which config now rejects at startup.
    assert _env_example_values()["DATABASE_URL"] == DEPLOY_DATABASE_URL


def test_no_committed_deploy_artifact_uses_the_relative_sqlite_url():
    """Guards against the original bug (`///` = relative `data/wordgames.db`)."""
    pattern = re.compile(r"sqlite\+aiosqlite:///(?!/)")
    for path in (DOCKERFILE_PATH, TEMPLATE_PATH, ENV_EXAMPLE_PATH):
        assert not pattern.search(_read(path)), f"relative SQLite URL in {path}"


# --- Non-root container user: pinned UID, matching host-permission script -----


def _dockerfile_uid_gid() -> tuple[int, int]:
    text = _read(DOCKERFILE_PATH)
    uid = re.search(r"(?m)^ARG\s+APP_UID=(\d+)\s*$", text)
    gid = re.search(r"(?m)^ARG\s+APP_GID=(\d+)\s*$", text)
    assert uid, "Dockerfile must pin a numeric UID: ARG APP_UID=<uid>"
    assert gid, "Dockerfile must pin a numeric GID: ARG APP_GID=<gid>"
    # The user must actually be created with those values.
    assert '--uid "$APP_UID"' in text
    assert '--gid "$APP_GID"' in text
    return int(uid.group(1)), int(gid.group(1))


def test_dockerfile_user_is_numeric_and_matches_pinned_args():
    text = _read(DOCKERFILE_PATH)
    user = re.search(r"(?m)^USER\s+(\d+):(\d+)\s*$", text)
    assert user, "USER must be numeric (uid:gid), not a bare user name"
    uid, gid = _dockerfile_uid_gid()
    assert (int(user.group(1)), int(user.group(2))) == (uid, gid)
    assert (uid, gid) == (EXPECTED_UID, EXPECTED_GID)


def test_setup_permissions_script_chowns_the_three_appdata_dirs():
    script = _read(SETUP_PERMISSIONS_PATH)
    assert script.startswith("#!/bin/sh")
    suid = re.search(r'(?m)^APP_UID="\$\{APP_UID:-(\d+)\}"', script)
    sgid = re.search(r'(?m)^APP_GID="\$\{APP_GID:-(\d+)\}"', script)
    assert suid, "setup-permissions.sh must default APP_UID to a numeric uid"
    assert sgid, "setup-permissions.sh must default APP_GID to a numeric gid"
    for sub in ("data", "images", "releases"):
        assert f'"$APP_DIR/{sub}"' in script, f"{sub} dir not handled"
    assert re.search(
        r'chown -R "\$APP_UID:\$APP_GID" "\$APP_DIR/data" '
        r'"\$APP_DIR/images" "\$APP_DIR/releases"',
        script,
    ), "one recursive chown over all three appdata dirs"
    assert re.search(r'(?m)^mkdir -p "\$APP_DIR/data"', script)


def test_setup_permissions_uid_agrees_with_the_container_uid():
    """If these drift, a fresh bind mount is unwritable again (D22)."""
    uid, gid = _dockerfile_uid_gid()
    script = _read(SETUP_PERMISSIONS_PATH)
    suid = int(re.search(r'(?m)^APP_UID="\$\{APP_UID:-(\d+)\}"', script).group(1))
    sgid = int(re.search(r'(?m)^APP_GID="\$\{APP_GID:-(\d+)\}"', script).group(1))
    assert (suid, sgid) == (uid, gid)


def test_template_description_mentions_the_permission_step():
    description = _template().findtext("Description") or ""
    assert "setup-permissions.sh" in description
    assert "UID" in description


# --- Publish script: remote target must not be hardcoded -----------------------


def test_publish_script_takes_remote_target_from_param_or_env():
    """Privacy rules (AGENTS.md): the committed script carries no Unraid host/IP.

    The remote target comes from the -Ssh parameter or the WORDGAMES_SSH_TARGET
    environment variable (local session only); the -Ssh param has no default.
    """
    text = _read(PUBLISH_SCRIPT)
    assert "WORDGAMES_SSH_TARGET" in text, (
        "remote target should come from the env-var fallback"
    )
    assert not re.search(r"\$Ssh\s*=\s*'", text), (
        "the -Ssh parameter must not carry a committed default value"
    )

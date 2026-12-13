"""Static documentation tests for the deploy pipeline docs (card DEPLOY-1c,
updated for decision D46 — deploy over the maintainer's existing SSH key).

Guards the contract between the committed docs and the reviewed scripts:

* ``deploy/DEPLOY.md`` exists, pins the release signing fingerprint, carries
  ONLY the sanctioned placeholders (192.0.2.x IPs, example.com domains, the
  public ghcr.io/github.com repos), its "## Deploy log" section is EXACTLY
  compatible with what ``deploy/deploy.ps1`` step 10 appends: same heading
  text (the script searches ``^##\\s+Deploy log``) and a table header whose
  cell count matches the row template ``Format-DeployLogLine`` in
  ``deploy/deploy-lib.ps1`` actually writes (asserted by parsing the lib
  function's return template — not by a hardcoded copy). D46: the one-time
  setup no longer generates a restricted key or installs an authorized_keys
  forced-command line; the direct-invocation form
  (``SSH_ORIGINAL_COMMAND='<verb> <args>' <script>``) and the
  ``[A-Za-z0-9._-]`` token rule are documented, and ``WORDGAMES_SSH_KEY``
  is documented as OPTIONAL.
* ``AGENTS.md`` carries the Deploy rule (``deploy/deploy.ps1``, ``-DryRun``
  guidance) and exactly one DEPLOY-1 stage-checklist line (ticked or not).
* ``.opencode/command/deploy.md`` exists, has a ``description:`` frontmatter
  and points at ``deploy/deploy.ps1``.
* ``deploy/.env.deploy.example`` lists all four env keys; D46: no
  restricted-key generation or forced-command wording remains, and
  ``WORDGAMES_SSH_KEY`` is documented as OPTIONAL (blank/absent -> ssh
  default key).

No pwsh, no git, no network: pure file assertions, so the tests run anywhere.
"""

from __future__ import annotations

import re
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
DEPLOY_DIR = REPO_ROOT / "deploy"
DEPLOY_MD = DEPLOY_DIR / "DEPLOY.md"
LIB_PS1 = DEPLOY_DIR / "deploy-lib.ps1"
DEPLOY_PS1 = DEPLOY_DIR / "deploy.ps1"
ENV_EXAMPLE = DEPLOY_DIR / ".env.deploy.example"
AGENTS_MD = REPO_ROOT / "AGENTS.md"
COMMAND_MD = REPO_ROOT / ".opencode" / "command" / "deploy.md"

# The pinned release signing certificate (decision D17 / Stage B4) — public
# certificate metadata, not a secret.
SIGNING_FINGERPRINT = (
    "29:76:5B:DF:3B:73:F9:69:CD:B3:35:35:D4:8E:8B:A7:BE:C6:D9:BF:"
    "62:F3:46:D5:E8:E4:19:39:AA:1B:7F:EE"
)

# The keys deploy/.env.deploy.example lists. WORDGAMES_CONTAINER is OPTIONAL
# (review finding N3): the authoritative container name lives in
# remote-deploy.conf ON UNRAID. WORDGAMES_SSH_KEY is OPTIONAL too (decision
# D46): blank/absent -> ssh uses the maintainer's normal default key.
# deploy.ps1 only REQUIRES WORDGAMES_SSH_TARGET + WORDGAMES_PUBLIC_URL (see
# test_deploy_ps1.py's test_ssh_key_is_optional_target_and_url_required).
# The example keeps all four keys so users' local .env.deploy files stay
# valid.
EXAMPLE_ENV_KEYS = (
    "WORDGAMES_SSH_TARGET",
    "WORDGAMES_SSH_KEY",
    "WORDGAMES_CONTAINER",
    "WORDGAMES_PUBLIC_URL",
)

# Sanctioned placeholder forms only (AGENTS.md privacy rules): 192.0.2.x for
# IPs, example.com for domains; ghcr.io/github.com are the PUBLIC repo/registry
# hosts every committed file already names; localhost for the local test server.
ALLOWED_DOMAIN_SUFFIXES = ("example.com", "github.com", "ghcr.io", "localhost")

FILE_EXTENSIONS = {
    "sh", "ps1", "py", "kts", "kt", "json", "md", "yml", "yaml", "xml",
    "bat", "cmd", "txt", "java", "sql", "db", "apk", "gradle", "properties",
    "conf", "log", "ts", "js", "css", "html", "toml", "ini", "env",
}


def _cells(line: str) -> list[str]:
    """Markdown table row -> stripped cell list."""
    return [c.strip() for c in line.strip().strip("|").split("|")]


def _deploy_log_section_lines() -> list[str]:
    """The lines of DEPLOY.md's '## Deploy log' section (heading excluded)."""
    lines = DEPLOY_MD.read_text(encoding="utf-8").splitlines()
    start = None
    for i, line in enumerate(lines):
        # The SAME regex deploy.ps1 step 10 uses to find the section.
        if re.search(r"^##\s+Deploy log", line):
            start = i
            break
    assert start is not None, 'DEPLOY.md has no "## Deploy log" heading'
    section: list[str] = []
    for line in lines[start + 1:]:
        if re.search(r"^##\s", line):
            break
        section.append(line)
    return section


def _log_row_template_cells() -> list[str]:
    """The cell placeholders Format-DeployLogLine writes, parsed from the
    committed lib function (NOT a hardcoded copy — if the script's row format
    changes, this test follows it)."""
    lib_text = LIB_PS1.read_text(encoding="utf-8")
    m = re.search(
        r"function Format-DeployLogLine\s*\{.*?return\s*\"([^\"]+)\"",
        lib_text,
        re.DOTALL,
    )
    assert m, "deploy-lib.ps1 has no Format-DeployLogLine return template"
    template = m.group(1)
    cells = _cells(template)
    assert all("$" in c for c in cells), f"unexpected row template: {template!r}"
    return cells


# --- DEPLOY.md -----------------------------------------------------------------------


def test_deploy_md_exists():
    assert DEPLOY_MD.exists(), "deploy/DEPLOY.md is missing (card DEPLOY-1c)"


def test_deploy_md_has_deploy_log_heading_the_script_finds():
    """deploy.ps1 step 10 searches '^##\\s+Deploy log'; the heading must match."""
    lines = DEPLOY_MD.read_text(encoding="utf-8").splitlines()
    matches = [l for l in lines if re.search(r"^##\s+Deploy log", l)]
    assert len(matches) == 1, f"expected exactly one '## Deploy log' heading, got {len(matches)}"


def test_deploy_log_table_header_matches_the_row_template():
    """The table header + separator must accept the row deploy.ps1 appends:
    same cell count as Format-DeployLogLine's template, and a valid separator."""
    template_cells = _log_row_template_cells()
    section = _deploy_log_section_lines()
    # Locate header + separator: the first two pipe lines of the section
    # (prose notes before the table are allowed; data rows are not — the
    # first real deploy appends one).
    pipe_lines = [l for l in section if l.strip().startswith("|")]
    assert len(pipe_lines) >= 2, "Deploy log section has no table"
    header, separator = pipe_lines[0], pipe_lines[1]
    assert len(_cells(header)) == len(template_cells), (
        f"header has {len(_cells(header))} cells, the script appends "
        f"{len(template_cells)}"
    )
    sep_cells = _cells(separator)
    assert len(sep_cells) == len(template_cells)
    for c in sep_cells:
        assert re.fullmatch(r":?-{3,}:?", c), f"bad separator cell: {c!r}"
    # deploy.ps1 must actually use this formatter and this heading search.
    ps1_text = DEPLOY_PS1.read_text(encoding="utf-8")
    assert "Format-DeployLogLine" in ps1_text
    assert r"^##\s+Deploy log" in ps1_text


def test_deploy_md_pins_signing_fingerprint():
    text = DEPLOY_MD.read_text(encoding="utf-8")
    assert SIGNING_FINGERPRINT.replace(":", ": ") not in text  # canonical form only
    assert SIGNING_FINGERPRINT in text


def test_deploy_md_no_private_address():
    """No RFC1918 LAN prefix, and no domain beyond the sanctioned placeholder
    forms. The LAN prefix is built by concatenation: the pre-push privacy hook
    flags the literal in ANY added line (same pattern as test_deploy_ps1.py)."""
    lan_prefix = "192" + ".168."
    text = DEPLOY_MD.read_text(encoding="utf-8")
    assert lan_prefix not in text
    for m in re.finditer(
        r"\b[A-Za-z0-9][A-Za-z0-9-]*(?:\.[A-Za-z0-9-]+)*\.(?:com|net|org|io|dev|app|xyz|site|online|tech|cloud|co|uk|us|eu|me|sh|gg|ai)\b",
        text,
    ):
        token = m.group(0).lower()
        if token.rsplit(".", 1)[-1] in FILE_EXTENSIONS:
            continue  # a file name, not a host
        assert any(
            token == suffix or token.endswith("." + suffix)
            for suffix in ALLOWED_DOMAIN_SUFFIXES
        ), f"private-looking domain token: {token}"


def test_deploy_md_placeholders_present():
    text = DEPLOY_MD.read_text(encoding="utf-8")
    assert "root@192.0.2.10" in text
    assert "https://app.example.com" in text


def test_deploy_md_never_bypasses_privacy_hook():
    """The guide documents the hook; it must never suggest bypassing it."""
    text = DEPLOY_MD.read_text(encoding="utf-8")
    assert "--no-verify" not in text


def test_deploy_md_drops_restricted_key_setup():
    """D46: the one-time setup no longer generates a restricted key, installs
    an authorized_keys forced-command line, or proves a restriction — those
    steps are GONE (deploy runs over the maintainer's existing SSH access)."""
    text = DEPLOY_MD.read_text(encoding="utf-8")
    assert "ssh-keygen" not in text, "restricted-key generation must be gone (D46)"
    assert "no-port-forwarding" not in text, (
        "the forced-command authorized_keys entry must be gone (D46)"
    )
    assert "wordgames_deploy" not in text, (
        "the retired restricted-key path must not be documented (D46)"
    )
    assert "Prove the restriction" not in text


def test_deploy_md_documents_direct_invocation_and_optional_key():
    """D46: the new setup wording is present — install the SCRIPT (root-owned,
    755, LF, sha256 match); WORDGAMES_SSH_KEY documented OPTIONAL (blank/
    absent -> ssh default key); the invocation form
    SSH_ORIGINAL_COMMAND='<verb> <args>' <script> and the [A-Za-z0-9._-]
    token rule are documented."""
    text = DEPLOY_MD.read_text(encoding="utf-8")
    assert "SSH_ORIGINAL_COMMAND='<verb> <args>'" in text
    assert "/mnt/user/appdata/wordgames/deploy/remote-deploy.sh" in text
    assert "[A-Za-z0-9._-]" in text
    # The script-install requirements (D46 setup step (a)).
    assert "chmod 755" in text
    assert "sha256" in text
    # WORDGAMES_SSH_KEY is documented OPTIONAL on its own table row.
    assert re.search(r"WORDGAMES_SSH_KEY[^\n]*OPTIONAL", text), (
        "the env table must document WORDGAMES_SSH_KEY as OPTIONAL (D46)"
    )


# --- AGENTS.md --------------------------------------------------------------------------


def test_agents_md_deploy_rule():
    text = AGENTS_MD.read_text(encoding="utf-8")
    assert "## Deploy" in text, "AGENTS.md has no '## Deploy' section"
    assert "deploy/deploy.ps1" in text
    assert "-DryRun" in text
    assert "deploy/DEPLOY.md" in text


def test_agents_md_deploy_checklist_line():
    lines = AGENTS_MD.read_text(encoding="utf-8").splitlines()
    hits = [l for l in lines if "Stage DEPLOY-1" in l]
    assert len(hits) == 1, f"expected exactly one DEPLOY-1 checklist line, got {len(hits)}"
    # Either state is valid: the box is live card status, not a docs contract.
    assert re.match(r"- \[[ x]\] Stage DEPLOY-1\b", hits[0]), hits[0]


# --- .opencode/command/deploy.md ------------------------------------------------------------


def test_opencode_deploy_command():
    assert COMMAND_MD.exists(), ".opencode/command/deploy.md is missing"
    text = COMMAND_MD.read_text(encoding="utf-8")
    assert text.startswith("---"), "command file must start with YAML frontmatter"
    frontmatter = text.split("---", 2)[1]
    assert "description:" in frontmatter
    assert "deploy/deploy.ps1" in text
    assert "-DryRun" in text


# --- deploy/.env.deploy.example ------------------------------------------------------------------


def test_env_example_lists_all_four_keys():
    """The example lists all four keys (WORDGAMES_CONTAINER stays for local
    reference even though it is optional — N3; WORDGAMES_SSH_KEY stays listed
    even though it is optional — D46)."""
    text = ENV_EXAMPLE.read_text(encoding="utf-8")
    for key in EXAMPLE_ENV_KEYS:
        assert re.search(rf"^{key}=", text, re.MULTILINE), f"{key} missing from .env.deploy.example"


def test_env_example_ssh_key_optional_no_restricted_key():
    """D46: the example documents WORDGAMES_SSH_KEY as OPTIONAL (blank/absent
    -> ssh uses the default key; when set it is used with -i + IdentitiesOnly)
    and carries NO restricted-key generation or forced-command wording."""
    text = ENV_EXAMPLE.read_text(encoding="utf-8")
    assert "ssh-keygen" not in text
    assert "no-port-forwarding" not in text
    assert "forced-command" not in text.lower()
    assert "wordgames_deploy" not in text
    # The OPTIONAL wording sits with the SSH_KEY comment block.
    key_idx = text.index("WORDGAMES_SSH_KEY=")
    comment_block = text[max(0, key_idx - 600):key_idx]
    assert "OPTIONAL" in comment_block
    assert "default key" in comment_block

---
description: Run the Word Games deployment pipeline (deploy/deploy.ps1) per the AGENTS.md Deploy rule
---

Run the Word Games deployment. Follow these steps exactly:

1. Confirm the repo is on branch `main` with a clean working tree, and HEAD equals `origin/main` (the `deploy/deploy.ps1` preflight enforces this anyway — if not, stop and report).
2. Read `deploy/DEPLOY.md` (the deployment guide) and the AGENTS.md "Deploy" rule.
3. Decide dry-run vs real run per the AGENTS.md Deploy rule: if anything in the pipeline (`deploy/`, `server/app/cli.py`, `remote-deploy.sh`, CI workflows) changed since the last deploy — the newest line of the Deploy log in `deploy/DEPLOY.md` marks it — run `pwsh deploy/deploy.ps1 -DryRun` FIRST; a real run follows only once the dry run passes. Use `-SkipVersionBump` / `-Minor` only as the AGENTS.md rule dictates.
4. Run `pwsh deploy/deploy.ps1` (or with `-DryRun` / `-SkipVersionBump` as decided) from the repo root.
5. Report the script's output faithfully, including any `DEPLOY FAILED at step N` line and the rollback report if one was printed.

Never improvise deployment steps, never edit the deploy scripts to work around a failure, and never bypass the pre-push privacy hook or use `--no-verify`.

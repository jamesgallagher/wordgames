# Word Games server image (Stage A5; D6/D22: one Python/FastAPI container, SQLite).
# Build from the repo root, exactly as CI does (.github/workflows/server-image.yml):
#   docker build -f server/Dockerfile .
FROM python:3.12-slim

# No .pyc churn, unbuffered logs for `docker logs`. python:slim plus
# --no-cache-dir pip keeps the image small: no dev tooling, no curl/wget
# (the healthcheck below uses the Python interpreter instead).
ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1

WORKDIR /app

# Dependencies first, in their own layer: app-code changes (the daily thing)
# must not reinstall fastapi/uvicorn/sqlalchemy. With only pyproject.toml
# present the build resolves and installs [project.dependencies]; the project
# wheel (empty at this point) is reinstalled with --no-deps once the app code
# has been copied below.
COPY server/pyproject.toml ./
RUN pip install --no-cache-dir .

# App code; reinstall so `app` lands in site-packages and
# `uvicorn app.main:create_app --factory` resolves regardless of workdir.
COPY server/app ./app
RUN pip install --no-cache-dir --no-deps .

# Volume mount targets, mapped by deploy/unraid/wordgames.xml (D16/D22):
#   /data      SQLite database (wordgames.db)
#   /images    daily companion artwork (D3)
#   /releases  published APKs + wordgames.json manifest (D17)
# DATABASE_URL is ABSOLUTE - FOUR slashes after the scheme. SQLAlchemy reads
# exactly three slashes as the RELATIVE path data/wordgames.db, which under the
# /app workdir puts the database in a throwaway in-container directory that is
# lost on the next `docker run`. deploy/unraid/{wordgames.xml,.env.example} and
# tests/test_deploy_artifacts.py carry the same string; change all three
# together. The app's own default is a relative dev-only path (app/config.py);
# this image ENV overrides it, and Unraid's DATABASE_URL template variable
# overrides this ENV.
# These defaults make plain `docker run` write into the volumes. On Unraid,
# dockerMan always passes template Variables, blank ones as EMPTY STRINGS, and
# `-e KEY=` beats both this ENV and any `--env-file` - so fill the required
# template fields in the Unraid Docker GUI (see deploy/unraid/.env.example for
# the precedence note).
ENV DATABASE_URL=sqlite+aiosqlite:////data/wordgames.db \
    DATA_DIR=/data \
    IMAGES_DIR=/images \
    RELEASES_DIR=/releases

# Non-root: the app does no privileged work (single container, D22). UID/GID are
# PINNED to 1000:1000 rather than left to useradd's defaults, because Unraid
# bind-mounts host dirs OVER /data, /images and /releases and dockerMan creates
# missing host dirs as root: the ownership set below is then hidden, and the
# container user gets permission denied on first write. Run
# deploy/unraid/setup-permissions.sh once (as root on Unraid) to chown those
# host dirs to this SAME uid:gid. The container never runs as root.
ARG APP_UID=1000
ARG APP_GID=1000
RUN groupadd --gid "$APP_GID" wordgames \
    && useradd --uid "$APP_UID" --gid "$APP_GID" --create-home --shell /usr/sbin/nologin wordgames \
    && mkdir -p /data /images /releases \
    && chown -R "$APP_UID:$APP_GID" /data /images /releases
USER 1000:1000

VOLUME ["/data", "/images", "/releases"]

EXPOSE 8080

# python:slim ships no curl/wget, so the healthcheck uses the interpreter
# itself; urlopen raises on non-2xx, which is the non-zero exit Docker expects.
HEALTHCHECK --interval=30s --timeout=5s --start-period=10s --retries=3 \
    CMD python -c "import urllib.request; urllib.request.urlopen('http://127.0.0.1:8080/health', timeout=4)"

# App factory (app/main.py create_app) via uvicorn --factory; bind all
# interfaces so the published port (Unraid: host 8087 -> container 8080) works.
CMD ["uvicorn", "app.main:create_app", "--factory", "--host", "0.0.0.0", "--port", "8080"]

#!/bin/bash
#
# Fast Pixelki deploy: builds the images on THIS machine and ships them to roshi-server,
# so the server never compiles (no CPU spike, no slow capped build).
#
# Usage (from anywhere):
#   pxls/scripts/ship-pixelki.sh              # backend + pxls-web, thin upload (~50 MB)
#   pxls/scripts/ship-pixelki.sh backend      # only the Pxls backend (players reconnect 30-60 s)
#   pxls/scripts/ship-pixelki.sh web          # only pxls-web (a few seconds)
#   pxls/scripts/ship-pixelki.sh all --full   # send whole images (~200 MB gzipped)
#
# Thin upload: only the backend jar and the pxls-web app files (without node_modules) are
# sent, and the server layers them onto the images it already runs (FROM ...:latest, a
# few seconds, no compiling). Each thin deploy adds one layer; run --full now and then,
# and always when pxls-web dependencies changed (the script switches to --full itself
# when package.json / package-lock.json differ from what the server runs).
#
# Config is not baked in: docker-pxls.conf, the palette and pxls-web's config.json5 are
# mounted on the server, so the server checkouts are reset to the pushed branch as well.
#
# Template-only changes (views/partials) can still go live without any image: see
# pixelki-pxls notes (docker cp + restart).

set -euo pipefail

HOST="roshi-server"
BRANCH="main"
HERE="$(cd "$(dirname "$0")/.." && pwd)"          # pxls/
PXLS="$HERE"
WEB="$(cd "$HERE/../pxls-web" && pwd)"
STAGE="$HERE/.ship"                                  # git-ignored staging folder
REMOTE_DOCKER='export DOCKER_HOST=unix:///run/user/$(id -u)/docker.sock;'

WHAT="all"; FULL=false
for arg in "$@"; do
    case "$arg" in
        all|backend|web) WHAT="$arg" ;;
        --full) FULL=true ;;
        *) echo "Unknown option: $arg (use all|backend|web, --full)" >&2; exit 2 ;;
    esac
done
DO_BACKEND=false; DO_WEB=false
[ "$WHAT" != web ] && DO_BACKEND=true
[ "$WHAT" != backend ] && DO_WEB=true

step() { printf '\n== %s\n' "$*"; }

# The server checkout is reset to origin/$BRANCH, so what we build must be exactly that.
check_repo() {
    local dir="$1" name="$2"
    git -C "$dir" fetch -q origin "$BRANCH"
    if [ -n "$(git -C "$dir" status --porcelain --untracked-files=no)" ]; then
        echo "$name has uncommitted changes; commit and push first." >&2; exit 1
    fi
    if [ "$(git -C "$dir" rev-parse HEAD)" != "$(git -C "$dir" rev-parse "origin/$BRANCH")" ]; then
        echo "$name HEAD is not origin/$BRANCH (push, or check out $BRANCH)." >&2; exit 1
    fi
    echo "  $name $(git -C "$dir" log -1 --format='%h %s')"
}

step "Checking repositories"
$DO_BACKEND && check_repo "$PXLS" "pxls"
$DO_WEB && check_repo "$WEB" "pxls-web"

# Dependencies changed since what the server runs: node_modules must be rebuilt, so thin is not enough.
if $DO_WEB && ! $FULL; then
    server_rev=$(ssh "$HOST" 'git -C ~/pxls-web rev-parse HEAD')
    if ! git -C "$WEB" cat-file -e "$server_rev" 2>/dev/null \
        || [ -n "$(git -C "$WEB" diff --name-only "$server_rev" HEAD -- package.json package-lock.json)" ]; then
        echo "  pxls-web dependencies changed since the server's $server_rev: switching to --full"
        FULL=true
    fi
fi

step "Building images locally"
$DO_BACKEND && (cd "$PXLS" && docker build -q -t pxls-pxls-backend:latest . >/dev/null && echo "  pxls-pxls-backend built")
# The word filter is a port of plvtuber-login's: refuse to ship one that disagrees with it.
if $DO_BACKEND; then
    if ! selftest=$(docker run --rm --entrypoint java pxls-pxls-backend:latest -cp /app/pxls.jar space.pxls.filter.WordRules 2>&1); then
        echo "$selftest" | tail -20
        echo "  word filter self-test failed: fix the port or re-export the cases (plvtuber-login: npm run export:word-rules)"
        exit 1
    fi
    echo "  word filter self-test passed"
    if ! selftest=$(docker run --rm --entrypoint java pxls-pxls-backend:latest -cp /app/pxls.jar space.pxls.user.LockstepDetector 2>&1); then
        echo "$selftest" | tail -20
        echo "  same-IP timing self-test failed (space.pxls.user.LockstepDetector)"
        exit 1
    fi
    echo "  same-IP timing self-test passed"
    if ! selftest=$(docker run --rm --entrypoint java pxls-pxls-backend:latest -cp /app/pxls.jar space.pxls.auth.RenewingOidcClient 2>&1); then
        echo "$selftest" | tail -20
        echo "  login renewal self-test failed (space.pxls.auth.RenewingOidcClient)"
        exit 1
    fi
    echo "  login renewal self-test passed"
fi
$DO_WEB && (cd "$WEB" && docker build -q -t pxls-web-frontend:latest . >/dev/null && echo "  pxls-web-frontend built")

IMAGES=(); $DO_BACKEND && IMAGES+=(pxls-pxls-backend:latest); $DO_WEB && IMAGES+=(pxls-web-frontend:latest)

if $FULL; then
    step "Sending whole images (${IMAGES[*]})"
    docker save "${IMAGES[@]}" | gzip -1 | ssh "$HOST" "$REMOTE_DOCKER gunzip | docker load"
else
    step "Packing changed files"
    rm -rf "$STAGE"; mkdir -p "$STAGE/payload"
    if $DO_BACKEND; then
        mkdir -p "$STAGE/payload/backend"
        cid=$(docker create pxls-pxls-backend:latest)
        docker cp -q "$cid:/app/pxls.jar" "$STAGE/payload/backend/pxls.jar"; docker rm -f "$cid" >/dev/null
        printf 'FROM pxls-pxls-backend:latest\nCOPY pxls.jar /app/pxls.jar\n' > "$STAGE/payload/backend/Dockerfile"
    fi
    if $DO_WEB; then
        mkdir -p "$STAGE/payload/web"
        cid=$(docker create pxls-web-frontend:latest)
        docker cp -q "$cid:/app" "$STAGE/payload/web/app"; docker rm -f "$cid" >/dev/null
        rm -rf "$STAGE/payload/web/app/node_modules" "$STAGE/payload/web/app/config.json5"
        printf 'FROM pxls-web-frontend:latest\nCOPY app/ /app/\n' > "$STAGE/payload/web/Dockerfile"
    fi
    tar czf "$STAGE/payload.tgz" -C "$STAGE/payload" .
    echo "  $(du -h "$STAGE/payload.tgz" | cut -f1) to send"

    step "Uploading"
    scp "$STAGE/payload.tgz" "$HOST:pixelki-payload.tgz"

    step "Layering onto the server's images"
    ssh "$HOST" "$REMOTE_DOCKER set -e; rm -rf ~/pixelki-payload && mkdir ~/pixelki-payload \
        && tar xzf ~/pixelki-payload.tgz -C ~/pixelki-payload \
        && if [ -d ~/pixelki-payload/backend ]; then docker build -q -t pxls-pxls-backend:latest ~/pixelki-payload/backend >/dev/null && echo '  backend image ready'; fi \
        && if [ -d ~/pixelki-payload/web ]; then docker build -q -t pxls-web-frontend:latest ~/pixelki-payload/web >/dev/null && echo '  web image ready'; fi \
        && rm -rf ~/pixelki-payload ~/pixelki-payload.tgz"
    rm -rf "$STAGE"
fi

step "Swapping containers"
ssh "$HOST" "$REMOTE_DOCKER set -e
    if $DO_BACKEND; then
        cd ~/Pxls && git fetch -q origin && git reset -q --hard origin/$BRANCH
        docker-compose up -d --no-build pxls-backend 2>&1 | tail -1
    fi
    if $DO_WEB; then
        cd ~/pxls-web && git fetch -q origin && git reset -q --hard origin/$BRANCH
        docker-compose up -d --no-build 2>&1 | tail -1
    fi
    docker image prune -f >/dev/null
    docker ps --filter name=pxls --format '  {{.Names}} {{.Status}}'"

step "Done"

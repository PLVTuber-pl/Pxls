#!/bin/bash
#
# Puts Pixelki (Pxls backend + pxls-web) on roshi-server at https://pixelki.plvtuber.pl
# (pxls.plvtuber.pl, the 2025 address, redirects there).
# Run from this machine; it works over SSH and asks for sudo on the server for nginx.
#
# Usage:
#   scripts/deploy-pixelki.sh            # testing mode: canvas always open, hidden (no site link)
#   scripts/deploy-pixelki.sh --launch   # follow the Pixelki event dates in PLVTuber admin
#   scripts/deploy-pixelki.sh --update   # just pull the branch and rebuild (keeps .env, config, nginx)
#
# Before the first run: admin -> OAuth apps -> first-party web app, client_secret_basic,
# grants authorization_code + refresh_token, scopes "openid profile offline_access",
# redirect URI exactly
#   https://pixelki.plvtuber.pl/auth?client_name=OidcClient
# The client ID and secret are typed here, never echoed, and go straight to ~/Pxls/.env.
#
# Leaves the 2025 edition alone: its volumes (pxls_postgres_data, pxls_board_data) are not
# touched; 2026 runs on its own volumes.

set -euo pipefail

HOST="roshi-server"
BRANCH="plvtuber-2026"
DOMAIN="pixelki.plvtuber.pl"
OLD_DOMAIN="pxls.plvtuber.pl"
WEB_PORT=4011
EVENT_URL="https://plvtuber.pl/api/community-events/pixelki/current"
DOCKER_ENV='set -o pipefail; export DOCKER_HOST=unix:///run/user/$(id -u)/docker.sock;'

# Prompts need a terminal; under Claude Code's "!" there is none.
INTERACTIVE=false; [ -t 0 ] && INTERACTIVE=true

MODE="test"
case "${1:-}" in
    "") ;;
    --launch) MODE="launch" ;;
    --update) MODE="update" ;;
    *) echo "Unknown option: $1 (use --launch or --update)" >&2; exit 2 ;;
esac

step() { echo; echo "== $*"; }

# --- 1. secrets + event mode -------------------------------------------------
if [ "$MODE" != "update" ]; then
    step "Pxls login client and event mode (~/Pxls/.env)"
    if ssh "$HOST" 'test -s ~/Pxls/.env'; then
        if $INTERACTIVE; then
            read -rp "~/Pxls/.env already exists. Replace the client ID/secret? [y/N] " replace
        else
            replace="n"; echo "  keeping the client ID/secret already in ~/Pxls/.env"
        fi
    elif $INTERACTIVE; then
        replace="y"
    else
        echo "No ~/Pxls/.env yet: run this in a terminal so it can ask for the client ID/secret." >&2; exit 1
    fi
    if [[ "$replace" =~ ^[Yy]$ ]]; then
        read -rp "OAuth client ID: " client_id
        read -rsp "OAuth client secret (hidden): " client_secret; echo
        [ -n "$client_id" ] && [ -n "$client_secret" ] || { echo "Both are required." >&2; exit 1; }
        # Sent over SSH stdin, written with 600 permissions; never on a command line.
        printf 'PXLS_AUTH_CLIENT_ID=%s\nPXLS_AUTH_CLIENT_SECRET=%s\n' "$client_id" "$client_secret" \
            | ssh "$HOST" 'umask 077; cat > ~/Pxls/.env.new'
        unset client_secret
    else
        ssh "$HOST" 'umask 077; grep -E "^PXLS_AUTH_CLIENT_(ID|SECRET)=" ~/Pxls/.env > ~/Pxls/.env.new'
    fi
    if [ "$MODE" = "test" ]; then
        ssh "$HOST" 'echo "PXLS_EVENT_STATUS_URL=" >> ~/Pxls/.env.new'
        echo "  testing mode: canvas always open"
    else
        echo "  launch mode: placing follows the Pixelki event in admin ($EVENT_URL)"
    fi
    ssh "$HOST" 'mv ~/Pxls/.env.new ~/Pxls/.env && chmod 600 ~/Pxls/.env'
fi

# --- 2. pxls-web config ------------------------------------------------------
if [ "$MODE" != "update" ]; then
    step "pxls-web config (~/pxls-web/config.json5)"
    ssh "$HOST" "cp ~/pxls-web/config.json5 ~/pxls-web/config.json5.bak-\$(date +%Y%m%d-%H%M%S) \
        && sed -i -E 's#^([[:space:]]*)origin:.*#\\1embedOrigin: \"https://plvtuber.pl\",#; s#^([[:space:]]*)title:.*#\\1title: \"PLVTuber Pixelki\",#' ~/pxls-web/config.json5 \
        && grep -E 'embedOrigin|title|proxyTo' ~/pxls-web/config.json5 | sed 's/^/  /'"
fi

# Google Analytics on the canvas: the same GA4 property as plvtuber.pl. Added once to
# an existing config, in every mode, so updates pick it up too.
ssh "$HOST" "grep -q gaMeasurementId ~/pxls-web/config.json5 || sed -i -E 's#^([[:space:]]*)title:(.*)#\\1title:\\2\\n\\1gaMeasurementId: \"G-L1T3PCD0C5\",#' ~/pxls-web/config.json5"

# --- 2b. host address for the backend's login/API route ----------------------
# login.plvtuber.pl and plvtuber.pl are mapped to the server's own nginx (see
# docker-compose.yml extra_hosts); keep the detected LAN address in .env.
ssh "$HOST" 'ip=$(hostname -I | awk "{print \$1}"); [ -n "$ip" ] || { echo "could not detect the server IP" >&2; exit 1; }
    touch ~/Pxls/.env; chmod 600 ~/Pxls/.env
    if grep -q "^PXLS_HOST_IP=" ~/Pxls/.env; then sed -i "s/^PXLS_HOST_IP=.*/PXLS_HOST_IP=$ip/" ~/Pxls/.env; else echo "PXLS_HOST_IP=$ip" >> ~/Pxls/.env; fi
    echo "  backend reaches login.plvtuber.pl via $ip (local nginx)"'

# --- 3. code + containers ----------------------------------------------------
step "Pull $BRANCH and build (this takes a few minutes)"
# checkout -f: the server's old local edits to docker-pxls.conf are already in the branch.
ssh "$HOST" "$DOCKER_ENV docker network inspect pxls-network >/dev/null 2>&1 || docker network create pxls-network >/dev/null
    cd ~/Pxls && git fetch -q origin && git checkout -q -f $BRANCH && git reset -q --hard origin/$BRANCH \
        && git log -1 --format='  Pxls     %h %s' && docker-compose up -d --build 2>&1 | tail -2
    cd ~/pxls-web && git fetch -q origin && git checkout -q $BRANCH && git reset -q --hard origin/$BRANCH \
        && git log -1 --format='  pxls-web %h %s' && docker-compose up -d --build 2>&1 | tail -2"

step "Waiting for the canvas to answer"
for i in $(seq 1 40); do
    if info=$(ssh "$HOST" "curl -sf http://127.0.0.1:$WEB_PORT/info" 2>/dev/null); then
        echo "$info" | python3 -c 'import json,sys; d=json.load(sys.stdin); print("  canvas {}x{}, {} colours, event: {}".format(d["width"], d["height"], len(d["palette"]), d.get("event")))'
        break
    fi
    [ "$i" = 40 ] && { echo "  no answer after 2 minutes; logs: ssh $HOST 'cd ~/Pxls && docker-compose logs --tail 50'" >&2; exit 1; }
    sleep 3
done

# --- 4. nginx + certificate --------------------------------------------------
if [ "$MODE" != "update" ]; then
    step "nginx: $DOMAIN -> 127.0.0.1:$WEB_PORT, $OLD_DOMAIN -> redirect"
    if ssh "$HOST" "test -L /etc/nginx/sites-enabled/$DOMAIN && grep -q 'listen 443' /etc/nginx/sites-available/$DOMAIN"; then
        echo "  already set up"
    elif $INTERACTIVE; then
        "$(dirname "$0")/pixelki-nginx.sh"
    else
        echo "  sudo needs a terminal. Open one and run:"
        echo "    $(cd "$(dirname "$0")" && pwd)/pixelki-nginx.sh"
    fi
fi

step "Public check"
code=$(curl -s -o /dev/null -w '%{http_code}' "https://$DOMAIN/info" || true)
echo "  https://$DOMAIN/info -> HTTP $code"
[ "$code" = "200" ] && echo "  Done: open https://$DOMAIN, sign in and place a pixel." \
    || echo "  Not reachable yet. Cloudflare may need a minute; check: ssh $HOST 'sudo nginx -t'"

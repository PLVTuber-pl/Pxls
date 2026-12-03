#!/bin/bash
#
# nginx + certificates for Pixelki on roshi-server:
#   pixelki.plvtuber.pl -> pxls-web on 127.0.0.1:4011
#   pxls.plvtuber.pl    -> 301 to pixelki.plvtuber.pl (the 2025 address)
#
# Run in a real terminal (not Claude Code's "!"): sudo on the server asks for your password.
#   scripts/pixelki-nginx.sh
#
# Existing site files are backed up next to themselves (.bak-<time>) before being replaced.
# Safe to run again: certbot keeps certificates that are still valid.

set -euo pipefail

HOST="roshi-server"
DOMAIN="pixelki.plvtuber.pl"
OLD_DOMAIN="pxls.plvtuber.pl"

if [ ! -t 0 ]; then
    echo "This needs a terminal for the sudo password. Open one and run:" >&2
    echo "  $0" >&2
    exit 1
fi

read -r -d '' SITE_MAIN <<'NGINX' || true
# Pixelki canvas (pxls-web on 127.0.0.1:4011). certbot adds the 443 block.
server {
    server_name pixelki.plvtuber.pl;
    # published templates are sent as base64 (pxls TemplatesHandler keeps them under 1 MB)
    client_max_body_size 2m;

    location / {
        proxy_pass http://127.0.0.1:4011;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;

        # WebSocket (pixels and chat)
        proxy_http_version 1.1;
        proxy_set_header Upgrade $http_upgrade;
        proxy_set_header Connection "upgrade";
        proxy_read_timeout 1h;
    }

    listen 80;
}
NGINX

read -r -d '' SITE_OLD <<'NGINX' || true
# 2025 address of the Pixelki canvas: send everyone to the new one. certbot adds the 443 block.
server {
    server_name pxls.plvtuber.pl;
    return 301 https://pixelki.plvtuber.pl$request_uri;
    listen 80;
}
NGINX

read -r -d '' INSTALL <<EOF || true
#!/bin/bash
set -euo pipefail
stamp=\$(date +%Y%m%d-%H%M%S)
for d in $DOMAIN $OLD_DOMAIN; do
    f=/etc/nginx/sites-available/\$d
    if [ -e "\$f" ]; then sudo cp "\$f" "\$f.bak-\$stamp"; echo "  backed up \$f"; fi
    sudo cp ~/pixelki-nginx/\$d "\$f"
    sudo ln -sf "\$f" /etc/nginx/sites-enabled/\$d
done
sudo nginx -t
sudo systemctl reload nginx
echo "== certificates"
sudo certbot --nginx --non-interactive --keep-until-expiring --redirect -d $DOMAIN
sudo certbot --nginx --non-interactive --keep-until-expiring --redirect -d $OLD_DOMAIN
sudo nginx -t
sudo systemctl reload nginx
EOF

echo "== Uploading site files to $HOST:~/pixelki-nginx"
ssh "$HOST" "mkdir -p ~/pixelki-nginx"
printf '%s\n' "$SITE_MAIN" | ssh "$HOST" "cat > ~/pixelki-nginx/$DOMAIN"
printf '%s\n' "$SITE_OLD" | ssh "$HOST" "cat > ~/pixelki-nginx/$OLD_DOMAIN"
printf '%s\n' "$INSTALL" | ssh "$HOST" "cat > ~/pixelki-nginx/install.sh && chmod +x ~/pixelki-nginx/install.sh"

echo "== Installing on $HOST (sudo will ask for your password)"
ssh -t "$HOST" "~/pixelki-nginx/install.sh"

echo "== Public check"
sleep 3
main=$(curl -s -o /dev/null -w '%{http_code}' "https://$DOMAIN/info" || true)
old=$(curl -s -o /dev/null -w '%{http_code} -> %{redirect_url}' "https://$OLD_DOMAIN/" || true)
echo "  https://$DOMAIN/info -> HTTP $main"
echo "  https://$OLD_DOMAIN/ -> HTTP $old"
if [ "$main" = "200" ]; then
    echo "  Done: open https://$DOMAIN, sign in and place a pixel."
else
    echo "  Not answering yet. Cloudflare can take a minute; run this again or check: ssh $HOST 'sudo nginx -t'"
fi

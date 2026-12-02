#!/bin/bash
#
# Read-only: every account created in a time window, on login.plvtuber.pl and on Pixelki,
# to spot a burst of alts. Nothing is changed. Emails show only their first letter and
# domain, IPs only as the mod panel's short codes (keyed, not reversible), so the output can be pasted around.
#
# Usage: scripts/check-signups.sh ["2026-12-01 22:30"] ["2026-12-02 00:30"]   (Polish time)

set -euo pipefail
FROM="${1:-2026-12-01 22:30}"
TO="${2:-2026-12-02 00:30}"
for t in "$FROM" "$TO"; do
    [[ "$t" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}\ [0-9]{2}:[0-9]{2}$ ]] || { echo "Times look like 2026-12-01 22:30" >&2; exit 2; }
done
FROM_ISO=$(TZ=Europe/Warsaw date -d "$FROM" --iso-8601=seconds)
TO_ISO=$(TZ=Europe/Warsaw date -d "$TO" --iso-8601=seconds)
echo "Window: $FROM_ISO .. $TO_ISO"

echo
echo "== login.plvtuber.pl accounts created in the window (id, created, name, sign-in methods)"
ssh roshi-server 'export DOCKER_HOST=unix:///run/user/$(id -u)/docker.sock;
docker exec -i plvtuber-api-mongo-1 sh -c '\''mongosh --quiet -u "$MONGO_INITDB_ROOT_USERNAME" -p "$MONGO_INITDB_ROOT_PASSWORD" --authenticationDatabase admin plvtuber_login --eval "$(cat)"'\''' <<JS
const from = new Date("$FROM_ISO"), to = new Date("$TO_ISO");
const mask = (e) => e ? e[0] + "***@" + e.split("@")[1] : "";
const fmt = (d) => d ? d.toLocaleString("sv-SE", { timeZone: "Europe/Warsaw" }) : "";
db.accounts.find({ createdAt: { \$gte: from, \$lte: to } }).sort({ createdAt: 1 }).forEach((a) => {
  const ids = db.identities.find({ accountId: a._id }).toArray()
    .map((i) => i.provider + (i.username ? ":" + i.username : "") + (i.email ? ":" + mask(i.email) + (i.emailVerified ? "" : "(unverified)") : ""));
  print([a._id.toString(), fmt(a.createdAt), a.status, JSON.stringify(a.displayName), ids.join(" ")].join("  "));
});
print("total: " + db.accounts.countDocuments({ createdAt: { \$gte: from, \$lte: to } }));
JS

echo
echo "== Pixelki accounts created in the window (sub = login account id; IPs hashed)"
ssh roshi-server 'export DOCKER_HOST=unix:///run/user/$(id -u)/docker.sock; cd ~/Pxls && docker-compose exec -T postgres psql -U pxls -d pxls -P pager=off -v ON_ERROR_STOP=1' <<SQL
SELECT u.id, u.username, u.sub,
       to_char((u.signup_time AT TIME ZONE current_setting('TimeZone')) AT TIME ZONE 'Europe/Warsaw', 'MM-DD HH24:MI:SS') AS signed_up,
       left(md5((SELECT value FROM plvtuber_settings WHERE key = 'ip_hash_secret') || host(u.signup_ip)),8) AS signup_ip,
       (SELECT string_agg(DISTINCT left(md5((SELECT value FROM plvtuber_settings WHERE key = 'ip_hash_secret') || host(l.ip)),8), ',') FROM ip_log l WHERE l."user" = u.id) AS all_ips,
       (SELECT count(*) FROM pixels p WHERE p.who = u.id) AS pixels,
       to_char((SELECT (min(time) AT TIME ZONE current_setting('TimeZone')) AT TIME ZONE 'Europe/Warsaw' FROM pixels p WHERE p.who = u.id), 'HH24:MI:SS') AS first_pixel,
       to_char((SELECT (max(time) AT TIME ZONE current_setting('TimeZone')) AT TIME ZONE 'Europe/Warsaw' FROM pixels p WHERE p.who = u.id), 'HH24:MI:SS') AS last_pixel,
       u.ban_expiry IS NOT NULL OR u.is_shadow_banned AS banned
FROM users u
WHERE (u.signup_time AT TIME ZONE current_setting('TimeZone')) BETWEEN '$FROM_ISO'::timestamptz AND '$TO_ISO'::timestamptz
ORDER BY u.signup_time;

\echo == Of those, IPs shared by more than one account
SELECT left(md5((SELECT value FROM plvtuber_settings WHERE key = 'ip_hash_secret') || host(l.ip)),8) AS ip, count(DISTINCT l."user") AS accounts, string_agg(DISTINCT u.username, ', ') AS usernames
FROM ip_log l JOIN users u ON u.id = l."user"
WHERE l."user" IN (SELECT id FROM users WHERE (signup_time AT TIME ZONE current_setting('TimeZone')) BETWEEN '$FROM_ISO'::timestamptz AND '$TO_ISO'::timestamptz)
GROUP BY l.ip HAVING count(DISTINCT l."user") > 1 ORDER BY 2 DESC;
SQL

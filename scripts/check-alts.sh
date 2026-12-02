#!/bin/bash
#
# Read-only look at one Pixelki player: their accounts on shared IPs and how fast they place.
# Nothing is changed. IPs are shown as the same short codes as the mod panel (keyed, not reversible), so the output can be pasted around.
# An IPv6 /64 block counts as one IP (plvtuber_ip_group, made by the Pxls backend on start).
#
# Usage: scripts/check-alts.sh <username> [hours=24]

set -euo pipefail
NAME="${1:?usage: check-alts.sh <username> [hours]}"
HOURS="${2:-24}"
[[ "$NAME" =~ ^[A-Za-z0-9_-]+$ ]] || { echo "Username may only contain letters, digits, _ and -" >&2; exit 2; }
[[ "$HOURS" =~ ^[0-9]+$ ]] || { echo "Hours must be a number" >&2; exit 2; }

ssh roshi-server 'export DOCKER_HOST=unix:///run/user/$(id -u)/docker.sock; cd ~/Pxls && docker-compose exec -T postgres psql -U pxls -d pxls -P pager=off -v ON_ERROR_STOP=1' <<SQL
\echo == The account
SELECT id, username, sub, signup_time, plvtuber_ip_code(signup_ip) AS signup_ip, plvtuber_ip_code(last_ip) AS last_ip,
       ban_expiry, is_shadow_banned, (SELECT count(*) FROM pixels p WHERE p.who = u.id) AS pixels
FROM users u WHERE username = '$NAME';

\echo == Every account that used one of its IPs (ip_log), plus same signup/last IP
WITH me AS (SELECT id FROM users WHERE username = '$NAME'),
     my_ips AS (SELECT ip FROM ip_log WHERE "user" = (SELECT id FROM me)
                UNION SELECT signup_ip FROM users WHERE id = (SELECT id FROM me) AND signup_ip IS NOT NULL
                UNION SELECT last_ip FROM users WHERE id = (SELECT id FROM me) AND last_ip IS NOT NULL),
     my_groups AS (SELECT DISTINCT plvtuber_ip_group(ip) AS g FROM my_ips),
     others AS (SELECT "user" AS id, ip FROM ip_log WHERE plvtuber_ip_group(ip) IN (SELECT g FROM my_groups)
                UNION SELECT id, signup_ip FROM users WHERE plvtuber_ip_group(signup_ip) IN (SELECT g FROM my_groups)
                UNION SELECT id, last_ip FROM users WHERE plvtuber_ip_group(last_ip) IN (SELECT g FROM my_groups))
SELECT u.id, u.username, u.signup_time, string_agg(DISTINCT plvtuber_ip_code(o.ip), ',') AS shared_ips,
       (SELECT count(*) FROM pixels p WHERE p.who = u.id) AS pixels,
       (SELECT max(time) FROM pixels p WHERE p.who = u.id) AS last_pixel
FROM others o JOIN users u ON u.id = o.id
GROUP BY u.id, u.username, u.signup_time ORDER BY u.signup_time;

\echo == Fastest placers in the last $HOURS h: most pixels in one minute (not mod actions)
SELECT u.username, date_trunc('minute', p.time) AS minute, count(*) AS pixels_in_minute
FROM pixels p JOIN users u ON u.id = p.who
WHERE p.time > now() - interval '$HOURS hours' AND NOT p.mod_action AND NOT p.rollback_action AND NOT p.undo_action
GROUP BY 1, 2 HAVING count(*) >= 8 ORDER BY 3 DESC LIMIT 25;

\echo == Its last 60 pixels, with who placed a pixel within 3 s before each one (lockstep accounts)
WITH mine AS (SELECT p.* FROM pixels p JOIN users u ON u.id = p.who WHERE u.username = '$NAME'
              ORDER BY p.time DESC LIMIT 60)
SELECT m.time, m.x, m.y, m.color,
       (SELECT string_agg(DISTINCT u2.username, ',') FROM pixels q JOIN users u2 ON u2.id = q.who
        WHERE q.who <> m.who AND q.time BETWEEN m.time - interval '3 seconds' AND m.time
          AND abs(q.x - m.x) <= 15 AND abs(q.y - m.y) <= 15) AS nearby_others
FROM mine m ORDER BY m.time;
SQL

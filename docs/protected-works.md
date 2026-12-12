# Protected works and faction join requests (design)

Status: draft for review by staff, 2026-12-11. Nothing built yet. Pixelki is paused while this is
decided (`pixelki pause`).

## Why

The canvas rules allow painting over anyone's pixels. On 10-11.12 a 36-member faction (AB) covered
the middle of a 7-member faction's (AUU) finished wolf art with its own drawing (1,771 pixels in one
night). Right after, a throwaway account (antyanty1) spent three hours dotting and crossing out AB's
block. Both were allowed by the rules. The small group had no way to defend its art except
retaliation, and the big group had no cheap way to repair. Players asked for fairer rules (Discord
tickets 0024-0027).

Goal: a finished work can be defended. Damaging it is slow, repairing it is fast. The canvas stays
open; nothing is hard-locked.

## Decisions taken (by the user, 2026-12-11)

1. Joining a faction needs acceptance. Players send a request; the owner or an officer accepts it.
2. Each faction can protect exactly one work, chosen from a template.
3. Changing the protected work starts a 24 h wait before it can be changed again.
4. Non-members placing a wrong colour on a protected work get a big cooldown penalty (no hard lock).
   Repairing (placing the template's colour) is cheap.
5. At rollout, staff assign one protected area to each faction from the art already on the canvas.

## 1. Faction join requests

Today any player can join any faction in one click (only a faction ban stops it). That makes
membership meaningless as a basis for protection.

- New: `faction_join_request (fid, uid, created_at, message)` and an officer flag on
  `faction_membership` (`role`: member / officer; the owner stays in `faction.owner`).
- "Dołącz" sends a request instead of joining. The owner and officers see pending requests in the
  faction panel (count badge) and accept or decline. The player gets a notification either way.
- Owner can make members officers and take it back. Officers can accept/decline and remove plain
  members; they cannot remove other officers, ban, delete or transfer the faction.
- Existing members stay members. Pending requests expire after 7 days. A declined player can ask again
  after 24 h. Faction bans keep working as now (banned players cannot request).
- Staff can still add or remove anyone (MOD panel / CLI).

## 2. Protected work

One per faction. Stored as:

`protected_work (id, fid, name, x, y, width, height, reference BYTEA, created_by, created_at,
changed_at, status, staff_note)`

`reference` holds one palette index per cell of the box, 255 = not part of the work (transparent in
the template). The server keeps every active work in an in-memory grid (cell → work id + colour) so
the placement check costs nothing per pixel.

### How it changes placing

For a placement on a cell that belongs to an active protected work:

| Who / what | Cooldown |
|---|---|
| Correct colour (repair), anyone | base × **repair multiplier** (default 0.25), replaces the 2.5× overwrite multiplier |
| Wrong colour, member of the owning faction | normal rules (the faction may rework its own art) |
| Wrong colour, anyone else | base × **damage multiplier** (default 10), replaces the 2.5× overwrite multiplier |

Stacked pixels (the user, 2026-12-11): stacking works as today. A player can spend the pixels they
have stacked, damage included; the penalty applies to the cooldown that follows, so the next new
pixel takes 10× as long. At most one stack (6 pixels) of damage, then a long wait.

"Member" = member for at least 24 h (so a fresh accepted member cannot be planted to grief). Both
multipliers and the 24 h live in `pxls.conf` (`protection { ... }`).

Undo within 5 s refunds as today. Staff (`board.cooldown.ignore`) are unaffected.

### Choosing and changing the work (by the faction)

- Owner or officer picks one of the faction's shared templates (`#tpl` links) and its position.
- The server checks before accepting:
  - size: the work's box at most `protection.maxWidth` × `protection.maxHeight` (200×200, the user
    2026-12-11) and inside the canvas. On the 11.12 canvas only three groupings go over: AB's block
    (345×196), HAT's tank (234×122) and BZI's area (244×125, possibly two works side by side);
  - finished: at least 80% of the reference cells already show the right colour;
  - owner (since 2026-12-11, replaces "60% placed by members"): the template's author is a
    member (or the owner) of the faction, and no OLDER active template by a member of another
    faction has at least half of the work's cells in the same place and colour (a re-upload of
    someone else's art; teams make their template before painting). Who placed the pixels does
    not matter, so outside helpers count toward "finished". The owner and officers still choose;
    staff `--force` skips this check;
  - no overlap with another faction's active protected work.
- Accepted: the work becomes active at once and everyone online sees the new outline.
- Changing or removing it starts a 24 h wait (`changed_at`) before the next change. Staff can lift it.

### Rollout: staff assign the first works

Before the canvas reopens, staff mark one area per faction from the current canvas, without
templates:

- CLI `pixelki protect assign <faction tag> <x1> <y1> <x2> <y2> [--name …] [--only-members]`
  (also a MOD panel dialog). The reference is the current canvas in the box; `--only-members` keeps
  only cells whose current pixel was placed by a faction member (the rest = 255).
- The same size and overlap limits apply; staff can override them.
- Staff agree the areas with each faction owner first (Discord). Whether to restore anything first
  (e.g. AUU's wolf) is a separate decision.

### Lapsing

Approved by the user 2026-12-11. A work that stays under 60% correct (50% until 2026-12-12) for 24 h stops being protected (status `lapsed`), so abandoned
art can be reused. The faction can re-activate it after repairing (same checks, no 24 h wait for the
same work).

## 3. What players see

- Canvas setting "Pokaż chronione prace": outlines of protected works with the faction tag.
- Pixel lookup: "Chroniona praca: <name> (<faction>)".
- Before a wrong-colour placement on someone else's protected work: a warning with the cooldown it will
  cost (shown once per work per session, then the cursor tint keeps reminding).
- Faction panel: the protected work, its condition (% correct), a damage list (who, when, how many
  pixels, last 48 h) and a "Napraw" template overlay that shows only the wrong cells.
- Info panel: the rules text gets a section about protected works.

## 4. Staff

- MOD panel "Chronione prace": list (faction, size, condition, last change), assign, edit box, remove,
  lift the 24 h wait, notes. Every action in the admin log.
- Griefing report: an account whose last 50 placements are mostly damage on protected works and
  that has built nothing of its own gets an automatic report in Zgłoszenia (would have flagged
  antyanty1 after a few minutes).
- `pixelki protect list|show|assign|remove|unlock` in the CLI.

## 5. Rules text to add (to be written in Polish and proofread)

- Each faction can protect one finished work. Damaging someone else's protected work costs a much
  longer cooldown; repairing is fast.
- Griefing without building anything, and messages aimed at a player or group on the canvas, break
  the rules (new point; covers the antyanty1 case in future).

## Settled 2026-12-11 (the user)

1. Defaults stay: damage ×10, repair ×0.25, box at most 200×200, 80% finished, template by a member,
   lapse after 24 h under 50% (60% since 2026-12-12).
2. Solo artists make a one-person faction; no separate solo protection.
3. Nothing is restored before reopening (AUU's wolf stays as it is; the owners can repair it).
4. The antyanty1 reports and the AB/AUU tickets get closed as "no violation of the rules at the
   time" with a reply pointing to the new system, after it is built. The canvas stays paused and
   nobody is answered until then.

## Built 2026-12-11 (not shipped)

Backend (this repo, branch feature/protected-works):

- `user/FactionRoster`: `faction_membership.role` + `joined_at` (rows from before get 2000-01-01,
  so existing members count as established at once), `faction_join_request`. Joining
  (`PUT /factions/{id} {joinState:true}`) now files a request; new PUT actions `cancelRequest`,
  `request {user, accept}`, `officer {user, state}` (owner only), `kick` (owner: anyone but
  themselves, officer: plain members). The owner and online officers get an alert per request.
- `protection/ProtectionManager`: the cell map, `classify` (REPAIR / OWN / DAMAGE), condition
  measured from the board every minute, lapsing, griefing reports (`insertServerReport`).
  `PacketHandler.handlePlace`: repair = base × 0.25, damage = base × 10 instead of the 2.5×;
  damage from the stack sets a pending penalty that the next real cooldown takes, and the stack
  does not refill until the penalty ends (`User.stackBlockedUntil`). Undo restores both.
- `protection/ProtectionHandler`: public `/protection`, `/protection/{id}` (reference base64),
  `/protection/{id}/damage` (members and staff), faction `/protection/faction/{fid}[/check|
  /remove|/reactivate]` (owner/officer), staff `/admin/protection[/assign|/remove|/note|
  /liftWait|/reactivate]` (`protection.manage`, moderator). Socket packet `protection` on change.
- Config block `protection {}` in reference.conf (defaults = the decisions above).
- CLI: `pixelki protect [list | assign | remove | note | reactivate | lift-wait]`.

Frontend (pxls-web, branch feature/protected-works): profile Frakcje tab (requests, officers,
kick, "Chroniona praca" dialog with check/protect/remove/reactivate and the damage list),
canvas overlay `public/include/protection.js` (faction-colour outlines, pink "do naprawy"
cells, two-click warning before damage, lookup line "Chroniona praca"), settings "Chronione
prace", MOD panel "Chronione prace", info panel section "Frakcje i chronione prace"
(proofread by Qwen).

Tested on a local docker stack: requests/accept/decline + 24 h re-ask wait, officer and kick
rights, template check + protect + 24 h change wait, cooldowns (damage 100 s on a 10 s base,
repair 3 s, own rework 25 s), stacked damage → penalty on the next cooldown and no stack refill,
undo removes the penalty and the damage row, griefing report, lapse + reactivate, staff assign
from canvas with --only-members, overlap refusal, browser outlines/repair marks/warning/profile/
MOD panel.

Known limits:
- A pending penalty from stacked damage lives in memory; a backend restart drops it.
- Pxls fires pointerup and mouseup for one click; the warning ignores the twin (< 50 ms).

Rollout (keep the canvas paused until done):
1. Ship backend + web (`ship-pixelki.sh all`); roles-reference.conf must be pushed (new
   `protection.manage`).
2. For each faction, staff pick its area: `pixelki protect assign <TAG> x1 y1 x2 y2
   --only-members` (shows what it would protect), then the same with `--yes`. Works over
   200×200 need `--force` or a smaller box.
3. `pixelki protect` to review, then unpause.

## Faction template lists (added 2026-12-11)

Each faction has a shared template list (`faction_template`, `FactionTemplates.java`, max 20).
Any member adds a #tpl template with `POST /templates/{code}/faction {fid, add:true}` (the
"Dodaj do [TAG]" button in the canvas Templates panel); the person who added it, the owner or
an officer removes it (`add:false`). `GET /templates` returns `factions` with each list. The list is
visible only to members. A deleted or taken-down template drops out of it.

The protected work must come from this list: `POST /protection/faction/{fid}` and `/check` refuse a
template that is not on it. Managers press "Chroń tę pracę" on a list entry (Templates panel) or pick
it in the profile dialog. `/check` also returns `waitSeconds`, so the dialogs show the change wait
before the click. Staff assignment (`/admin/protection`, `pixelki protect assign`) is unchanged.

## Works by faction size (2026-12-11)

A player asked what stops a 10-person guild from splitting into 10 one-person factions with one
protected work each. Helpers count toward "finished" and the template author is whoever uploaded
it, so splitting cost almost nothing while staying together allowed a single work. The user chose
to let bigger factions protect more works:

- allowance = `protection.worksBase` (1) + one per `protection.membersPerExtraWork` (10)
  established members (owner included, members after `memberAge`, banned and shadowbanned
  accounts left out). AB with 36 members may protect 4 works, a solo faction 1;
- adding a work to a free place does not start the 24 h change wait, but is refused while a wait
  runs (so remove + add cannot skip it); replacing or removing a work starts the wait;
- a work may not overlap another active work, the faction's own included (except the one it
  replaces);
- a faction over its allowance (members left) for `protection.overLimitAfter` (24 h) loses its
  newest extra works: status `lapsed`, `lapse_reason` `over_limit`; re-activating needs room;
- staff assign follows the allowance too (`--force` skips only size/finished/owner);
  `pixelki protect assign … --replace <id>` puts a work in place of another.
- Cutting one big work into chunks across split factions to dodge the 200×200 limit is handled
  by staff judgment (staff may remove the protection), no code guard.

API: `GET /protection/faction/{fid}` returns `works[]`, `members`, `allowance`; protect/check take
`replace`; remove/reactivate take `{id}`. `GET /templates` factions carry `works[]`, `allowance`,
`membersPerExtraWork`. Tested on a local stack (12 IP players).

## Filling the space around another work (2026-12-11)

A player asked about protecting a template whose pixels lie partly on another protected work.
Option `cutOverlap` (checkbox "Wytnij części leżące na innych chronionych pracach" in the
template panel, profile window and MOD panel; CLI `protect assign … --cut`): the template's cells
on other active works become "not part" and the rest is protected, so a work can fill the space
around another. Authorship (older-copy check) is judged on the whole template, "finished" and
the lapse condition on what is left. The overlap refusal message points to the option. Tested
locally: 2,091-pixel template around a 441-pixel work, 441 cut, 1,650 protected.

## Templates made from the canvas (added 2026-12-11)

For art painted without a template. Templates panel → "Utwórz szablon z zaznaczenia": the player
taps two opposite corners on the canvas (pan and zoom still work between the taps; Esc or
"Anuluj" leaves), names it, and `POST /templates/snapshot {x1, y1, x2, y2, title}` makes the
template on the server (pxls-web `public/include/canvasSnapshot.js`, pxls
`TemplatesHandler.snapshot`).

- The server reads the box from the board itself: only cells whose current pixel a player
  placed (`ReferenceBuilder.paintedOnCanvas`; background and starting art stay transparent),
  empty edges trimmed, one image pixel per canvas pixel in palette colours, `unconverted`.
  So the reference matches the canvas 100% at creation.
- Box at most `templates.snapshotMaxSide` (default 500) per side. Same gates as sharing (signed
  in, not banned, `templates.minPixels`, link limit, name filter) and the same rate limit.
- The row is marked `public_templates.from_canvas`; the panel shows ", z płótna" after the
  position.
- Protection (the user, 2026-12-11): a snapshot is made after the painting, so its age proves
  nothing. Protecting one needs the faction's members (owner included) to have placed at least
  `protection.minByMembers` (60%) of its matching pixels, on top of the usual rules. Helpers
  still count for uploaded templates.
- In the older-copy check an older snapshot blocks only if its author's faction painted at least
  60% of it, so snapshotting someone's art first does not take it from them.
- Tested on a local stack: a snapshot of another faction's art is refused (0%), the painters'
  own snapshot protects (100% finished, not blocked by the earlier foreign snapshot), and a later
  uploaded copy of it is blocked by the painters' snapshot.

## Only painted cells are protected (added 2026-12-11)

The user: claiming at 80% made the last 20% go 4× faster (repair ×0.25 counted for unpainted
cells too) and reserved empty space. Now a work protects only its "joined" cells, the ones that
have shown the template's colour since it was protected (`protected_work.joined`, one bit per
cell of the box, `set_bit` order).

- At protection: joined = cells right on the canvas now.
- A cell joins when someone places the right colour there (Kind FINISH, normal cooldown), or
  when the minute check finds it right (staff fills, rollbacks). Undoing that placement takes
  it out again.
- Not joined: ordinary canvas (no damage penalty, no repair discount, no "do naprawy" mark, no
  warning; the lookup line says the pixel is not protected yet).
- Joined: repair ×0.5 (`protection.repairMultiplier`, was 0.25), damage ×10, members as before.
- Works from before (joined NULL) are filled in once at start: right now, or ever had the
  template's colour in the pixel history.
- `GET /protection/{id}` carries `joined` (base64 bits); summaries carry the `joined` count.
- Tested on a local stack: unpainted wrong colour 10 s, unpainted right colour 10 s and joins,
  place + undo leaves it out, damage 100 s, repair 5 s, backfill, client lookup.

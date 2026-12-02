# Word filter (chat and names)

Pixelki filters chat, account names and faction names/tags with plvtuber-login's word
filter (plvtuber-login `docs/name-filter.md`). Moderators manage the list in the PLVTuber
admin panel, Names page → Rules; each rule applies to names, chat or both.

## Where the list comes from

- `resources/word-rules.json`: the built-in list, bundled. In force from start until the
  first successful read, and for good when `wordFilter.rulesUrl` is empty.
- `wordFilter.rulesUrl` (`https://login.plvtuber.pl/apps/word-rules`): read every
  `refreshInterval` (30 s) with `auth.client` / `auth.secret` (HTTP Basic, first-party app
  only). 304 while unchanged. A failed or odd answer keeps the last good list.

## Chat

Checked word by word (`space.pxls.filter.WordFilter.checkChat`), plus letters typed one by
one (`n i g g e r`) and slur word pairs (`kill yourself`). @mentions are skipped.

- **Ordinary swearing** (`vulgar`): allowed, as the chat rules say ("Zwykłe przekleństwa są
  w porządku"). Still refused in names.
- **Insults** (`other`, e.g. pedał, ciota in chat): shown with the words starred out. The
  original stays in `chat_messages.content`, the shown text in `filtered`.
- **Slur**: not shown to anyone. `ChatFilterEnforcer`:
  - stores the message already purged (`purge_reason` "Filtr czatu: <term>"), so staff can
    read it from the report but it never appears in chat or history;
  - records the hit in `chat_filter_hits`;
  - chat ban: a new account (`wordFilter.chat.newAccountAge` 24 h or
    `newAccountPixels` 50 all-time) is muted for good at the first slur; anyone else gets
    `strikes` (15 min, then 24 h) per slur within `strikeWindow` (7 days), then permanent;
  - files a chat report (reporter "Filtr czatu") in Zgłoszenia with the original text;
  - staff (`user.admin`) are never banned automatically; their message is still not shown.

## Names

- Sign-up (`UserManager.signUp`): the name from login.plvtuber.pl is checked as a platform
  name. A refused name becomes `Gracz`/`GraczN` with a rename request; a slur also turns
  chat off for good and files a server report with the original name.
- Self-rename (`/execNameChange`): checked as a typed name (staff look-alikes refused too).
- Faction names and tags: checked as platform names (a "PLVTuber fans" faction is fine).
- Staff renames (`/admin/forceNameChange`) are not filtered.

## Keeping the port in step with login

`WordNormalizer` and `WordFilter` are line-by-line ports of plvtuber-login's
`src/names/normalize.ts` and `rules.ts`. `resources/word-filter-cases.json` holds shared
cases with login's answers; `WordRules.selfTest` runs them:

- `java -cp pxls.jar space.pxls.filter.WordRules` (exit code 1 on any disagreement);
- console: `wordfilter selftest`, and `cf <text>` to see how a text is treated;
- `scripts/ship-pixelki.sh` refuses to ship a backend that fails it.

After changing the built-in list, the cases or the matching in login, run
`npm run export:word-rules -- <this repo>/resources` there and commit both JSON files here.

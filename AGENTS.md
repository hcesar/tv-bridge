# TV Bridge — guide for AI agents

You are piloting a real Android TV / Google TV through the TV Bridge app.
Read this before sending commands.

## Connect

The user gives you a pairing URL:

```
https://tvbridge.gamecenter-hc.workers.dev/r/<roomId>#<token>
```

- `roomId` is the path segment after `/r/`; `token` is the fragment after `#`.
- **The token is a password.** Never log it, commit it, or repeat it back
  unnecessarily. If it leaks, tell the user to generate a new code in the app.
- Every request carries `Authorization: Bearer <token>`.

```sh
BASE=https://tvbridge.gamecenter-hc.workers.dev
ROOM=<roomId>; TOKEN=<token>

# Send a batch of commands (they run in order, stopping at the first error)
curl -X POST $BASE/r/$ROOM/commands \
  -H "Authorization: Bearer $TOKEN" -H 'content-type: application/json' \
  -d '{"commands":[{"id":"'$(date +%s)'-c1","cmd":"state"}]}'

# Read results (wait = long-poll seconds; repeat with a short wait if needed)
curl "$BASE/r/$ROOM/results?ids=<the id you sent>&wait=10" -H "Authorization: Bearer $TOKEN"

# Is the TV online?
curl $BASE/r/$ROOM/status -H "Authorization: Bearer $TOKEN"
```

Rules that will bite you if ignored:

- **Command ids must be unique** (prefix them with a timestamp). An id is
  single-use for 10 minutes: the relay answers HTTP 409 with `duplicate` and
  `duplicateIds` and queues nothing; the TV does not run a repeated id either
  (`"duplicate": true`). If a POST's answer was lost, read `results` for the
  same ids before sending anything again.
- A batch stops at the first failing command; the rest come back with
  `"skipped": true` (TV Bridge 1.16+) and did not run.
- **Use `media` `play` / `pause`, not `key` `play_pause`**, which toggles.
  Add `"package":"disney"` (name or alias) to hit that app's session only;
  without it the foreground app is preferred.
- Commands expire after 5 minutes. If the TV is offline (standby, app
  closed), nothing runs — ask the user to wake it instead of queueing.
- Results include a `screen` summary (foreground package, focused label)
  after each command. Use it to verify, not assume.

`pilot.py` in this repo is a reference client:
`TVBRIDGE_URL=<pairing url> python3 pilot.py '{"cmd":"state"}'`.

## Experiment 1.22+

Use `experiment` only for diagnostics. Keep normal navigation on the usual
commands. Send one standalone request and inspect the result before acting
again. Shortcuts and app schemas reject it. No shell, intent, arbitrary
keycode or numeric action is accepted. Stop on `needs_user` or
`aborted_by_user`. Never activate a purchase or subscription.

```text
{"cmd":"experiment","op":"gesture","points":[[x,y],...],"durationMs":350,"continueStroke":false,"screenshot":false}
{"cmd":"experiment","op":"perform_action","action":"CLICK","index":3}  // ou "text":"..." ou "bounds":[l,t,r,b]
{"cmd":"experiment","op":"global_action","action":"BACK"}
```

- **gesture** takes 1–32 screen pixel pairs, or fractions in 0..1 with
  `"normalized":true` (1 maps to the last pixel). One point taps or holds.
  Multiple points trace a swipe or fling. `durationMs` is 1–10000, default 350.
  `continueStroke:true` requires at least 2 ms and reserves the last millisecond
  for a chained stationary release at the endpoint within this command.
  Check `dispatched`, `completed`, `cancelled` and, when chained,
  `continuationDispatched`. ROMs may refuse or cancel. The callback timeout
  is duration plus 2500 ms. On timeout or continuation error, inspect the
  screen before any further input. There is no automatic retry.
- **perform_action** takes exactly one active-window selector. Use the zero-based
  `i` from a fresh `read_screen` as `index`, exact `bounds`, or a case- and
  accent-insensitive `text` substring of the label or description. As with
  `click_text`, text skips editable fields and menu labels. Non-clickable nodes
  are eligible. Multiple matches return an error with `data.candidates` indices.
  The action runs directly on `data.target` and returns raw `performed`.
  Actions are CLICK, LONG_CLICK, FOCUS, ACCESSIBILITY_FOCUS, CLEAR_ACCESSIBILITY_FOCUS,
  SCROLL_FORWARD, SCROLL_BACKWARD, EXPAND, COLLAPSE, DISMISS, SELECT, CLEAR_SELECTION,
  CLEAR_FOCUS, SET_SELECTION (integer UTF-16 offsets
  `0 <= selectionStart <= selectionEnd <= text length`),
  NEXT_AT_MOVEMENT_GRANULARITY and PREVIOUS_AT_MOVEMENT_GRANULARITY
  (`movementGranularity` of CHARACTER, WORD, LINE, PARAGRAPH or PAGE),
  NEXT_HTML_ELEMENT and PREVIOUS_HTML_ELEMENT (`htmlElement` such as H1).
- **global_action** returns the Android `code` and raw `performed`, without
  ADB or focus fallback. Names are BACK, HOME, RECENTS, NOTIFICATIONS,
  QUICK_SETTINGS, POWER_DIALOG, TOGGLE_SPLIT_SCREEN, LOCK_SCREEN, TAKE_SCREENSHOT,
  DISMISS_NOTIFICATION_SHADE, DPAD_UP (16), DPAD_DOWN (17), DPAD_LEFT (18),
  DPAD_RIGHT (19) and DPAD_CENTER (20). D-pad support varies by ROM.
  SDK 34 has no MENU or MEDIA_PLAY_PAUSE global constant.

Check `data.op` and `data.after` (also returned as `screen`) for `package`,
`focusedLabel`, `focusedBounds` and `nodeCount` (same traversal as
`read_screen` with maxNodes 900 and depth limit 24). Sensitive labels are
withheld. `ok:true` can accompany a raw false result. Any operation accepts
`"screenshot":true` for `data.screenshot` with the usual screenshot options
and JPEG limit of 460800 bytes. A capture error can follow an executed action.

## App schemas (1.20+)

Check `{"cmd":"list_app_schemas"}` first and read the record's notes.
Use `{"cmd":"import_app_schemas","schemas":[...]}` with reviewed [apps/](apps/)
records or save your own. Missing schemas have no automatic default.
Send one action at a time and verify the screen between commands.

```json
{"cmd":"app_action","app":"disney","action":"search","query":"Return of the Jedi"}
{"cmd":"app_action","app":"disney","action":"open_title","title":"Return of the Jedi"}
{"cmd":"app_action","app":"disney","action":"play"}
```

Other actions are `pause`, `resume` and `continueWatching` (requires a saved route).
Media defaults require a session for that app. Check `state` for the right title.
Never assume inclusion. Stop on `needs_user` or `aborted_by_user`.

Optional `"requiresAdb":["search","openTitle"]` lists distinct actions
(`search`, `openTitle`, `play`, `pause`, `resume`, `continueWatching`).
When `state` reports `adbPaired: false`, listed actions fail before any
step. Pair ADB or adjust the schema. Only declare a requirement after
testing on the device.

Learn the Search entry point once, verify the keyboard and learn how to open
the actual result card. Save with `save_app_schema` and fields `app`, optional
`package`, `goToSearch`, `keyboard`, `openTitle`, playback routes, `confirm`,
`intents` and `notes`. Choose `inputText`, `treeKeyboard` (key events off) or a
registered `blindKeyboard`. Inspect starting focus before every blind search.
The Prime sample starts **after** the manual checks in `prime-busca`.
Recheck the selected title and included Play control before each OK sequence.
Netflix needs a photo and device verification. Claro requires manual Search setup.

Use `export_app_schemas` to back up records and `delete_app_schema` with `app`
to remove one. Limit records to 50 steps total and 16,384 characters.
Keep schema commands outside shortcuts. See [README](README.md#app-schemas-120)
for link forms, placeholders, step rules, confirmation and import limits.

## Saved shortcuts

The bridge stores **shortcuts** on the device: named sequences of
primitive commands, with `{{param}}` placeholders.

- `{"cmd":"list_shortcuts"}` — what is already learned (name,
  description, steps).
- `{"cmd":"run_shortcut","name":"disney-search-play","params":{"query":"retorno de jedi"}}`
  — `{{query}}` is replaced only inside string values of the steps; quotes are
  safe. Params are strings, numbers or booleans; a missing one leaves the
  placeholder as written.
- `{"cmd":"save_shortcut","name":"...","description":"...","steps":[...]}`
- `{"cmd":"delete_shortcut","name":"..."}`
- `{"cmd":"export_shortcuts"}` / `{"cmd":"import_shortcuts","shortcuts":[...]}`
  — move shortcuts between devices, or version them in this repo under
  `shortcuts/` (one JSON file per shortcut, same shape as export).

Workflow: if a shortcut exists for the app/task, run it and verify the
result. If not, pilot manually (below), and once a sequence works,
**save it as a shortcut** with a description of what you learned
(entry point, quirks, how playback is confirmed), so the next agent
just calls it. Prefer parameterized shortcuts (`{{query}}`) over
one-off title-specific ones. If a shortcut breaks (layout changed),
re-learn it manually and overwrite it with `save_shortcut`.

A step may carry `expect` (wait_for conditions checked after it), `retry`
(0-5) and `onFail` (`stop` default, or `continue`):
`{"cmd":"click_text","text":"ASSISTIR","expect":{"screenChanged":true},"retry":2}`.
Retry repeats the action, so only where twice is harmless; it is refused on
typing other than `ensure_text`. See README.md.

Prefer `wait_for` to a fixed `wait` in shortcuts. Wait for a sign that the
next action is available, e.g. `{"cmd":"wait_for","package":"disney","text":"ASSISTIR","timeoutMs":25000}`.
A timeout stops the shortcut. Inspect the last screen before retrying.
For an empty tree, try `screenStable: true` and verify the menu with a screenshot.

## Piloting manually (learning a new app)

Loop: `state` → `read_screen` → act → `read_screen` again. Never act
blind twice in a row.

Commands: `experiment` (diagnostics only), `type_prime_grid`, `ensure_text`, `probe_intents`, `state`, `read_screen` (`maxNodes` ≤ 900), `read_windows`,
`screenshot`, `open_app` (allowlist: `max`, `netflix`, `youtube`,
`prime`, `disney`, `globoplay`, `tvbridge`), `open_url` (allowlisted
streaming domains only, optional `app` to pin the package),
`click_text`, `click_xy` (`{x,y}` or `{nx,ny}` fractions), `swipe`,
`click_focused`, `type_text` (**use this to type**, see below), `set_text`
(`submit` optional), `type_keyboard` (low level, key by key), `key`
(`back|home|up|down|left|right|ok|play_pause`, a digit `0`-`9`, or a digit
string such as `1234`; see below), `volume`
(`delta`/`level`), `media` (`play|pause|next|previous`, optional `package`), `wait` (`ms`),
`wait_for`, `wait_for_text`, plus the app schema and shortcut commands above, the blind keyboard
commands (`save_keyboard`, `list_keyboards`, `delete_keyboard`, `export_keyboards`,
`import_keyboards`, `type_on_keyboard`) and the built-in
`{"cmd":"shortcut","action":"search_play","app":"max","query":"..."}` /
`resume_continue_watching` for Max.

Except for the Prime grid below, to type anything (a search, a name, an e-mail) use one command, not
`set_text` or manual `type_keyboard`:
`{"cmd":"type_text","text":"Coração Valente"}` (optional `submit`, `append`,
`clear`, max 200 characters). It picks, in order: the accessibility input method
(1.15+, Android 13+, `via: "inputMethod"`: whole text with accents, no ADB) when a
text field is focused; real key events (needs the TV's ADB paired and Network
debugging on); the input method for an editor the tree does not show; setting the
focused field; the on-screen keyboard; the only text field. Open the app's search
first. With key events, or on a keyboard, accents without a key are dropped
and characters without a key are skipped (`normalized`, `skipped` in the
result). Check `verified`: when `false`, `read_screen`/`screenshot` before going
on. With `via: "inputMethod"` and nothing on screen, repeat with
`"inputMethod": false`. It can take up to two minutes, so keep waiting on
`results`; do not re-send. Details in README.md.

`{"cmd":"ensure_text","text":"..."}` (1.17+) makes the focused or only field
hold the text and is safe to repeat. It fails without a readable field (Prime:
use `type_text`) and on password fields.

To reach a control, in this order: deep link (`open_url`/`open_app`) →
`click_text`/`click_focused` (they try `ACTION_CLICK`, then focus + a real OK;
`via` says which worked) → `key` arrows, checking `focusedLabel` each press
(with geometric and paired ADB fallbacks) → `click_xy` last.

Do not guess what an app accepts: `{"cmd":"probe_intents","app":"prime"}` lists,
without opening anything, whether it declares search, play-from-search and each
deep link (`urls` adds your own). Then confirm the link that resolves by opening
it and reading the screen.

Since 1.13, key events and the on-screen keyboard clear only readable,
nonempty fields by default. With `cleared: "skippedUnreadable"`, old text
may remain. `clear: true` restores blind clearing (up to 40 backspaces),
which may exit search. `append: true` or `clear: false` always preserves text.

**Prime Video (1.18+)** on the Xiaomi ignores text key events and exposes
neither a readable tree nor an IME editor. Run `prime-busca` to open Prime,
inspect its screenshot, then navigate to Search one key and screenshot at
a time. Only after confirming an empty field and focus on A, run
`{"cmd":"run_shortcut","name":"prime-search-play","params":{"query":"todo mundo odeia o chris"}}`.
It stops at a results screenshot. Check the query and title visually.
Never assume inclusion or press a payment control.

Direct use: `{"cmd":"type_prime_grid","text":"Chris","start":"a"}`.
D-pad and OK assume six columns, no wrap and focus retained after OK.
The final row is provisionally 7890, space, delete (JSON `\b`). Clear
is unmapped. Verify wide keys on the device. Package checks cannot confirm
Search. Check `normalized`, `skipped` and a screenshot before continuing
from the predicted `finalKey`. Never retry automatically.

**Blind keyboards (1.19+)** replace guessing for Prime-like apps: register the on-screen
grid once, from a screenshot, and type with `type_on_keyboard`. Flow: `list_keyboards` first;
if the app's keyboard is there, open its search and
`{"cmd":"type_on_keyboard","name":"<name>","text":"..."}`, then `screenshot` to confirm. If not
(or the layout changed), open the search, `screenshot`, read the grid from the image (rows,
labels, holes as `""`, special keys `space`/`delete`/`clear`/`enter`, where the cursor starts),
`save_keyboard` `{name, app, rows, cursor:{row,col}, source, notes}`, test with a short text and
check by screenshot. Same name = update (the version goes up). `export_keyboards` and save the
JSON under `keyboards/<name>.json`. A move never crosses a hole or a short row, so keep holes
where the image has them. Errors: wrong foreground package (nothing typed; open the app's
search), missing key (nothing typed; re-register from a new screenshot). After a result, the
next call on the same open keyboard should pass `"cursor"` from it. No `retry` on
`type_on_keyboard`. Details in README.md.

Standalone D-pad arrows (1.23+) report ordered `attempts` and the successful
route in `via`. The order is `globalAction` → `focus` (directional or initial)
→ `geometric` → `accessibilityFocus` → `scrollAction` → `movementGranularity`
→ `gestureSwipe` → `keyEvents` (optional paired ADB). Shortcuts, schema steps,
blind keyboards and Prime grids skip the four probes between geometry and ADB.
The probes require an observable change within about 500 ms. An empty tree
can hide real movement, and an unrelated change can look like success.

On TCL Android 12 (SDK 31), global D-pad actions and accessibility
InputMethod `sendKeyEvent` require API 33 in stock Android. TV Bridge still
tries global actions for vendor support. To test without ADB, check
`state` for `adbPaired: false`. With permission at the Max profile picker,
capture Renato highlighted, send `{"cmd":"key","key":"left"}` once and
compare a fresh screenshot for Marcia. Record `attempts`, `via` or the
error even if nothing moved. Verify visually before any further key.
Repeat on Netflix from a known profile.

Use `"routes":["gestureSwipe"]` to isolate the swipe on a standalone arrow.
Standalone `key ok` still uses only `globalAction` or `focusedClick`.

Number keys: `{"cmd":"key","key":"7"}` or a whole sequence at once,
`{"cmd":"key","key":"1234"}` (string, max 32; prefer this for PINs). This is
not KEYCODE injection: it writes into the focused editable field (pasting
when the field is masked and already filled, which overwrites the TV's
clipboard and normally leaves it empty) or clicks an on-screen numeric keypad
(all of 0-9 visible), and fails when none works. The result's `via` says
which was used; a sequence returns only the count (`digits`), never the
digits or a focused label, so use `read_screen` if you need to check. On a
failure, check the screen before retrying: earlier digits stay typed.

Hard-won lessons:

- **Always use the app's search** when there is one. Rows and layouts
  change; search does not. Deep links to a search screen
  (e.g. `https://www.disneyplus.com/search`) beat hunting for a search
  icon — some sidebars are not in the accessibility tree at all.
- **TV apps ignore touch.** `click_xy`/gestures work on phones, not as
  the main route on TV. Click/focus nodes from the tree; D-pad `key`
  commands try geometric focus movement before paired ADB for arrows.
- The search field itself matches the typed title — never click the
  editable field or the "N results found" announcement; click the
  result card.
- Confirm playback before claiming success: a `playing` node in the
  tree, a Pause button, or the media session in `state`. Screenshots of
  DRM video are black; menus screenshot fine.
- Profile pickers, PINs, logins and purchases stop automation
  (`code: "needs_user"`, `needsUser.type`). Ask the user — do not guess. Only
  after they answer may a standalone command carry `"userConfirmed": true`
  (never for purchases). `click_xy`, `key` and `type_text` are not blocked
  (TV Remote uses them) but their result carries `needsUser`: stop there, do
  not use them to get around the block.
- `code: "aborted_by_user"` means the person pressed their remote. Stop and ask
  before sending anything else that acts on the TV.
- "Continue watching" / last-episode state lives inside the user's
  profile in each app; there is no external source for it.
- Never rent, buy or subscribe to anything. If a title is not included
  in an existing subscription, stop and tell the user.
- Titles may be catalogued under another language (e.g. "Largados e
  Pelados" = "Naked and Afraid" on Max). Search the catalogue title.

## Safety

- The pairing URL grants screen reading, screenshots and clicks.
  Treat it as a credential; use it only for the task the user asked.
- Do not change device settings, accounts or subscriptions unless the
  user explicitly asked.
- Leave the TV in a sane state when done (pause or Home if you started
  something only as a test, and say so).

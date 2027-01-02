# TV Bridge

TV Bridge lets an AI assistant (or any HTTP client you trust) pilot an
Android TV / Google TV device remotely: read the screen, click elements,
type on the on-screen keyboard, open streaming apps, search for a title
and press play — and confirm that playback actually started.

It was built so a person with low vision can simply ask for a program
("I want to watch Naked and Afraid") and have it open in the right
streaming app, on the last episode they were watching, without touching
the remote.

## How it works

```
You / your AI assistant ──HTTPS──▶ Relay (Cloudflare Worker) ◀──short polls── TV Bridge app on the TV
```

- The app on the TV generates a random room id + token and shows them as
  a QR code / URL: `https://<relay>/r/<roomId>#<token>`.
- **That URL is a password.** Whoever has the full URL (including the
  part after `#`) can pilot the TV. The relay only stores a SHA-256 hash
  of the token.
- The app connects *outbound* to the relay and polls for commands with
  `wait=0`. It waits for `retryAfterMs` (default 3 seconds) after an empty
  response and polls again immediately after dispatching a batch.
  No port forwarding, VPN or
  Tailscale is needed.
- Commands are a closed list (no shell, no arbitrary intents; input by key
  events runs only `input` with listed key codes over ADB):
  `state`, `read_screen`, `read_windows`, `screenshot`, `open_app`
  (allowlisted streaming apps), `open_url` (allowlisted streaming
  domains), `click_text`, `click_focused`, `click_xy`, `type_text`, `ensure_text`,
  `probe_intents`, `type_keyboard`, `type_prime_grid`, `key`
  (back/home/D-pad/ok/play-pause and digits, see below), `volume`, `media`, `wait`,
  `wait_for`, `wait_for_text`, `swipe`, `set_text`, `type_on_keyboard`,
  `experiment` (diagnostics only), `app_action`, device management of app schemas, keyboards and saved **shortcuts** — sequences of primitive steps
  recorded on the device, e.g. "search Disney+ for *Return of the Jedi*
  and press play", replayable with one command.
- Screen reading and clicking use an Android **AccessibilityService**;
  playback state comes from the media session (notification access).
  Screenshots of DRM-protected video come back black — that is expected.
- Prefer each app's own **search** over navigating rows: layouts change,
  search does not.

The pilot protocol is documented in the relay source
(`relay/src/worker.js`) and `pilot.py` is a small reference client.

### Command ids, batches and duplicates (1.16+)

Give every command a new `id`. An id is single-use for 10 minutes, so that a
resend never repeats an action or returns an old result as if it were new.

- The relay refuses the whole `POST /commands` with HTTP 409
  `{"ok":false,"duplicate":true,"duplicateIds":[...]}` when any id was already
  used (queued, running or answered) or appears twice in the batch. Nothing is
  queued. If you are retrying because the answer to a POST was lost, `GET /results`
  for those ids; do not send them again.
- The TV also remembers the ids it has started (kept across restarts, 10
  minutes, at most 1000). A repeated one is not executed; its result is
  `{"ok":false,"duplicate":true}`. The relay keeps the original result if it
  still has it. Shortcut steps are not affected.

A batch stops at its first error. Every later command still gets a result,
`{"ok":false,"skipped":true}`, so there is nothing to wait for. A skipped
command did not run; send it again with a new id.

### `media` and play/pause

`{"cmd":"media","action":"play|pause|next|previous","package":"disney"}`

Use `media` with `play` or `pause` to reach a known state, in shortcuts and
retries too. `key` `play_pause` toggles: sending it twice undoes it.

`package` (optional, 1.16+) is a package name or an `open_app` alias and only
that app's session is used; without one the command fails instead of going to
another app. Without `package`, the foreground app's session is preferred,
then a playing one, then any.

### Experiment 1.22+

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

### App schemas (1.20+)

Learn a streaming app once on each TV. Store a record under its lowercase
`app` slug (1–40 letters, digits, underscores or hyphens, starting with a letter
or digit). Use an `open_app` alias when available. An optional `package` narrows
the alias to one of its packages or identifies a custom app for media control.
Registration never expands the launch allowlist.

1. Inspect `state`, `read_screen` and `probe_intents`. Test the route to Search
   manually and save it as `goToSearch`. Include a wait for a ready field when possible.
2. Choose `keyboard` and test a short query. Check actual results, especially
   when `verified` is false or absent.
3. Learn `openTitle` from a result card and verify the detail page. Learn
   an included play control and a playback condition. Stop for a profile, PIN,
   login or purchase. Never rent, buy or subscribe.
4. Save the working record and export it for reuse. Review the starting
   screen and notes in [apps/](apps/) before using a sample on another TV.

Each line below is a separate command. Inspect results between actions.

```json
{"cmd":"save_app_schema","app":"disney","goToSearch":{"url":"https://www.disneyplus.com/search","app":"disney"},"keyboard":{"type":"inputText"},"confirm":{"mediaPlaying":"disney"}}
{"cmd":"list_app_schemas"}
{"cmd":"app_action","app":"disney","action":"search","query":"Return of the Jedi"}
{"cmd":"app_action","app":"disney","action":"openTitle","title":"Return of the Jedi"}
{"cmd":"app_action","app":"disney","action":"play"}
{"cmd":"app_action","app":"disney","action":"pause"}
{"cmd":"app_action","app":"disney","action":"resume"}
{"cmd":"app_action","app":"max","action":"continue_watching"}
{"cmd":"export_app_schemas"}
{"cmd":"import_app_schemas","schemas":[{"app":"max","confirm":{"mediaPlaying":"max"}}]}
{"cmd":"delete_app_schema","app":"max"}
```

- Save accepts flat fields or a `schema` object. It replaces the record, increments
  `version` from 1 and sets UTC `updatedAt`. List and export return full records
  in `schemas`. Import validates the whole array before writing, rejects duplicate
  apps and preserves supplied versions and ISO timestamps. Missing records require
  explicit save or import. The Max import above illustrates a media-only record.
- Schema fields, keyboard types and action names also accept snake_case.
  `goToSearch` and `keyboard` go together. Search runs that route, then types
  `query` once. `inputText` uses `type_text`, `treeKeyboard` uses it with
  `keyEvents:false`, and `{"type":"blindKeyboard","name":"prime-video"}`
  requires a separately registered `type_on_keyboard` grid.
- `openTitle` requires `title`. Its route can use `{{title}}` in string values
  (URL-encoded in links). Without a route it calls `click_text`. Query and
  title must be nonblank and at most 200 characters.
- `play`, `pause` and `resume` use their own routes when present. Otherwise
  they send package-scoped media play, pause and play respectively. This needs
  an existing session. `continueWatching` requires a learned route and fails
  clearly without one. The examples do not provide that route.
- Optional `confirm` holds `wait_for` conditions checked after play, resume
  and continueWatching. Use a reliable playing label or `{"mediaPlaying":"prime"}`
  for a playing session of that alias or package (requires notification access).
  Verify the actual title separately. Without confirmation, success only reports
  command execution.
- Each route is a nonempty array of shortcut steps or an `open_url` link
  `{"url":"…","app":"disney"}` (app optional), optionally wrapped in
  `{"intent":{…}}`. Export normalizes links to steps. `intents` holds up to
  10 informational links with the same allowlist. Arbitrary intents are refused.
- Supported steps are `open_app`, `open_url`, `click_text`, `click_focused`,
  `key`, `media`, `type_text`, `ensure_text`, `type_keyboard`, `set_text`,
  `type_prime_grid`, `type_on_keyboard`, `wait`, `wait_for`, `wait_for_text`,
  `state`, `read_screen`, `read_windows` and `screenshot`. Omit step IDs.
  Shortcut `expect`, `retry` and `onFail` rules apply. Schema commands and
  `app_action` are top-level only. Limit each record to 50 stored steps total,
  2,000 characters of `notes` and 16,384 serialized characters. Import up to
  50 records at a time within the relay body limit of 256 KiB.
- Results identify `app`, canonical `action`, `schemaVersion`, `updatedAt`
  and ordered `stepResults`. These summaries omit text, images and labels.
  Request a separate screen read or screenshot for verification. Both
  `needs_user` and `aborted_by_user` always stop the run.

Optional `"requiresAdb":["search","openTitle"]` lists distinct actions
(`search`, `openTitle`, `play`, `pause`, `resume`, `continueWatching`).
When `state` reports `adbPaired: false`, listed actions fail before any
step. Pair ADB or adjust the schema. Only declare a requirement after
testing on the device.

Run `bash tools/test_schema.sh` for host tests with JDK 17, Android SDK 34
and Python 3. They use lightweight JSON test containers and parse the sample
files with Python. Storage and TV interaction still need device checks.

### Shortcut parameters

`run_shortcut` replaces `{{name}}` with `params.name` inside the string values of
the saved steps (not in field names). Quotes and backslashes are plain text and
a value cannot add fields or commands. Values must be strings, numbers or
booleans; anything else fails before the first step. A placeholder with no
parameter stays as written.

### Control and screenshots

With TV Bridge 1.7 and the updated relay, batches containing keys, volume,
media, `type_prime_grid` (1.18 relay), `type_text`, `ensure_text` (needs the 1.17 relay) or clicks go ahead of pending screenshots and state reads. Controls
remain FIFO. Each POST is a batch that stops at its first error. A standalone
screenshot can run alongside controls. The first result reports relay and
device queue time (`relayQueueMs`, `tvQueueMs`) separately from command `ms`.
Navigation returns the current focus immediately. Use `wait_for` when
a later step depends on a screen transition.

Screenshot defaults are `maxWidth: 960` (320–1280), `quality: 70` (30–95)
and `maxBytes: 460800` (16384–460800). With `skipUnchanged: true`, pass
the last received `frameHash` as `previousHash` on the next request.
An identical JPEG returns `unchanged: true` and its byte count without
`base64`. Omit the hash to request a fresh image.

### `wait_for` (1.14+)

Use the same command on its own or as a shortcut step. The TV checks
immediately and repeats until all supplied conditions hold in one poll.

```json
{"cmd":"wait_for","timeoutMs":20000,"pollMs":400,"package":"disney","text":"ASSISTIR"}
```

- `text` and `textAbsent` check for a substring in any node or in none of
  them. `focused` checks the focused label. Matching ignores case, accents
  and extra whitespace, as in `wait_for_text`. A search field can match too.
- `package` accepts a foreground package name or an `open_app` alias
  such as `youtube`, which matches any of its listed packages.
- `mediaPlaying` (1.20+) requires a playing session for the specified package or app alias.
- `minNodes` sets a positive minimum node count. Use `1` for a non-empty tree.
- `screenChanged: true` compares the current frame with the first successful
  capture of this wait. `screenStable: true` requires two consecutive
  identical reduced frames at least 800 ms apart.

Supply at least one condition. With `any`, one whole group must match
along with all conditions outside the array. For example, wait for either
a focused play button or a populated screen containing the play label
while Disney+ is in front.

```json
{"cmd":"wait_for","package":"disney","any":[{"focused":"ASSISTIR"},{"text":"ASSISTIR","minNodes":20}]}
```

Prime Video can expose an empty tree. If a transition is still expected,
wait for the screen to change and then settle. Omit `screenChanged` if
the menu may already be open.

```json
{"cmd":"wait_for","package":"prime","screenChanged":true,"screenStable":true,"timeoutMs":30000}
```

Check the menu with `screenshot`. Animation can prevent stability and a
black DRM frame can look stable even during playback.

`timeoutMs` defaults to 15000 (clamped to 1000–120000). `pollMs` defaults
to 400 (100–5000, minimum 800 for frame checks). Capture failures are
retried. Success returns `satisfied`, `elapsedMs`, `polls` and observed
screen details without image data. A timeout stops the batch or shortcut
and reports the last observations, including any persistent capture error.

### Shortcut steps: `expect`, `retry`, `onFail` (1.17+)

Any step of a shortcut may carry three optional fields. Steps without them run
as before.

```json
{"cmd":"click_text","text":"ASSISTIR","expect":{"package":"disney","screenChanged":true,"timeoutMs":20000},"retry":2,"onFail":"stop"}
```

- `expect`: the conditions of [`wait_for`](#wait_for-114) (`text`, `textAbsent`,
  `focused`, `package`, `minNodes`, `screenChanged`, `screenStable`, `any`,
  `timeoutMs`, `pollMs`), checked after the step. If they do not hold in time
  the step fails. Here `screenChanged` compares with the screen **before** the step.
- `retry`: integer 0 to 5 extra attempts, one second apart, when the command
  or its `expect` fails. If the command worked and the condition holds by the
  time of the retry, the command is not repeated. A retry does repeat the
  action, so use it only where twice is harmless. It is refused on `type_text`,
  `type_prime_grid`, `type_keyboard` and typing keys (digits, letters, delete, enter): use
  `ensure_text`.
- `onFail`: `"stop"` (default) ends the shortcut; `"continue"` records the
  failure and runs the next step. The run still returns `ok: true`, with
  `failedSteps: [n]`. There is no `"retry"` value; use `retry`.
- Invalid values are rejected by `save_shortcut`, `import_shortcuts` and again
  by `run_shortcut` before anything runs.
- Neither field overrides the two stops below (`needs_user`, `aborted_by_user`):
  they always end the shortcut.

Each step result that uses these fields, or fails, has
`step: {index, attempts, expect: "none"|"ok"|"failed"|"notRun", onFail}`
(`onFail` only when it failed). A failed `run_shortcut` carries the step results
in `data.stepResults`. From the first typing step on, results omit what was
typed and focused labels.

### `ensure_text`: make the field hold a text (1.17+)

`{"cmd":"ensure_text","text":"Coração Valente","submit":false}`

For shortcuts and retries: if the focused (or only) text field already holds the
text, ignoring case, nothing is typed (`alreadyPresent: true`). Otherwise the
old content is replaced through the `type_text` routes and checked. It fails,
typing nothing, when there is no readable field (Prime Video) or the field is a
password/PIN, because repeating could duplicate. It also fails when the field
ends up different (for example a keyboard without accented keys). Result:
`alreadyPresent`, `verified` (`false` only if the field vanished after typing),
`via`, `chars`, `submitted`. The text is not echoed. `keyEvents: false` skips
ADB key events, which are used only for text that has a key for every character.

### How to reach a control, in order

1. **Deep link**: `open_url` / `open_app` (see [`probe_intents`](#probe_intents-what-an-app-accepts-117)).
2. **Semantic click**: `click_text` / `click_focused` send `ACTION_CLICK`.
3. **Focus + OK**: if that is refused, or nothing observable changes within 2 s
   (tree, focus, windows, app, media session), TV Bridge sends `ACTION_FOCUS`,
   checks the focus landed, and presses a real `DPAD_CENTER` (global action on
   Android 13+, else the paired ADB; without either this step is skipped).
4. **D-pad**: `key` arrows, checking `focusedLabel` after each press.
5. **Geometric fallback**: built into the arrows when focus search fails. If focus cannot move,
   the arrows try [paired ADB](#key-navigation-and-number-keys) last.
6. **`click_xy`**: last. TV apps often ignore touch.

Steps 2 and 3 run inside one click command; 4 to 6 are the caller's. The result
says `via: "actionClick"|"focusOk"|"tap"`, `changed`, and `focusOkSkipped` with
the reason when step 3 could not run. `tap` (a gesture at the node) happens only
when `ACTION_CLICK` was refused. Editable fields never get step 3. If a second
activation would do harm and the effect is invisible to accessibility (a toggle),
send `"fallback": false`.

### Profile, PIN, login and purchase screens (1.17+)

Automation does not cross these on its own. The result is `ok: false`,
`code: "needs_user"` and
`needsUser: {type: "profile"|"pin"|"login"|"purchase", detected, package, ask}`.

| Where | Profile, PIN, login | Purchase screen |
| --- | --- | --- |
| Every click, `key ok`, typing and digit step of a shortcut, and the end of a shortcut; the built-in Max automation | blocked | blocked |
| Standalone `experiment`, `click_text`, `click_focused`, `ensure_text`, `set_text`, `type_keyboard`, `type_prime_grid` | blocked unless `userConfirmed: true` | blocked |
| Standalone `click_xy`, `key` (OK, digits, letters), `type_text` | runs, result carries `needsUser` | runs, result carries `needsUser` |

The last row is how a person drives the TV from TV Remote, so it is not
blocked; an agent must still stop when it sees `needsUser`. Send
`userConfirmed: true` only after the person answered (which profile, for
example). Ordinary navigation arrows, back, home, reads and waits are never blocked.

Buttons that buy, rent or subscribe ("Buy HD $9.99", "Alugar", "Assine para
assistir", "Start free trial") are refused as the target of `click_text` and
`click_focused` everywhere, and of `key ok` / `click_xy` inside shortcuts. A
detail page that merely shows such a button does not stop anything.

Detection reads the accessibility tree: heading phrases in English and
Portuguese at the start of a short label, or a password field. It is
conservative, so it can miss a screen: apps with an empty tree (Prime Video), a
drawn-only profile picker, or other wording and languages. It can also stop on a
settings page that shows "Payment method". A button whose name is exactly a
purchase word (a film called *Rent*) is refused too.

### The TV remote stops an automation (1.17+)

If the person presses a key on the remote while commands are acting on the
screen, the automation stops: waits and `expect` wake at once, the remaining
steps and the batches already queued on the TV do not run, and the result has
`code: "aborted_by_user"`. The key itself goes on to the app as usual. The
current action may have partly happened (a gesture or command already sent
cannot be taken back). Commands sent after the key press run normally, so an
agent must ask before resuming. Outside automation, and for batches that only
read or wait, keys are ignored.

Telling the person's keys from injected ones: a key counts as the person's if it
comes over HDMI-CEC or has a hardware scan code; without a scan code it is
injected if it has no real input device, or is one TV Bridge is sending at that
moment. Anything else counts as the person. To be checked on each TV: a remote
app or vendor remote that injects keys with neither a scan code nor a device is
not noticed, and another tool that injects with a device is taken for the person.
Keys the system never shows to accessibility services (power, on some TVs home)
do not stop anything.

### `probe_intents`: what an app accepts (1.17+)

`{"cmd":"probe_intents","app":"prime"}` or `{"cmd":"probe_intents","package":"com.netflix.ninja"}`
(allowlisted apps only), optionally with `"urls":["..."]` (up to 10) to test more
links. It only asks `PackageManager`; **nothing is opened**.

```json
{"app":"prime","packages":[{"package":"…","installed":true,"versionName":"…",
  "probes":[{"probe":"search","action":"android.intent.action.SEARCH","resolves":false,"activities":[]},
            {"probe":"view","url":"https://www.primevideo.com/detail/B000000000","action":"android.intent.action.VIEW",
             "resolves":true,"activities":[{"activity":"pkg/.Activity","exported":true}]}],
  "intentFilters":[{"activity":"…","actions":[],"categories":[],"schemes":[],"hosts":[],"paths":[]}]}]}
```

Probes: `launcher`, `leanbackLauncher`, `search` (`ACTION_SEARCH`),
`mediaPlayFromSearch`, `gmsSearch`, and `view` for example links with fictitious
ids. `declaredWithoutDefault` marks a filter an implicit start would not reach.
`intentFilters` holds only the filters these probes matched; Android does not
let an app list all of another's. A link that resolves is a candidate: the app
may still ignore it, so confirm with `open_url` and a screen read.

### Prime Video search with `type_prime_grid` (1.18+)

On the tested Xiaomi, Prime exposes an empty tree, ignores keyboard text
events and offers no input method editor. Use accessibility D-pad and OK.
**Check the search grid and focus visually before typing.** The bridge
checks the foreground package before every press. It cannot recognize
Search, a missed move or a purchase prompt in an empty tree.

Import both JSON files from `shortcuts/` as entries in `import_shortcuts.shortcuts`.

1. Run `prime-busca` to open Prime and inspect its screenshot. There is no
   verified search link or fixed route from the landing screen. Navigate to
   Search with the remote or one D-pad command per screenshot. Confirm an
   empty query and focus on A. Stop on a profile, login, PIN or purchase.
2. Run the following shortcut **once** from that screen.

```json
{"cmd":"run_shortcut","name":"prime-search-play","params":{"query":"todo mundo odeia o chris"}}
```

It waits for stable frames before and after typing and stops at the results
screenshot. Check the actual query and matching title. Stability alone
cannot confirm results. No result or playback action is selected because
the tree cannot establish which item matches or whether it is included
with Prime. Never rent, buy or subscribe.

For direct use, choose one command from a visually confirmed starting key.

```json
{"cmd":"type_prime_grid","text":"Todo mundo odeia o Chris"}
{"cmd":"type_prime_grid","start":"s","text":"\b"}
```

`text` takes 1–200 code points. It appends at the cursor without clearing
or submitting. Use a literal space for space and JSON `\b` for one delete.
`start` defaults to `a` and accepts one exact grid character.

```text
abcdef
ghijkl
mnopqr
stuvwx
yzáãçé
123456
7890[space][delete]
```

The last two cells are provisional. Wide keys and Clear need device
verification. Clear has no mapping. Each move takes a shortest Manhattan
path without wrap, assuming OK leaves focus in place. NFC text is lowercased,
keeping á, ã, ç and é and falling back to base letters for other decomposable
Latin accents. Unsupported characters send no presses.

Direct results report `via: "primeGrid"`, `verified: false`, predicted
`finalKey`, zero-based `row` and `column`, `chars`, `deletes`, total `presses`,
`normalized`, `skipped` and `skippedCount`. Never retry blindly after an
interruption. Check a fresh screenshot first. Shortcut screenshots show
the query even when the text fields in step results are redacted.

### `type_text`: send a whole text

`{"cmd":"type_text","text":"Coração Valente","submit":false,"append":false}`

The one way to type: TV Bridge (1.9+) picks the route. TV Remote's text box and
AI agents both use it. The route is, in order:

1. **Input method** (1.15+, `via: "inputMethod"`), when a text field is focused in
   the accessibility tree. See [below](#input-method). Android 13+, no ADB.
2. **Key events** (1.11+, `via: "keyEvents"`), as from a physical keyboard. Some apps
   ignore these even when delivery succeeds. **Requires
   [ADB pairing](#automatic-unblock-over-adb) and Network debugging on.**
3. **Input method again**, if step 1 did not apply (an editor, but no focused
   field in the tree) and key events typed nothing.
4. **Focused text field:** the text is set directly (`via: "setText"`),
   accents, capitals and symbols included.
5. **On-screen keyboard** (Disney+, Max), recognised by at least 20 different
   letter keys: typed key by key (`via: "keyboard"`). Also used if the focused
   field does not accept the text.
6. **The only visible text field**, when nothing is focused and there is no
   keyboard: it is clicked and set.

Otherwise it fails with nothing typed.

#### Input method

The accessibility service declares `flagInputMethodEditor`, so on **Android 13
(API 33) or newer** it can write through the focused editor's `InputConnection`
(`AccessibilityInputConnection`). It does not replace the TV's keyboard. The
whole text goes in at once, accents, capitals and symbols included, with no ADB.
It only works if the app has a standard editor with input focus; a keyboard that
the app draws itself, with no editor behind it, is not one. Which streaming apps
qualify has to be [measured on the device](#test-script-input-method-on-the-xiaomi).

It is skipped, and the next route used, below Android 13, when no editor has
input focus, or when the editor takes raw keys only (`TYPE_NULL`).

**Why it goes before key events only sometimes.** A focused field in the tree
lets TV Bridge check the result, and the input method is then the better route.
With nothing readable there, a commit that the app ignores may look the same as
one that worked. Key events keep priority, so paired TVs behave there as before.

**Never twice.** The commit has no answer, so TV Bridge reads the editor and the
field back (twice if needed):

- they show the text: `verified: true`;
- they changed but differ (length limit, filter, autocorrection):
  `mismatch: true` and `fieldText`. Nothing else is tried;
- unchanged, and known to show content (a readable tree field, or an editor that
  held or showed text): nothing went in, so the next route is used;
- otherwise (unreadable, or empty before and after with no tree field):
  `via: "inputMethod", verified: false`, and nothing else is tried. **Look at the
  screen.** If nothing is there, repeat with `"inputMethod": false`.

Clearing uses `deleteSurroundingText`, which unlike a delete key never navigates
back. `submit` runs the editor's action (search, go, done); without one, the
field's IME enter, else an Enter key on the connection. `submitted: true` means
the request was sent.

- `inputMethod` (optional boolean, default `true`): `false` skips this route, as
  `keyEvents: false` skips key events.
- `inputMethodUnavailable` in a result (or error) says why the route was not
  used. It is absent when an earlier route did the typing.

#### Key events

An accessibility service cannot inject keys into another app, so TV Bridge runs
Android's `input` command through the TV's own `adbd` (`127.0.0.1:5555`). The
command is built only from integer key codes of a closed list (`AdbClient.keyCommand`);
no caller text reaches the shell, and the relay has no access to a shell.

- The closed list includes D-pad up, down, left, right (19–22) and center (23).
- Typing keys: `a`-`z`, `0`-`9`, space, `* # , . - = ; ' / @ +`, enter, delete;
  capitals and `! & ( ) ? : " _` with `input keycombination` (Android 12+). Where
  that is missing, letters go lowercase (`caseNotPreserved`) and those symbols are
  skipped.
- Accents become the base letter (`normalized`), other characters are skipped
  (`skipped`, `skippedCount`). This applies even with a focused field: send
  `"keyEvents": false` to keep accents there.
- To clear a readable, nonempty field, move to the end so text after the
  cursor is removed too, then send one Android DEL (67) per Unicode code point
  (up to 200). Never send BACK. Without a readable field, skip MOVE_END
  because it may navigate away.
- Up to 16 characters go in one `input` call, on one connection.
- With no readable field the result is `ok: true, verified: false`: the events
  were injected, but **the app may ignore them or they may go somewhere else**.
  Look at the screen. Open the search and put the focus on it first.
- A readable field that does not change at all falls back to the other routes.
- A password field is only typed this way if every character has an unshifted key;
  otherwise `setText` is used.
- **Fallback:** if ADB is not paired, debugging is off, the connection fails or the
  TV refuses injection *before any character is typed*, the other routes are used;
  the result (or error) says why (`keyEventsUnavailable`). If it fails **midway**,
  nothing else is tried (it would type twice): the error says how many characters
  went in.

- `text`: 1 to 200 characters, not only spaces. Line breaks and tabs become one
  space (they never submit); curly quotes, long dashes and `…` become ASCII.
- `clear` (optional boolean, 1.13+) controls the input method, key events and the
  on-screen keyboard.
  - Omitted: clear only readable, nonempty fields. An empty field reports
    `cleared: "alreadyEmpty"`. An unreadable field reports
    `cleared: "skippedUnreadable"` and typing starts at the current cursor.
    Old searches may now remain in the field.
  - `true`: restore blind clearing for unreadable fields. Up to 40 backspaces
    (`blindBackspace`) may leave part of a longer search. **An app may exit
    search on a delete in an empty field.**
  - `false`: preserve existing text on all routes, including direct field entry.
  - On the input method, `true` deletes up to 200 characters on each side even if
    unreadable; that is safe (no navigation).
- `append: true` overrides even `clear: true`. Like `clear: false`, it skips
  clearing and omits `cleared`. The default for `append` is `false`.
- `cleared: "deleteSurroundingText"` is the input method's deletion.
  `cleared: "backspace"` means a counted deletion (up to 200). The on-screen
  keyboard prefers its clear key (`clearKey`) when clearing is requested.
  If deletion fails, it reports `none` or `partial`. Direct field entry
  (`setText`) omits `cleared`.
- `submit` (default `false`): presses the field's IME enter or the keyboard's
  enter/done key; `submitted` says whether something accepted it.

Result `data`: `via`, `typed`, `chars`, `verified`, and when relevant
`normalized` (`["ç→c"]`), `skipped` + `skippedCount`, `caseNotPreserved`,
`cleared`, `retried`, `mismatch` + `fieldText`, `submitted`. `ok: true` with
`verified: false` means the keys were accepted but there was no readable field
to check: look at the screen. `mismatch: true` means the field still differs
after one correction. For password fields the text and characters are not
echoed, only counts.

Keyboard limitations:

- On the on-screen keyboard, an accent without its own key is dropped (`ã`→`a`, `ç`→`c`).
- A character without a key is skipped and reported. Symbol/number layouts
  are not switched to (`123`, `#+=`).
- Capitals need a shift key whose labels visibly change; otherwise the letter
  is typed as shown on the keyboard.
- If it stops midway, the error says how many characters went in. Typing takes
  roughly half a second per character, so wait for the result (up to two
  minutes).

`set_text` and `type_keyboard` remain as low-level commands for old shortcuts.

### Blind keyboards: type on a grid the tree does not show (1.19+)

Some apps (Prime Video) have an empty accessibility tree, ignore key events and offer no
editor, so the only way to type is the on-screen keyboard with D-pad + OK. A **blind
keyboard** is a named grid of key labels, read by the agent from a screenshot and stored on the
TV. `type_on_keyboard` then plans the shortest D-pad path (BFS) for a whole text and presses it.

Stored record (what `save_keyboard` returns and `export_keyboards` lists):

```json
{
  "name": "example-qwerty",
  "app": "prime",
  "package": "com.amazon.amazonvideo.livingroom",
  "rows": [["q","w","e"], ["a","s","d"], ["space","space","enter"]],
  "cursor": {"row": 0, "col": 0},
  "wrap": {"x": false, "y": false},
  "source": "screenshot 2026-12-31",
  "notes": "free text",
  "version": 1,
  "updatedAt": "2026-12-31T12:00:00Z"
}
```

- `name`: lowercase slug (`[a-z0-9][a-z0-9_-]*`, up to 40 characters).
- `rows`: up to 12 rows of up to 24 labels (max 16 characters each); rows may have different
  lengths; `""` or `null` is a hole (nothing there). Labels are lowercased. Special keys:
  `space`, `delete`, `clear`, `enter`; common names (`backspace`, `espaço`, `limpar`, `search`,
  `go`, `return`, ...) are folded into them. A label may repeat (two wide space keys): the
  nearest one is used.
- `cursor`: the key the cursor is on when the keyboard opens (`{row,col}` or `[row,col]`, from 0).
- `wrapX` / `wrapY` (flat) or `wrap:{x,y}`: moving off an edge enters from the other side of
  the same row / column. Default `false`.
- `app` (an alias of the `open_app` list) and/or `package`: the app this keyboard belongs to;
  an alias also fills `package`. When set, `type_on_keyboard` checks the foreground package.
- `version` starts at 1 and goes up by one each time `save_keyboard` saves the same name.

A move goes to the adjacent cell only if it exists: a hole or a shorter row blocks it (no
guessing), so draw holes where the screenshot shows no key.

Commands (all but `type_on_keyboard` only touch the stored records):

- `{"cmd":"save_keyboard","name":"prime-video","app":"prime","rows":[[...]],"cursor":{"row":0,"col":0},"source":"...","notes":"..."}`
  (the same fields may be nested under `"keyboard"`). Validates the grid, then saves; same name
  = update.
- `{"cmd":"list_keyboards"}` / `{"cmd":"export_keyboards"}`: `{keyboards:[...]}`, full records by name.
- `{"cmd":"import_keyboards","keyboards":[...]}`: validates all first, writes none on an error;
  keeps `version` / `updatedAt` when present.
- `{"cmd":"delete_keyboard","name":"..."}`.
- `{"cmd":"type_on_keyboard","name":"prime-video","text":"todo mundo","submit":false,"clear":false,"cursor":{"row":1,"col":2},"delayMs":150}`
  - the text is lowercased and stripped of accents (a space is the `space` key);
  - everything is planned before the first press: a missing key (it lists them all), a missing
    `clear` / `enter` key or an unreachable key is an error and nothing is typed;
  - `clear` presses the `clear` key first; `submit` presses `enter` last;
  - `cursor` overrides where the cursor is (use the `cursor` of the last result when typing a
    second time on the same open keyboard; reopening the search resets it to the registered one);
  - it refuses when the foreground package is not the registered one, and checks the TV remote
    between presses;
  - result: `{keyboard, version, typed, characters, moves, cursor:{row,col}}`. If a press is
    refused midway the error says how many characters went in and the presumed cursor.
  - No `retry` on it in a shortcut step (it would type twice); it may be a step, and its
    result is redacted there like the other typing commands.

Register or update from a screenshot (no one types the grid):

1. Open the app's search so the keyboard is on screen, `screenshot`.
2. Read the image: rows top to bottom, every key label, holes, the special keys (`space`,
   `delete`, `clear`, `enter`), and which key the cursor starts on.
3. `save_keyboard`, with `source` (what you used) and `notes`.
4. Test with a short `type_on_keyboard` (`"ab"`), then `screenshot` to confirm. Menus screenshot
   fine; DRM video does not.
5. If the layout changed, take a new screenshot and `save_keyboard` with the same name:
   the version goes up. `export_keyboards` and keep the JSON in `keyboards/<name>.json`.

Expected errors: `the screen is not keyboard <name>: expected package ..., foreground is ...`
(open the right app and its search; nothing was typed), `the keyboard has no key for: 'x'`
(the label is not in the grid: re-register from a fresh screenshot), `no path from ... to ...`
(holes isolate a key: the grid is probably wrong). On a mismatch between what is typed and what
the screenshot shows, fix the grid or the `cursor` and save again.

### `key`: navigation and number keys

`{"cmd":"key","key":"<name>"}` accepts `back`, `home`, `up`, `down`,
`left`, `right`, `ok`, `play_pause`, one letter (`"a"` to `"z"`), `space`,
`delete`, `enter` (these need the paired ADB above; use `type_text` for more than
one), a digit (`"0"` to `"9"`) or a string
of up to 32 digits typed in order, for a channel number, PIN or search:
`{"cmd":"key","key":"1234"}`. `play_pause` toggles; prefer
[`media` `play` / `pause`](#media-and-playpause).

Standalone D-pad arrows (1.23+) report ordered `attempts` and the successful
route in `via`. The order is `globalAction` → `focus` (directional or initial)
→ `geometric` → `accessibilityFocus` → `scrollAction` → `movementGranularity`
→ `gestureSwipe` → `keyEvents` (optional paired ADB). Shortcuts, schema steps,
blind keyboards and Prime grids skip the four probes between geometry and ADB.
The probes require an observable change within about 500 ms. An empty tree
can hide real movement, and an unrelated change can look like success.

The probes try a visible focusable, clickable or labelled target, then
scroll forward (down/right) or backward (up/left), move by line or page
where supported, then swipe from the center in the opposite direction
(18% of the screen dimension in 120 ms). To isolate a route, use
`{"cmd":"key","key":"left","routes":["gestureSwipe"]}`. The optional
filter takes unique arrow route names in a nonempty array. Execution
keeps the order above.

On TCL Android 12 (SDK 31), global D-pad actions and accessibility
InputMethod `sendKeyEvent` require API 33 in stock Android. TV Bridge still
tries global actions for vendor support. To test without ADB, check
`state` for `adbPaired: false`. With permission at the Max profile picker,
capture Renato highlighted, send `{"cmd":"key","key":"left"}` once and
compare a fresh screenshot for Marcia. Record `attempts`, `via` or the
error even if nothing moved. Verify visually before any further key.
Repeat on Netflix from a known profile.

`ok` reports `globalAction` or `focusedClick` (click or tap on the focused
control). It fails if neither works. Verify the screen after each press.

The digit result carries `via`: `focusedField`, `clipboardPaste`,
`screenKeypad`, or several joined with `+`. A single digit also returns
`key` and `focusedLabel` (only the class name if an editable field is
focused). A sequence returns `digits` (how many were typed) instead: it
is never echoed, and neither `data` nor `screen` carries a focused label,
because results stay on the relay for a while.

Digit commands are **not** real remote key presses (only `type_text` uses ADB
for digits): an accessibility service cannot
inject `KEYCODE_0`..`KEYCODE_9` into another app. Each digit is either

1. inserted at the cursor of the focused editable field,
2. pasted, if that field is masked (password/PIN) and already has text
   that cannot be read back (e.g. one digit per command), or
3. clicked on an on-screen numeric keypad, recognised only when all ten
   digits are visible as separate keys that accept an accessibility click.

Otherwise the command fails. Earlier digits of a sequence stay typed; the
error says how many. So a video player that only listens to the remote's
number buttons (live TV channel change with nothing on screen) cannot be
driven this way.

**Clipboard.** The paste route puts that one digit on the TV's clipboard
(marked sensitive on Android 13+), pastes it and checks that the masked
length grew. Afterwards the previous clip is restored if TV Bridge can
read it; Android 10+ normally hides it from background apps, so in
practice **the clipboard is left empty** and what was there is lost. It
needs a field that offers the paste action; otherwise the keypad is tried.

## Automatic unblock over ADB

TV Bridge 1.10+ contains a small ADB client. Pair it **once**. When
accessibility stays off after boot or an update, the paired client runs
both commands automatically, in order:

```sh
appops set com.henrique.tvbridge ACCESS_RESTRICTED_SETTINGS allow
pm grant com.henrique.tvbridge android.permission.WRITE_SECURE_SETTINGS
```

The first lifts the restriction. The second lets TV Bridge turn its service
back on. Both must exit successfully. If either fails, check the error and
follow the fallback instructions on the TV.

### Pair on the TV (route 1: TV Bridge to itself)

1. *Settings → System → About*: press **Android TV OS build** 7 times.
2. *Settings → System → Developer options*: turn on **USB debugging** and
   **Network debugging**. If there is **Disable ADB authorization timeout**,
   turn it on.
3. Open **TV Bridge → Set up ADB auto-fix → Pair now**.
4. In the *Allow USB debugging?* dialog, tick **Always allow from this
   computer** and press **Allow**.

The screen then shows *ADB auto-fix paired*. TV Bridge reconnects once right
away to check the key was remembered; if you allowed it only once, it says so.
If an old dialog is still on screen, answer it and press *Pair now* again.

### Pair from the phone (route 2: TV Remote to the TV)

Use it if route 1 cannot connect. Same steps 1 and 2, then in **TV Remote →
TV setup** type the TV's address (TV Bridge shows it in the setup dialog),
tap **Pair** and accept the dialog on the TV. TV Remote runs both commands when
the TV reports accessibility off; that needs TV Remote open on the same
Wi-Fi. TV Bridge picks the result up within about half a minute while its
process is running; otherwise open TV Bridge on the TV.

### What is still manual

- Pair once and authorize the client on the TV as described above.
- **Network debugging must stay on.** If a reboot or update switches it off,
  turn it on again; TV Bridge retries with increasing delays (1 to 30
  minutes), or at once if you open it after a while.
- Pairing again if you revoke USB debugging authorizations, clear the app's
  data or reinstall it. Android also forgets a key unused for 7 days unless
  the timeout is disabled; TV Bridge connects once a day to prevent that.

### How it works and what it does not do

- It is the classic network-debugging protocol: TCP port 5555 with RSA key
  authentication (`CNXN`, `AUTH`, `OPEN shell:`), in `AdbClient.java`
  (duplicated in the two apps; `tools/test_adb.sh` keeps them identical).
- **Wireless debugging with a pairing code is not implemented.** It runs over
  TLS 1.3 with a SPAKE2/Ed25519 exchange bound to the TLS keying-material
  exporter, plus mDNS to find the ports. Android's public APIs expose no
  exporter, and there is no SPAKE2 library without Gradle. A TV that offers
  only Wireless debugging, with nothing listening on 5555, cannot use either
  route.
- TV Remote runs only the two fixed commands above. TV Bridge also uses the
  pairing for [key events](#key-events): `input` with key codes from a closed
  list. There is no shell field; relay text never becomes part of a command.
- Automatic attempts never open a dialog on the TV; only *Pair* does.

**Security.** A key accepted this way is a full ADB shell credential for the
TV, even though these apps only run the fixed commands described here. It is generated on the
device, kept in the app's private storage (excluded from backups) and never
logged or sent anywhere. *Network debugging* left on lets other devices on
your network ask to connect; refuse dialogs you did not start. To undo, use
*Developer options → Revoke USB debugging authorizations*.

### Test script (Xiaomi MDZ-33-AA, Android TV 14)

Note at each step what the TV Bridge screen says. An APK built locally is
signed with a different key from the release builds, so Android refuses to
install it over a release: uninstall TV Bridge (and TV Remote) first, or test
with the release APKs built by CI.

1. Install `tv-bridge.apk` 1.10 **with a file manager or Downloader** (this
   sets the restriction, which is the case to test).
2. Do steps 1 and 2 of the pairing. Write down whether the menu has *Network
   debugging*, only *Wireless debugging*, or neither.
3. Open TV Bridge, pair without granting any permissions externally (steps 3 and 4). Expected: *Paired*, *ADB auto-fix
   paired*, and *Accessibility on* within 15 seconds.
   - *nothing is listening on 127.0.0.1:5555*: Network debugging is not
     serving localhost. Try route 2 over the LAN.
   - *port needs Wireless debugging*: report it.
4. Reboot the TV and wait 2 minutes without opening anything. Open TV Bridge.
   Expected: accessibility on. Check that Network debugging is still on.
5. Reinstall the same APK with the file manager, do **not** open the app for 2
   minutes, then open it. Expected: *Unblocked over ADB* and accessibility on.
   No debugging dialog.
6. Publish or wait for a newer release and use **Check for updates**. Expected:
   accessibility stays on or comes back by itself.
7. Route 2: clear TV Bridge's data (so route 1 is unpaired; this also creates
   a new relay pairing code). Install `tv-remote.apk` 1.5, connect it with the
   new code, then **TV setup → Pair** and accept on the TV. Expected: *Paired*
   on the phone and accessibility on. Then reinstall TV Bridge with the file
   manager, open it on the TV and watch TV Remote. Expected: *Unblocking over
   ADB…*, then accessibility returns without touching either device.
8. Leave the TV unused for more than 7 days, then repeat step 5.

### Test script: input method on the Xiaomi

Not yet run on a device: record the results here or in the ticket, do not assume
them. Use 1.15 or newer (see the signing note above; reinstalling creates a new pairing
code and needs ADB pairing again). Check that accessibility is on. Send commands
with `TVBRIDGE_URL=<pairing url> python3 pilot.py '<command>'` (never paste the
URL into notes).

For each of **Disney+**, **Max** and **Prime Video**, open the app's search and
put the focus where you would type (first on the text box if there is one, then
also on the on-screen keyboard). Send `{"cmd":"read_screen"}`, then:

1. `{"cmd":"type_text","text":"Coração","keyEvents":false}`: the input method
   without ADB. Then `screenshot` and `read_screen`.
2. `{"cmd":"type_text","text":"chris"}`: the normal order. The old text must be
   replaced, not appended to.
3. `{"cmd":"type_text","text":" odeia","append":true,"submit":true}`: appends,
   and the search runs.
4. If 1 gave `verified: false`, clear the search and repeat it with
   `"inputMethod": false` to see what the other routes do.

Also try it once in a password field (e.g. a login form you already have open;
do not sign out for this): the result must not echo the text.

| App | read_screen shows a focused field? | `via` | `verified` | `inputMethodUnavailable` | Text on screen? | Submit worked? |
|---|---|---|---|---|---|---|
| Disney+ | | | | | | |
| Max | | | | | | |
| Prime Video | | | | | | |

The text must never appear twice. A `verified: true` with nothing on screen is a
bug: note it. Also check that a normal remote and the TV's own keyboard still
work with accessibility on.

## Requirements

- Android TV / Google TV device on **Android 11 (API 30) or newer**
  (developed and tested on a Xiaomi TV Stick 4K 2nd gen, Android 14,
  and a TCL Google TV, Android 12).
- For a Samsung/LG TV (Tizen/webOS have no accessibility service an app
  can use), plug an Android TV stick/box into HDMI and let CEC switch
  the TV to that input. Fire TV sticks running Vega OS cannot install
  Android APKs at all; Fire OS 8 (Android 11) models work.

## Install

Installation is manual (sideloading). This app is not distributed
through Google Play: it uses an accessibility service to read and
operate *other* apps' screens and to take screenshots on command,
which falls under Google Play's restricted accessibility / sensitive
permissions policies and would not pass review for general
distribution. That is also why Android shows extra warnings when
installing and enabling it — they are expected for this kind of tool,
and you should only install builds you trust (your own, or from this
repo's releases).

1. Download `tv-bridge.apk` from the
   [latest release](https://github.com/hcesar/tv-bridge/releases) and
   install it on the TV (Downloader app, Send Files to TV, USB stick,
   or `adb install`). If Play Protect blocks the install, temporarily
   turn off *Play Store → Settings → Play Protect → Scan apps*, install,
   then turn it back on.
2. Open **TV Bridge**. It shows a QR code and the pairing URL.
3. Set up [ADB auto-fix](#automatic-unblock-over-adb) or enable
   **TV Bridge** under **Accessibility** if Android allows it.
   Also grant **notification access**
   (used to confirm what is playing).
4. Scan the QR code with your phone and give the URL to whoever will
   pilot the TV. Keep it private — it is a password. Generate a new
   code in the app to invalidate the old one.

On your phone, [TV Remote](remote/README.md#graph) 1.6+ can use the same
pairing link. Tap **Graph** beside **Send** to inspect the active TV window’s
accessibility tree, find the focused item, and copy or share a snapshot
for debugging.

### Android 13/14: the accessibility switch keeps turning itself off

Apps installed from a file are "restricted": on Android TV 13/14 there is
no *Allow restricted settings* menu, and the accessibility switch
silently turns back off. Set up [ADB auto-fix](#automatic-unblock-over-adb).
If auto-fix fails, use an authorized ADB shell as a fallback:

```sh
appops set com.henrique.tvbridge ACCESS_RESTRICTED_SETTINGS allow
pm grant com.henrique.tvbridge android.permission.WRITE_SECURE_SETTINGS
```

Then open TV Bridge once; it enables its own accessibility service.
The second command also lets it re-enable itself after a reboot
(Android TV 14 turns accessibility services off on restart).

**Check for updates** (1.12+) saves the APK as
`Downloads/tv-bridge-<version>.apk` and installs it from there. If the
installation fails, the file stays: open it with a file manager. (Updating
from 1.11 or earlier fails with *Files still open*, so install 1.12 by hand
once.)

**After an update installed from a file** (Downloader, file manager,
`adb install` of a downloaded APK) the `appops` grant is reset and
Android turns accessibility off again. Updating through the app's own
**Check for updates** button should *not* reset it (see the AOSP notes
below) — prefer that route. When accessibility does end up off,
the paired client runs both commands automatically.

- If auto-fix fails, TV Bridge and TV Remote show the fallback commands.
- It re-enables itself as soon as the grant is back: right after an
  update (`MY_PACKAGE_REPLACED`), after boot, after its own in-app
  update, and every ~10 s while the app screen is open.

**Why ADB is needed.** An app cannot grant itself this appop through Android's
APIs: `AppOpsManager.setMode` needs `MANAGE_APP_OPS_MODES`
(`signature|installer|verifier`), and `OPSTR_ACCESS_RESTRICTED_SETTINGS` is a
SystemApi. `WRITE_SECURE_SETTINGS` does not cover appops. The ADB shell may
do it, so TV Bridge (or TV Remote) connects to the TV's own `adbd` as an
authorized computer would.

**What the AOSP source shows (android14-release).**
- `InstallPackageHelper` sets the appop to `MODE_ERRORED` on install/update
  only when the session's `packageSource` is `PACKAGE_SOURCE_LOCAL_FILE` or
  `PACKAGE_SOURCE_DOWNLOADED_FILE` (these are set by the system installer
  for file installs). The value comes straight from
  `SessionParams.packageSource`; there is no permission check and no
  installer-identity check. The in-app `Updater` leaves it at the default
  (`PACKAGE_SOURCE_UNSPECIFIED`), which does *not* trigger the restriction,
  so `setPackageSource(STORE)` would change nothing and is not used. If the
  reset still happens after an in-app update on the TV, the OEM ROM differs
  from AOSP (to be checked on the device); updates through a file manager
  or Downloader are the ones expected to reset it.
- Writing `enabled_accessibility_services` directly does **not** bypass the
  block: `AccessibilityManagerService.updateServicesLocked` calls
  `isAccessibilityTargetAllowed`, which requires the appop to be
  `MODE_ALLOWED` (when `config_enhancedConfirmationModeEnabled` is true);
  otherwise it calls `disableAccessibilityServiceLocked` and skips the bind.
  So the retries only take effect after the appops allow; they are a
  convenience, not a workaround.

## Build from source

No Gradle. The build is `javac → d8 → aapt2 → zipalign → apksigner`:

```sh
python3 -m pip install pillow   # only to generate launcher icons
python3 tools/make_icon.py
bash app/build.sh               # needs JDK 17 + Android SDK build-tools 34
```

`JAVA_HOME` and `ANDROID_HOME` are honored; without them the script
falls back to a local toolchain under `~/workspace/tools/android`.

## Releases (CI)

Every push to `main` that touches `app/**` or `tools/**` builds the APK
on GitHub Actions and publishes it as a GitHub Release automatically.
The tag comes from `--version-name` in `app/build.sh` (`1.3` becomes
`v1.3.0`); if that release already exists, its APK asset is replaced.
Bump the version in `app/build.sh` for a new release. The *Release*
workflow can also be run manually with an explicit tag.

Signing: the keystore is stored encrypted in `ci/keystore.enc.b64`
(AES-256, PBKDF2) and the repository secret `KEYSTORE_PASSPHRASE`
decrypts it in CI, so releases are signed with the same key
(password `android`, alias `debug`) and can update each other. Without
the secret, CI generates a throwaway debug key per run and each release
must be installed fresh.

## Relay

`relay/` is a Cloudflare Worker (one Durable Object per room, logs off).
Device polls return immediately even if a client requests a wait. An early
repeat with an empty queue gets HTTP 429 with the remaining `retryAfterMs`.
Queued commands bypass this limit. Controllers can long-poll for results
for up to 10 seconds per request and repeat for pending IDs.
Commands expire after 5 minutes, results after
10, and a room with no activity for 30 days is deleted — the app
re-registers itself with the same URL when it comes back.

```sh
cd relay && npm install && npm test && npx wrangler deploy
```

Then point `RELAY_BASE` in `RemotePilot.java` at your Worker.

## Privacy & safety

- The pairing URL is a password; treat it like one and regenerate it
  after sharing.
- The command list is closed and allowlisted — no shell, no arbitrary
  apps or URLs. With ADB paired, whoever has the pairing URL can also send typing
  keys (never power, home or volume codes) through `type_text`, `ensure_text`
  and `key`, and D-pad OK through the click commands.
- Screenshots and screen reads happen only on command; nothing is
  recorded continuously.
- Never rent, buy or subscribe to content through automation: if a
  title is not in an existing subscription, stop and say so.

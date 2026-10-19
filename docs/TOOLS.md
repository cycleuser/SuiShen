# Tools

Every capability the model can reach. The runtime does not send a JSON schema
(even a trimmed one is ~1k tokens); it sends this list as text, one line per tool:

```text
- tap(index, x, y): Tap an element from the last ui_dump by its index, or tap raw coordinates with x and y.
```

Switching a tool off in **Settings** or turning off the permission it needs
removes it from that list, so the model is never tempted to call something that
will fail. Tools marked *risky* ask for confirmation first when
*Settings &rarr; confirm risky actions* is on.

The full protocol (one JSON object per step, forced by a grammar) is in
[ARCHITECTURE.md](ARCHITECTURE.md#the-agent-protocol).

## Offline shelf

Needs `files/library/library.db`, built with `scripts/build_library.py` from the ZIM
archives. Three tools, because the corpus is a thousand whole books: a single
search-everything tool would fill the context with the wrong passages.

| Tool | Arguments | Risky | What it does |
| --- | --- | --- | --- |
| `library_search` | `query`, `limit` | — | Finds works by title, author, year or collection. Returns id, author, title, collection, length. |
| `library_read` | `id`, `start`, `chars` | — | Reads a slice. `start` 1 skips the front matter (a table of contents is not an opening) and begins at the first real paragraph. |
| `library_find` | `id`, `phrase`, `limit` | — | Finds a phrase inside one work and returns snippets with context, for quoting. |

## Screen

Needs the accessibility service. Read the screen with `ui_dump` first, then act
by element index — coordinates go stale the moment the screen changes.

| Tool | Arguments | What it does |
| --- | --- | --- |
| `ui_dump` | — | Every tappable or labelled element with index and centre. Call it first, and again after every action. |
| `tap` | `index` or `x, y` | Tap an element from the last dump, or raw coordinates. |
| `long_press` | `index` | Press and hold an element. |
| `swipe` | `direction`, `amount` | Scroll up/down/left/right; `amount` is 0.1–0.9 of the screen. |
| `type_text` | `text`, `index` | Write into a field, by dump index or into whatever is focused. |
| `press` | `key` | `back`, `home`, `recents`, `notifications`, `quicksettings`, `lock`, `screenshot`. |
| `wait` | `seconds` | Let the screen settle, 0.2–10 s. |
| `screenshot` | — | Save a PNG of the screen into the app's files and return the path. |

## Apps and the web

| Tool | Arguments | Needs | What it does |
| --- | --- | --- | --- |
| `launch_app` | `name` | — | Open an app by name or package. |
| `app_list` | `query` | — | Installed apps, filtered by name. |
| `current_app` | — | accessibility | Which app and activity is in the foreground. |
| `screen_size` | — | — | Resolution in pixels. |
| `open_url` | `url` | — | Open a link in the browser. |
| `search_web` | `query` | — | Search in the browser and leave the results on screen. |
| `open_settings_panel` | `panel` | — | `wifi`, `bluetooth`, `data`, `airplane`, `sound`, `display`, `battery`, `apps`, `location`, `accessibility`, `storage`, `nfc`, `hotspot`, `keyboard`, `date`, `language`, `developer`. |
| `open_intent` | `action` | — | A raw intent action for anything the other tools miss. |

## System

| Tool | Arguments | Needs | What it does |
| --- | --- | --- | --- |
| `device_info` | — | — | Battery, charging, volume, ringer, brightness, network, airplane, torch, storage, time, foreground app. |
| `set_volume` | `level`, `stream` | — | Volume as a percentage; stream is `media`, `ring`, `alarm`, `notification`. |
| `volume` | `action`, `stream` | — | `up`, `down`, `mute`. |
| `set_brightness` | `level` | `WRITE_SETTINGS` (special) | Screen brightness 5–100 %. |
| `set_ringer` | `mode` | Do-Not-Disturb access | `normal`, `vibrate`, `silent`. |
| `set_torch` | `on` | camera | Camera flash. |
| `set_alarm` | `hour`, `minute`, `label` | — | Creates an alarm through the clock app's public intent, with `SKIP_UI` on so no confirm screen appears. 24 h: 明天早上七点 is `hour: 7`, 晚上七点 is `hour: 19`. Needs `com.android.alarm.permission.SET_ALARM`, declared in the manifest. |
| `set_timer` | `seconds` or `minutes` or `hours` or `duration`, `label` | — | Starts a countdown immediately. `duration` accepts `10m`, `1h30m`, `90s`. |
| `silence` | — | — | Media, ring, notification and system volume to zero, ringer silent. **Alarms are left audible on purpose** and the result says so. |
| `unsilence` | — | — | Ringer normal, media at half, ring and alarms audible again. |
| `open_settings` | `panel` | — | Opens a settings page instead of describing where it is: `wifi`, `bluetooth`, `sound`, `display`, `battery`, `dnd`, `apps`, `location`, `airplane`, `accessibility`, `language`, `notifications`, `storage`, `data`. |
| `clipboard_get` / `clipboard_set` | `text` | — | Read or copy clipboard text. |
| `location` | — | location permission | Last known location. |
| `time_now` | — | — | The phone's current date and time. |

## People

Off by default as a group: **Settings &rarr; allow calls and messages**. All of
them are *risky*, so they also stop for confirmation.

| Tool | Arguments | Needs | What it does |
| --- | --- | --- | --- |
| `call` | `target` | `CALL_PHONE` | Dial a number or a contact name. |
| `send_sms` | `to`, `text` | `SEND_SMS` | Opens the SMS composer prefilled — it does not send silently. |
| `share_text` | `text` | — | The system share sheet. |
| `contacts_search` | `query` | `READ_CONTACTS` | Find a contact and their numbers. |

## Notifications

Need the notification-listener permission (Notification access in system
settings). The listener only *keeps what Android hands it since the app
started*; it is not a history database. The tool says so, so the model says so.

| Tool | Arguments | What it does |
| --- | --- | --- |
| `notifications_list` | `limit` | Recent notifications: time, app, title, text. |
| `notifications_dismiss_all` | — | Dismiss what is dismissable. |

## Memory

A flat key/value store in the app's own storage, injected into every request so
the model can see what it has been told before.

| Tool | Arguments | What it does |
| --- | --- | --- |
| `remember` | `key`, `value` | Store a fact. |
| `recall` | `key` | Read one fact, or list all of them with no key. |
| `forget` | `key` | Delete one. |

## Also in Settings, not in the tool list

* **Speak replies** — reads the final answer out loud through the system TTS.
* **Floating bubble** — an overlay you can drag; tap it to talk to the assistant
  from inside another app (needs *display over other apps*).
* **Show tool calls** — whether each call and its result appear in the chat.
* **Max steps** — how many tool rounds one request may use (default 8).

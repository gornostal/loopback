# Loopback

<img src="assets/logo.png" alt="Loopback logo" width="128" align="right">

Human-in-the-loop for AI agents. An agent asks a question, your phone buzzes, you tap an option (or type your own answer), the agent carries on.

```
agent ──POST /api/agent/requests──▶ Loopback server ──FCM push──▶ Android app
agent ◀── long-poll answer ── Loopback server ◀── answer ──  you
```

The prompt the phone shows mirrors Claude Code's `AskUserQuestion`: a title, optional markdown context, a list of options with descriptions (single or multi-select), and an optional free-text "my answer" field.

Agents can also send a one-way **notification** ("build finished", "deploy failed"): same push, same inbox, but nothing to answer and nobody waits.

## Repo

| Dir | What |
|---|---|
| `LoopbackServer/` | Bun + TypeScript API server. SQLite storage, FCM push, long-polling. Zero runtime dependencies. |
| `LoopbackAndroid/` | Kotlin / Jetpack Compose app. Inbox, request detail, settings, push handling. |
| `LoopbackDesktop/` | Tauri 2 desktop app (Linux, macOS, Windows). Same inbox, live over SSE, desktop notifications, tray. |
| `LoopbackCLI/` | `install.py`: installs the **Loopback skills** (`loopback` to ask, `loopback-notify` to notify, each with `SKILL.md` + `loopback.py`) into Claude Code and Codex. Plain Python, no dependencies. |

## Server

```sh
cd LoopbackServer
cp .env.example .env          # set LOOPBACK_APP_KEY and LOOPBACK_AGENT_KEY (openssl rand -hex 32 each)
bun install                   # dev deps only (types)
bun run dev                   # http://localhost:8787
```

Push notifications need a Firebase project:

1. Firebase console → create a project → add an Android app with package `name.gornostal.loopback`.
2. Download `google-services.json` into `LoopbackAndroid/app/`.
3. Project settings → Service accounts → *Generate new private key* → save as `LoopbackServer/service-account.json` and point `FIREBASE_SERVICE_ACCOUNT` at it.
   On a host where you can't ship a file (Railway, etc.), set `FIREBASE_SERVICE_ACCOUNT_B64` to `base64 -w0 service-account.json` instead.

Without a service account the server still works; it just logs that it can't push, and the app shows requests when you open or pull-to-refresh it.

### API

The API has two halves, each with its own key:

| Who | Prefix | Key | Can |
|---|---|---|---|
| **Agents** (skill, CLI, curl) | `/api/agent` | `LOOPBACK_AGENT_KEY` | Create requests and notifications, then fetch, wait on or cancel them **by id**. Can't list, answer or see devices. |
| **Android & desktop apps** | `/api/app` | `LOOPBACK_APP_KEY` | List and read every request, answer, register for push, stream changes. |

Request ids are 128 random bits encoded in base58 (about 22 chars, e.g. `7Xq9KfJ2mVb4nRtYp8LwHc`). An agent can't list requests and the ids can't be guessed, so in practice an agent only reaches the requests it created itself. Send the key as `Authorization: Bearer <key>`. Using one half's key on the other half returns `401`.

#### Agent API

| Method | Path | Purpose |
|---|---|---|
| `POST` | `/api/agent/requests[?wait=N]` | Create a request. Returns `201` with the request, including its `id`. With `wait`, blocks up to N s (max 600) and returns the request as it stands then: answered, cancelled or still pending. |
| `POST` | `/api/agent/notifications` | Send a one-way notification: `{ "title", "context"?, "source"? }`. Pushed to the phone and stored with `kind: "notify"`, `status: "notified"`; returns `201` with the object. Nothing to wait for; `wait` returns it immediately and answering or cancelling it gives `409`. |
| `GET` | `/api/agent/requests/:id` | Current state, instantly. |
| `GET` | `/api/agent/requests/:id/wait?timeout=N` | Long-poll until answered or cancelled (default 60 s, max 600). Returns the current state on timeout. |
| `DELETE` | `/api/agent/requests/:id` | Cancel a pending request. Dismisses the phone notification. `409` if it's already answered. |

#### App API

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/api/app/requests?status=pending&limit=100` | List. `status` = `pending` \| `answered` \| `cancelled` \| `notified` \| `inbox` \| `all`, `limit` ≤ 500. `inbox` = pending requests plus unread notifications. Returns `{ "requests": [...] }`. |
| `GET` | `/api/app/requests/:id` | Fetch one. |
| `POST` | `/api/app/requests/:id/answer` | `{ "selected": ["Deploy"], "text": "but watch the logs" }`. `selected` must be labels from the request's `options`; more than one only when `multiSelect` is true. Wakes any agent waiting on it. `400` on an unknown label or too many picks, `409` if no longer pending. |
| `POST` | `/api/app/requests/:id/read` | Mark a notification read (sets `readAt`; idempotent). The app calls this when you open one. `409` for a non-notification. |
| `POST` | `/api/app/requests/read` | Mark all unread notifications read; pending questions are untouched. Returns the ones that changed as `{ "requests": [...] }`. |
| `GET` | `/api/app/events` | Server-sent events stream of every change (see below). The desktop app uses it instead of FCM. |
| `POST` | `/api/app/devices` | `{ "token", "platform", "name" }`: register an FCM token. The app does this on its own. |
| `GET` | `/api/app/devices` | List registered devices (tokens truncated). |

`GET /health` needs no key.

`GET /api/app/events` (`text/event-stream`) opens with `event: hello` and then sends one event per change, with the
full request object as `data`: `request` (new question), `notification` (new one-way message), `answered`,
`cancelled` and `read`. A `: ping` comment every 20 s keeps the connection alive. There is no replay: clients refetch
their list on every `hello`, so whatever happened while they were disconnected is picked up then.

```sh
curl -N -H "Authorization: Bearer $LOOPBACK_APP_KEY" http://localhost:8787/api/app/events
```

Create body:

```jsonc
{
  "title": "Deploy to production?",            // required; push title
  "context": "Tests **passed**.\n\n- 3 migrations\n- ~2 min downtime",  // markdown, optional
  "options": [                                 // optional; strings or {label, description}
    { "label": "Deploy", "description": "Ship it now" },
    { "label": "Hold" }
  ],
  "multiSelect": false,                        // default false; true → checkboxes, answer.selected may hold several labels
  "allowFreeText": true,                       // default true → shows "My answer" field
  "source": "deploy-bot"                       // shown in the inbox and notification
}
```

Request object (returned everywhere):

```jsonc
{
  "id": "052f…", "createdAt": "2026-10-02T09:53:08.483Z",
  "kind": "ask" | "notify",                    // notify → no options, no answer, status is always "notified"
  "status": "pending" | "answered" | "cancelled" | "notified",
  "title": "…", "context": "…", "options": [...], "multiSelect": false, "allowFreeText": true, "source": "…",
  "answer": null | { "selected": ["Deploy"], "text": "…", "answeredAt": "…" },
  "readAt": null | "…"                         // notify only: when you opened it in the app; null while unread
}
```

### Asking from an agent

The easiest path is the skills. Install them once:

```sh
cd LoopbackCLI && ./install.py
```

It asks for the server base URL, the agent key (`LOOPBACK_AGENT_KEY`), which skills to install, which
agents (Claude, Codex or both) and the scope: **Global** (`~/.claude/skills/<skill>`,
`~/.codex/skills/<skill>`) or **This project** (`./.claude/skills/<skill>`, `./.codex/skills/<skill>`,
relative to the current directory). The URL and key go to `~/.config/loopback/config.json` (mode 600),
never into the skill dirs, so a project-scoped install is safe to commit. Re-run it to update; it offers
the saved values as defaults.

There are two skills, installed by default together:

| Skill | What the agent uses it for |
|---|---|
| `loopback` | Ask you a question and wait for (or poll for) the answer. |
| `loopback-notify` | Tell you something that needs no reply: a task finished, a deploy failed, "ping me when…". |

**Only when you're away (Linux, GNOME/Pantheon).** `LoopbackCLI/presence/loopback-presence.py install`
adds a systemd user unit that hides the globally installed skills while you're at the laptop (input in
the last 5 min and screen unlocked) and brings them back when you're idle, locked or logged out, so
agents ask in the terminal when you're there and on your phone when you're not. It renames
`SKILL.md` ⇄ `SKILL.md.disabled`, leaves `loopback.py` in place so a pending `wait <id>` still works, and
does nothing if there are no global installs. `status` shows the current state; `uninstall` removes it
and re-enables the skills.

Each skill tells the agent when to reach for you and how to call the bundled script, which is the same
plain Python 3 file with no dependencies in both (run it without arguments for help):

```sh
python3 ~/.claude/skills/loopback/loopback.py ask "Deploy api v2.3?" \
  --context "CI green. 1 migration." \
  --option "Deploy now :: run the migration and roll out" --option "Hold" \
  --source claude-code --timeout 300
# → {"id":"…","status":"answered","title":"…","answer":{"selected":["Deploy now"],"text":"watch error rates"}}
```

Humans can be slow, so the script supports two modes:

- **Blocking**: `ask … --timeout 300` long-polls and exits 0 with the answer, 2 if cancelled, or 3 if still
  pending. On 3 the agent re-runs `wait <id> --timeout 300` until it gets an answer.
- **Polling**: `ask … --no-wait` returns the id immediately; the agent keeps working and calls
  `status <id>` (instant) or `wait <id>` (blocks) later.

`cancel <id>` withdraws a pending request. The same commands work from your shell.

The `loopback-notify` skill uses the same script's `notify` command. It returns immediately with exit 0:

```sh
python3 ~/.claude/skills/loopback-notify/loopback.py notify "Release v2.3 is live" \
  --context "Deployed at 14:02 UTC. **0 errors** in the first 5 minutes." --source claude-code
# → {"id":"…","status":"notified","title":"Release v2.3 is live"}
```

Without the CLI, plain curl works too (blocks up to 5 min):

```sh
curl -s -X POST "http://localhost:8787/api/agent/requests?wait=300" \
  -H "Authorization: Bearer $LOOPBACK_AGENT_KEY" -H "Content-Type: application/json" \
  -d '{"title":"Merge PR #42?","options":["Merge","Request changes"],"source":"claude-code"}' \
  | jq .answer
```

## Android app

```sh
cd LoopbackAndroid
./gradlew assembleDebug        # → app/build/outputs/apk/debug/app-debug.apk
```

Requires JDK 17+, Android SDK 36. The Firebase plugin is applied only if `app/google-services.json` exists, so the app builds without it (push disabled; Settings explains how to enable it).

First launch opens Settings: enter the server URL and the **app** key (`LOOPBACK_APP_KEY`), tap **Save & test connection**. The app registers its FCM token with the server automatically. For a server on your LAN use plain `http://192.168.x.x:8787` (cleartext is allowed); for an emulator, `adb reverse tcp:8787 tcp:8787` and use `http://localhost:8787`.

Screens:

- **Inbox** — Pending / History tabs, pull to refresh, refreshes itself when a push arrives. Unread notifications sit in Pending alongside questions; opening one marks it read and moves it to History with a "Notification" badge, and **Mark all notifications read** does that for all of them at once.
- **Request** — source, time, title, markdown context, options (radio or checkbox), "My answer" field, **Send answer**. Already-answered or cancelled requests open read-only; notifications show just the title and message.
- **Settings** — server URL, app key, push status, re-register device.

## Desktop app

```sh
cd LoopbackDesktop
bun install
bun run tauri dev              # or: bun run tauri build  → bundles in src-tauri/target/release/bundle/
```

Needs Rust and the [Tauri prerequisites](https://v2.tauri.app/start/prerequisites/) (on Debian/Ubuntu:
`libwebkit2gtk-4.1-dev librsvg2-dev libayatana-appindicator3-dev`). On first launch it opens Settings: enter the server
URL and the **app** key and click **Save & connect**. The config lives in the OS config dir (e.g.
`~/.config/name.gornostal.loopback.desktop/config.json`, mode 600).

- **Live**: one SSE connection to `/api/app/events`, held by the Rust side (no CORS, keeps running with the window
  closed), reconnecting with backoff. No Firebase needed.
- **Desktop notifications** for new questions and notifications while the window isn't focused. On Linux, clicking one
  opens the request, single-select questions with up to 3 options get one-click answer buttons, and the notification
  is withdrawn once the request is answered, cancelled or read elsewhere. macOS and Windows show plain notifications.
- **Inbox / History** with the same request view as the phone: markdown context, options, "My answer". Keys: `↑`/`↓`
  (or `j`/`k`) to move, `1`–`9` to pick an option, `Ctrl+Enter` to send.
- **Install on Linux** for your user (binary in `~/.local/bin`, icons, desktop entry with a "Start in tray" action):
  `./install-linux.sh` (builds first; `--no-build` to reuse the last build, `--uninstall` to remove).
- **Tray**: closing the window keeps Loopback running in the tray. `loopback-desktop --hidden` starts it without
  opening the window (for autostart); launching it again brings the running instance forward.

## Status

v0.1: single user, one app key + one shared agent key, Android only. Questions and notifications use separate Android notification channels ("Agent requests" is high priority, "Agent notifications" is default), so you can quieten one without the other. The desktop app gets the same requests live over SSE. Not yet: iOS, request expiry, answer edits, multiple users, web inbox.

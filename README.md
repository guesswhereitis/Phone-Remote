# Phone Remote

Let Claude use your Android phone. It works from any Claude chat (as a connector) and from Claude Code sessions (command line).
No computer, cable, ADB or root is needed: the phone keeps one connection to a small Cloudflare Worker that you deploy yourself. The free plan is enough.

<p>
  <img src="docs/img/main.png" width="270" alt="Main screen">
  <img src="docs/img/perms.png" width="270" alt="Permissions">
</p>

```
Claude chat / Claude Code ──► your Cloudflare Worker (relay + MCP connector) ◄── WebSocket ── Android app (accessibility service)
```

## What Claude can do with it

- Read the screen as a list of elements, tap, long-press, type, swipe, scroll, and press back, home and recents.
- Take screenshots, open apps, links and system settings, and read recent notifications.
- Move files both ways. Files sent to the phone show up at once in My Files and the gallery.
- **Ask you on the phone before anything important.** A notification with Allow / Decline appears, so you don't have to go back to the chat. Claude decides what is important: sending messages, deleting, payments, security settings, installing apps.

Claude never types passwords, PINs or one-time codes, and it leaves the final pay/confirm button to you.

## What you need

- An Android phone with Android 11 or newer.
- A Cloudflare account (free) and Node.js 18+ on any computer, used once to deploy the relay.
- Claude with custom connectors (claude.ai or the Claude app), and/or Claude Code.

## Setup

### 1. Deploy the relay

```sh
cd relay
npm install
npx wrangler login                       # opens the browser once
openssl rand -hex 24                     # run twice: one value for KEY, one for MCP_SECRET
npx wrangler secret put KEY              # the phone's key
npx wrangler secret put MCP_SECRET       # the secret part of the connector address
npx wrangler deploy                      # prints https://phone-relay.<you>.workers.dev
```

### 2. Install the app

Download the APK from [Releases](../../releases), or build it yourself (see below).

1. Open the app and tap **Server**. Enter the worker address and the `KEY`, then tap **Save and reconnect**.
2. Turn on the accessibility service **Phone Remote**.
   - Switch greyed out? *App info → ⋮ → Allow restricted settings* (Android 13+, for apps installed from a file).
3. Open **Permissions** and allow the rest: background work, notifications, files, and so on. Each one is optional, but some tools need them.

The status card turns green: **Connected**.

### 3. Add the connector to Claude

In Claude: *Settings → Connectors → Add custom connector*. The address is:

```
https://phone-relay.<you>.workers.dev/mcp/<MCP_SECRET>
```

Now any chat can use the `phone_*` tools. Try: *"What is on my phone screen?"*

### 4. (Optional) Command line for Claude Code

Create a file `.relay` in the project root. git ignores it.

```
url=https://phone-relay.<you>.workers.dev
key=<KEY>
mcp=<MCP_SECRET>
```

Then:

```sh
python3 tools/phone.py status
python3 tools/phone.py ui                # elements on the screen
python3 tools/phone.py tap "Settings"
python3 tools/phone.py shot              # screenshot -> shots/latest.jpg
node tools/opd.mjs &                     # optional: keeps one connection open, so commands are faster
```

`python3 tools/phone.py` with no arguments lists every command.

## Building the app

```sh
export ANDROID_HOME=/path/to/android-sdk
gradle assembleDebug       # debug build; the address and key from .relay are built in
gradle assembleRelease     # release build; empty server settings, entered in the app
```

To sign the release build, create `.signing` in the project root. git ignores it.

```
storeFile=/path/to/release.jks
storePassword=...
keyAlias=...
keyPassword=...
```

The same values also work as `-PstoreFile=...` properties or as `SIGNING_STORE_FILE`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS` and `SIGNING_KEY_PASSWORD` environment variables.

A release build never contains your relay address or key, unless you pass `-PbakeRelay=true`.

## Project layout

| Folder | What it is |
|---|---|
| `app/` | Android app (Kotlin, Android 11+). An accessibility service that reads the screen, taps, types, swipes, takes screenshots, exchanges files and asks for confirmation. 9 languages. |
| `relay/` | Cloudflare Worker with a Durable Object. Keeps the phone's WebSocket, forwards commands, and serves the MCP connector at `/mcp/<secret>`. |
| `tools/phone.py` | Command line for Claude Code sessions. |
| `tools/opd.mjs` | Local helper that keeps one connection open, so each command is faster. |
| `tools/draw.py` | Smooth strokes for drawing apps. |
| `tools/fake_phone.mjs` | Test double of the app, for trying out the relay without a phone. |

## Safety

- Anyone who has the key or the connector address can control the phone. Keep both secret. If they leak, change them with `wrangler secret put` and redeploy.
- The notification "Remote control is on" has a button that stops everything at once.
- **Confirmations.** "Allow" needs the phone unlocked. While a question waits, every other command is refused.
- **Private data stays out of the connector:** SMS, contacts, call log, camera and microphone are not exposed.
- Every connector call is logged on the relay: `GET /audit` with `Authorization: Bearer <KEY>`.

## Limits

- Some apps hide their screen from accessibility services or ignore injected taps, for example many banking apps. Claude then works from screenshots, or tells you what to tap.
- The package installer's Install/Update button can't be pressed by an accessibility service. You tap it.
- While the phone is locked, Claude can read notifications and move files, but it can't tap until you unlock it.

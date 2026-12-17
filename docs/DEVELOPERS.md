# Phone Remote: for developers

This page is for people who want to build the app themselves, deploy the relay from the command line, or drive the phone from Claude Code. To just use Phone Remote, the [README](../README.md) is enough.

```
Claude chat / Claude Code ──► Cloudflare Worker (relay + MCP connector) ◄── WebSocket ── Android app (accessibility service)
```

## Project layout

| Folder | What it is |
|---|---|
| `app/` | Android app (Kotlin, Android 11+, no AndroidX). An accessibility service that reads the screen, taps, types, swipes, takes screenshots, exchanges files and asks for confirmation. 9 languages. |
| `relay/` | Cloudflare Worker with a Durable Object. Keeps the phone's WebSocket, forwards commands, and serves the MCP connector at `/mcp/<MCP_SECRET>`. |
| `tools/phone.py` | Command line for Claude Code sessions. |
| `tools/opd.mjs` | Local helper that keeps one connection open, so each command is faster. |
| `tools/fake_phone.mjs` | Test double of the app, for trying out the relay without a phone. |

## Relay from the command line

```sh
cd relay
npm install
npx wrangler login
openssl rand -hex 24                     # run twice: one value for KEY, one for MCP_SECRET
npx wrangler secret put KEY
npx wrangler secret put MCP_SECRET
npx wrangler deploy
```

The relay refuses to work while `KEY` or `MCP_SECRET` is missing, shorter than 16 characters, or still the example value.

Endpoints:

| Path | Auth | What |
|---|---|---|
| `GET /phone?key=KEY` | key | WebSocket the app connects to |
| `POST /cmd` | `Bearer KEY` | one command, e.g. `{"op":"tap","t":"Settings"}` → the phone's reply |
| `GET /status` | `Bearer KEY` | is the phone online |
| `GET /op?key=KEY` | key | WebSocket for a stream of commands (used by `opd.mjs`) |
| `POST /mcp/MCP_SECRET` | the secret in the path | MCP server (Streamable HTTP, JSON replies) |
| `GET /audit` | `Bearer KEY` | last connector calls |

## Command line (Claude Code)

Create `.relay` in the project root. git ignores it.

```
url=https://phone-relay.<you>.workers.dev
key=<KEY>
mcp=<MCP_SECRET>
```

`PHONE_URL` and `PHONE_KEY` environment variables work too.

```sh
python3 tools/phone.py status
python3 tools/phone.py ui                # elements on the screen, numbered
python3 tools/phone.py tap "Settings"    # by text, by number, or tap X Y
python3 tools/phone.py shot              # screenshot -> shots/latest.jpg
node tools/opd.mjs &                     # optional: keeps one connection open
```

`python3 tools/phone.py` with no arguments lists every command. From Python: `import phone; phone.cmd("tap", t="Settings")`. Command timeouts are in milliseconds.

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

These values also work as `-PstoreFile=...` properties, or as `SIGNING_STORE_FILE`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS` and `SIGNING_KEY_PASSWORD` environment variables.

A release build never contains your relay address or key, unless you pass `-PbakeRelay=true`.

A debug build and a release build have different signatures. Android won't install one over the other: remove the app first.

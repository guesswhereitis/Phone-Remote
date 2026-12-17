# Phone Remote

Control an Android phone from Claude: from Claude Code sessions (command line) and from any Claude chat (as a connector).
No computer, cable or ADB is needed: the phone keeps one connection to a small free Cloudflare Worker.

```
Claude chat / Claude Code ──► Cloudflare Worker (relay + MCP connector) ◄── WebSocket ── Android app (accessibility service)
```

## Parts

| Folder | What it is |
|---|---|
| `app/` | Android app (Kotlin, Android 11+). An accessibility service that reads the screen, taps, types, swipes, takes screenshots and exchanges files. It also asks the owner for confirmation with a notification. |
| `relay/` | Cloudflare Worker with a Durable Object. Keeps the phone's WebSocket, forwards commands, and serves the MCP connector at `/mcp/<secret>`. |
| `tools/phone.py` | Command line for Claude Code sessions (`phone.py ui`, `tap "Text"`, `shot`, `seq ...`). |
| `tools/opd.mjs` | Local helper that keeps one connection open, so each command is faster. |
| `tools/draw.py` | Smooth strokes for drawing apps. |
| `tools/fake_phone.mjs` | Test double of the app for trying out the relay. |

## Setup

1. **Relay**
   - `cd relay && npm i`
   - `npx wrangler secret put KEY` (the phone key)
   - `npx wrangler secret put MCP_SECRET` (the long random part of the connector address)
   - `npx wrangler deploy`
2. **Config file.** Create `.relay` in the project root. It is ignored by git. It has three lines:
   - `url=https://<your-worker>.workers.dev`
   - `key=<KEY>`
   - `mcp=<MCP_SECRET>`
3. **App**
   - `gradle assembleDebug`. The relay address and key from `.relay` are built in, and they can also be changed in the app.
   - Install the APK and turn on the accessibility service "Phone Remote".
4. **Connector.** In Claude: Settings → Connectors → Add custom connector → `https://<your-worker>.workers.dev/mcp/<MCP_SECRET>`.

## Safety

- Anyone who has the key or the connector address can control the phone. Keep both secret. If they leak, change them with `wrangler secret put` and redeploy.
- The notification "Удалённое управление включено" has a button that stops everything at once.
- **Confirmations.** Before important actions (sending messages, deleting, security settings, installing apps, sharing documents), the connector asks on the phone: Разрешить / Отклонить. "Allow" needs the phone unlocked. While a question waits, all other commands are refused.
- **Rules in the connector.** It never types passwords, PINs or one-time codes, and it never presses the final payment button.
- **Private data stays out of the connector:** SMS, contacts, call log, camera and microphone are not exposed there.
- Connector calls are logged on the relay: `GET /audit` with `Authorization: Bearer KEY`.

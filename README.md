# Phone Remote

**[Русская версия](README.ru.md)**

**Claude can use your Android phone for you,** as if it were holding it: it sees the screen, taps, types and scrolls.
You write in a Claude chat, and it does the job on your phone, even when the phone is in another room.

<p>
  <img src="docs/img/main.png" width="270" alt="The app">
  <img src="docs/img/perms.png" width="270" alt="Permissions">
</p>

## What you can ask

- *"Open Telegram and read me the last message from Anna."*
- *"Turn on Do Not Disturb until 8 in the morning."*
- *"Find the ticket PDF in my Downloads and send it to me here."*
- *"Fill in this form in Chrome with my address."*
- *"Take a screenshot and tell me why this app shows an error."*

## How it works

```
 You, in a Claude chat ─►  your small server  ◄─ the Phone Remote app on your phone
```

The app on the phone stays connected to a small server that **you create for yourself**, for free, on Cloudflare. Claude sends commands to this server, and the server passes them to the phone. Nobody else is in between: no shared service, no third party.

## Is it safe?

- **Only you can use it.** The server is yours and is protected by two long passwords that only you know.
- **Claude asks you first.** Before anything important (sending a message, deleting, paying, changing security settings), the phone shows a notification with **Allow** and **Decline**.
- **Claude never types passwords, PIN codes or SMS codes,** and it never presses the final "Pay" button. You do that.
- **SMS, contacts, call log, camera and microphone** are not available to Claude through the chat connector.
- **One tap turns everything off:** the **Turn off** button in the phone's notification.

## Setup (about 15 minutes, once)

You need an Android phone (Android 11 or newer), a computer with a browser for steps 1–2, and a Claude account.

### Step 1. Make up two passwords

Use a password manager (or any password generator) to create **two different passwords**, each **30+ letters and digits, no spaces.** Save them somewhere: you'll need them in a minute.

- **Password 1 (`KEY`):** the phone's password. You'll type it into the app.
- **Password 2 (`MCP_SECRET`):** goes into the link that connects Claude to your server.

### Step 2. Create your server

1. Press this button:

   [![Deploy to Cloudflare](https://deploy.workers.cloudflare.com/button)](https://deploy.workers.cloudflare.com/?url=https://github.com/guesswhereitis/Phone-Remote/tree/main/relay)

2. Sign in to Cloudflare, or create a free account. Cloudflare will also ask to connect your GitHub account: it keeps a copy of the server's code there.
3. When it asks for **KEY** and **MCP_SECRET**, paste password 1 and password 2.
4. Press **Deploy** and wait a minute.
5. At the end you'll see your server's address, like `https://phone-relay.a1b2c3d4.workers.dev`. The middle part is your Cloudflare account's own name; it can look like random letters and digits, that's normal. **Copy it.**

### Step 3. Install the app on the phone

1. On the phone, open [Releases](../../releases) and download the latest `PhoneRemote.apk`.
2. Open the file. If Android asks, allow installing apps from this browser.
3. Open **Phone Remote** and tap **Server**:
   - **Server address:** the address from step 2;
   - **Access key:** password 1;
   - tap **Save and reconnect**.
4. In **Accessibility**, tap **Open**, find **Phone Remote** and turn it on.
   - *Switch greyed out?* Go back, long-press the Phone Remote icon → **App info** → **⋮** (top right) → **Allow restricted settings**, then try again.
5. Open **Permissions** and allow what you'd like Claude to have. At least allow **Background work** and **Notifications**.

The top card turns green and says **Connected**. ✅

### Step 4. Connect Claude

1. In Claude (claude.ai or the Claude app) open **Settings → Connectors → Add custom connector**.
2. Name: `Phone`. URL: your server address, then `/mcp/`, then password 2:

   ```
   https://phone-relay.a1b2c3d4.workers.dev/mcp/PASSWORD-2
   ```

   This link works like a password: anyone who has it can use your phone. Don't post it or show it in screenshots.

3. Save. In a chat, make sure the **Phone** connector is turned on.

### Step 5. Try it

Write in any Claude chat: ***"What is on my phone screen right now?"***

## If something doesn't work

| What you see | What to do |
|---|---|
| The app says **The server rejected the key** | The access key in the app is not the same as `KEY` on the server. Type password 1 again, carefully. |
| The app says **No connection** | Check the server address: it starts with `https://` and ends with `.workers.dev`. Check the internet on the phone. |
| Claude says the phone is offline | Open the Phone Remote app once. Make sure **Background work** is allowed, so Android doesn't put the app to sleep. |
| Opening the server address shows "not set up" | The passwords on the server are missing or too short. Cloudflare dashboard → your worker → **Settings → Variables and Secrets**. |
| Claude can't tap in some app | Some apps, like many banking apps, block this on purpose. Claude will tell you what to tap instead. |
| Claude can't press **Install** or **Update** | Android doesn't let apps press that button. You tap it. |

## How to stop

- **For a moment:** tap **Turn off** in the notification, or **Turn off remote control** in the app.
- **For good:** delete the app, remove the connector in Claude, and delete the worker in Cloudflare.

---

Want to build the app yourself or control the phone from Claude Code? See **[docs/DEVELOPERS.md](docs/DEVELOPERS.md)**.

## License

[MIT](LICENSE)

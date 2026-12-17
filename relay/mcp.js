// MCP server (Streamable HTTP, stateless, JSON replies): the phone as a Claude
// connector. Every chat and session that has the connector can see and control
// the phone screen and exchange files with the phone's shared storage.
// Private data (SMS, contacts, call log, camera, microphone) is deliberately
// NOT exposed here.

const INSTRUCTIONS = `Phone Remote controls the owner's Android phone through an accessibility service (phone_status gives the model and screen size).
How to work:
- Start with phone_status, then phone_screen. Elements are listed as [index] "text" Class @x,y flags. Prefer tapping by visible text (t) or index (i); use x,y only when the screen list is empty.
- Some apps (banking apps, drawing apps, games) expose no elements: use phone_screenshot and tap by coordinates. Screenshot pixels / scale = screen coordinates. Banking apps may ignore taps completely; then tell the user which buttons to press.
- After an action the reply has "changed": false when the screen stayed the same, so the tap probably did not land.
- If the phone is offline, ask the user to open the Phone Remote app.
Rules from the owner (always follow):
- The user presses final purchase, payment, send-money and confirm buttons themselves. Go up to that point and stop.
- Never type passwords, PINs, one-time or SMS codes, and never try biometrics. When unlocking is needed, wait (phone_wait) for the user to do it without asking again each time.
- If the user switches to another app while you work, stop and ask instead of tapping in the wrong app (use the pkg parameter as a guard).
- When the task is finished, open the Claude app again: phone_launch with app "com.anthropic.claude".
- Answer in the user's language (usually Russian).
When to ask the owner (phone_confirm) and when to act alone:
- Act alone for routine, reversible steps: opening apps, navigating, scrolling, searching, reading, filling in a form you will not submit, saving files, toggling things the user explicitly asked for.
- Before an important or irreversible step, call phone_confirm first, with a short clear question that names the action and the exact target (who receives what, what gets deleted, which setting changes), and act only if the answer is "yes". This covers: sending a message, email or post to other people; deleting data, chats, files, contacts or accounts; changing passwords, security, privacy or account settings; granting permissions or installing/uninstalling apps; sharing personal data (documents, address, photos) with others; booking, cancelling or signing anything; any step you could not undo. If the user's request already named this exact action and target ("send X to Y"), confirm anyway only when something is unclear or bigger than asked.
- The owner answers on the phone itself (a notification with Разрешить / Отклонить), so they do not have to come back to the chat. "no" means stop and tell the user; "timeout" means do not act, tell the user it is waiting for them.
- Payments and purchases are different: never press the final pay/buy/send-money button even after a confirmation; stop there and let the user press it.
Files:
- phone_file_put saves a file on the phone (from a link, text or base64), by default into Download/Claude. It never replaces an existing file unless overwrite=true. The file shows up at once in My Files, the gallery and file pickers, so it can then be attached or uploaded in any app (choose it in the app's file picker under Downloads/Claude).
- phone_files lists a folder, phone_file_get fetches a file from the phone (images come back as images, text as text).`;

const S = (props, required = []) => ({ type: "object", properties: props, required });
const target = {
  t: { type: "string", description: "Visible text, description or view id of the element (the phone scrolls to find it)" },
  i: { type: "integer", description: "Element index from the last phone_screen" },
  exact: { type: "boolean", description: "Text must match exactly" },
};
const guard = { pkg: { type: "string", description: "Only act if this app package is in front (safety guard)" } };

const TOOLS = [
  { name: "phone_status", description: "Is the phone online; model, app version, screen on/locked, battery, network, app in front.",
    inputSchema: S({}), annotations: { readOnlyHint: true } },
  { name: "phone_screen", description: "List the elements on the phone screen (text, buttons, coordinates).",
    inputSchema: S({ q: { type: "string", description: "Only lines containing this text" },
      only_click: { type: "boolean", description: "Only interactive elements" },
      full: { type: "boolean", description: "Include keyboard and system bars" } }), annotations: { readOnlyHint: true } },
  { name: "phone_screenshot", description: "Screenshot of the phone screen as an image.",
    inputSchema: S({ max: { type: "integer", description: "Longest side in pixels, default 1000" },
      crop: { type: "array", items: { type: "integer" }, description: "[x1,y1,x2,y2] in screen pixels" } }), annotations: { readOnlyHint: true } },
  { name: "phone_tap", description: "Tap (or long-press) an element by text or index, or a point x,y.",
    inputSchema: S({ ...target, x: { type: "number" }, y: { type: "number" }, long: { type: "boolean" }, ...guard }) },
  { name: "phone_type", description: "Type text into a field (the focused one, or the one given by t/i). Never use for passwords, PINs or codes.",
    inputSchema: S({ text: { type: "string" }, ...target, enter: { type: "boolean", description: "Press Enter/Send after typing" },
      append: { type: "boolean" }, ...guard }, ["text"]) },
  { name: "phone_swipe", description: "Swipe from x1,y1 to x2,y2.",
    inputSchema: S({ x1: { type: "number" }, y1: { type: "number" }, x2: { type: "number" }, y2: { type: "number" },
      ms: { type: "integer", description: "Duration, default 300" }, ...guard }, ["x1", "y1", "x2", "y2"]) },
  { name: "phone_scroll", description: "Scroll the main list (or the element t/i) down, up, left or right.",
    inputSchema: S({ dir: { type: "string", enum: ["down", "up", "left", "right"] }, ...target, ...guard }) },
  { name: "phone_key", description: "System key: back, home, recents, notifications, quick (quick settings), lock, screenshot.",
    inputSchema: S({ key: { type: "string", enum: ["back", "home", "recents", "notifications", "quick", "lock", "screenshot"] } }, ["key"]) },
  { name: "phone_launch", description: "Open an app by name or package (e.g. \"Telegram\", \"com.anthropic.claude\").",
    inputSchema: S({ app: { type: "string" } }, ["app"]) },
  { name: "phone_apps", description: "List installed apps (name = package).",
    inputSchema: S({ q: { type: "string", description: "Filter by name or package" } }), annotations: { readOnlyHint: true } },
  { name: "phone_open_url", description: "Open a link (web page, deep link, tel:, mailto:, geo:) on the phone.",
    inputSchema: S({ url: { type: "string" } }, ["url"]) },
  { name: "phone_wait", description: "Wait until text t appears (or disappears with gone=true), or, without t, until the screen changes. Use while the user unlocks something.",
    inputSchema: S({ t: { type: "string" }, gone: { type: "boolean" },
      timeout: { type: "integer", description: "Milliseconds, default 15000, max 100000" } }), annotations: { readOnlyHint: true } },
  { name: "phone_notifications", description: "Recent notifications (app and text).",
    inputSchema: S({ n: { type: "integer", description: "How many, default 20" } }), annotations: { readOnlyHint: true } },
  { name: "phone_confirm", description: "Ask the owner on the phone itself: a notification with Разрешить / Отклонить (Allow needs the phone unlocked). Use before important or irreversible actions. Returns yes, no or timeout. While the question waits, all other phone commands are refused.",
    inputSchema: S({ question: { type: "string", description: "Short question in the user's language naming the action and target, e.g. \"Отправить письмо «Termin» на info@example.de?\"" },
      details: { type: "string", description: "Optional details shown under the question" },
      timeout: { type: "integer", description: "How long to wait, ms; default 90000, max 100000" } }, ["question"]) },
  { name: "phone_wake", description: "Turn the screen on (it does not unlock; the user unlocks).",
    inputSchema: S({}) },
  { name: "phone_files", description: "List a folder of the phone's shared storage (Download, Documents, DCIM/Camera, Pictures, ...), newest first.",
    inputSchema: S({ path: { type: "string", description: "Folder, default \"Download\"" }, q: { type: "string", description: "Only names containing this" },
      n: { type: "integer", description: "How many, default 50" } }), annotations: { readOnlyHint: true } },
  { name: "phone_file_get", description: "Fetch a file from the phone (max 6 MB). Images are returned as images, text files as text, other files (PDF, ...) as an embedded file.",
    inputSchema: S({ path: { type: "string", description: "Path in shared storage, e.g. \"Download/letter.pdf\"" } }, ["path"]), annotations: { readOnlyHint: true } },
  { name: "phone_file_put", description: "Save a file on the phone so it can be opened, attached or uploaded there. Give exactly one source: url (downloaded by the server), text, or base64.",
    inputSchema: S({ name: { type: "string", description: "File name with extension, e.g. \"Bewerbung.pdf\" (taken from the url if omitted)" },
      folder: { type: "string", description: "Folder in shared storage, default \"Download/Claude\"" },
      url: { type: "string", description: "http(s) link to download the file from" },
      text: { type: "string", description: "Text content (saved as UTF-8)" },
      base64: { type: "string", description: "File content in base64" },
      overwrite: { type: "boolean", description: "Replace a file with the same name (default: keep both, the new one gets \" (1)\")" } }) },
];

const pick = (a, keys) => Object.fromEntries(keys.filter((k) => a[k] !== undefined && a[k] !== null && a[k] !== "").map((k) => [k, a[k]]));

function textResult(res, extra = "") {
  const { ui, shot, id, ui_hash, relay_ms, ...rest } = res;
  let head = res.ok ? "OK" : "ОШИБКА: " + res.error;
  const info = Object.entries(rest).filter(([k]) => !["ok", "error"].includes(k)).map(([k, v]) => `${k}=${typeof v === "object" ? JSON.stringify(v) : v}`).join(" ");
  if (info) head += "  " + info;
  if (res.changed === false) head += "\nВНИМАНИЕ: экран не изменился — действие, похоже, не сработало.";
  return { content: [{ type: "text", text: head + extra + (ui ? "\n" + ui.trimEnd() : "") }], isError: !res.ok };
}

const MIME = { jpg: "image/jpeg", jpeg: "image/jpeg", png: "image/png", webp: "image/webp", gif: "image/gif",
  pdf: "application/pdf", txt: "text/plain", md: "text/markdown", csv: "text/csv", json: "application/json",
  html: "text/html", xml: "application/xml", log: "text/plain", ics: "text/calendar", vcf: "text/vcard",
  doc: "application/msword", docx: "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
  xlsx: "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", zip: "application/zip",
  mp3: "audio/mpeg", m4a: "audio/mp4", mp4: "video/mp4", apk: "application/vnd.android.package-archive" };
const extOf = (n) => (n.match(/\.([A-Za-z0-9]+)$/) || [])[1]?.toLowerCase() || "";
const fmtSize = (b) => b < 1024 ? b + " Б" : b < 1048576 ? (b / 1024).toFixed(0) + " КБ" : (b / 1048576).toFixed(1) + " МБ";
const cleanName = (n) => n.replace(/[\\/:*?"<>|\x00-\x1f]/g, "_").trim().slice(0, 150);

// German local time (CET/CEST: summer time from the last Sunday of March to the last Sunday of October, 01:00 UTC)
function berlin(ms) {
  const y = new Date(ms).getUTCFullYear();
  const lastSun = (m) => { const d = new Date(Date.UTC(y, m + 1, 0, 1)); d.setUTCDate(d.getUTCDate() - d.getUTCDay()); return d.getTime(); };
  const off = ms >= lastSun(2) && ms < lastSun(9) ? 2 : 1;
  return new Date(ms + off * 3600000).toISOString().slice(0, 16).replace("T", " ");
}

function toB64(buf) {
  const u = new Uint8Array(buf); let s = "";
  for (let i = 0; i < u.length; i += 0x8000) s += String.fromCharCode.apply(null, u.subarray(i, i + 0x8000));
  return btoa(s);
}
function fromB64Text(b64) {
  const bin = atob(b64); const u = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) u[i] = bin.charCodeAt(i);
  return new TextDecoder().decode(u);
}
const textB64 = (t) => toB64(new TextEncoder().encode(t));
const errText = (t) => ({ content: [{ type: "text", text: t }], isError: true });

async function callTool(hub, name, a) {
  const run = (cmd) => hub.command({ timeout: 30000, ...cmd });
  switch (name) {
    case "phone_status": {
      const st = await hub.phoneInfo();
      if (!st.online) return { content: [{ type: "text", text: "Телефон не подключён: попросите пользователя открыть приложение Phone Remote." }], isError: true };
      const r = await run({ op: "state", ui: false });
      return { content: [{ type: "text", text: JSON.stringify({ ...st.info, ...r, id: undefined, relay_ms: undefined }) }], isError: !r.ok };
    }
    case "phone_screen": {
      const cmd = { op: "ui", ...pick(a, ["q"]) };
      if (a.only_click) cmd.only = "click";
      if (a.full) cmd.ui = "full";
      return textResult(await run(cmd));
    }
    case "phone_screenshot": {
      const cmd = { op: "shot", ui: false, max: Math.min(Number(a.max) || 1000, 1600), q: 70 };
      if (Array.isArray(a.crop) && a.crop.length === 4) cmd.crop = a.crop;
      const r = await run(cmd);
      if (!r.ok || !r.shot) return textResult(r);
      const s = r.shot;
      const note = `Скриншот ${s.w}x${s.h}, масштаб ${s.scale}: координаты экрана = пиксели / ${s.scale}` +
        (s.x0 !== undefined ? ` + (${s.x0},${s.y0})` : "") + `. Впереди: ${r.front}`;
      return { content: [{ type: "image", data: s.jpg || s.webp, mimeType: s.jpg ? "image/jpeg" : "image/webp" }, { type: "text", text: note }] };
    }
    case "phone_tap":
      return textResult(await run({ op: a.long ? "long" : "tap", ...pick(a, ["t", "i", "x", "y", "exact", "pkg"]) }));
    case "phone_type":
      return textResult(await run({ op: "type", ...pick(a, ["text", "t", "i", "exact", "enter", "append", "pkg"]) }));
    case "phone_swipe":
      return textResult(await run({ op: "swipe", ...pick(a, ["x1", "y1", "x2", "y2", "ms", "pkg"]) }));
    case "phone_scroll":
      return textResult(await run({ op: "scroll", dir: a.dir || "down", ...pick(a, ["t", "i", "exact", "pkg"]) }));
    case "phone_key":
      return textResult(await run({ op: "key", key: a.key }));
    case "phone_launch":
      return textResult(await run({ op: "launch", app: a.app }));
    case "phone_apps": {
      const r = await run({ op: "apps", ui: false });
      if (!r.ok) return textResult(r);
      const q = (a.q || "").toLowerCase();
      const list = (r.apps || []).filter((x) => !q || x.toLowerCase().includes(q));
      return { content: [{ type: "text", text: list.join("\n") || "ничего не найдено" }] };
    }
    case "phone_open_url":
      return textResult(await run({ op: "url", url: a.url }));
    case "phone_wait": {
      const timeout = Math.min(Number(a.timeout) || 15000, 100000);
      const cmd = a.gone && a.t ? { op: "wait_for", t: a.t, gone: true } : { op: "wait_change", ...pick(a, ["t"]) };
      return textResult(await hub.command({ ...cmd, timeout, relay_timeout: timeout + 8000 }));
    }
    case "phone_notifications": {
      const r = await run({ op: "notifs", n: Math.min(Number(a.n) || 20, 40), ui: false });
      if (!r.ok) return textResult(r);
      return { content: [{ type: "text", text: (r.notifs || []).join("\n") || "уведомлений нет" }] };
    }
    case "phone_files": {
      const path = (a.path || "Download").replace(/^\/+|\/+$/g, "");
      const r = await run({ op: "fls", path, ui: false });
      if (!r.ok) return textResult(r);
      const q = (a.q || "").toLowerCase();
      const list = (r.entries || []).filter((e) => !q || e.name.toLowerCase().includes(q))
        .sort((x, y) => y.modified - x.modified).slice(0, Math.min(Number(a.n) || 50, 300));
      const lines = list.map((e) => (e.dir ? "[папка] " : "") + e.name + (e.dir ? "" : "  " + fmtSize(e.size)) +
        "  " + berlin(e.modified));
      return { content: [{ type: "text", text: `${path}/ (${(r.entries || []).length} всего)\n` + (lines.join("\n") || "пусто") }] };
    }
    case "phone_file_get": {
      const r = await run({ op: "fget", path: a.path, ui: false, timeout: 60000 });
      if (!r.ok) return textResult(r);
      const ext = extOf(r.name), mime = MIME[ext] || "application/octet-stream";
      const note = { type: "text", text: `${a.path} (${fmtSize(r.size)}, ${mime})` };
      if (mime.startsWith("image/")) return { content: [{ type: "image", data: r.data, mimeType: mime }, note] };
      if (mime.startsWith("text/") || ["json", "xml", "csv", "md", "log", "ics", "vcf"].includes(ext)) {
        let t = fromB64Text(r.data);
        if (t.length > 200000) t = t.slice(0, 200000) + "\n…(обрезано)";
        return { content: [note, { type: "text", text: t }] };
      }
      return { content: [note, { type: "resource", resource: { uri: "phone:///" + encodeURI(a.path), mimeType: mime, blob: r.data } }] };
    }
    case "phone_file_put": {
      const sources = ["url", "text", "base64"].filter((k) => a[k] !== undefined && a[k] !== null && a[k] !== "");
      if (sources.length !== 1) return errText("укажите ровно один источник: url, text или base64");
      let data, name = a.name;
      if (a.url) {
        let u; try { u = new URL(a.url); } catch { return errText("неверная ссылка"); }
        if (!/^https?:$/.test(u.protocol)) return errText("нужна ссылка http(s)");
        const resp = await fetch(u.toString(), { redirect: "follow", headers: { "User-Agent": "Mozilla/5.0 (Linux; Android 14) PhoneRemote/1.0", Accept: "*/*" } });
        if (!resp.ok) return errText(`скачать не удалось: HTTP ${resp.status}`);
        const buf = await resp.arrayBuffer();
        if (buf.byteLength > 15 * 1048576) return errText("файл больше 15 МБ");
        data = toB64(buf);
        if (!name) {
          const cd = resp.headers.get("content-disposition") || "";
          const m = cd.match(/filename\*?=(?:UTF-8'')?"?([^";]+)"?/i);
          name = m ? decodeURIComponent(m[1]) : decodeURIComponent(u.pathname.split("/").pop() || "");
        }
      } else if (a.text !== undefined && a.text !== "") data = textB64(a.text);
      else {
        data = String(a.base64).replace(/^data:[^,]*,/, "").replace(/\s+/g, "");
        if (data.length > 21 * 1048576) return errText("файл больше 15 МБ");
      }
      name = cleanName(name || "");
      if (!name) return errText("укажите имя файла (name) с расширением");
      const folder = (a.folder || "Download/Claude").replace(/^\/+|\/+$/g, "");
      const r = await run({ op: "fput", path: folder + "/" + name, data, noclobber: !a.overwrite, ui: false, timeout: 90000 });
      if (!r.ok) return textResult(r);
      return { content: [{ type: "text", text: `Сохранено на телефоне: ${r.path || folder + "/" + name} (${fmtSize(r.written)}). ` +
        "Файл уже виден в «Моих файлах» и в окне выбора файлов (Загрузки → Claude)." }] };
    }
    case "phone_confirm": {
      const timeout = Math.min(Math.max(Number(a.timeout) || 90000, 5000), 100000);
      const text = a.details ? `${a.question}\n${a.details}` : a.question;
      const r = await hub.command({ op: "confirm", title: "Claude: нужно ваше подтверждение", text, timeout, relay_timeout: timeout + 10000, ui: false });
      if (!r.ok) return textResult(r);
      if (r.answer === undefined) return errText("приложение на телефоне устарело (нужна версия 0.7.0) — подтверждение недоступно, спросите пользователя в чате");
      const msg = { yes: "Пользователь РАЗРЕШИЛ на телефоне.", no: "Пользователь ОТКЛОНИЛ на телефоне — не делайте этого.",
        timeout: "Ответа нет (время вышло) — не делайте этого, сообщите пользователю, что ждёте его подтверждения." }[r.answer] || ("ответ: " + r.answer);
      return { content: [{ type: "text", text: `answer=${r.answer}\n${msg}` }] };
    }
    case "phone_wake":
      return textResult(await run({ op: "wake" }));
    default:
      return { content: [{ type: "text", text: "неизвестный инструмент: " + name }], isError: true };
  }
}

const rpcResult = (id, result) => ({ jsonrpc: "2.0", id, result });
const rpcError = (id, code, message) => ({ jsonrpc: "2.0", id, error: { code, message } });

async function handleOne(msg, hub) {
  const { id, method, params = {} } = msg || {};
  if (id === undefined || id === null) return null; // notification
  switch (method) {
    case "initialize":
      return rpcResult(id, {
        protocolVersion: params.protocolVersion || "2025-06-18",
        capabilities: { tools: { listChanged: false } },
        serverInfo: { name: "phone-remote", title: "Phone Remote", version: "1.3.0" },
        instructions: INSTRUCTIONS,
      });
    case "ping": return rpcResult(id, {});
    case "tools/list": return rpcResult(id, { tools: TOOLS });
    case "tools/call":
      try { return rpcResult(id, await callTool(hub, params.name, params.arguments || {})); }
      catch (e) { return rpcResult(id, { content: [{ type: "text", text: "сбой: " + e }], isError: true }); }
    case "resources/list": return rpcResult(id, { resources: [] });
    case "prompts/list": return rpcResult(id, { prompts: [] });
    default: return rpcError(id, -32601, "method not found: " + method);
  }
}

export async function handleMcp(req, hub) {
  const cors = { "Access-Control-Allow-Origin": "*", "Access-Control-Allow-Headers": "*", "Access-Control-Allow-Methods": "POST, GET, DELETE, OPTIONS" };
  if (req.method === "OPTIONS") return new Response(null, { status: 204, headers: cors });
  if (req.method === "DELETE") return new Response(null, { status: 200, headers: cors });
  if (req.method !== "POST") return new Response("method not allowed", { status: 405, headers: { ...cors, Allow: "POST" } });
  let body;
  try { body = await req.json(); } catch { return Response.json(rpcError(null, -32700, "parse error"), { status: 400, headers: cors }); }
  if (Array.isArray(body)) {
    const out = (await Promise.all(body.map((m) => handleOne(m, hub)))).filter(Boolean);
    return out.length ? Response.json(out, { headers: cors }) : new Response(null, { status: 202, headers: cors });
  }
  const out = await handleOne(body, hub);
  return out ? Response.json(out, { headers: cors }) : new Response(null, { status: 202, headers: cors });
}

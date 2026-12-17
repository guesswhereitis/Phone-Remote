// Operator daemon: keeps one WebSocket to the relay open and serves
// commands from phone.py on http://127.0.0.1:8765/cmd, so each command
// skips process start-up of a new TLS connection.
//   node tools/opd.mjs            (reads .relay)
import { readFileSync } from "node:fs";
import { createServer } from "node:http";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const cfg = Object.fromEntries(
  readFileSync(join(root, ".relay"), "utf8").trim().split("\n").map((l) => {
    const i = l.indexOf("="); return [l.slice(0, i), l.slice(i + 1)];
  }));
const wsUrl = cfg.url.replace(/^http/, "ws").replace(/\/$/, "") + "/op?key=" + encodeURIComponent(cfg.key);
const PORT = Number(process.env.OPD_PORT || 8765);

let ws = null, ready = null, seq = 0;
const pending = new Map();

function connect() {
  ready = new Promise((resolve) => {
    const s = new WebSocket(wsUrl);
    s.onopen = () => { ws = s; resolve(s); };
    s.onmessage = (ev) => {
      const m = JSON.parse(ev.data);
      const p = pending.get(m.id);
      if (p) { pending.delete(m.id); p(m); }
    };
    s.onclose = () => {
      if (ws === s) ws = null;
      for (const [id, p] of pending) p({ id, ok: false, error: "the channel to the relay closed" });
      pending.clear();
      setTimeout(connect, 500);
      resolve(null);
    };
    s.onerror = () => {};
  });
}
connect();
// keep the socket warm (and noticed by proxies) with a cheap status call
setInterval(() => { if (ws) ws.send(JSON.stringify({ op: "status", id: "keepalive" })); }, 20000);

async function send(cmd, timeoutMs) {
  const s = ws || (await ready);
  if (!s) return { ok: false, error: "no channel to the relay" };
  const id = "c" + ++seq;
  return new Promise((resolve) => {
    pending.set(id, resolve);
    setTimeout(() => { if (pending.delete(id)) resolve({ id, ok: false, error: "channel timeout" }); }, timeoutMs);
    s.send(JSON.stringify({ ...cmd, id }));
  });
}

createServer(async (req, res) => {
  let body = "";
  for await (const chunk of req) body += chunk;
  let cmd = {};
  try { cmd = body ? JSON.parse(body) : {}; } catch {}
  if (req.url === "/health") { res.writeHead(200); res.end(ws ? "up" : "connecting"); return; }
  if (req.url === "/status") cmd = { op: "status" };
  const out = await send(cmd, Math.min(Number(cmd.timeout) || 25000, 120000) + 5000);
  res.writeHead(200, { "Content-Type": "application/json" });
  res.end(JSON.stringify(out));
}).listen(PORT, "127.0.0.1", () => console.log("opd on", PORT));

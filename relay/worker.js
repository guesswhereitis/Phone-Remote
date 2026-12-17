// Phone relay: the phone keeps one WebSocket open here; the operator sends
// commands with POST /cmd and gets the phone's answer in the same response.
//
//   GET  /phone?key=KEY   (WebSocket)  the phone app connects here
//   POST /cmd             Bearer KEY   {"op":"tap","i":12,...} -> phone's reply
//   GET  /status          Bearer KEY   is the phone online?
//   GET  /op?key=KEY      (WebSocket)  operator channel: send commands as JSON
//                                      messages, get replies on the same socket
//   POST /mcp/MCP_SECRET               MCP server (Streamable HTTP, JSON replies):
//                                      the phone as a Claude connector, for chats and sessions
//   GET  /audit           Bearer KEY   last connector calls

import { handleMcp } from "./mcp.js";

// Refuse to work with missing, short or example secrets (".dev.vars.example" values).
const weak = (s) => !s || s.length < 16 || s.startsWith("change-me");

export default {
  async fetch(req, env) {
    if (weak(env.KEY) || weak(env.MCP_SECRET))
      return new Response("Phone Remote relay is not set up: give KEY and MCP_SECRET long random values " +
        "(Cloudflare dashboard → this worker → Settings → Variables and Secrets), then try again.\n", { status: 503 });
    // Pinned to Western Europe, next to the phone. The hint only applies when
    // the object is first created, hence the new name.
    const hub = env.HUB.get(env.HUB.idFromName("main-weur"), { locationHint: "weur" });
    const url = new URL(req.url);
    // The connector runs here, in the stateless worker, so a deploy takes effect at
    // once (the hub object keeps its old code while the phone socket stays open).
    if (url.pathname.startsWith("/mcp/")) {
      const secret = url.pathname.slice(5).replace(/\/+$/, "");
      if (!env.MCP_SECRET || secret !== env.MCP_SECRET) return new Response("not found", { status: 404 });
      const auth = { Authorization: `Bearer ${env.KEY}` };
      const proxy = {
        async command(cmd) {
          const r = await hub.fetch(new Request("https://hub/cmd?audit=1", { method: "POST", headers: auth, body: JSON.stringify(cmd) }));
          try { return await r.json(); } catch { return { ok: false, error: "relay: HTTP " + r.status }; }
        },
        async phoneInfo() {
          const r = await hub.fetch(new Request("https://hub/status", { headers: auth }));
          return r.json();
        },
      };
      return handleMcp(req, proxy);
    }
    return hub.fetch(req);
  },
};

export class Hub {
  constructor(state, env) {
    this.state = state;
    this.env = env;
    this.pending = new Map(); // command id -> resolve(reply)
  }

  // The most recently connected phone socket.
  phone() {
    let best = null, bestSince = -1;
    for (const ws of this.state.getWebSockets("phone")) {
      const a = ws.deserializeAttachment() || {};
      if (ws.readyState === 1 && (a.since || 0) > bestSince) { best = ws; bestSince = a.since || 0; }
    }
    return best;
  }

  async fetch(req) {
    const url = new URL(req.url);

    if (url.pathname === "/phone") {
      if (!this.env.KEY || url.searchParams.get("key") !== this.env.KEY)
        return new Response("forbidden", { status: 403 });
      if (req.headers.get("Upgrade") !== "websocket")
        return new Response("expected websocket", { status: 426 });
      for (const old of this.state.getWebSockets("phone")) {
        try { old.close(1000, "replaced"); } catch {}
      }
      const [client, server] = Object.values(new WebSocketPair());
      this.state.acceptWebSocket(server, ["phone"]);
      server.serializeAttachment({ since: Date.now() });
      return new Response(null, { status: 101, webSocket: client });
    }

    if (url.pathname === "/op") {
      if (!this.env.KEY || url.searchParams.get("key") !== this.env.KEY)
        return new Response("forbidden", { status: 403 });
      if (req.headers.get("Upgrade") !== "websocket")
        return new Response("expected websocket", { status: 426 });
      const [client, server] = Object.values(new WebSocketPair());
      this.state.acceptWebSocket(server, ["op"]);
      return new Response(null, { status: 101, webSocket: client });
    }

    if (!this.env.KEY || req.headers.get("Authorization") !== `Bearer ${this.env.KEY}`)
      return new Response("forbidden", { status: 403 });

    if (url.pathname === "/audit") {
      return Response.json((await this.state.storage.get("audit")) || []);
    }

    if (url.pathname === "/status") {
      const ws = this.phone();
      const a = ws ? ws.deserializeAttachment() || {} : {};
      return Response.json({ online: !!ws, since: a.since || null, info: a.info || null });
    }

    if (url.pathname === "/cmd" && req.method === "POST") {
      const ws = this.phone();
      if (!ws) return Response.json({ ok: false, error: "the phone is not connected" }, { status: 503 });
      let cmd;
      try { cmd = await req.json(); } catch { return Response.json({ ok: false, error: "bad json" }, { status: 400 }); }
      if (url.searchParams.get("audit")) return Response.json(await this.command(cmd));
      return Response.json(await this.send(ws, cmd));
    }

    return new Response("not found", { status: 404 });
  }

  // One command from the connector: to the phone (if online), noted in the audit log.
  async command(cmd) {
    const ws = this.phone();
    const res = ws ? await this.send(ws, cmd) : { ok: false, error: "the phone is not connected: open the Phone Remote app" };
    try {
      const log = (await this.state.storage.get("audit")) || [];
      const { data, ...rest } = cmd;
      log.push({ t: new Date().toISOString(), cmd: rest, ok: !!res.ok, error: res.error || undefined });
      await this.state.storage.put("audit", log.slice(-300));
    } catch {}
    return res;
  }

  phoneInfo() {
    const ws = this.phone();
    const a = ws ? ws.deserializeAttachment() || {} : {};
    return { online: !!ws, since: a.since || null, info: a.info || null };
  }

  // Forward one command to the phone and wait for its reply.
  async send(ws, cmd) {
    const id = crypto.randomUUID();
    const opId = cmd.id;
    cmd.id = id;
    const timeout = Math.min(Number(cmd.relay_timeout || cmd.timeout) || 25000, 120000);
    const t0 = Date.now();
    const res = await new Promise((resolve) => {
      this.pending.set(id, resolve);
      setTimeout(() => {
        if (this.pending.delete(id)) resolve({ id, ok: false, error: "timeout: the phone did not answer" });
      }, timeout);
      try { ws.send(JSON.stringify(cmd)); }
      catch (e) { this.pending.delete(id); resolve({ id, ok: false, error: "sending failed: " + e }); }
    });
    res.relay_ms = Date.now() - t0;
    if (opId !== undefined) res.id = opId;
    return res;
  }

  async webSocketMessage(ws, msg) {
    let m;
    try { m = JSON.parse(typeof msg === "string" ? msg : new TextDecoder().decode(msg)); } catch { return; }
    if (this.state.getTags(ws).includes("op")) {
      const phone = this.phone();
      if (m.op === "status") {
        const a = phone ? phone.deserializeAttachment() || {} : {};
        ws.send(JSON.stringify({ id: m.id, ok: true, online: !!phone, since: a.since || null, info: a.info || null }));
      } else if (!phone) {
        ws.send(JSON.stringify({ id: m.id, ok: false, error: "the phone is not connected" }));
      } else {
        const res = await this.send(phone, m);
        try { ws.send(JSON.stringify(res)); } catch {}
      }
      return;
    }
    if (m.hello) {
      ws.serializeAttachment({ ...(ws.deserializeAttachment() || {}), info: m.hello });
      return;
    }
    const resolve = this.pending.get(m.id);
    if (resolve) { this.pending.delete(m.id); resolve(m); }
  }

  failPending(why) {
    if (this.phone()) return; // another phone socket is still up
    for (const [id, resolve] of this.pending) resolve({ id, ok: false, error: why });
    this.pending.clear();
  }

  async webSocketClose(ws) { if (this.state.getTags(ws).includes("phone")) this.failPending("the phone disconnected"); }
  async webSocketError(ws) { if (this.state.getTags(ws).includes("phone")) this.failPending("connection error with the phone"); }
}

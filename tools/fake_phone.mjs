// Test double for the Android app: connects to the relay like the phone does
// and answers commands with a canned screen. Usage:
//   node tools/fake_phone.mjs http://127.0.0.1:8787 KEY
const [base, key] = process.argv.slice(2);
const url = base.replace(/^http/, "ws") + "/phone?key=" + encodeURIComponent(key);
const ws = new WebSocket(url);
ws.onopen = () => {
  console.log("fake phone connected");
  ws.send(JSON.stringify({ hello: { model: "Fake Phone", android: "15", w: 1080, h: 2400 } }));
};
ws.onmessage = (ev) => {
  const cmd = JSON.parse(ev.data);
  const ui = "# org.telegram.messenger app active\n[0] TextView \"Чаты\" @540,120\n[1] ImageButton desc=\"Новое сообщение\" @960,2200 click\n";
  const res = { id: cmd.id, ok: true, phone_ms: 5 };
  if (cmd.op === "boom") Object.assign(res, { ok: false, error: "неизвестная команда: boom" });
  if (cmd.ui !== false) res.ui = ui + `# выполнено: ${JSON.stringify(cmd)}\n`;
  setTimeout(() => ws.send(JSON.stringify(res)), 20);
};
ws.onclose = (e) => { console.log("closed", e.code, e.reason); process.exit(0); };
ws.onerror = (e) => console.log("error", e.message || e);

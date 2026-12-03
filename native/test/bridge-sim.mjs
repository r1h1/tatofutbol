// EnderTV · prueba del servidor nativo SIN teléfono: Playwright hace de «app nativa».
//  · sirve android-tv/app/src/main/assets/site como lo haría la app;
//  · /api/* → llama a window.__ttvServe en la página (como la app) y devuelve lo que responde;
//  · TatoNet.fetch → Node descarga la URL (como lo haría el teléfono/la TV, sin CORS);
//  · /api/hls → proxy en Node (como el código nativo).
// Uso: node native/test/bridge-sim.mjs [carpeta de capturas]   (UA de TV: TV=1)
import http from "node:http"; import fs from "node:fs"; import path from "node:path";
import { chromium, exe } from "/Users/tatomac/Desktop/Projects/tatoviajes/tests/pw.mjs";
const ROOT = new URL("../../android-tv/app/src/main/assets/site/", import.meta.url).pathname, OUT = process.argv[2] || "/tmp";
const MIME = { ".html": "text/html", ".js": "text/javascript", ".css": "text/css", ".json": "application/json", ".svg": "image/svg+xml", ".png": "image/png", ".webp": "image/webp", ".jpg": "image/jpeg", ".webmanifest": "application/manifest+json" };
const UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36";
let page, seq = 0; const waiting = {};
const srv = http.createServer(async (q, r) => {
  const u = new URL(q.url, "http://x");
  if (u.pathname === "/sw.js") { r.writeHead(404); return r.end(); }
  if (u.pathname.startsWith("/api/hls")) {                       // proxy nativo
    const t = u.searchParams.get("u"), ref = u.searchParams.get("r"); const h = { "user-agent": UA, accept: "*/*" }; if (ref) { h.referer = ref; h.origin = new URL(ref).origin; }
    try { const up = await fetch(t, { headers: h }); const ct = up.headers.get("content-type") || ""; const isList = /mpegurl/i.test(ct) || /\.m3u8?(\?|$)/i.test(t);
      if (isList) { const body = await up.text(); const base = up.url || t; const wrap = (abs) => "/api/hls?u=" + encodeURIComponent(abs) + (ref ? "&r=" + encodeURIComponent(ref) : "");
        const out = body.split(/\r?\n/).map((l) => { const s = l.trim(); if (!s) return l; if (s.startsWith("#")) return s.replace(/URI="([^"]+)"/g, (m, x) => 'URI="' + wrap(new URL(x, base).href) + '"'); return wrap(new URL(s, base).href); }).join("\n");
        r.writeHead(up.ok ? 200 : 502, { "content-type": "application/vnd.apple.mpegurl" }); return r.end(out); }
      r.writeHead(up.status, { "content-type": ct || "video/mp2t" }); r.end(Buffer.from(await up.arrayBuffer())); } catch (e) { r.writeHead(502); r.end(); }
    return;
  }
  if (u.pathname.startsWith("/api/")) {                          // función en la página
    const id = ++seq, t0 = Date.now();
    const res = await new Promise(async (ok) => { waiting[id] = ok; for (let i = 0; i < 100; i++) { const v = await page.evaluate(([id, p]) => (window.__ttvServe ? window.__ttvServe(id, p) : 0), [id, u.pathname + u.search]).catch(() => 0); if (v) return; await new Promise((x) => setTimeout(x, 100)); } ok({ status: 503, type: "application/json", body: "{}" }); });
    console.log(`   api ${u.pathname}${u.search.slice(0, 50)} → ${res.status} en ${Date.now() - t0} ms (${res.body.length} B)`);
    r.writeHead(res.status, { "content-type": res.type, "cache-control": "no-store" }); return r.end(res.body);
  }
  let f = path.join(ROOT, decodeURIComponent(u.pathname)); if (f.endsWith("/")) f += "index.html";
  if (!fs.existsSync(f)) { r.writeHead(404); return r.end(); }
  r.writeHead(200, { "content-type": MIME[path.extname(f)] || "application/octet-stream" }); fs.createReadStream(f).pipe(r);
});
await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
const b = await chromium.launch({ executablePath: exe });
const ctx = await b.newContext({ viewport: process.env.TV ? { width: 960, height: 540 } : { width: 393, height: 852 }, deviceScaleFactor: 2, userAgent: process.env.TV ? "Mozilla/5.0 (Linux; Android 11; MiTV-MZTU0; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/120.0.0.0 Safari/537.36 Android TV TatoTVApp/2.0" : "Mozilla/5.0 (Linux; Android 14; Pixel) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/120.0.0.0 Mobile Safari/537.36 TatoTVMobile/2.0", locale: "es-GT", timezoneId: "America/Guatemala" });
await ctx.exposeFunction("__pwNet", async (req) => {
  const ctl = new AbortController(); const tm = setTimeout(() => ctl.abort(), req.timeout || 20000);
  try { const r = await fetch(req.url, { headers: req.headers, redirect: "follow", signal: ctl.signal }); const buf = Buffer.from(await r.arrayBuffer()); const h = {}; r.headers.forEach((v, k) => { h[k] = v; });
    return { status: r.status, url: r.url, headers: JSON.stringify(h), b64: buf.toString("base64") }; } catch (e) { return { status: 0 }; } finally { clearTimeout(tm); }
});
await ctx.exposeFunction("__pwDone", (id, status, type, body) => { const ok = waiting[id]; delete waiting[id]; ok && ok({ status, type, body }); });
await ctx.addInitScript(() => {
  window.TatoNet = { fetch: (j) => { const q = JSON.parse(j); window.__pwNet(q).then((x) => window.__ttvNetDone(q.id, x.status, x.url, x.headers, x.b64)); }, done: (id, s, t, b) => window.__pwDone(id, s, t, b) };
  try { localStorage.setItem("ttv:legal", JSON.stringify({ v: "2026-11", t: 1 })); } catch (e) { }
});
page = await ctx.newPage();
const errs = []; page.on("pageerror", (e) => errs.push(e.message)); page.on("console", (m) => { if (m.type() === "error") errs.push(m.text().slice(0, 160)); });
const T0 = Date.now();
await page.goto(`http://127.0.0.1:${srv.address().port}/${process.env.SPORT ? '?sport=' + process.env.SPORT : ''}`);
await page.waitForFunction(() => document.querySelectorAll("#list [data-id]").length > 0 || /No se encontró/.test(document.body.innerText), null, { timeout: 90000 }).catch(() => {});
console.log("primera agenda visible en", Date.now() - T0, "ms");
await page.waitForTimeout(3000);
const info = await page.evaluate(() => ({ filas: document.querySelectorAll("[data-id]").length, vivo: [...document.querySelectorAll("[data-id]")].filter((e) => /en vivo|live/i.test(e.textContent)).length, texto: document.body.innerText.slice(0, 300).replace(/\n+/g, " | ") }));
console.log(JSON.stringify(info));
await page.screenshot({ path: OUT + "/ttv-sim.png" });
if (process.env.FOCUSTEST) {   // mando: abrir un partido con OK, cerrar con Atrás → ¿el foco vuelve a la tarjeta?
  const desc = () => page.evaluate(() => { const a = document.activeElement; return a ? a.tagName + "#" + a.id + "." + String(a.className).slice(0, 30) + " [" + (a.getAttribute("data-id") || "") + "] " + (a.textContent || "").trim().slice(0, 30) : "-"; });
  await page.evaluate(() => { const c = [...document.querySelectorAll("#list [data-id]")].find((e) => /señal/.test(e.textContent)); c.focus(); window.__card = c.getAttribute("data-id"); });
  console.log("antes:", await desc());
  await page.keyboard.press("Enter"); await page.waitForTimeout(+(process.env.WAIT || 4000));
  console.log("con el video:", await desc());
  await page.evaluate(() => { window.__log = []; const o = HTMLElement.prototype.focus; HTMLElement.prototype.focus = function () { window.__log.push((this.id || this.className || this.tagName) + " ← " + (new Error().stack.split("\n")[2] || "").trim()); return o.apply(this, arguments); }; });
  await page.evaluate(() => TTV.back()); await page.waitForTimeout(1500);
  console.log("después de Atrás:", await desc(), "· tarjeta:", await page.evaluate(() => window.__card));
  console.log((await page.evaluate(() => window.__log)).join("\n"));
}
if (process.env.PLAY) {   // abrir el primer partido con señal y ver si el video avanza (SPORT=basketball PLAY=1)
  const pick = await page.evaluate(() => { const all = [...document.querySelectorAll("#list [data-id]")].filter((e) => /señal/i.test(e.textContent)); const n = (e) => +((/(\d+) señal/.exec(e.textContent) || [])[1] || 0);
    const live = all.filter((e) => /en vivo|live/i.test(e.textContent) && !/final/i.test(e.textContent)).sort((a, b) => n(b) - n(a)); const c = live[0] || all[0]; if (!c) return null; c.click(); return c.textContent.replace(/\s+/g, " ").slice(0, 90); });
  console.log("partido:", pick);
  for (let i = 0; i < 8; i++) { await page.waitForTimeout(4000); const v = await page.evaluate(() => { const v = document.querySelector("video"); const st = document.querySelector("#player, .player"); return v ? { t: Math.round(v.currentTime * 10) / 10, rs: v.readyState, err: v.error && v.error.code, src: (v.currentSrc || "").slice(0, 80), msg: st ? st.innerText.replace(/\s+/g, " ").slice(0, 120) : "" } : null; }); console.log("  video", i, JSON.stringify(v)); }
  await page.screenshot({ path: OUT + "/ttv-play.png" });
}
console.log("errores:", JSON.stringify(errs.slice(0, 5)));
await b.close(); srv.close();

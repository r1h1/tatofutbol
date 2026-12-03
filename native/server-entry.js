/* EnderTV · native/server-entry.js
   «Servidor» de las apps nativas (Android, Android TV, iPhone/iPad): corre DENTRO de la app, sin Vercel.
   Son las MISMAS funciones de api/*.js; la app nativa:
     · recibe las peticiones de la página a /api/schedule, /api/resolve, /api/servers, /api/news y /api/channels y llama a
       window.__ttvServe(id, ruta) → la respuesta vuelve por el puente (TatoNet.done / webkit ttvdone);
     · hace las descargas de esas funciones desde el propio equipo (sin CORS, con Referer/User-Agent): cada `fetch` de lib/ y
       api/ se compila como __ttvFetch (esbuild define) y pasa por el puente (TatoNet.fetch / webkit ttvnet);
     · /api/hls (listas y segmentos de video) lo atiende el código nativo directamente (no pasa por JavaScript).
   Se empaqueta con tools/build-native.mjs → native/dist/ttv-server.js. */
import schedule from "../api/schedule.js";
import resolve from "../api/resolve.js";
import servers from "../api/servers.js";
import news from "../api/news.js";
import channels from "../api/channels.js";

const HANDLERS = { schedule, resolve, servers, news, channels };
window.__TTV_NATIVE = true;   // lib/core.js guard(): en la app no hay límites por IP ni filtro de bots (el «servidor» es el propio equipo)
const W = window;
const android = () => (W.TatoNet && typeof W.TatoNet.fetch === "function" ? W.TatoNet : null);
const ios = () => (W.webkit && W.webkit.messageHandlers && W.webkit.messageHandlers.ttvnet ? W.webkit.messageHandlers : null);

/* ── fetch por el equipo ─────────────────────────────────────────────────────────────────────────────── */
const pend = Object.create(null);
let seq = 0;
function abortError() { try { return new DOMException("The operation was aborted.", "AbortError"); } catch (e) { const x = new Error("aborted"); x.name = "AbortError"; return x; } }
function plainHeaders(h) {
  const o = {};
  if (!h) return o;
  if (typeof h.forEach === "function" && !Array.isArray(h)) { h.forEach((v, k) => { o[String(k).toLowerCase()] = String(v); }); return o; }
  if (Array.isArray(h)) { h.forEach(([k, v]) => { o[String(k).toLowerCase()] = String(v); }); return o; }
  Object.keys(h).forEach((k) => { o[k.toLowerCase()] = String(h[k]); });
  return o;
}
export function nativeFetch(input, init) {
  init = init || {};
  const url = typeof input === "string" ? input : (input && input.url) || String(input);
  return new Promise((res, rej) => {
    const sig = init.signal;
    if (sig && sig.aborted) { rej(abortError()); return; }
    const id = ++seq;
    pend[id] = { res, rej, url };
    if (sig) sig.addEventListener("abort", () => { if (pend[id]) { delete pend[id]; rej(abortError()); try { const a = android(); if (a && a.cancel) a.cancel(id); } catch (e) { /* nada */ } } });
    const req = { id, url, method: String(init.method || "GET").toUpperCase(), headers: plainHeaders(init.headers), timeout: 20000 };
    try {
      const a = android(), i = ios();
      if (a) a.fetch(JSON.stringify(req));
      else if (i) i.ttvnet.postMessage(req);
      else { delete pend[id]; rej(new TypeError("Sin puente nativo")); }
    } catch (e) { delete pend[id]; rej(new TypeError("Failed to fetch")); }
  });
}
function b64bytes(b64) {
  const s = atob(b64 || ""), n = s.length, out = new Uint8Array(n);
  for (let i = 0; i < n; i++) out[i] = s.charCodeAt(i);
  return out;
}
/** La app nativa termina una descarga: status 0 = error de red. */
W.__ttvNetDone = function (id, status, finalUrl, headersJson, b64) {
  const p = pend[id];
  if (!p) return;
  delete pend[id];
  if (!status) { p.rej(new TypeError("Failed to fetch")); return; }
  let hdr = {};
  try { hdr = JSON.parse(headersJson || "{}"); } catch (e) { hdr = {}; }
  const bytes = b64bytes(b64);
  let body = bytes;
  // fetch decodifica siempre en UTF-8 al leer .text(): si la página declara otro juego de caracteres se decodifica aquí
  const cs = /charset=["']?([\w-]+)/i.exec(hdr["content-type"] || "");
  if (cs && !/^utf-?8$/i.test(cs[1])) { try { body = new TextDecoder(cs[1]).decode(bytes); } catch (e) { body = bytes; } }
  const st = status >= 200 && status <= 599 ? status : 502;
  let r;
  try { r = new Response(st === 204 || st === 205 || st === 304 ? null : body, { status: st, headers: hdr }); }
  catch (e) { r = new Response(body, { status: st }); }
  try { Object.defineProperty(r, "url", { value: finalUrl || p.url }); } catch (e) { /* nada */ }
  p.res(r);
};
W.__ttvFetch = nativeFetch;

/* ── peticiones de la página a /api/… ─────────────────────────────────────────────────────────────────── */
function done(id, status, type, body) {
  const a = android(), i = ios();
  if (a && a.done) a.done(id, status, type, body);
  else if (i && i.ttvdone) i.ttvdone.postMessage({ id, status, type, body });
}
// Hace de CDN como en Vercel: cada respuesta se guarda en memoria lo que diga su `s-maxage` (agenda de hoy 15 s, otros días 30 min…) y dos
// pedidos iguales al mismo tiempo comparten UNA ejecución. «Actualizar en vivo» pide con ?_=<hora>: es otra clave → siempre fresco.
const cdn = new Map(), inflight = new Map();
async function run(path) {
  const u = new URL(path, location.href);
  const name = u.pathname.replace(/^.*\/api\//, "").replace(/\.js$/, "").replace(/\/$/, "");
  const h = HANDLERS[name];
  if (!h) return { status: 404, type: "application/json", body: JSON.stringify({ error: "no existe" }) };
  const key = name + "?" + u.searchParams.toString();
  const hit = cdn.get(key);
  if (hit && hit.exp > Date.now()) return hit.v;
  if (inflight.has(key)) return inflight.get(key);
  const p = (async () => {
    // Petición «de la propia página»: un Headers suelto (no el de un Request) sí permite sec-fetch-site, así pasa sameOrigin()
    const req = { url: u.href, method: "GET", headers: new Headers({ "sec-fetch-site": "same-origin", accept: "application/json" }) };
    const r = await h(req);
    const v = { status: r.status, type: r.headers.get("content-type") || "application/json; charset=utf-8", body: await r.text() };
    const m = /s-maxage=(\d+)/.exec(r.headers.get("cache-control") || "");
    if (r.status === 200 && m && +m[1] > 0) {
      cdn.set(key, { v, exp: Date.now() + Math.min(+m[1], 1800) * 1000 });
      if (cdn.size > 80) { const now = Date.now(); for (const [k, e] of cdn) if (e.exp <= now || cdn.size > 60) cdn.delete(k); }
    }
    return v;
  })();
  inflight.set(key, p);
  try { return await p; } finally { inflight.delete(key); }
}
W.__ttvServe = function (id, path) {
  run(path).then((v) => done(id, v.status, v.type, v.body), (e) => done(id, 500, "application/json", JSON.stringify({ error: String((e && e.message) || e) })));
  return 1;
};
W.__ttvServerReady = true;

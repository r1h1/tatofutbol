/* EnderTV · tools/build-native.mjs
   Prepara las apps nativas (Android TV, Android teléfono, iPhone/iPad) para funcionar SIN Vercel:
     1) native/server-entry.js + api/*.js + lib/*.js → native/dist/ttv-server.js (esbuild; cada `fetch` pasa por la app nativa)
     2) copia la página ya empaquetada (dist/site, de tools/package.mjs) a android-tv/app/src/main/assets/site y a ios/TatoTV/Web,
        sin lo que solo sirve en Vercel (api/, lib/, vercel.json, package.json).
   Uso: node tools/package.mjs && node tools/build-native.mjs   (o SKIP_CHANNELS=1 node tools/package.mjs para no pedir canales) */
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import * as esbuild from "esbuild";

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const SITE = path.join(ROOT, "dist", "site");
const OUT = path.join(ROOT, "native", "dist", "ttv-server.js");

await esbuild.build({
  entryPoints: [path.join(ROOT, "native", "server-entry.js")],
  bundle: true, format: "iife", platform: "browser", minify: true, legalComments: "none",
  target: ["es2019"],   // WebView de Android 7+ y iOS 13+
  define: { fetch: "__ttvFetch" },       // TODAS las descargas de las funciones pasan por la app nativa (sin CORS, con Referer)
  outfile: OUT,
  logLevel: "warning",
});
const kb = (f) => (fs.statSync(f).size / 1024).toFixed(0) + " KB";
console.log("✓ servidor nativo:", path.relative(ROOT, OUT), kb(OUT));

if (!fs.existsSync(path.join(SITE, "index.html"))) { console.error("✗ Falta dist/site: corre antes «node tools/package.mjs»"); process.exit(1); }
// Lo que solo sirve en la web (Vercel, buscadores, redes sociales, tienda de la PWA) no va dentro de las apps: APK/app más livianas.
const SKIP = new Set(["api", "lib", "vercel.json", "package.json", "robots.txt", "sitemap.xml", "llm.txt", "llms.txt", "screenshots", "legal.html", "404.html", "500.html"]);
const SKIP_IMG = new Set(["og2.png", "logo2-512.png"]);
function copyDir(src, dst) {
  fs.rmSync(dst, { recursive: true, force: true });
  fs.mkdirSync(dst, { recursive: true });
  for (const e of fs.readdirSync(src, { withFileTypes: true })) {
    if (SKIP.has(e.name) && src === SITE) continue;
    if (SKIP_IMG.has(e.name) && src === path.join(SITE, "img")) continue;
    const a = path.join(src, e.name), b = path.join(dst, e.name);
    if (e.isDirectory()) copyDir(a, b); else fs.copyFileSync(a, b);
  }
}
for (const dst of [path.join(ROOT, "android-tv", "app", "src", "main", "assets", "site"), path.join(ROOT, "ios", "TatoTV", "Web")]) {
  if (!fs.existsSync(path.dirname(dst))) continue;
  copyDir(SITE, dst);
  fs.mkdirSync(path.join(dst, "native"), { recursive: true });
  fs.copyFileSync(OUT, path.join(dst, "native", "ttv-server.js"));
  // la página carga el servidor ANTES que su propio código (sin tocar index.html del sitio web)
  const idx = path.join(dst, "index.html");
  let html = fs.readFileSync(idx, "utf8");
  if (!html.includes("native/ttv-server.js")) html = html.replace(/<script\b/i, '<script defer src="native/ttv-server.js"></script>\n<script');
  fs.writeFileSync(idx, html);
  console.log("✓ página copiada a", path.relative(ROOT, dst));
}

package com.tatotv.tv

import android.annotation.SuppressLint
import android.content.pm.ActivityInfo
import android.util.Base64
import android.view.WindowInsets
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * EnderTV 2.0 para Android TV y teléfonos: TODO corre en el equipo, sin Vercel.
 *  · La página viene DENTRO de la app (assets/site) y se abre en https://appassets.androidplatform.net (origen reservado por Android).
 *  · Las peticiones de la página a /api/schedule, /api/resolve, /api/servers, /api/news y /api/channels las responde el MISMO código
 *    de api/…js, que corre en la página (native/ttv-server.js): la app le pasa la petición (window.__ttvServe) y espera la respuesta.
 *  · Las descargas de ese código (agendas, ESPN, páginas de reproductores) las hace la app desde el equipo (puente TatoNet), sin CORS y
 *    con el Referer que piden los sitios; como salen de la IP de la casa, los enlaces atados a IP funcionan directo.
 *  · El video (/api/hls: listas .m3u8 y segmentos) lo pasa la app directamente, sin JavaScript de por medio.
 * Variante tv: diseño de pantalla grande y mando (TatoTVApp). Variante mobile: diseño de celular (TatoTVMobile).
 * Además: Atrás del mando/teléfono cierra lo abierto, Play/Pausa, pantalla completa real y pantalla encendida solo con video.
 */
class MainActivity : Activity() {
    companion object {
        const val HOST = "appassets.androidplatform.net"
        const val HOME = "https://$HOST/index.html"
        /** User-Agent de las descargas del «servidor» (el mismo que usaba Vercel: lib/core.js). */
        const val UA_SRV = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36"
        val TV: Boolean = BuildConfig.TV
    }

    private val io = Executors.newFixedThreadPool(12)                 // descargas del «servidor» (agendas, páginas, ESPN…)
    private val serves = ConcurrentHashMap<String, Serve>()            // peticiones /api/… esperando a la página
    private val conns = ConcurrentHashMap<Int, HttpURLConnection>()   // descargas en curso (para cancelarlas)
    class Serve { val latch = CountDownLatch(1); @Volatile var status = 504; @Volatile var type = "application/json"; @Volatile var body = "{\"error\":\"sin respuesta\"}" }

    private lateinit var root: FrameLayout
    private lateinit var web: WebView
    private var fullView: View? = null
    private var fullCb: WebChromeClient.CustomViewCallback? = null
    private var lastBack = 0L
    private val ui = Handler(Looper.getMainLooper())

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        web = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            isFocusable = true; isFocusableInTouchMode = true
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false; isHorizontalScrollBarEnabled = false
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            if (Build.VERSION.SDK_INT >= 26) setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, true)
        }
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true                       // localStorage (aviso legal, deporte elegido) y Service Worker
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false       // el video arranca al abrir la señal, sin tocar otra vez
            cacheMode = WebSettings.LOAD_DEFAULT
            loadWithOverviewMode = true; useWideViewPort = true
            setSupportZoom(false); builtInZoomControls = false; displayZoomControls = false
            setSupportMultipleWindows(false)                // sin ventanas emergentes (anuncios de reproductores de terceros)
            javaScriptCanOpenWindowsAutomatically = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            allowFileAccess = true                          // solo para la pantalla «Sin internet» incluida en la app
            allowContentAccess = false
            textZoom = 100
            // TV: modo TV de la página (js/boot.js: pantalla grande + mando) · teléfono: diseño normal de celular
            userAgentString = if (TV) "$userAgentString Android TV TatoTVApp/2.0" else "$userAgentString TatoTVMobile/2.0"
        }
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
        web.addJavascriptInterface(Bridge(), "TatoApp")
        web.addJavascriptInterface(Net(), "TatoNet")
        // Diseño de escritorio SIEMPRE (también con versiones ya publicadas en Vercel que no conocen la app): se corre antes que la página
        if (TV && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            try { WebViewCompat.addDocumentStartJavaScript(web, DESKTOP_JS, setOf("https://$HOST")); WebViewCompat.addDocumentStartJavaScript(web, NAV_JS, setOf("https://$HOST")) } catch (_: Exception) { }
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                val u = r.url
                if (!r.isForMainFrame) return false
                if (u.scheme == "https" && u.host == HOST) return false
                // enlaces de afuera (GitHub, créditos…): al navegador de la TV si hay; si no, se ignoran
                try { startActivity(Intent(Intent.ACTION_VIEW, u)) } catch (_: ActivityNotFoundException) {
                    Toast.makeText(this@MainActivity, "Esta TV no tiene navegador para abrir el enlace", Toast.LENGTH_SHORT).show()
                }
                return true
            }
            override fun onPageFinished(v: WebView, url: String) {
                if (clearOnLoad && url.startsWith(HOME)) { clearOnLoad = false; v.clearHistory() }   // Atrás no vuelve a la página en blanco
                v.evaluateJavascript(HOOKS, null)
                v.requestFocus()
            }
            /** futbolenvivo: su reproductor interno solo responde con el Referer de su página externa. La app lo pide así
             *  (desde la IP de la casa, que sí recibe el video); con cualquier versión publicada en Vercel. */
            override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? {
                val u = r.url; val host = u.host ?: return null
                if (host == HOST) return local(r)                     // la página, su «servidor» y el video
                if (!r.method.equals("GET", true) || !host.endsWith("futbolenvivo.cfd")) return null
                val path = u.path ?: ""
                val ref = when {
                    host.startsWith("vivo.") && path.startsWith("/vivo/stream/") -> "https://frted.futbolenvivo.cfd/eventos/" + (u.lastPathSegment ?: "")
                    host.startsWith("frted.") && path.startsWith("/eventos/") -> ""   // la externa: sin Referer (con el de EnderTV da 400)
                    else -> return null
                }
                return try {
                    val c = java.net.URL(u.toString()).openConnection() as java.net.HttpURLConnection
                    c.connectTimeout = 10000; c.readTimeout = 15000; c.instanceFollowRedirects = true
                    c.setRequestProperty("User-Agent", web.settings.userAgentString)
                    c.setRequestProperty("Accept", "text/html,application/xhtml+xml,*/*")
                    if (ref.isNotEmpty()) c.setRequestProperty("Referer", ref)
                    val code = c.responseCode
                    val raw = ((if (code >= 400) c.errorStream else c.inputStream) ?: java.io.ByteArrayInputStream(ByteArray(0))).use { it.readBytes() }
                    val type = (c.contentType ?: "text/html").substringBefore(";").trim()
                    // sin los anuncios del sitio («Confirm you're not a robot» con QR, ventanas emergentes, contadores): solo quedan el
                    // reproductor (clappr de jsdelivr) y los archivos propios del sitio
                    val html = if (type.contains("html")) cleanAds(String(raw, Charsets.UTF_8)).toByteArray(Charsets.UTF_8) else raw
                    WebResourceResponse(type, "utf-8", code, if (code == 200) "OK" else "Error", mapOf("Access-Control-Allow-Origin" to "*"), java.io.ByteArrayInputStream(html))
                } catch (_: Exception) { null }
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(view: View, cb: CustomViewCallback) {
                if (fullView != null) { cb.onCustomViewHidden(); return }
                fullView = view; fullCb = cb
                root.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                web.visibility = View.GONE
                view.isFocusable = true; view.requestFocus()
                if (!TV) requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                immersive()
            }
            override fun onHideCustomView() { leaveFull() }
            override fun getDefaultVideoPoster() = android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888)
        }
        root.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)
        if (!TV) {
            // teléfono: barras del sistema visibles (negras) y la página debajo de ellas, no detrás (Android 15 dibuja de borde a borde)
            @Suppress("DEPRECATION") run { window.statusBarColor = Color.BLACK; window.navigationBarColor = Color.BLACK }
            root.setOnApplyWindowInsetsListener { v, ins ->
                if (fullView == null) {
                    if (Build.VERSION.SDK_INT >= 30) { val b = ins.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()); v.setPadding(b.left, b.top, b.right, b.bottom) }
                    else @Suppress("DEPRECATION") v.setPadding(ins.systemWindowInsetLeft, ins.systemWindowInsetTop, ins.systemWindowInsetRight, ins.systemWindowInsetBottom)
                } else v.setPadding(0, 0, 0, 0)
                ins
            }
        }
        immersive()
        web.loadUrl(HOME)                               // siempre fresca (no se restaura una página vieja)
        web.requestFocus()
    }

    /**
     * Antes de que cargue la página: (1) ancho lógico de 1360 px (laptop al 100 %; antes 1600 = 85 %) en vez de los 960 de una TV 1080p, que caían en
     * el diseño de tableta; (2) «modo ligero» apagado si nadie lo eligió (en TV quitaba fondos e imágenes); (3) las versiones viejas
     * marcan <html class="tv"> (necesario para el mando) con letra de 20 px: se deja la del escritorio (16 px).
     */
    private val DESKTOP_JS = """
        (function(){
          try { if (!localStorage.getItem('ttv:lite')) localStorage.setItem('ttv:lite', '"off"'); } catch (e) {}
          function vp(m){ if (m && m.getAttribute && m.getAttribute('name') === 'viewport' && m.getAttribute('content') !== 'width=1360') m.setAttribute('content', 'width=1360'); }
          var css = 'html.tv{font-size:16px!important}html.tv .shell{padding-top:0!important}';
          function style(){ if (document.getElementById('tatoapp-css') || !document.head) return; var s = document.createElement('style'); s.id = 'tatoapp-css'; s.textContent = css; document.head.appendChild(s); }
          var mo = new MutationObserver(function(ms){ for (var i = 0; i < ms.length; i++) for (var j = 0; j < ms[i].addedNodes.length; j++) { var n = ms[i].addedNodes[j]; if (n.tagName === 'META') vp(n); if (n.tagName === 'HEAD' || n.tagName === 'BODY') style(); } });
          mo.observe(document, { childList: true, subtree: true });
          document.addEventListener('DOMContentLoaded', function(){ var m = document.querySelector('meta[name="viewport"]'); vp(m); style(); setTimeout(function(){ mo.disconnect(); }, 3000); });
        })();
    """.trimIndent()

    /**
     * Navegación con el mando hecha por la app (funciona igual con cualquier versión publicada en Vercel):
     *  · flechas: va al elemento más cercano en esa dirección; arriba/abajo prefiere la MISMA columna (así se llega a
     *    «Actualizar en vivo» y al selector de deporte; antes se saltaban);
     *  · menú de deportes: de uno en uno (la página movía uno y su navegación otro → saltaba de 2 en 2);
     *  · en el buscador, izquierda/derecha se quedan en el texto.
     */
    private val NAV_JS = """
        (function(){
          if (window.__tatoNav) return; window.__tatoNav = 1;
          // El WebView de la TV mueve el foco SOLO al primer botón («FÚTBOL») cuando aparece o se va el video (al abrir y al cerrar el
          // reproductor). Un cambio de foco que no pidió la página (focus()), ni una flecha que nadie atendió, ni un clic, se deshace.
          var good = null, inScript = 0, navAt = 0, ptrAt = 0, of = HTMLElement.prototype.focus;
          HTMLElement.prototype.focus = function(){ inScript++; try { return of.apply(this, arguments); } finally { inScript--; } };
          ['mousedown', 'pointerdown', 'touchstart'].forEach(function(n){ document.addEventListener(n, function(){ ptrAt = Date.now(); }, true); });
          window.addEventListener('keydown', function(e){ var k = e.keyCode; if (!e.defaultPrevented && (k === 9 || (k >= 37 && k <= 40))) navAt = Date.now(); });
          document.addEventListener('focusin', function(e){
            var t = e.target, now = Date.now();
            if (!inScript && now - navAt > 400 && now - ptrAt > 600 && good && good !== t && document.contains(good) && good.getClientRects().length) {
              var g = good; setTimeout(function(){ if (document.activeElement !== g && document.contains(g)) { inScript++; try { of.call(g); } finally { inScript--; } } }, 0); return;
            }
            good = t;
          }, true);
          function vis(el){ var r = el.getBoundingClientRect(); return r.width > 0 && r.height > 0 && !el.disabled && !el.hidden; }
          function scope(){
            var ids = ['gate', 'legal', 'player'], i, m;
            for (i = 0; i < ids.length; i++) { m = document.getElementById(ids[i]); if (m && !m.hidden) return m; }
            m = document.getElementById('sport-menu'); if (m && !m.hidden) return m;
            return document;
          }
          function items(sc){ var q = sc.querySelectorAll('button, a[href], input, select, [tabindex="0"], li[role="option"]'), o = [], i; for (i = 0; i < q.length; i++) if (vis(q[i]) && q[i].tabIndex >= 0) o.push(q[i]); return o; }
          function show(el){ try { el.scrollIntoView({ block: 'nearest', inline: 'nearest' }); } catch (e) {} }
          function move(dir){
            var sc = scope(), cur = document.activeElement, all = items(sc), i;
            if (!cur || cur === document.body || !sc.contains(cur)) { var on = sc.querySelector('.mode.on') || all[0]; if (on) { on.focus(); show(on); return true; } return false; }
            var a = cur.getBoundingClientRect(), ax = a.left + a.width / 2, ay = a.top + a.height / 2, best = null, bd = 1e12;
            for (i = 0; i < all.length; i++) {
              var el = all[i]; if (el === cur) continue;
              var r = el.getBoundingClientRect(), dx = r.left + r.width / 2 - ax, dy = r.top + r.height / 2 - ay, d;
              var oh = Math.min(a.right, r.right) - Math.max(a.left, r.left) > 4, ov = Math.min(a.bottom, r.bottom) - Math.max(a.top, r.top) > 4;
              if (dir === 'up') { if (dy >= -2) continue; d = oh ? (a.top - r.bottom) : 1e6 + Math.abs(dy) + Math.abs(dx) * 2.5; }
              else if (dir === 'down') { if (dy <= 2) continue; d = oh ? (r.top - a.bottom) : 1e6 + Math.abs(dy) + Math.abs(dx) * 2.5; }
              else if (dir === 'left') { if (dx >= -2 || !ov) continue; d = Math.abs(dx) + Math.abs(dy) * 2.5; }
              else { if (dx <= 2 || !ov) continue; d = Math.abs(dx) + Math.abs(dy) * 2.5; }
              if (d < bd) { bd = d; best = el; }
            }
            if (best) { if (best.tagName === 'INPUT') { best.setAttribute('readonly', ''); best.__tvRo = 1; } best.focus(); show(best); return true; }
            return false;
          }
          // buscador: al llegar con las flechas NO se abre el teclado de la TV; se abre al presionar OK
          document.addEventListener('keydown', function(e){ var t = e.target; if (t && t.__tvRo && (e.keyCode === 13 || e.keyCode === 23)) { t.removeAttribute('readonly'); t.__tvRo = 0; e.preventDefault(); t.blur(); setTimeout(function(){ t.focus(); try { t.click(); } catch (x) {} }, 30); } }, true);
          document.addEventListener('focusout', function(e){ var t = e.target; if (t && t.__tvRo) { t.removeAttribute('readonly'); t.__tvRo = 0; } }, true);
          window.addEventListener('keydown', function(e){
            var k = e.keyCode, dir = k === 37 ? 'left' : k === 39 ? 'right' : k === 38 ? 'up' : k === 40 ? 'down' : '';
            if (!dir || e.altKey || e.ctrlKey || e.metaKey) return;
            var t = document.activeElement, typing = t && (t.tagName === 'INPUT' || t.tagName === 'TEXTAREA' || t.isContentEditable);
            if (typing && (dir === 'left' || dir === 'right')) return;
            var menu = document.getElementById('sport-menu');
            if (menu && !menu.hidden && t && menu.contains(t) && (dir === 'up' || dir === 'down')) {
              var n = dir === 'down' ? t.nextElementSibling : t.previousElementSibling;
              if (n) { n.focus(); show(n); }
              e.preventDefault(); e.stopPropagation(); return;
            }
            if (move(dir)) { e.preventDefault(); e.stopPropagation(); }
          }, true);
        })();
    """.trimIndent()

    /** Quita de una página de futbolenvivo los scripts de anuncios: externos que no son del reproductor y los cargadores ocultos. */
    private fun cleanAds(h: String): String {
        val ok = Regex("""(cdn\.jsdelivr\.net|staticcdn-[\w-]+\.pages\.dev|futbolenvivo\.cfd)""")
        var out = Regex("""<script\b[^>]*\bsrc\s*=\s*["']([^"']+)["'][^>]*>\s*</script>""", RegexOption.IGNORE_CASE).replace(h) { m -> if (ok.containsMatchIn(m.groupValues[1])) m.value else "" }
        out = Regex("""<script\b[^>]*data-cfasync\s*=\s*["']false["'][^>]*>[\s\S]*?</script>""", RegexOption.IGNORE_CASE).replace(out) { m -> if (m.value.contains("src=") && ok.containsMatchIn(m.value)) m.value else "" }
        out = Regex("""<script\b[^>]*>[^<]*(_Hasync|histats)[\s\S]*?</script>""", RegexOption.IGNORE_CASE).replace(out, "")
        return out
    }

    /** En la página: avisa a la app cuándo hay video sonando (pantalla encendida solo entonces). */
    private val HOOKS = """
        (function(){ if (window.__tatoApp) return; window.__tatoApp = 1;
          function st(){ var v=document.querySelectorAll('video'), p=false, i; for(i=0;i<v.length;i++) if(!v[i].paused && !v[i].ended && v[i].readyState>2) p=true; try{ TatoApp.playing(p); }catch(e){} }
          ['playing','pause','ended','emptied','waiting'].forEach(function(t){ document.addEventListener(t, st, true); });
        })();
    """.trimIndent()

    /** Atrás en la página: TTV.back() (js/tv.js) y, en versiones publicadas sin él, lo mismo a mano (reproductor, aviso, menú). */
    private val BACK_JS = """
        (function(){try{
          if (window.TTV && TTV.back) return TTV.back()?1:0;
          var g=document.getElementById('gate'); if (g && !g.hidden) return 0;
          if (window.P && P.isOpen && P.isOpen()) { P.close(); return 1; }
          var l=document.getElementById('legal'); if (window.Legal && l && !l.hidden) { Legal.close(); return 1; }
          var m=document.getElementById('sport-menu'); if (m && !m.hidden) { m.hidden=true; return 1; }
          return 0;
        }catch(e){return 0}})()
    """.trimIndent()

    // ─────────────────────────── «servidor» dentro de la app ───────────────────────────

    /** Todo lo de https://appassets.androidplatform.net: archivos de la página, /api/hls (nativo) y /api/… (código de la página). */
    private fun local(r: WebResourceRequest): WebResourceResponse {
        val u = r.url; val path = u.path ?: "/"
        if (!r.method.equals("GET", true) && !r.method.equals("HEAD", true)) return text(405, "{}")
        return when {
            path == "/sw.js" -> text(404, "")                                   // sin Service Worker: la página ya está en el equipo
            path.startsWith("/api/hls") -> hls(u, r.requestHeaders)
            path.startsWith("/api/") -> api(path + (u.encodedQuery?.let { "?$it" } ?: ""))
            else -> asset(path)
        }
    }

    private fun text(code: Int, body: String, type: String = "application/json") = WebResourceResponse(type, "utf-8", code, reason(code),
        mapOf("Cache-Control" to "no-store", "Access-Control-Allow-Origin" to "*"), ByteArrayInputStream(body.toByteArray(Charsets.UTF_8)))
    private fun reason(code: Int) = when (code) { 200 -> "OK"; 206 -> "Partial Content"; 404 -> "Not Found"; else -> if (code < 400) "OK" else "Error" }
    /** WebResourceResponse no acepta 1xx/3xx. */
    private fun okCode(c: Int) = if (c in 200..299 || c in 400..599) c else 502

    private fun asset(path: String): WebResourceResponse {
        var p = path.trimStart('/')
        if (p.isEmpty() || p.endsWith("/")) p += "index.html"
        if (p.contains("..")) return text(403, "")
        return try {
            val ext = p.substringAfterLast('.', "").lowercase()
            val type = MIME[ext] ?: "application/octet-stream"
            val textual = type.startsWith("text/") || type.contains("javascript") || type.contains("json") || type.contains("svg")
            WebResourceResponse(type, if (textual) "utf-8" else null, 200, "OK", mapOf("Cache-Control" to "no-cache"), assets.open("site/$p"))
        } catch (_: Exception) { text(404, "", "text/plain") }
    }
    private val MIME = mapOf("html" to "text/html", "js" to "text/javascript", "css" to "text/css", "json" to "application/json",
        "webmanifest" to "application/manifest+json", "svg" to "image/svg+xml", "png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg",
        "webp" to "image/webp", "gif" to "image/gif", "ico" to "image/x-icon", "txt" to "text/plain", "woff2" to "font/woff2", "xml" to "application/xml")

    /** /api/schedule|resolve|servers|news|channels: lo responde native/ttv-server.js en la página; aquí se espera (hilo de red del WebView). */
    private fun api(path: String): WebResourceResponse {
        val id = UUID.randomUUID().toString().replace("-", "")          // id imposible de adivinar: un iframe de terceros no puede falsear respuestas
        val s = Serve(); serves[id] = s
        fun ask(n: Int) {
            ui.post {
                web.evaluateJavascript("window.__ttvServe?__ttvServe('$id'," + JSONObject.quote(path) + "):0") { v ->
                    // la página aún carga su «servidor»: se reintenta cada 100 ms (máx. 15 s)
                    if (v != "1" && n < 150 && serves.containsKey(id)) ui.postDelayed({ ask(n + 1) }, 100)
                }
            }
        }
        ask(0)
        s.latch.await(40, TimeUnit.SECONDS)
        serves.remove(id)
        return WebResourceResponse(s.type.substringBefore(";").trim().ifEmpty { "application/json" }, "utf-8", okCode(s.status), reason(s.status),
            mapOf("Cache-Control" to "no-store", "Access-Control-Allow-Origin" to "*"), ByteArrayInputStream(s.body.toByteArray(Charsets.UTF_8)))
    }

    /** ¿URL pública http(s)? (como isSafeUrl de lib/core.js: nada de la red de la casa ni del propio equipo). */
    private fun safe(raw: String): Boolean {
        val u = try { Uri.parse(raw) } catch (_: Exception) { return false }
        if (u.scheme != "http" && u.scheme != "https") return false
        val h = (u.host ?: return false).lowercase()
        if (h == "localhost" || h.endsWith(".local") || h.endsWith(".internal") || h.startsWith("[") || h == HOST) return false
        val m = Regex("""^(\d{1,3})\.(\d{1,3})\.\d{1,3}\.\d{1,3}$""").find(h) ?: return true
        val a = m.groupValues[1].toInt(); val b = m.groupValues[2].toInt()
        return !(a == 0 || a == 10 || a == 127 || (a == 169 && b == 254) || (a == 172 && b in 16..31) || (a == 192 && b == 168) || a >= 224)
    }

    /** Abre una conexión siguiendo redirecciones (también de http a https, que HttpURLConnection no sigue sola). */
    private fun open(start: String, headers: Map<String, String>, timeout: Int, track: Int = 0): Pair<HttpURLConnection, String>? {
        var url = start
        for (hop in 0..8) {
            if (!safe(url)) return null
            val c = URL(url).openConnection() as HttpURLConnection
            if (track != 0) conns[track] = c
            c.instanceFollowRedirects = false; c.connectTimeout = 10000; c.readTimeout = timeout; c.useCaches = false
            for ((k, v) in headers) if (k != "host" && k != "content-length" && k != "accept-encoding" && k != "connection") c.setRequestProperty(k, v)
            if (headers.keys.none { it.equals("user-agent", true) }) c.setRequestProperty("User-Agent", UA_SRV)
            val code = c.responseCode
            if (code in 300..399) {
                val loc = c.getHeaderField("Location") ?: return Pair(c, url)
                url = URL(URL(url), loc).toString(); c.disconnect(); continue
            }
            return Pair(c, url)
        }
        return null
    }
    private fun readCapped(i: InputStream?, max: Int): ByteArray {
        if (i == null) return ByteArray(0)
        i.use { s -> val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(32 * 1024); var n: Int
            while (s.read(buf).also { n = it } > 0) { out.write(buf, 0, n); if (out.size() >= max) break }
            return out.toByteArray() }
    }

    /** Descarga pedida por el «servidor» de la página; el resultado vuelve con window.__ttvNetDone. */
    private fun netFetch(id: Int, q: JSONObject) {
        var status = 0; var finalUrl = q.optString("url"); var bytes = ByteArray(0); val outH = JSONObject()
        try {
            val hj = q.optJSONObject("headers"); val hm = HashMap<String, String>()
            hj?.keys()?.forEach { k -> hm[k.lowercase()] = hj.optString(k) }
            val r = open(finalUrl, hm, q.optInt("timeout", 20000).coerceIn(3000, 60000), id)
            if (r != null) {
                val (c, u) = r
                status = c.responseCode; finalUrl = u
                for ((k, v) in c.headerFields) if (k != null) outH.put(k.lowercase(), v.joinToString(", "))
                bytes = readCapped(if (status >= 400) c.errorStream else c.inputStream, 6 * 1024 * 1024)
                c.disconnect()
            }
        } catch (_: Exception) { status = 0 } finally { conns.remove(id) }
        val js = "window.__ttvNetDone&&__ttvNetDone($id,$status," + JSONObject.quote(finalUrl) + "," + JSONObject.quote(outH.toString()) + ",'" + Base64.encodeToString(bytes, Base64.NO_WRAP) + "')"
        ui.post { try { web.evaluateJavascript(js, null) } catch (_: Exception) { } }
    }

    /** Proxy de video (igual que api/hls.js): listas .m3u8 reescritas para que sus partes pasen por aquí y segmentos con el Referer del origen. */
    private fun hls(u: Uri, reqH: Map<String, String>?): WebResourceResponse {
        val target = u.getQueryParameter("u") ?: ""; val ref = u.getQueryParameter("r") ?: ""
        if (!safe(target)) return text(400, "{\"error\":\"url inválida\"}")
        val h = HashMap<String, String>(); h["user-agent"] = UA_SRV; h["accept"] = "*/*"
        if (ref.isNotEmpty() && safe(ref)) { h["referer"] = ref; try { val o = Uri.parse(ref); h["origin"] = "${o.scheme}://${o.host}${if (o.port > 0) ":" + o.port else ""}" } catch (_: Exception) { } }
        reqH?.entries?.firstOrNull { it.key.equals("range", true) }?.let { h["range"] = it.value }
        return try {
            val (c, finalUrl) = open(target, h, 20000) ?: return text(400, "{}")
            val code = c.responseCode
            if (code != 200 && code != 206) { c.disconnect(); return text(if (code == 404) 404 else 502, "{\"error\":\"origen $code\"}") }
            val ct = (c.contentType ?: "").lowercase()
            val isList = ct.contains("mpegurl") || Regex("""\.m3u8?(\?|$)""", RegexOption.IGNORE_CASE).containsMatchIn(target)
            if (isList) {
                val body = String(readCapped(c.inputStream, 4 * 1024 * 1024), Charsets.UTF_8); c.disconnect()
                if (body.trimStart().startsWith("#EXTM3U")) return text(200, rewrite(body, finalUrl, ref), "application/vnd.apple.mpegurl")
                return text(200, body, ct.substringBefore(";").ifEmpty { "text/plain" })
            }
            val out = HashMap<String, String>(); out["Access-Control-Allow-Origin"] = "*"; out["Cache-Control"] = "no-store"
            c.getHeaderField("Content-Length")?.let { out["Content-Length"] = it }
            c.getHeaderField("Content-Range")?.let { out["Content-Range"] = it }
            WebResourceResponse(ct.substringBefore(";").ifEmpty { "video/mp2t" }, null, code, reason(code), out, c.inputStream)
        } catch (_: Exception) { text(502, "{\"error\":\"origen no responde\"}") }
    }
    private fun wrap(abs: String, ref: String): String {
        fun enc(x: String) = URLEncoder.encode(x, "UTF-8").replace("+", "%20")
        return "/api/hls?u=" + enc(abs) + (if (ref.isNotEmpty()) "&r=" + enc(ref) else "")
    }
    private fun rewrite(text: String, base: String, ref: String): String {
        val b = URL(base); val uri = Regex("""URI="([^"]+)"""")
        return text.split(Regex("""\r?\n""")).joinToString("\n") { line ->
            val t = line.trim()
            when {
                t.isEmpty() -> line
                t.startsWith("#") -> uri.replace(t) { m -> try { "URI=\"" + wrap(URL(b, m.groupValues[1]).toString(), ref) + "\"" } catch (_: Exception) { m.value } }
                else -> try { wrap(URL(b, t).toString(), ref) } catch (_: Exception) { line }
            }
        }
    }

    /** Puente del «servidor» (solo lo usa native/ttv-server.js). */
    inner class Net {
        @JavascriptInterface fun fetch(json: String) {
            val q = try { JSONObject(json) } catch (_: Exception) { return }
            val id = q.optInt("id"); if (id <= 0) return
            try { io.execute { netFetch(id, q) } } catch (_: Exception) { }
        }
        @JavascriptInterface fun cancel(id: Int) { conns.remove(id)?.let { c -> io.execute { try { c.disconnect() } catch (_: Exception) { } } } }
        @JavascriptInterface fun done(id: String, status: Int, type: String, body: String) {
            val s = serves[id] ?: return
            s.status = status; s.type = type; s.body = body; s.latch.countDown()
        }
    }

    inner class Bridge {
        @JavascriptInterface fun playing(on: Boolean) = ui.post {
            if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        @JavascriptInterface fun retry() = ui.post { reload() }
    }

    private fun reload() { web.loadUrl(HOME) }

    private fun leaveFull() {
        val v = fullView ?: return
        root.removeView(v); fullView = null
        web.visibility = View.VISIBLE
        fullCb?.onCustomViewHidden(); fullCb = null
        if (!TV) requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        web.requestFocus(); immersive(); root.requestApplyInsets()
    }

    @Suppress("DEPRECATION")
    private fun immersive() {
        if (!TV && fullView == null) { window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE; return }   // teléfono: barras visibles salvo en pantalla completa
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.action != KeyEvent.ACTION_DOWN) {
            return if (e.keyCode == KeyEvent.KEYCODE_BACK) true else super.dispatchKeyEvent(e)
        }
        when (e.keyCode) {
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> { onBack(); return true }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                val op = when (e.keyCode) { KeyEvent.KEYCODE_MEDIA_PLAY -> "play"; KeyEvent.KEYCODE_MEDIA_PAUSE -> "pause"; else -> "toggle" }
                web.evaluateJavascript("(function(){var v=document.querySelector('#player video')||document.querySelector('video');if(!v)return;var o='$op';if(o==='play'||(o==='toggle'&&v.paused))v.play();else v.pause();})()", null)
                return true
            }
        }
        // el WebView siempre recibe las flechas y OK (si el foco se perdió, se recupera)
        if (fullView == null && !web.hasFocus()) web.requestFocus()
        return super.dispatchKeyEvent(e)
    }

    private fun onBack() {
        if (fullView != null) { web.evaluateJavascript("try{document.exitFullscreen&&document.exitFullscreen()}catch(e){}", null); leaveFull(); return }
        // 1) la página cierra el reproductor / ventanas (js/tv.js → TTV.back) · 2) historial · 3) doble Atrás para salir
        web.evaluateJavascript(BACK_JS) { r ->
            if (r == "1") return@evaluateJavascript
            if (web.canGoBack()) web.goBack() else exitTwice()
        }
    }
    private fun exitTwice() {
        val now = System.currentTimeMillis()
        if (now - lastBack < 2000) { finish(); return }
        lastBack = now
        Toast.makeText(this, "Presiona Atrás otra vez para salir", Toast.LENGTH_SHORT).show()
    }

    override fun onWindowFocusChanged(has: Boolean) { super.onWindowFocusChanged(has); if (has) immersive() }
    /**
     * Al salir de la app (Home, apagar la TV, protector de pantalla, otra app): se DETIENE todo — reproductor cerrado, video y audio parados,
     * descargas del «servidor» canceladas y la página cambiada por una en blanco (así ningún iframe de terceros sigue bajando video).
     * Al volver: recarga completa (la agenda en vivo se pide de nuevo; nada viejo en memoria).
     */
    private var stopped = false
    private var clearOnLoad = false
    private fun unmuteTv() { try { val ui = getSystemService(android.app.UiModeManager::class.java); if (ui?.currentModeType != android.content.res.Configuration.UI_MODE_TYPE_TELEVISION) return; val am = getSystemService(android.media.AudioManager::class.java) ?: return; val s = android.media.AudioManager.STREAM_MUSIC; if (am.isStreamMute(s)) am.adjustStreamVolume(s, android.media.AudioManager.ADJUST_UNMUTE, 0); if (am.getStreamVolume(s) == 0) am.setStreamVolume(s, maxOf(1, am.getStreamMaxVolume(s) / 5), 0) } catch (_: Exception) {} }
    override fun onResume() { super.onResume(); unmuteTv(); web.onResume(); web.resumeTimers() }
    override fun onPause() { web.onPause(); super.onPause() }
    override fun onStart() {
        super.onStart()
        if (stopped) { stopped = false; clearOnLoad = true; web.resumeTimers(); web.onResume(); web.loadUrl(HOME) }
    }
    override fun onStop() {
        stopped = true
        if (fullView != null) leaveFull()
        try { web.evaluateJavascript("try{if(window.P&&P.isOpen&&P.isOpen())P.close(true)}catch(e){}try{document.querySelectorAll('video,audio').forEach(function(v){try{v.pause();v.removeAttribute('src');v.load()}catch(e){}})}catch(e){}", null) } catch (_: Exception) { }
        conns.values.forEach { c -> io.execute { try { c.disconnect() } catch (_: Exception) { } } }; conns.clear()
        serves.values.forEach { it.latch.countDown() }
        web.stopLoading(); web.loadUrl("about:blank")
        web.pauseTimers()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        super.onStop()
    }
    override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out) }      // no se guarda la página: al volver siempre recarga
    override fun onTrimMemory(level: Int) { super.onTrimMemory(level); if (level >= TRIM_MEMORY_RUNNING_LOW) web.freeMemory() }
    override fun onDestroy() {
        io.shutdownNow(); serves.values.forEach { it.latch.countDown() }
        root.removeAllViews(); web.destroy()
        super.onDestroy()
    }

    @Suppress("unused") private fun open(u: String) = startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u)))
}

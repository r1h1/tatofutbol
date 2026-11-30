package com.tatotv.tv

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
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
import android.webkit.WebResourceError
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
 * TatoTV para Android TV: abre https://tatotv.vercel.app en el WebView del sistema, como cualquier navegador o PWA.
 * La TV no levanta ningún servidor: todo lo resuelve Vercel. Lo nativo solo agrega lo que una página no puede hacer en TV:
 *  · botón Atrás del mando → cierra el reproductor/ventanas de la página (TTV.back) y, si no hay nada abierto, sale con doble Atrás;
 *  · Play/Pausa del mando → el video; pantalla completa real (onShowCustomView); pantalla encendida solo mientras hay video;
 *  · sin internet → pantalla propia que se reintenta sola al volver la red.
 * El modo TV de la página (letra grande, foco visible, flechas) se activa por el User-Agent («Android TV»). El puntero de un
 * mouse o «air mouse» funciona directo en el WebView.
 */
class MainActivity : Activity() {
    companion object {
        val HOME: String = BuildConfig.HOME
        val HOST: String = Uri.parse(BuildConfig.HOME).host ?: "tatotv.vercel.app"
    }

    private lateinit var root: FrameLayout
    private lateinit var web: WebView
    private var fullView: View? = null
    private var fullCb: WebChromeClient.CustomViewCallback? = null
    private var lastBack = 0L
    private var offline = false
    private val ui = Handler(Looper.getMainLooper())
    private var net: ConnectivityManager.NetworkCallback? = null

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
            userAgentString = "$userAgentString Android TV TatoTVApp/1.0"   // activa el modo TV de la página (js/boot.js)
        }
        web.addJavascriptInterface(Bridge(), "TatoApp")
        // Diseño de escritorio SIEMPRE (también con versiones ya publicadas en Vercel que no conocen la app): se corre antes que la página
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            val o = Uri.parse(HOME); val origin = "${o.scheme}://${o.host}${if (o.port > 0) ":" + o.port else ""}"
            try { WebViewCompat.addDocumentStartJavaScript(web, DESKTOP_JS, setOf(origin)); WebViewCompat.addDocumentStartJavaScript(web, NAV_JS, setOf(origin)) } catch (_: Exception) { }
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                val u = r.url
                if (!r.isForMainFrame) return false
                if ((u.scheme == "https" || (BuildConfig.DEBUG && u.scheme == "http")) && (u.host == HOST || u.host?.endsWith(".$HOST") == true)) return false
                if (u.scheme == "file") return false
                // enlaces de afuera (GitHub, créditos…): al navegador de la TV si hay; si no, se ignoran
                try { startActivity(Intent(Intent.ACTION_VIEW, u)) } catch (_: ActivityNotFoundException) {
                    Toast.makeText(this@MainActivity, "Esta TV no tiene navegador para abrir el enlace", Toast.LENGTH_SHORT).show()
                }
                return true
            }
            override fun onPageFinished(v: WebView, url: String) {
                if (url.startsWith("http")) { offline = false; v.evaluateJavascript(HOOKS, null) }
                v.requestFocus()
            }
            /** futbolenvivo: su reproductor interno solo responde con el Referer de su página externa. La app lo pide así
             *  (desde la IP de la casa, que sí recibe el video); con cualquier versión publicada en Vercel. */
            override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? {
                val u = r.url; val host = u.host ?: return null
                if (!r.method.equals("GET", true) || !host.endsWith("futbolenvivo.cfd")) return null
                val path = u.path ?: ""
                val ref = when {
                    host.startsWith("vivo.") && path.startsWith("/vivo/stream/") -> "https://frted.futbolenvivo.cfd/eventos/" + (u.lastPathSegment ?: "")
                    host.startsWith("frted.") && path.startsWith("/eventos/") -> ""   // la externa: sin Referer (con el de TatoTV da 400)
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
            override fun onReceivedError(v: WebView, r: WebResourceRequest, e: WebResourceError) {
                if (r.isForMainFrame) showOffline()
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(view: View, cb: CustomViewCallback) {
                if (fullView != null) { cb.onCustomViewHidden(); return }
                fullView = view; fullCb = cb
                root.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                web.visibility = View.GONE
                view.isFocusable = true; view.requestFocus()
                immersive()
            }
            override fun onHideCustomView() { leaveFull() }
            override fun getDefaultVideoPoster() = android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888)
        }
        root.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)
        immersive()
        if (state != null) web.restoreState(state) else web.loadUrl(HOME)
        web.requestFocus()
        watchNetwork()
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

    inner class Bridge {
        @JavascriptInterface fun playing(on: Boolean) = ui.post {
            if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        @JavascriptInterface fun retry() = ui.post { reload() }
    }

    private fun reload() { offline = false; web.loadUrl(HOME) }
    private fun showOffline() {
        offline = true
        web.loadUrl("file:///android_asset/offline.html")
    }
    private fun watchNetwork() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) { ui.postDelayed({ if (offline) reload() }, 1500) }
        }
        try { cm.registerDefaultNetworkCallback(cb); net = cb } catch (_: Exception) { }
    }

    private fun leaveFull() {
        val v = fullView ?: return
        root.removeView(v); fullView = null
        web.visibility = View.VISIBLE
        fullCb?.onCustomViewHidden(); fullCb = null
        web.requestFocus(); immersive()
    }

    @Suppress("DEPRECATION")
    private fun immersive() {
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
        if (offline) { exitTwice(); return }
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
    override fun onResume() { super.onResume(); web.onResume(); web.resumeTimers() }
    override fun onPause() { web.onPause(); super.onPause() }
    override fun onStop() { web.pauseTimers(); window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); super.onStop() }
    override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out); web.saveState(out) }
    override fun onTrimMemory(level: Int) { super.onTrimMemory(level); if (level >= TRIM_MEMORY_RUNNING_LOW) web.freeMemory() }
    override fun onDestroy() {
        net?.let { try { (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(it) } catch (_: Exception) { } }
        root.removeAllViews(); web.destroy()
        super.onDestroy()
    }

    @Suppress("unused") private fun open(u: String) = startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u)))
}

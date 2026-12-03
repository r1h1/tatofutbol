// EnderTV · pantalla de la app: WKWebView con la página incluida (http://127.0.0.1:<puerto>/) y el puente del «servidor»:
//  · «ttvnet»: native/ttv-server.js pide una descarga → URLSession (sin CORS, con Referer/User-Agent) → window.__ttvNetDone(…)
//  · «ttvdone»: la página terminó una petición /api/… que le pasó LocalServer (window.__ttvServe)
//  · «ttvapp»: hay video sonando → pantalla encendida
import UIKit
import WebKit

final class WebViewController: UIViewController, WKScriptMessageHandler, WKNavigationDelegate, WKUIDelegate {
    private var web: WKWebView!
    private var stopped = false
    private var waiting: [String: (Int, String, String) -> Void] = [:]      // id → respuesta para LocalServer (solo en el hilo principal)

    override var prefersStatusBarHidden: Bool { false }
    override var preferredStatusBarStyle: UIStatusBarStyle { .lightContent }
    override var prefersHomeIndicatorAutoHidden: Bool { true }

    override func loadView() {
        let cfg = WKWebViewConfiguration()
        cfg.allowsInlineMediaPlayback = true
        cfg.mediaTypesRequiringUserActionForPlayback = []
        cfg.allowsPictureInPictureMediaPlayback = true
        cfg.preferences.javaScriptCanOpenWindowsAutomatically = false         // sin ventanas emergentes de reproductores de terceros
        let uc = WKUserContentController()
        let proxy = WeakHandler(self)
        uc.add(proxy, name: "ttvnet"); uc.add(proxy, name: "ttvdone"); uc.add(proxy, name: "ttvapp")
        uc.addUserScript(WKUserScript(source: WebViewController.hooks, injectionTime: .atDocumentEnd, forMainFrameOnly: true))
        #if DEBUG
        // SOLO pruebas en el simulador (sin toques): `simctl launch … -ttvTestLegal` acepta el aviso legal
        if ProcessInfo.processInfo.arguments.contains("-ttvTestLegal") {
            uc.addUserScript(WKUserScript(source: "try{localStorage.setItem('ttv:legal',JSON.stringify({v:'2026-11',t:1}))}catch(e){}", injectionTime: .atDocumentStart, forMainFrameOnly: true))
        }
        if ProcessInfo.processInfo.arguments.contains("-ttvTestPlay") {          // abre el partido en vivo con más señales
            uc.addUserScript(WKUserScript(source: "setTimeout(function(){var b=null,m=-1;document.querySelectorAll('[data-id]').forEach(function(e){var x=/EN VIVO/i.test(e.textContent)&&/(\\d+) señal/.exec(e.textContent);if(x&&+x[1]>m){m=+x[1];b=e}});if(b)b.click()},9000)", injectionTime: .atDocumentEnd, forMainFrameOnly: true))
        }
        #endif
        cfg.userContentController = uc
        cfg.applicationNameForUserAgent = "Mobile/15E148 TatoTVMobile/2.0"          // diseño de celular/tableta de la página
        web = WKWebView(frame: .zero, configuration: cfg)
        web.isOpaque = false
        web.backgroundColor = .black
        web.scrollView.backgroundColor = .black
        web.scrollView.contentInsetAdjustmentBehavior = .never                 // la página ya respeta la isla dinámica (viewport-fit=cover)
        web.navigationDelegate = self
        web.uiDelegate = self
        web.allowsBackForwardNavigationGestures = false
        if #available(iOS 16.4, *) { web.isInspectable = true }
        view = web
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        LocalServer.shared.serveApi = { [weak self] path, reply in
            DispatchQueue.main.async { self?.serve(path, reply) }
        }
        web.load(URLRequest(url: LocalServer.shared.baseURL.appendingPathComponent("index.html")))
        // Al salir de la app se DETIENE todo (reproductor, video, audio y la página); al volver, recarga completa con la agenda en vivo nueva.
        NotificationCenter.default.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: .main) { [weak self] _ in
            guard let self = self else { return }
            self.web.evaluateJavaScript("try{if(window.P&&P.isOpen&&P.isOpen())P.close(true)}catch(e){}try{document.querySelectorAll('video,audio').forEach(function(v){try{v.pause();v.removeAttribute('src');v.load()}catch(e){}})}catch(e){}", completionHandler: nil)
            for (_, r) in self.waiting { r(503, "application/json", "{}") }; self.waiting.removeAll()
            self.web.stopLoading(); self.web.loadHTMLString("<html style='background:#000'></html>", baseURL: nil)
            self.stopped = true
            UIApplication.shared.isIdleTimerDisabled = false
        }
        NotificationCenter.default.addObserver(forName: UIApplication.willEnterForegroundNotification, object: nil, queue: .main) { [weak self] _ in
            guard let self = self else { return }
            if !LocalServer.shared.isAlive { LocalServer.shared.restart() }
            if self.stopped { self.stopped = false; self.web.load(URLRequest(url: LocalServer.shared.baseURL.appendingPathComponent("index.html"))) }
        }
    }

    /// Pasa /api/… a la página; si su «servidor» aún carga, se reintenta cada 100 ms (máx. 15 s). Espera la respuesta máx. 40 s.
    private func serve(_ path: String, _ reply: @escaping (Int, String, String) -> Void, tries: Int = 0) {
        let id = UUID().uuidString.replacingOccurrences(of: "-", with: "")
        waiting[id] = reply
        let js = "window.__ttvServe?__ttvServe('\(id)',\(WebViewController.quote(path))):0"
        web.evaluateJavaScript(js) { [weak self] v, _ in
            guard let self = self else { return }
            if (v as? Int) != 1 && (v as? NSNumber)?.intValue != 1 {
                self.waiting[id] = nil
                if tries < 150 { DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) { self.serve(path, reply, tries: tries + 1) } }
                else { reply(503, "application/json", "{\"error\":\"la página no respondió\"}") }
                return
            }
            DispatchQueue.main.asyncAfter(deadline: .now() + 40) { [weak self] in
                if let r = self?.waiting.removeValue(forKey: id) { r(504, "application/json", "{\"error\":\"sin respuesta\"}") }
            }
        }
    }

    func userContentController(_ uc: WKUserContentController, didReceive m: WKScriptMessage) {
        guard m.frameInfo.isMainFrame else { return }                         // solo la página de EnderTV (nunca iframes de terceros)
        switch m.name {
        case "ttvdone":
            guard let d = m.body as? [String: Any], let id = d["id"] as? String, let r = waiting.removeValue(forKey: id) else { return }
            r((d["status"] as? NSNumber)?.intValue ?? 500, d["type"] as? String ?? "application/json", d["body"] as? String ?? "")
        case "ttvnet":
            guard let d = m.body as? [String: Any], let id = (d["id"] as? NSNumber)?.intValue, let raw = d["url"] as? String else { return }
            netFetch(id: id, raw: raw, headers: d["headers"] as? [String: String] ?? [:], timeout: (d["timeout"] as? NSNumber)?.doubleValue ?? 20000)
        case "ttvapp":
            UIApplication.shared.isIdleTimerDisabled = (m.body as? Bool) ?? false
        default: break
        }
    }

    /// Descarga pedida por el «servidor» de la página (agendas, ESPN, páginas de reproductores).
    private func netFetch(id: Int, raw: String, headers: [String: String], timeout: Double) {
        func finish(_ status: Int, _ url: String, _ h: [String: String], _ body: Data) {
            let hj = (try? JSONSerialization.data(withJSONObject: h)).flatMap { String(data: $0, encoding: .utf8) } ?? "{}"
            let js = "window.__ttvNetDone&&__ttvNetDone(\(id),\(status),\(WebViewController.quote(url)),\(WebViewController.quote(hj)),'\(body.base64EncodedString())')"
            DispatchQueue.main.async { self.web.evaluateJavaScript(js, completionHandler: nil) }
        }
        guard LocalServer.safe(raw), let url = URL(string: raw) else { finish(0, raw, [:], Data()); return }
        var r = URLRequest(url: url, timeoutInterval: max(3, min(60, timeout / 1000)))
        for (k, v) in headers where !["host", "content-length", "accept-encoding", "connection"].contains(k.lowercased()) { r.setValue(v, forHTTPHeaderField: k) }
        if r.value(forHTTPHeaderField: "User-Agent") == nil { r.setValue(LocalServer.uaServer, forHTTPHeaderField: "User-Agent") }
        LocalServer.shared.session.dataTask(with: r) { data, resp, err in
            guard err == nil, let h = resp as? HTTPURLResponse else { finish(0, raw, [:], Data()); return }
            var out: [String: String] = [:]
            for (k, v) in h.allHeaderFields { out[String(describing: k).lowercased()] = String(describing: v) }
            let body = data ?? Data()
            finish(h.statusCode, h.url?.absoluteString ?? raw, out, body.count > 6 * 1024 * 1024 ? body.prefix(6 * 1024 * 1024) : body)
        }.resume()
    }

    static func quote(_ s: String) -> String {
        let d = (try? JSONSerialization.data(withJSONObject: [s])) ?? Data("[\"\"]".utf8)
        let a = String(data: d, encoding: .utf8) ?? "[\"\"]"
        return String(a.dropFirst().dropLast())
    }

    /// Avisa a la app cuándo hay video sonando (pantalla encendida solo entonces).
    static let hooks = """
    (function(){ if (window.__tatoApp) return; window.__tatoApp = 1;
      function st(){ var v=document.querySelectorAll('video'), p=false, i; for(i=0;i<v.length;i++) if(!v[i].paused && !v[i].ended && v[i].readyState>2) p=true; try{ webkit.messageHandlers.ttvapp.postMessage(p); }catch(e){} }
      ['playing','pause','ended','emptied','waiting'].forEach(function(t){ document.addEventListener(t, st, true); });
    })();
    """

    // enlaces de afuera (créditos, GitHub) → Safari; la página y los reproductores siguen dentro
    func webView(_ w: WKWebView, decidePolicyFor a: WKNavigationAction, decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        let u = a.request.url
        if a.targetFrame?.isMainFrame == true, let u = u, u.host != "127.0.0.1", u.scheme == "http" || u.scheme == "https" {
            UIApplication.shared.open(u); decisionHandler(.cancel); return
        }
        decisionHandler(.allow)
    }
    // ventanas emergentes (anuncios): nunca
    func webView(_ w: WKWebView, createWebViewWith c: WKWebViewConfiguration, for a: WKNavigationAction, windowFeatures f: WKWindowFeatures) -> WKWebView? { nil }
    // si iOS cierra el proceso de la página (memoria), se vuelve a abrir
    func webViewWebContentProcessDidTerminate(_ w: WKWebView) { w.reload() }
}

/// Evita el ciclo de memoria WKUserContentController → handler.
private final class WeakHandler: NSObject, WKScriptMessageHandler {
    weak var target: WKScriptMessageHandler?
    init(_ t: WKScriptMessageHandler) { target = t }
    func userContentController(_ uc: WKUserContentController, didReceive m: WKScriptMessage) { target?.userContentController(uc, didReceive: m) }
}

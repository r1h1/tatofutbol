// EnderTV · servidor local de la app (solo 127.0.0.1: nadie más de la red puede conectarse).
//  · Archivos de la página incluida en la app (carpeta Web).
//  · /api/schedule|resolve|servers|news|channels → los responde el código de api/…js que corre en la página (native/ttv-server.js):
//    se le pasa la petición con window.__ttvServe(id, ruta) y la respuesta llega por el mensaje «ttvdone» (ver WebViewController).
//  · /api/hls → proxy de video nativo (como api/hls.js): listas .m3u8 reescritas y segmentos con el Referer que pide el origen.
// Puerto fijo: la página guarda sus datos (aviso legal, deporte elegido) por origen.
import Foundation
import Network

final class LocalServer {
    static let shared = LocalServer()
    static let preferredPort: UInt16 = 51935
    private var listener: NWListener?
    private let queue = DispatchQueue(label: "tatotv.http", attributes: .concurrent)
    private let root: URL = Bundle.main.url(forResource: "Web", withExtension: nil)!
    private(set) var port: UInt16 = 0
    /// Lo pone WebViewController: ejecuta /api/… en la página y devuelve (estado, tipo, cuerpo).
    var serveApi: ((String, @escaping (Int, String, String) -> Void) -> Void)?

    static let uaServer = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36"
    lazy var session: URLSession = {
        let c = URLSessionConfiguration.default
        c.requestCachePolicy = .reloadIgnoringLocalCacheData
        c.urlCache = nil
        c.httpCookieStorage = nil
        c.timeoutIntervalForRequest = 20
        c.httpMaximumConnectionsPerHost = 8
        return URLSession(configuration: c)
    }()

    var baseURL: URL { URL(string: "http://127.0.0.1:\(port)/")! }

    @discardableResult
    func start() -> Bool {
        if isAlive { return true }
        for p in LocalServer.preferredPort..<(LocalServer.preferredPort + 5) where listen(p) { port = p; return true }
        return false
    }

    /// Al volver de segundo plano iOS puede dejar el socket muerto: se reabre en el MISMO puerto (si cambiara, la página perdería sus datos).
    func restart() {
        guard port != 0 else { start(); return }
        listener?.cancel(); listener = nil
        for i in 0..<12 { if listen(port) { return }; Thread.sleep(forTimeInterval: i < 4 ? 0.1 : 0.3) }
    }

    var isAlive: Bool { if let l = listener, case .ready = l.state { return true }; return false }

    private func listen(_ p: UInt16) -> Bool {
        let params = NWParameters.tcp
        params.requiredInterfaceType = .loopback
        params.allowLocalEndpointReuse = true
        guard let port = NWEndpoint.Port(rawValue: p), let l = try? NWListener(using: params, on: port) else { return false }
        let sem = DispatchSemaphore(value: 0)
        var ok = false
        l.stateUpdateHandler = { s in
            switch s { case .ready: ok = true; sem.signal(); case .failed, .cancelled: sem.signal(); default: break }
        }
        l.newConnectionHandler = { [weak self] c in self?.accept(c) }
        l.start(queue: queue)
        _ = sem.wait(timeout: .now() + 3)
        if ok { listener = l; l.stateUpdateHandler = { [weak self] s in switch s { case .failed, .cancelled, .waiting: if self?.listener === l { self?.listener = nil }; default: break } } } else { l.cancel() }
        return ok
    }

    private func accept(_ c: NWConnection) {
        c.start(queue: DispatchQueue(label: "tatotv.conn"))       // una cola por conexión: sus mensajes llegan en orden
        receive(c, Data())
    }

    private func receive(_ c: NWConnection, _ buf: Data) {
        c.receive(minimumIncompleteLength: 1, maximumLength: 64 * 1024) { [weak self] data, _, done, err in
            guard let self = self else { return }
            if err != nil || (data == nil && done) { c.cancel(); return }
            var b = buf; if let d = data { b.append(d) }
            guard let end = b.range(of: Data("\r\n\r\n".utf8)) else { if b.count > 64 * 1024 { c.cancel() } else { self.receive(c, b) }; return }
            let head = String(data: b.subdata(in: 0..<end.lowerBound), encoding: .utf8) ?? ""
            let lines = head.components(separatedBy: "\r\n")
            let first = lines.first?.split(separator: " ").map(String.init) ?? []
            var hdr: [String: String] = [:]
            for l in lines.dropFirst() { if let i = l.firstIndex(of: ":") { hdr[l[..<i].lowercased()] = l[l.index(after: i)...].trimmingCharacters(in: .whitespaces) } }
            let rest = b.count > end.upperBound ? b.subdata(in: end.upperBound..<b.count) : Data()
            self.respond(c, method: first.first ?? "", target: first.count > 1 ? first[1] : "/", headers: hdr) { self.receive(c, rest) }
        }
    }

    private func send(_ c: NWConnection, _ status: Int, _ type: String, _ body: Data, extra: [String: String] = [:], head: Bool = false, next: @escaping () -> Void) {
        var h = "HTTP/1.1 \(status) \(status < 400 ? "OK" : "Error")\r\nContent-Type: \(type)\r\nContent-Length: \(body.count)\r\n"
        h += "Cache-Control: no-store\r\nAccess-Control-Allow-Origin: *\r\nX-Content-Type-Options: nosniff\r\nConnection: keep-alive\r\n"
        for (k, v) in extra { h += "\(k): \(v)\r\n" }
        h += "\r\n"
        var out = Data(h.utf8); if !head { out.append(body) }
        c.send(content: out, completion: .contentProcessed { e in if e != nil { c.cancel() } else { next() } })
    }

    private func respond(_ c: NWConnection, method: String, target: String, headers: [String: String], next: @escaping () -> Void) {
        let parts = target.split(separator: "?", maxSplits: 1).map(String.init)
        var path = parts.first ?? "/"
        path = path.removingPercentEncoding ?? path
        let query = parts.count > 1 ? parts[1] : ""
        if method != "GET" && method != "HEAD" { send(c, 405, "text/plain", Data(), next: next); return }
        if path == "/sw.js" { send(c, 404, "text/plain", Data(), next: next); return }   // sin Service Worker: la página ya está en el equipo
        if path.hasPrefix("/api/hls") { hls(c, query: query, headers: headers, next: next); return }
        if path.hasPrefix("/api/") {
            guard let serve = serveApi else { send(c, 503, "application/json", Data("{}".utf8), next: next); return }
            serve(path + (query.isEmpty ? "" : "?" + query)) { [weak self] status, type, body in
                self?.queue.async { self?.send(c, status, type, Data(body.utf8), next: next) }
            }
            return
        }
        if path == "/" { path = "/index.html" }
        let file = root.appendingPathComponent(String(path.dropFirst())).standardizedFileURL
        guard file.path.hasPrefix(root.standardizedFileURL.path) else { send(c, 403, "text/plain", Data(), next: next); return }
        if let d = try? Data(contentsOf: file) { send(c, 200, LocalServer.mime(file.pathExtension), d, extra: ["Cache-Control": "no-cache"], head: method == "HEAD", next: next) }
        else { send(c, 404, "text/plain", Data(), next: next) }
    }

    // ── video ─────────────────────────────────────────────────────────────────────────────────────────────────
    private func hls(_ c: NWConnection, query: String, headers: [String: String], next: @escaping () -> Void) {
        var q: [String: String] = [:]
        for kv in query.split(separator: "&") { let p = kv.split(separator: "=", maxSplits: 1).map(String.init); if p.count == 2 { q[p[0]] = p[1].replacingOccurrences(of: "+", with: " ").removingPercentEncoding ?? p[1] } }
        let target = q["u"] ?? "", ref = q["r"] ?? ""
        guard LocalServer.safe(target), let url = URL(string: target) else { send(c, 400, "application/json", Data("{\"error\":\"url inválida\"}".utf8), next: next); return }
        var r = URLRequest(url: url, timeoutInterval: 20)
        r.setValue(LocalServer.uaServer, forHTTPHeaderField: "User-Agent")
        r.setValue("*/*", forHTTPHeaderField: "Accept")
        if !ref.isEmpty, LocalServer.safe(ref), let ru = URL(string: ref), let sch = ru.scheme, let host = ru.host {
            r.setValue(ref, forHTTPHeaderField: "Referer")
            r.setValue("\(sch)://\(host)\(ru.port.map { ":\($0)" } ?? "")", forHTTPHeaderField: "Origin")
        }
        if let range = headers["range"] { r.setValue(range, forHTTPHeaderField: "Range") }
        session.dataTask(with: r) { [weak self] data, resp, err in
            guard let self = self else { return }
            guard err == nil, let h = resp as? HTTPURLResponse, let data = data else { self.send(c, 502, "application/json", Data("{\"error\":\"origen no responde\"}".utf8), next: next); return }
            if h.statusCode != 200 && h.statusCode != 206 { self.send(c, h.statusCode == 404 ? 404 : 502, "application/json", Data("{}".utf8), next: next); return }
            let ct = (h.value(forHTTPHeaderField: "Content-Type") ?? "").lowercased()
            let isList = ct.contains("mpegurl") || target.range(of: #"\.m3u8?(\?|$)"#, options: [.regularExpression, .caseInsensitive]) != nil
            if isList, let text = String(data: data, encoding: .utf8), text.trimmingCharacters(in: .whitespacesAndNewlines).hasPrefix("#EXTM3U") {
                let base = h.url ?? url
                self.send(c, 200, "application/vnd.apple.mpegurl", Data(LocalServer.rewrite(text, base: base, ref: ref).utf8), next: next)
                return
            }
            var extra: [String: String] = [:]
            if let cr = h.value(forHTTPHeaderField: "Content-Range") { extra["Content-Range"] = cr }
            self.send(c, h.statusCode, ct.isEmpty ? "video/mp2t" : ct, data, extra: extra, next: next)
        }.resume()
    }

    static func enc(_ s: String) -> String {
        var allowed = CharacterSet.alphanumerics; allowed.insert(charactersIn: "-_.!~*'()")
        return s.addingPercentEncoding(withAllowedCharacters: allowed) ?? s
    }
    static func wrap(_ abs: String, _ ref: String) -> String { "/api/hls?u=" + enc(abs) + (ref.isEmpty ? "" : "&r=" + enc(ref)) }
    static func rewrite(_ text: String, base: URL, ref: String) -> String {
        let re = try! NSRegularExpression(pattern: #"URI="([^"]+)""#)
        return text.components(separatedBy: .newlines).map { line -> String in
            let t = line.trimmingCharacters(in: .whitespaces)
            if t.isEmpty { return line }
            if t.hasPrefix("#") {
                var out = t
                for m in re.matches(in: t, range: NSRange(t.startIndex..., in: t)).reversed() {
                    guard let r = Range(m.range(at: 1), in: t), let full = Range(m.range, in: t), let abs = URL(string: String(t[r]), relativeTo: base)?.absoluteString else { continue }
                    out.replaceSubrange(full, with: "URI=\"" + wrap(abs, ref) + "\"")
                }
                return out
            }
            guard let abs = URL(string: t, relativeTo: base)?.absoluteString else { return line }
            return wrap(abs, ref)
        }.joined(separator: "\n")
    }

    /// Como isSafeUrl de lib/core.js: solo http(s) públicos (nada de la red de la casa ni del propio equipo).
    static func safe(_ raw: String) -> Bool {
        guard let u = URL(string: raw), let sch = u.scheme?.lowercased(), sch == "http" || sch == "https", let h = u.host?.lowercased() else { return false }
        if h == "localhost" || h.hasSuffix(".local") || h.hasSuffix(".internal") || h.hasPrefix("[") || h.contains(":") { return false }
        let n = h.split(separator: ".").compactMap { Int($0) }
        if n.count == 4 && h.split(separator: ".").count == 4 {
            let a = n[0], b = n[1]
            if a == 0 || a == 10 || a == 127 || (a == 169 && b == 254) || (a == 172 && (16...31).contains(b)) || (a == 192 && b == 168) || a >= 224 { return false }
        }
        return true
    }

    static func mime(_ ext: String) -> String {
        switch ext.lowercased() {
        case "html": return "text/html; charset=utf-8"
        case "js", "mjs": return "text/javascript; charset=utf-8"
        case "css": return "text/css; charset=utf-8"
        case "json": return "application/json"
        case "webmanifest": return "application/manifest+json"
        case "png": return "image/png"
        case "jpg", "jpeg": return "image/jpeg"
        case "webp": return "image/webp"
        case "svg": return "image/svg+xml"
        case "ico": return "image/x-icon"
        case "txt": return "text/plain; charset=utf-8"
        default: return "application/octet-stream"
        }
    }
}

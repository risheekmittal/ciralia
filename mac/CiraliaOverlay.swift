// CiraliaOverlay — a small always-on-top card in the bottom-left corner showing what Ciralia is
// doing, step by step, for whoever is watching the screen. It renders the Worker's
// /api/stage/overlay page; clicks pass straight through it, so it never gets in the way.
// Build: swiftc -O CiraliaOverlay.swift -o CiraliaOverlay     Run: ./CiraliaOverlay   (Ctrl-C to quit)
import AppKit
import WebKit

func config() -> [String: String] {
    let path = (NSHomeDirectory() as NSString).appendingPathComponent(".ciralia/config")
    guard let text = try? String(contentsOfFile: path, encoding: .utf8) else { return [:] }
    var out: [String: String] = [:]
    for line in text.split(separator: "\n") where line.contains("=") && !line.hasPrefix("#") {
        let parts = line.split(separator: "=", maxSplits: 1).map { String($0).trimmingCharacters(in: .whitespaces) }
        out[parts[0]] = parts[1].trimmingCharacters(in: CharacterSet(charactersIn: "\"'"))
    }
    return out
}

let cfg = config()
guard let token = cfg["CIRALIA_TOKEN"], !token.isEmpty else {
    print("Missing CIRALIA_TOKEN in ~/.ciralia/config"); exit(1)
}
let base = cfg["CIRALIA_BASE"] ?? "https://ciralia.com"
let app = NSApplication.shared
app.setActivationPolicy(.accessory)          // no Dock icon, no menu bar

let size = NSSize(width: 400, height: 250)
let screen = NSScreen.main!.visibleFrame
let panel = NSPanel(contentRect: NSRect(x: screen.minX + 16, y: screen.minY + 16, width: size.width, height: size.height),
                    styleMask: [.borderless, .nonactivatingPanel], backing: .buffered, defer: false)
panel.level = .statusBar
panel.isOpaque = false
panel.backgroundColor = .clear
panel.hasShadow = false                      // the card draws its own
panel.ignoresMouseEvents = true
panel.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary, .stationary]

let web = WKWebView(frame: NSRect(origin: .zero, size: size))
web.setValue(false, forKey: "drawsBackground")
web.load(URLRequest(url: URL(string: "\(base)/api/stage/overlay?token=\(token)")!))
panel.contentView = web
panel.orderFrontRegardless()
app.run()

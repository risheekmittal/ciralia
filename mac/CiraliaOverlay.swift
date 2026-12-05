// CiraliaOverlay — a small always-on-top card showing what Ciralia is doing, step by step, for
// whoever is watching the screen. It renders the Worker's /api/stage/overlay page. It starts
// bottom right (over the lower website pane, clear of the phone mirror and the feed) and moves out
// of the way of whatever the cursor is on: the thing being pointed at is never covered. Clicks
// pass straight through it.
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

let size = NSSize(width: 380, height: 210)   // fits the session-feed column on a laptop screen
let screen = NSScreen.main!.visibleFrame
// Home: the bottom of the session-feed column (22%–50% of the screen), whose lower half is empty and
// which the card repeats anyway. Clear of the phone mirror and the website.
let home = NSPoint(x: screen.minX + screen.width * 0.22 + (screen.width * 0.28 - size.width) / 2, y: screen.minY + 14)
let panel = NSPanel(contentRect: NSRect(origin: home, size: size),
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

// ── Stay out of the way of what is being pointed at ────────────────────────────────────────
// The thing in focus is an area, not a point: a heading, a button, an option card. So the card
// keeps clear of a focus box around the cursor. It may sit anywhere to the right of the phone
// mirror (over the session feed, which it repeats anyway, or over the website), and when the
// focus box reaches it, it steps aside to the nearest free spot rather than jumping across the
// screen. Candidate spots are a grid; the phone column (left 22%) is never covered.
let pad: CGFloat = 14
let focus = NSSize(width: 380, height: 220)               // roughly a heading block, centred on the cursor
let phoneRight = screen.minX + screen.width * 0.22
let siteRect = NSRect(x: screen.minX + screen.width * 0.5, y: screen.minY, width: screen.width * 0.5, height: screen.height)
func spots() -> [NSPoint] {
    let xs = stride(from: phoneRight + pad, through: screen.maxX - size.width - pad, by: 60).map { $0 } +
             [screen.maxX - size.width - pad]
    let ys = stride(from: screen.minY + pad, through: screen.maxY - size.height - pad, by: 50).map { $0 } +
             [screen.maxY - size.height - pad]
    return xs.flatMap { x in ys.map { y in NSPoint(x: x, y: y) } }
}
func focusBox(_ m: NSPoint) -> NSRect {
    NSRect(x: m.x - focus.width / 2, y: m.y - focus.height / 2, width: focus.width, height: focus.height)
}
func dist(_ a: NSPoint, _ b: NSPoint) -> CGFloat { hypot(a.x - b.x, a.y - b.y) }

Timer.scheduledTimer(withTimeInterval: 0.2, repeats: true) { _ in
    let box = focusBox(NSEvent.mouseLocation)                 // global, bottom-left origin, like frames
    guard panel.frame.intersects(box) else { return }
    let here = panel.frame.origin
    let free = spots().filter { !NSRect(origin: $0, size: size).intersects(box) }
    // Nearest free spot, but every point of website covered costs: the feed column comes first.
    func cost(_ p: NSPoint) -> CGFloat {
        let overSite = NSRect(origin: p, size: size).intersection(siteRect)
        return dist(p, here) + (overSite.isNull ? 0 : overSite.width * overSite.height / 120)
    }
    guard let best = free.min(by: { cost($0) < cost($1) }) else { return }
    FileHandle.standardError.write("dodge: focus \(box.origin) -> card to \(best)\n".data(using: .utf8)!)
    // A plain animated setFrame: the animator proxy does not move a non-activating panel.
    panel.setFrame(NSRect(origin: best, size: size), display: true, animate: true)
}
app.run()

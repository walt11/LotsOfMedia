import TVServices
import UIKit

/// Continue Watching and the optional pinned items from the last selected profile.
final class ContentProvider: TVTopShelfContentProvider {
    // Keep the non-Sendable TVServices objects on the caller's executor.
    // Only the value snapshot crosses from the background keychain read.
    nonisolated(nonsending) override func loadTopShelfContent() async -> TVTopShelfContent? {
        let stored = await Task.detached(priority: .userInitiated) { TopShelfSnapshot.load() }.value
        guard !Task.isCancelled, let snapshot = stored, snapshot.posterArt == true else { return nil }
        var sections: [TVTopShelfItemCollection<TVTopShelfSectionedItem>] = []
        if !snapshot.items.isEmpty {
            let items = snapshot.items.map { entry -> TVTopShelfSectionedItem in
                let item = TVTopShelfSectionedItem(identifier: entry.ratingKey)
                item.title = entry.subtitle.map { "\(entry.title) · \($0)" } ?? entry.title
                item.imageShape = .poster
                Self.setImage(entry.imageURL, for: item)
                if let p = entry.progress { item.playbackProgress = p }
                item.displayAction = TVTopShelfAction(url: TopShelfSnapshot.link("item", entry.ratingKey, server: snapshot.serverID, user: snapshot.userID))
                item.playAction = TVTopShelfAction(url: TopShelfSnapshot.link("play", entry.ratingKey, server: snapshot.serverID, user: snapshot.userID))
                return item
            }
            let section = TVTopShelfItemCollection(items: items)
            section.title = snapshot.userName.map { "Continue Watching · \($0)" } ?? "Continue Watching"
            sections.append(section)
        }

        if let pins = snapshot.pins, !pins.isEmpty {
            var items: [TVTopShelfSectionedItem] = []
            for pin in pins {
                let item = TVTopShelfSectionedItem(identifier: "pin:\(snapshot.pinScope ?? snapshot.serverID ?? ""):\(pin.kind.rawValue):\(pin.key)")
                item.title = pin.title
                item.imageShape = .hdtv
                let action = TVTopShelfAction(url: TopShelfSnapshot.pinLink(pin, server: snapshot.serverID, user: snapshot.userID))
                item.displayAction = action
                if pin.kind == .channel { item.playAction = action }
                let artwork: URL?
                if let image = pin.imageURL { artwork = image }
                else { artwork = await Self.placeholder(for: pin.kind) }
                Self.setImage(artwork, for: item)
                items.append(item)
            }
            let section = TVTopShelfItemCollection(items: items)
            section.title = snapshot.userName.map { "Pinned · \($0)" } ?? "Pinned"
            sections.append(section)
        }

        return sections.isEmpty ? nil : TVTopShelfSectionedContent(sections: sections)
    }

    private static func setImage(_ url: URL?, for item: TVTopShelfSectionedItem) {
        guard let url else { return }
        item.setImageURL(url, for: .screenScale1x)
        item.setImageURL(url, for: .screenScale2x)
    }

    /// One small cached image per kind for servers without artwork for a pin.
    @MainActor private static func placeholder(for kind: TopShelfSnapshot.PinKind) -> URL? {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("home-pin-\(kind.rawValue).png")
        if FileManager.default.fileExists(atPath: url.path) { return url }
        let size = CGSize(width: 640, height: 360)
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        let data = UIGraphicsImageRenderer(size: size, format: format).pngData { context in
            UIColor(red: 0.12, green: 0.10, blue: 0.095, alpha: 1).setFill()
            context.fill(CGRect(origin: .zero, size: size))
            if let symbol = UIImage(systemName: kind.symbol, withConfiguration: UIImage.SymbolConfiguration(pointSize: 90, weight: .semibold)) {
                symbol.withTintColor(UIColor(red: 1, green: 0.52, blue: 0.22, alpha: 1), renderingMode: .alwaysOriginal)
                    .draw(at: CGPoint(x: (size.width - symbol.size.width) / 2, y: (size.height - symbol.size.height) / 2))
            }
        }
        do { try data.write(to: url, options: .atomic); return url } catch { return nil }
    }
}

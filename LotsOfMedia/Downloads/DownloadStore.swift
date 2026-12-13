import Foundation

/// On-disk layout and persistence for downloads.
///
///   Application Support/Downloads/
///     downloads.json            – all records (atomic writes)
///     <recordID>/seg_<n>        – completed byte-range segments
///     <recordID>/seg_<n>.resume – URLSession resume data for an interrupted segment
///     <recordID>/media.<ext>    – the final assembled file
///     <recordID>/poster.jpg     – artwork for offline browsing
enum DownloadStore {
    static let root: URL = {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        var dir = base.appendingPathComponent("Downloads", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? dir.setResourceValues(values)
        return dir
    }()

    static var indexURL: URL { root.appendingPathComponent("downloads.json") }

    /// Pure path computation – no disk access, safe to call from view bodies.
    static func directory(for id: String) -> URL { root.appendingPathComponent(id, isDirectory: true) }

    /// Creates a record's directory; only callers that are about to write need this.
    @discardableResult
    static func ensureDirectory(for id: String) -> URL {
        let dir = directory(for: id)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true,
                                                 attributes: [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication])
        return dir
    }

    static func segmentURL(id: String, index: Int) -> URL { directory(for: id).appendingPathComponent("seg_\(index)") }
    static func resumeDataURL(id: String, index: Int) -> URL { directory(for: id).appendingPathComponent("seg_\(index).resume") }
    static func mediaURL(id: String, ext: String) -> URL { directory(for: id).appendingPathComponent("media.\(ext)") }
    static func posterURL(id: String) -> URL { directory(for: id).appendingPathComponent("poster.jpg") }
    static func artURL(id: String) -> URL { directory(for: id).appendingPathComponent("art.jpg") }

    /// An index that can be read but only partially decoded is unsafe for cleanup.
    /// Recover the latest validated copy when possible. Keep the damaged bytes for repair.
    static func load(at url: URL = indexURL) -> (records: [DownloadRecord], readable: Bool) {
        let fm = FileManager.default
        let exists = fm.fileExists(atPath: url.path)
        let backup = url.appendingPathExtension("backup")
        guard exists || fm.fileExists(atPath: backup.path) else { return ([], true) }
        let data = try? Data(contentsOf: url)
        if exists && data == nil { return ([], false) }
        if let data, let records = validated(data) { return (records, true) }
        let recovered = data.map(decodeRecords) ?? []
        guard let backupData = try? Data(contentsOf: backup), var records = validated(backupData) else {
            return (recovered, false)
        }
        if let data {
            do { try quarantine(data, at: url) } catch { return (recovered, false) }
            let newer = Dictionary(uniqueKeysWithValues: recovered.map { ($0.id, $0) })
            let known = Set(records.map(\.id))
            records = records.map { newer[$0.id] ?? $0 } + recovered.filter { !known.contains($0.id) }
        }
        guard let restored = try? JSONEncoder().encode(records),
              (try? restored.write(to: url, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])) != nil
        else { return (records, false) }
        return (records, true)
    }

    private static func quarantine(_ data: Data, at url: URL) throws {
        try data.write(to: url.appendingPathExtension("invalid-" + UUID().uuidString),
                       options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }

    static func validated(_ data: Data) -> [DownloadRecord]? {
        guard let all = try? JSONDecoder().decode([DownloadRecord].self, from: data),
              Set(all.map(\.id)).count == all.count, all.allSatisfy(safeRecord) else { return nil }
        return all
    }

    private static func safeRecord(_ r: DownloadRecord) -> Bool {
        func component(_ name: String) -> Bool {
            !name.isEmpty && name != "." && name != ".." && !name.contains("/") && !name.utf8.contains(0)
        }
        return !r.id.isEmpty && r.id.allSatisfy { $0.isLetter || $0.isNumber || $0 == "_" || $0 == "-" }
            && component(r.fileExtension) && (r.fileName.map(component) ?? true)
    }

    /// Only the explicit repair action can replace a partially decoded inventory.
    static func rebuild(_ records: [DownloadRecord]) throws {
        try ioQueue.sync {
            let original = try Data(contentsOf: indexURL)
            guard validated(original) == nil else { throw PlexError.invalidResponse }
            try quarantine(original, at: indexURL)
            let data = try JSONEncoder().encode(records)
            guard validated(data) != nil else { throw PlexError.invalidResponse }
            try data.write(to: indexURL, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        }
    }

    static func decodeRecords(_ data: Data) -> [DownloadRecord] {
        if let all = validated(data) { return all }
        guard let items = (try? JSONSerialization.jsonObject(with: data)) as? [Any] else { return [] }
        var seen = Set<String>()
        return items.compactMap { item in
            guard JSONSerialization.isValidJSONObject(item), let bytes = try? JSONSerialization.data(withJSONObject: item),
                  let rec = try? JSONDecoder().decode(DownloadRecord.self, from: bytes),
                  safeRecord(rec), seen.insert(rec.id).inserted else { return nil }
            return rec
        }
    }

    /// Remove only empty folders. An unindexed media file may be the sole copy remaining after recovery.
    static func removeOrphans(keeping ids: Set<String>) {
        let fm = FileManager.default
        guard let names = try? fm.contentsOfDirectory(atPath: root.path) else { return }
        for name in names where !ids.contains(name) {
            var isDir: ObjCBool = false
            let url = root.appendingPathComponent(name)
            guard fm.fileExists(atPath: url.path, isDirectory: &isDir), isDir.boolValue else { continue }
            guard let entries = try? fm.contentsOfDirectory(atPath: url.path), entries.isEmpty else { continue }
            _ = rmdir(url.path)
        }
    }

    /// Serial queue so saves never block the UI and always land in order.
    private static let ioQueue = DispatchQueue(label: "net.jwalter.LotsOfMedia.downloads.store", qos: .utility)

    static func save(_ records: [DownloadRecord], retiring oldFile: URL? = nil) {
        ioQueue.async {
            // Offline browsing only needs a lean copy of the metadata.
            let lean = records.map { r -> DownloadRecord in var r = r; r.metadata = r.metadata.trimmedForStorage(); return r }
            guard let data = try? JSONEncoder().encode(lean) else { return }
            do {
                try data.write(to: indexURL, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
                // Keep an independent copy so even in-place damage can be recovered.
                let backup = indexURL.appendingPathExtension("backup")
                let temp = backup.appendingPathExtension("new")
                try? FileManager.default.removeItem(at: temp)
                try FileManager.default.copyItem(at: indexURL, to: temp)
                guard rename(temp.path, backup.path) == 0 else { return }
                if let oldFile { try? FileManager.default.removeItem(at: oldFile) }
            } catch { return }
        }
    }

    /// Waits for pending saves (before suspension).
    static func flush() { ioQueue.sync {} }

    static func removeFiles(for id: String) {
        try? FileManager.default.removeItem(at: root.appendingPathComponent(id, isDirectory: true))
    }

    static func removeSegmentFiles(for id: String) {
        let dir = directory(for: id)
        let files = (try? FileManager.default.contentsOfDirectory(atPath: dir.path)) ?? []
        for f in files where f.hasPrefix("seg_") { try? FileManager.default.removeItem(at: dir.appendingPathComponent(f)) }
    }

    static func fileSize(_ url: URL) -> Int64? {
        (try? FileManager.default.attributesOfItem(atPath: url.path)[.size] as? NSNumber)?.int64Value
    }

    static func fileIsComplete(_ record: DownloadRecord) -> Bool {
        guard record.state == .completed, let name = record.fileName,
              let bytes = fileSize(directory(for: record.id).appendingPathComponent(name)), bytes > 0 else { return false }
        return record.totalBytes == nil || record.totalBytes == bytes
    }

    static func availableCapacity() -> Int64? {
        let values = try? root.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey])
        return values?.volumeAvailableCapacityForImportantUsage
    }

    static func usedBytes() -> Int64 {
        guard let e = FileManager.default.enumerator(at: root, includingPropertiesForKeys: [.fileSizeKey]) else { return 0 }
        var total: Int64 = 0
        for case let url as URL in e {
            total += Int64((try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0)
        }
        return total
    }
}

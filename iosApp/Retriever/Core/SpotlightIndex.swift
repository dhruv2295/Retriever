// Starred files and saved searches in the device's own Spotlight index (CoreSpotlight), so a search from the Home
// Screen finds them. Only names, folders and the saved words go in, never what Retriever read inside a file; the index
// stays on this device, and an item goes when its file is unstarred or its search removed.

import CoreSpotlight
@preconcurrency import RetrieverCore
import UniformTypeIdentifiers

enum SpotlightIndex {
    /// What a Spotlight item opens.
    enum Target: Equatable {
        case file(uri: String)
        case search(String)
    }

    /// The most starred files indexed; Spotlight is for the few the person keeps close.
    static let maxItems: Int32 = 500

    private static let starredDomain = "app.retriever.starred"
    private static let savedDomain = "app.retriever.saved"
    private static let filePrefix = "file:"
    private static let searchPrefix = "search:"

    static func identifier(_ target: Target) -> String {
        switch target {
        case .file(let uri): filePrefix + uri
        case .search(let phrase): searchPrefix + phrase
        }
    }

    /// The target of a tapped item's identifier; nil for one this app didn't index.
    static func target(_ identifier: String) -> Target? {
        if identifier.hasPrefix(filePrefix) {
            let uri = String(identifier.dropFirst(filePrefix.count))
            return uri.isEmpty ? nil : .file(uri: uri)
        }
        if identifier.hasPrefix(searchPrefix) {
            let phrase = String(identifier.dropFirst(searchPrefix.count))
            return phrase.isEmpty ? nil : .search(phrase)
        }
        return nil
    }

    /// One item's fields, plain values so they cross into the index's own queue.
    struct Entry: Equatable, Sendable {
        let id: String
        let title: String
        let detail: String
        let type: String
    }

    static func entry(_ file: SourceFile) -> Entry {
        let fallback: UTType =
            switch file.kind {
            case .photo, .screenshot: .image
            case .video: .movie
            case .audio: .audio
            case .pdf: .pdf
            default: .item
            }
        let type = UTType(mimeType: file.mime) ?? fallback
        return Entry(id: identifier(.file(uri: file.uri)), title: file.name, detail: file.folder, type: type.identifier)
    }

    static func entry(saved phrase: String) -> Entry {
        Entry(id: identifier(.search(phrase)), title: phrase, detail: Words.shared.strings.savedSearches, type: UTType.text.identifier)
    }

    /// Replaces the starred files in the index with `files`; none clears them.
    static func indexStarred(_ files: [SourceFile]) {
        replace(domain: starredDomain, with: files.map(entry))
    }

    /// Replaces the saved searches in the index with `phrases`; none clears them.
    static func indexSaved(_ phrases: [String]) {
        replace(domain: savedDomain, with: phrases.map { entry(saved: $0) })
    }

    private static func replace(domain: String, with entries: [Entry]) {
        let index = CSSearchableIndex.default()
        index.deleteSearchableItems(withDomainIdentifiers: [domain]) { _ in
            guard !entries.isEmpty else { return }
            let items = entries.map { e in
                let attributes = CSSearchableItemAttributeSet(contentType: UTType(e.type) ?? .item)
                attributes.title = e.title
                attributes.displayName = e.title
                attributes.contentDescription = e.detail
                let item = CSSearchableItem(uniqueIdentifier: e.id, domainIdentifier: domain, attributeSet: attributes)
                // Kept until removed here; the default lets an item lapse after a month.
                item.expirationDate = .distantFuture
                return item
            }
            CSSearchableIndex.default().indexSearchableItems(items) { _ in }
        }
    }
}

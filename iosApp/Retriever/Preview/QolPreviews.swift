// Xcode canvas previews of the redesigned screens: folders, a folder's grid, Search's filters and saved searches,
// duplicates, the rich document reader's panes, and the shared Find and match bars. English sample data only.

@preconcurrency import RetrieverCore
import SwiftUI

// MARK: Sample data

private enum QolSamples {
    static let day: Int64 = 86_400_000
    static let now = Int64(Date().timeIntervalSince1970 * 1000)

    static func file(_ name: String, _ kind: Kind, _ folder: String, mime: String, size: Int64, daysAgo: Int64) -> SourceFile {
        SourceFile(
            uri: "folder://preview/\(folder)/\(name)", name: name, folder: folder, mime: mime, kind: kind, size: size,
            modifiedAt: now - daysAgo * day, takenAt: nil)
    }

    static func node(
        _ path: String, name: String? = nil, files: Int64, bytes: Int64, subfolders: Int32 = 0, media: Bool = false, subtitle: String? = nil
    ) -> FolderNode {
        FolderNode(
            path: path, name: name ?? String(path.split(separator: "/").last ?? ""), files: files, bytes: bytes, latestModified: now,
            subfolderCount: subfolders, directFiles: files, isMediaHeavy: media, subtitlePath: subtitle)
    }

    static let folders = [
        node(
            "Android/media/com.whatsapp/WhatsApp/Media", name: "WhatsApp", files: 4_812, bytes: 6_300_000_000, subfolders: 6,
            media: true, subtitle: "Android/media/com.whatsapp"),
        node("DCIM/Camera", files: 2_140, bytes: 9_800_000_000, media: true),
        node("Documents", files: 312, bytes: 420_000_000, subfolders: 4),
        node("Download", files: 96, bytes: 1_200_000_000, subfolders: 2),
        node("Documents/Taxes/2026", name: "Taxes/2026", files: 18, bytes: 0, subtitle: "Documents"),
    ]

    static let subfolders = [
        node("WhatsApp/Media/WhatsApp Images", files: 3_904, bytes: 4_100_000_000, subfolders: 1, media: true),
        node("WhatsApp/Media/WhatsApp Documents", files: 208, bytes: 640_000_000),
    ]

    static let folderFiles: [Store.StoredFile] = (1...14).map { i in
        let f =
            switch i {
            case 4: file("Ticket PNR 4417.pdf", .pdf, "WhatsApp/Media", mime: "application/pdf", size: 310_000, daysAgo: 3)
            case 9: file("VID-20261201-WA0003.mp4", .video, "WhatsApp/Media", mime: "video/mp4", size: 18_400_000, daysAgo: 7)
            default: file("IMG-202612\(String(format: "%02d", i))-WA00\(i).jpg", .photo, "WhatsApp/Media", mime: "image/jpeg", size: 240_000, daysAgo: Int64(i))
            }
        return Store.StoredFile(
            id: Int64(i), file: f, attempts: 0, state: .indexed, partial: false, extent: nil, contentRead: true, quickHash: nil, fullHash: nil)
    }

    static let hits: [SearchEngine.Hit] = [
        SearchEngine.Hit(
            file: file("Electricity bill October.pdf", .pdf, "Documents/Bills", mime: "application/pdf", size: 340_000, daysAgo: 12), fileId: 1,
            chunkId: 11, locator: "p. 1", snippet: "Total \u{2}amount\u{3} due by 15 November: \u{2}₹2,340\u{3}", score: 1),
        SearchEngine.Hit(
            file: file("Electricity bill September.pdf", .pdf, "Documents/Bills", mime: "application/pdf", size: 320_000, daysAgo: 42), fileId: 2,
            chunkId: 21, locator: "p. 1", snippet: "Previous \u{2}amount\u{3} paid, thank you", score: 0.9),
    ]

    static let duplicates = [
        DuplicateGroup(
            size: 4_200_000,
            files: [
                file("IMG_2041.jpg", .photo, "DCIM/Camera", mime: "image/jpeg", size: 4_200_000, daysAgo: 30),
                file("IMG_2041 (1).jpg", .photo, "Download", mime: "image/jpeg", size: 4_200_000, daysAgo: 2),
                file("IMG-20261108-WA0012.jpg", .photo, "WhatsApp/Media", mime: "image/jpeg", size: 4_200_000, daysAgo: 1),
            ]),
        DuplicateGroup(
            size: 12_600_000,
            files: [
                file("Lease agreement 2026.pdf", .pdf, "Documents", mime: "application/pdf", size: 12_600_000, daysAgo: 60),
                file("Lease agreement 2026 copy.pdf", .pdf, "Download", mime: "application/pdf", size: 12_600_000, daysAgo: 5),
            ]),
    ]

    static let markdown = """
        # Trip to Goa

        A **long weekend** by the sea, _planned_ with ~~too many~~ just enough stops. See [the booking](https://example.com).

        ## Packing

        - [x] Passport and `PNR 4417`
        - [x] Sunscreen
        - [ ] Charger
          - Spare cable

        > Check-in closes 45 minutes before departure.

        ```swift
        let budget = 18_500
        print("Per day: \\(budget / 3)")
        ```

        | Day | Plan | Cost |
        |-----|------|-----:|
        | Fri | Fly in, beach shacks | ₹4,200 |
        | Sat | Old Goa churches | ₹1,800 |
        | Sun | Spice farm | ₹2,500 |

        ---

        1. Book the cab
        2. Pay the deposit
        """

    static let json = """
        {"trip":"Goa","days":3,"budget":18500,"paid":true,"stops":[{"name":"Baga","night":1},{"name":"Panjim","night":2}],\
        "notes":null,"tags":["beach","food","churches"]}
        """

    static let code = """
        // Splits a bill between friends.
        func split(_ total: Double, among people: Int) -> Double {
            guard people > 0 else { return total }
            return (total / Double(people)).rounded()
        }
        let share = split(2_340, among: 3)

        """ + "let summary = \"" + String(repeating: "Everyone pays their share on time. ", count: 60) + "\""

    static let csv = """
        Date,Description,Category,Amount,Paid by
        2026-11-01,Electricity bill October,Utilities,2340,Asha
        2026-11-03,Groceries,Food,1875.50,Ravi
        2026-11-05,"Internet, 100 Mbps",Utilities,999,Asha
        2026-11-09,Dinner at Baga,Food,3200,Meera
        2026-11-12,Cab to airport,Travel,850,Ravi
        2026-11-15,Rent November,Housing,32000,Asha
        2026-11-18,Water bill,Utilities,410,Meera
        """
}

// MARK: Previews

#Preview("Folders — Redesigned") {
    NavigationStack {
        List {
            Section {
                ForEach(QolSamples.folders, id: \.path) { FolderRow(node: $0, exclude: {}, prioritize: {}) }
            } header: {
                Text(Words.shared.strings.foldersWithFiles).foregroundStyle(Color.primary)
            }
        }
        .navigationTitle(Words.shared.WHAT_IT_CAN_SEE)
    }
}

#Preview("Browse — Folder Grid & Kind Pills") {
    NavigationStack {
        VStack(spacing: 0) {
            ForEach(QolSamples.subfolders, id: \.path) { node in
                FolderRow(node: node, inList: false).padding(.horizontal).padding(.vertical, 6)
                Divider().padding(.leading)
            }
            FileListView(query: .folder("WhatsApp/Media"), services: nil, files: QolSamples.folderFiles)
        }
    }
}

#Preview("Search — Filters & Saved") {
    let model = AppModel(fixture: .caughtUp)
    model.savedSearches = ["electricity bill", "passport scan", "wifi password"]
    let filters = SearchModel.Filters(folder: "Documents/Bills", date: .last30Days, person: nil, sort: .newest)
    return NavigationStack {
        SearchView(model: model, search: .fixture(text: "bill amount", hits: QolSamples.hits, filters: filters), presented: true)
    }
    .environment(model)
}

#Preview("Search — Saved Searches on Home") {
    let model = AppModel(fixture: .caughtUp)
    model.savedSearches = ["electricity bill", "passport scan", "wifi password"]
    return NavigationStack { SearchView(model: model, search: .fixture(recent: ["boarding pass", "lease agreement"])) }
        .environment(model)
}

#Preview("Duplicates — Similar Shots") {
    let model = AppModel(fixture: .caughtUp)
    return NavigationStack { DuplicatesView(model: model, groups: QolSamples.duplicates) }
        .environment(model)
}

#Preview("Rich Doc — Markdown Formatted") {
    let content = RichDoc.prepare(QolSamples.markdown, truncated: false, kind: .markdown)
    MarkdownPane(blocks: content.blocks, terms: ["passport"], active: 1, truncated: false)
}

#Preview("Rich Doc — Raw Source / JSON") {
    let json = RichDoc.prepare(QolSamples.json, truncated: false, kind: .json)
    let code = RichDoc.prepare(QolSamples.code, truncated: true, kind: .code)
    VStack(spacing: 0) {
        LinesPane(lines: json.pretty, style: .source(json: true, tint: true), terms: ["Baga"], active: nil, truncated: false)
        Divider()
        LinesPane(lines: code.lines ?? [], style: .source(json: false, tint: true), terms: [], active: nil, truncated: true)
    }
}

#Preview("Rich Doc — CSV Table") {
    let content = RichDoc.prepare(QolSamples.csv, truncated: false, kind: .csv)
    if let table = content.table {
        CSVPane(table: table, columnChars: content.columnChars, terms: ["utilities"], active: 3, truncated: false)
    }
}

#Preview("Viewer — Match Bar & Find Bar") {
    @Previewable @State var typed = "electricity"
    @Previewable @State var match = 1
    VStack(spacing: 24) {
        FindBar(prompt: Words.shared.strings.searchInDoc, text: $typed, submit: {}, done: {})
        MatchBar(match: match, total: 4) { match = ReaderMatches.step(match, by: $0, total: 4) }
        MatchBar(match: 0, total: 0) { _ in }
        Spacer()
    }
}

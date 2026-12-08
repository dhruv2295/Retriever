// Ported from Retriever's Android BrowseScreen.kt (same project): files by kind, size or folder, a page at a time.
// Modified for iOS: a sort menu in the toolbar, and paging when the last file appears.

import RetrieverCore
import SwiftUI

/// Which files a list shows and how they're sorted.
struct FileQuery: Hashable {
    enum Sort: CaseIterable {
        case newest, largest, name

        var label: String {
            switch self {
            case .newest: Words.shared.strings.sortNewest
            case .largest: Words.shared.strings.sortLargest
            case .name: Words.shared.strings.sortName
            }
        }

        /// What the order means, said once on the list so "Newest" is the same date the rows show.
        var caption: String {
            switch self {
            case .newest: Words.shared.strings.sortNewestDetail
            case .largest: Words.shared.strings.sortLargestDetail
            case .name: Words.shared.strings.sortNameDetail
            }
        }

        var store: Store.Sort {
            switch self {
            case .newest: Store.Sort.newest
            case .largest: Store.Sort.largest
            case .name: Store.Sort.name
            }
        }
    }

    var kind: Kind?
    var folder: String?
    var sort = Sort.newest
    var title: String
    /// The files the person starred, newest star first; the sort menu doesn't apply.
    var starredOnly = false
    /// Photos and videos taken within these times (ms), oldest first; the sort menu doesn't apply.
    var takenRange: ClosedRange<Int64>?
    /// One person's photos (core's Person.id), newest first; the sort menu doesn't apply.
    var person: Int64?

    /// A folder's own files, titled by its last part ("" is the top level).
    static func folder(_ path: String) -> FileQuery {
        FileQuery(folder: path, title: path.split(separator: "/").last.map(String.init) ?? Words.shared.strings.topLevel)
    }
}

/// Search within one folder, set by the screen that owns the search field; nil where there is none.
struct SearchInFolder {
    var action: ((String) -> Void)?
}

extension EnvironmentValues {
    @Entry var searchInFolder = SearchInFolder()
}

/// Files a page at a time: pictures as a grid, everything else as rows.
struct FileListView: View {
    let query: FileQuery
    let services: AppServices?
    @State private var sort: FileQuery.Sort
    @State private var pages: FilePages
    @State private var slow = false
    @State private var subfolders: [FolderNode] = []
    /// A folder's first read of its subfolders is done (or failed): until then its files wait, so the list opens at its top.
    @State private var subfoldersRead = false
    /// The path bar's steps, an app's media wrappers joined under its name; empty until read.
    @State private var breadcrumbs: [FolderBreadcrumb] = []
    @State private var selection = FileSelection()
    /// The kinds a folder holds, for its filter pills, and the one picked (nil: all).
    @State private var kinds: Set<Kind> = []
    @State private var kindFilter: Kind?
    /// The person's choice of grid or list in a folder; nil follows what the folder mostly holds.
    @State private var manualGrid: Bool?
    @Environment(\.openFile) private var openFile
    @Environment(\.searchInFolder) private var searchInFolder
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(AppModel.self) private var model: AppModel?

    init(query: FileQuery, services: AppServices?, files: [Store.StoredFile]? = nil) {
        self.query = query
        self.services = services
        _sort = State(initialValue: query.sort)
        _pages = State(
            initialValue: FilePages(files: files) { sort, kind, offset in
                guard let retriever = services?.retriever else { return [] }
                if let person = query.person { return try await retriever.personPhotos(id: person, limit: FilePages.pageSize, offset: offset) }
                if let range = query.takenRange {
                    return try await retriever.filesTakenBetween(from: range.lowerBound, to: range.upperBound, limit: FilePages.pageSize, offset: offset)
                }
                if query.starredOnly { return try await retriever.starredFiles(limit: FilePages.pageSize, offset: offset) }
                return try await retriever.files(kind: kind ?? query.kind, folder: query.folder, sort: sort.store, limit: FilePages.pageSize, offset: offset)
            })
    }

    /// Large files sorted another way is just every file. On iOS that is Photos plus the folders picked, never "all files".
    static func title(_ query: FileQuery, sort: FileQuery.Sort) -> String {
        query.kind == nil && query.folder == nil && !query.starredOnly && query.takenRange == nil && query.person == nil && sort != .largest
            ? Words.shared.strings.filesRetrieverCanAccess : query.title
    }

    /// A person's title follows their name, which can change here; until the people load, the name Home opened them with.
    private var title: String {
        guard let id = query.person else { return Self.title(query, sort: sort) }
        return person(id).map { Words.shared.personTitle(name: $0.name) } ?? query.title
    }

    private func person(_ id: Int64) -> Person? { model?.people.first { $0.id == id } }

    /// An unfiltered list that is empty means nothing is included yet; a kind, folder or day that is empty is just that.
    private var libraryEmpty: Bool { query.kind == nil && query.folder == nil && query.takenRange == nil && !query.starredOnly && query.person == nil }

    /// The sort menu applies to plain lists only.
    private var sortable: Bool { !query.starredOnly && query.takenRange == nil && query.person == nil }

    private var grid: Bool {
        if query.kind.map(Self.visual) == true || query.takenRange != nil || query.person != nil { return true }
        guard query.folder != nil else { return false }
        if let manualGrid { return manualGrid }
        if let kindFilter { return Self.visual(kindFilter) }
        return Self.prefersGrid(pages.files.prefix(Int(FilePages.pageSize)).map(\.file))
    }

    static func visual(_ kind: Kind) -> Bool { kind == .photo || kind == .screenshot || kind == .video }

    /// A folder that is mostly pictures (70% or more of the first page) opens as a grid, as Photos would show it.
    static func prefersGrid(_ files: [SourceFile]) -> Bool {
        !files.isEmpty && files.filter { visual($0.kind) }.count * 10 >= files.count * 7
    }

    /// The kinds to filter a folder by, in the order Home lists them; none unless there are two to choose between.
    static func kindFilters(_ kinds: Set<Kind>) -> [Kind] {
        let present = [Kind.photo, .screenshot, .video, .pdf, .doc, .audio].filter { kinds.contains($0) }
        return present.count > 1 ? present : []
    }

    /// The folders here, unless a kind is picked: then only its files.
    private var shownSubfolders: [FolderNode] { kindFilter == nil ? subfolders : [] }

    var body: some View {
        // One read of the stars for every row. Starred follows them as they change (here, in a viewer), without reloading its pages.
        let starred = model?.starred ?? []
        let visible = query.starredOnly ? pages.files.filter { starred.contains($0.file.uri) } : pages.files
        // A folder holding only folders is a list of them, not an empty one.
        let folders = shownSubfolders
        let nothing = visible.isEmpty && folders.isEmpty
        // Files drawn before a folder's subfolders would have the folders put above them once read.
        let waitingForFolders = query.folder != nil && services != nil && !subfoldersRead
        Group {
            if (nothing && pages.loading) || waitingForFolders {
                // Never an empty Group: its modifiers (title, task) would vanish with it.
                ZStack { if slow { ProgressView().controlSize(.large) } }.frame(maxWidth: .infinity, maxHeight: .infinity)
            } else if nothing && pages.failed {
                StateView(mood: .trouble, title: Words.shared.strings.couldntLoadFiles, message: Words.shared.strings.wentWrongReadingList) {
                    Button(Words.shared.TRY_AGAIN) { Task { await pages.loadPage() } }.buttonStyle(.primaryAction)
                }
            } else if nothing {
                if query.starredOnly {
                    StateView(mood: .noMatch, title: Words.shared.strings.keepUsefulFilesClose, message: Words.shared.strings.tapStarToFindHere)
                } else if libraryEmpty {
                    StateView(mood: .noMatch, title: Words.shared.strings.chooseFilesToSearch, message: Words.shared.strings.addPhotosOrFolder) {
                        NavigationLink(Words.shared.WHAT_IT_CAN_SEE, value: Route.folders).buttonStyle(.primaryAction)
                    }
                } else {
                    StateView(mood: .noMatch, title: Words.shared.strings.nothingHereYet, message: Words.shared.strings.filesShowUpHere(words: Copy.words))
                }
            } else if grid {
                ScrollView {
                    if !folders.isEmpty {
                        LazyVStack(spacing: 0) {
                            ForEach(folders, id: \.path) { node in
                                folderRow(node, inList: false).padding(.horizontal).padding(.vertical, 6)
                                Divider().padding(.leading)
                            }
                        }
                        .buttonStyle(.plain)
                    }
                    LazyVGrid(columns: gridColumns(typeSize, spacing: 4), spacing: 4) {
                        ForEach(visible, id: \.id) { stored in
                            ResultCell(
                                file: stored.file, starred: starred.contains(stored.file.uri), onOpen: { openFile(stored.file, among: visible.map(\.file)) },
                                notThisPerson: query.person.map { id in { notThisPerson(id, stored) } }
                            )
                            .onAppear { more(after: stored) }
                        }
                    }
                    .padding(4)
                }
            } else {
                List {
                    ForEach(folders, id: \.path) { node in folderRow(node) }
                    ForEach(visible, id: \.id) { stored in
                        let f = stored.file
                        FileButton(
                            file: f, subtitle: subtitle(f),
                            coverage: Words.shared.coverage(file: stored, inside: services?.retriever.readInside() ?? []),
                            starred: starred.contains(f.uri), onOpen: { openFile(f, among: visible.map(\.file)) }
                        )
                        .onAppear { more(after: stored) }
                    }
                }
                .listStyle(.plain)
            }
        }
        .navigationTitle(selection.title(title))
        .safeAreaInset(edge: .top) {
            VStack(alignment: .leading, spacing: 0) {
                if let folder = query.folder { FolderPath(folder: folder, breadcrumbs: breadcrumbs) }
                let filters = Self.kindFilters(kinds)
                if query.folder != nil && !filters.isEmpty { KindPills(kinds: filters, selected: $kindFilter) }
                if sortable && !visible.isEmpty {
                    Text(sort.caption).font(.footnote).foregroundStyle(Color.primary).frame(maxWidth: .infinity, alignment: .leading).padding(.horizontal)
                        .padding(.vertical, 4)
                }
            }
        }
        // Not this folder again: its files are already here.
        .transformEnvironment(\.showFolder) { show in
            guard let here = query.folder else { return }
            let others = show
            show = ShowFolder { $0.folder == here ? nil : others($0) }
        }
        .toolbar {
            if let id = query.person, let model {
                ToolbarItem(placement: .topBarTrailing) {
                    PersonActions(person: person(id), others: model.people.filter { $0.id != id }, rename: { model.renamePerson(id, $0) }) { other in
                        model.mergePeople(into: id, from: other) { Task { await pages.reload(sort) } }
                    }
                }
            }
            if let folder = query.folder, let search = searchInFolder.action {
                ToolbarItem(placement: .topBarTrailing) {
                    Button(Words.shared.strings.searchInFolder, systemImage: "magnifyingglass") { search(folder) }
                }
            }
            if query.folder != nil && !nothing {
                ToolbarItem(placement: .topBarTrailing) {
                    let on = grid
                    Button(on ? Words.shared.strings.listView : Words.shared.strings.gridView, systemImage: on ? "list.bullet" : "square.grid.2x2") {
                        manualGrid = !on
                    }
                }
            }
            if sortable {
                ToolbarItem(placement: .topBarTrailing) {
                    Menu {
                        Picker(Words.shared.strings.sortBy, selection: $sort) {
                            ForEach(FileQuery.Sort.allCases, id: \.self) { Text($0.label).tag($0) }
                        }
                    } label: {
                        Label(Words.shared.strings.sortMenu, systemImage: "arrow.up.arrow.down")
                    }
                }
            }
        }
        .selectingFiles(selection, files: visible.map(\.file), settled: !pages.loading) { gone in
            for stored in pages.files where gone.contains(stored.file.uri) { pages.remove(stored) }
        }
        .safeAreaInset(edge: .bottom) {
            if pages.failed && !pages.files.isEmpty {
                VStack(spacing: 8) {
                    Text(Words.shared.strings.couldntLoadMoreFiles)
                    Button(Words.shared.TRY_AGAIN) { Task { await pages.loadPage() } }.buttonStyle(.bordered)
                }
                .padding().frame(maxWidth: .infinity).background(.bar)
            }
        }
        .alert(
            model?.peopleMessage ?? "", isPresented: Binding(get: { model?.peopleMessage != nil }, set: { if !$0 { model?.peopleMessage = nil } })
        ) { Button(Words.shared.strings.ok) {} }
        .onChange(of: model?.fileRevision) {
            Task {
                await pages.load(sort, kind: kindFilter)
                await loadSubfolders()
                await loadKinds()
            }
        }
        .task(id: Scope(sort: sort, kind: kindFilter)) {
            guard services != nil else { return }
            await loadSubfolders()
            await loadKinds()
            await pages.load(sort, kind: kindFilter)
        }
        .task(id: pages.loading) {
            slow = false
            guard pages.loading else { return }
            try? await Task.sleep(for: .milliseconds(300))
            slow = !Task.isCancelled && pages.loading
        }
    }

    private func more(after stored: Store.StoredFile) {
        guard stored.id == pages.files.last?.id, !pages.failed else { return }
        Task { await pages.loadPage() }
    }

    private func notThisPerson(_ id: Int64, _ stored: Store.StoredFile) {
        model?.notThisPerson(id, fileId: stored.id) { pages.remove(stored) }
    }

    /// Which pages are shown: the order, and in a folder the kind picked.
    private struct Scope: Hashable {
        let sort: FileQuery.Sort
        let kind: Kind?
    }

    /// In a folder, the place is already said above the list; the rows say what each file is instead.
    private func subtitle(_ f: SourceFile) -> String {
        let size = Copy.bytes(f.size)
        let date = Format.date(f.modifiedAt)
        return query.folder == nil
            ? Words.shared.strings.sizeFolderDate(size: size, folder: f.folder, date: date)
            : Words.shared.strings.kindSizeDate(kind: Words.shared.kindLabel(kind: f.kind), size: size, date: date)
    }

    private func folderRow(_ node: FolderNode, inList: Bool = true) -> FolderRow {
        FolderRow(
            node: node, exclude: model.map { model in { model.setExcluded(node.path, true) } },
            prioritize: services.map { services in { prioritize(node.path, services) } }, inList: inList)
    }

    private func prioritize(_ path: String, _ services: AppServices) {
        Task {
            _ = try? await services.retriever.prioritizeFolder(folder: path)
            model?.wake()
        }
    }

    /// A folder's folders and its path bar's steps; on a failed read the ones already shown stay.
    private func loadSubfolders() async {
        defer { subfoldersRead = true }
        guard let folder = query.folder, let retriever = services?.retriever else { return }
        if let steps = try? await retriever.folderBreadcrumbs(path: folder) { breadcrumbs = steps }
        guard let nodes = try? await retriever.folderTree(parent: folder, sort: .name) else { return }
        subfolders = nodes
    }

    /// The kinds a folder holds; a kind picked that is no longer there goes back to all.
    private func loadKinds() async {
        guard let folder = query.folder, let retriever = services?.retriever, let found = try? await retriever.folderKinds(folder: folder) else { return }
        kinds = found
        if let kindFilter, !Self.kindFilters(found).contains(kindFilter) { self.kindFilter = nil }
    }
}

/// "All · Photos · PDFs": a folder's files of one kind at a time.
private struct KindPills: View {
    let kinds: [Kind]
    @Binding var selected: Kind?

    var body: some View {
        ScrollView(.horizontal) {
            HStack(spacing: 8) {
                pill(Words.shared.strings.filterAll, on: selected == nil) { selected = nil }
                ForEach(kinds, id: \.self) { kind in
                    pill(Words.shared.kindLabelPlural(kind: kind), on: selected == kind) { selected = kind }
                }
            }
            .padding(.horizontal)
            .padding(.vertical, 4)
        }
        .scrollIndicators(.hidden)
    }

    private func pill(_ title: String, on: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(title)
                .font(.subheadline.weight(on ? .semibold : .regular))
                .padding(.horizontal, 14)
                .frame(minHeight: 44)
                .background(on ? AnyShapeStyle(.tint) : AnyShapeStyle(.quaternary), in: Capsule())
                .foregroundStyle(on ? AnyShapeStyle(.white) : AnyShapeStyle(.primary))
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(on ? .isSelected : [])
    }
}

/// "All folders › Photos › Camera": each folder above this one opens; this one is where the list is. Core's breadcrumbs
/// join an app's media wrappers into one step under its name; before they are read, each part of the path is a step.
struct FolderPath: View {
    let folder: String
    var breadcrumbs: [FolderBreadcrumb] = []

    struct Step: Hashable {
        let path: String
        let label: String
    }

    /// The steps to show: core's, else the path split at each "/"; files with no folder are one step, "Top level".
    static func steps(_ folder: String, _ breadcrumbs: [FolderBreadcrumb]) -> [Step] {
        let parts = folder.split(separator: "/", omittingEmptySubsequences: false).map(String.init)
        let steps =
            breadcrumbs.isEmpty
            ? parts.indices.map { Step(path: parts[...$0].joined(separator: "/"), label: parts[$0]) }
            : breadcrumbs.map { Step(path: $0.path, label: $0.label) }
        return steps.map { $0.label.isEmpty ? Step(path: $0.path, label: Words.shared.strings.topLevel) : $0 }
    }

    var body: some View {
        // From the leading edge when it fits; a deep path scrolls, opened at its end, where you are.
        ViewThatFits(in: .horizontal) {
            crumbs.frame(maxWidth: .infinity, alignment: .leading)
            ScrollView(.horizontal) { crumbs }.scrollIndicators(.hidden).defaultScrollAnchor(.trailing)
        }
    }

    private var crumbs: some View {
        let steps = Self.steps(folder, breadcrumbs)
        return HStack(spacing: 6) {
            NavigationLink(Words.shared.strings.allFolders, value: Route.folders)
            ForEach(steps.indices, id: \.self) { i in
                Image(systemName: "chevron.right").font(.caption).foregroundStyle(.secondary).accessibilityHidden(true)
                if i == steps.count - 1 {
                    Text(steps[i].label).accessibilityAddTraits(.isHeader)
                } else {
                    NavigationLink(steps[i].label, value: Route.files(.folder(steps[i].path)))
                }
            }
        }
        .font(.subheadline)
        .lineLimit(1)
        .padding(.horizontal)
        .frame(minHeight: 44)
    }
}

@Observable @MainActor
final class FilePages {
    static let pageSize: Int32 = 60
    private(set) var files: [Store.StoredFile]
    private(set) var loading: Bool
    private(set) var failed = false
    private(set) var exhausted: Bool
    private(set) var loadedSort: FileQuery.Sort?
    private(set) var loadedKind: Kind?
    @ObservationIgnored private var generation = 0
    @ObservationIgnored private var offset: Int32 = 0
    @ObservationIgnored private var seen: Set<Int64> = []
    /// A page of files in this order, of this kind (nil: the query's own), from this row.
    private let fetch: @MainActor (FileQuery.Sort, Kind?, Int32) async throws -> [Store.StoredFile]

    init(files: [Store.StoredFile]? = nil, fetch: @escaping @MainActor (FileQuery.Sort, Kind?, Int32) async throws -> [Store.StoredFile]) {
        self.files = files ?? []
        loading = files == nil
        exhausted = files != nil
        self.fetch = fetch
    }

    func load(_ sort: FileQuery.Sort, kind: Kind? = nil) async {
        guard loadedSort != sort || loadedKind != kind else { return }
        generation += 1
        loadedSort = sort
        loadedKind = kind
        files = []
        offset = 0
        seen = []
        exhausted = false
        loading = false
        await loadPage()
    }

    /// From the first page again, in the same order: the rows changed (a person merged).
    func reload(_ sort: FileQuery.Sort) async {
        let kind = loadedKind
        loadedSort = nil
        await load(sort, kind: kind)
    }

    /// The row leaves at once, without reloading the pages; the next page starts one row earlier.
    func remove(_ file: Store.StoredFile) {
        guard let i = files.firstIndex(where: { $0.id == file.id }) else { return }
        files.remove(at: i)
        offset -= 1
    }

    func loadPage() async {
        guard let sort = loadedSort, !loading, !exhausted else { return }
        let kind = loadedKind
        let gen = generation
        loading = true
        failed = false
        defer { if gen == generation { loading = false } }
        do {
            let count = files.count
            repeat {
                let page = try await fetch(sort, kind, offset)
                guard gen == generation else { return }
                guard !Task.isCancelled else {
                    if files.isEmpty { loadedSort = nil }
                    return
                }
                // A fully overlapping page adds no row to trigger onAppear, so keep paging until one does.
                offset += Int32(page.count)
                files += page.filter { seen.insert($0.id).inserted }
                exhausted = page.count < Self.pageSize
            } while files.count == count && !exhausted
        } catch {
            guard gen == generation else { return }
            if Task.isCancelled {
                if files.isEmpty { loadedSort = nil }
            } else {
                failed = true
            }
        }
    }
}

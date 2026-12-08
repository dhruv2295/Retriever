// Ported from Retriever's Android FoldersScreen.kt (same project): folders with file counts, and stopping
// Retriever from searching one. Modified for iOS: the folders picked in the Files app, adding and removing them,
// and bringing an excluded folder back.

import RetrieverCore
import SwiftUI

struct FoldersView: View {
    let model: AppModel
    @State private var folders: [FolderNode] = []
    @State private var picked: [FolderSource.Folder] = []
    @State private var unreachable: [FolderSource.Folder] = []
    @State private var loading = true
    @State private var failed = false
    @State private var removing: FolderSource.Folder?
    @State private var adding = false
    @State private var note: String?
    @State private var sort = FolderSort.smart

    private var services: AppServices? { model.services }
    private var excluded: Set<String> { model.snap?.excludedFolders ?? [] }

    var body: some View {
        List {
            let shown = folders.filter { f in !excluded.contains { f.path == $0 || f.path.hasPrefix($0 + "/") } }
            if !shown.isEmpty {
                Section {
                    ForEach(shown, id: \.path) { f in
                        FolderRow(node: f, exclude: { model.setExcluded(f.path, true) }, prioritize: { prioritize(f.path) })
                    }
                } header: {
                    Text(Words.shared.strings.foldersWithFiles).foregroundStyle(Color.primary)
                }
            }
            if failed && !(picked.isEmpty && unreachable.isEmpty) {
                Section { Button(Words.shared.strings.couldntLoadFolderList) { Task { await load() } } }
            }
            Section {
                ForEach(picked) { f in
                    Label(f.name, systemImage: "folder.badge.person.crop")
                        .swipeActions { Button(Words.shared.strings.removeFolder, role: .destructive) { removing = f } }
                        .contextMenu { Button(Words.shared.strings.removeFolder, systemImage: "trash", role: .destructive) { removing = f } }
                }
                ForEach(unreachable) { f in
                    Label {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(f.name)
                            Text(Words.shared.strings.cantOpenFolderAnyMore)
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                        }
                    } icon: {
                        Image(systemName: "exclamationmark.triangle").foregroundStyle(.orange)
                    }
                    .accessibilityElement(children: .combine)
                    .swipeActions { Button(Words.shared.strings.removeFolder, role: .destructive) { removing = f } }
                    .contextMenu { Button(Words.shared.strings.removeFolder, systemImage: "trash", role: .destructive) { removing = f } }
                }
                Button {
                    adding = true
                } label: {
                    Label(Words.shared.ADD_FOLDER, systemImage: "folder.badge.plus")
                        .fixedSize(horizontal: false, vertical: true)
                        .frame(minWidth: 44, minHeight: 44).contentShape(Rectangle())
                }
            } header: {
                Text(Words.shared.strings.foldersYouAdded).foregroundStyle(Color.primary)
            } footer: {
                Text(Words.shared.strings.alsoSearchesOwnFolder)
                    .foregroundStyle(Color.primary).fixedSize(horizontal: false, vertical: true)
            }
            if !excluded.isEmpty {
                Section(Words.shared.FOLDERS_TO_SKIP) {
                    ForEach(excluded.sorted(), id: \.self) { path in
                        LabeledContent {
                            Button {
                                model.restoreFolder(path)
                            } label: {
                                Text(Words.shared.strings.includeFolder).frame(minWidth: 44, minHeight: 44).contentShape(Rectangle())
                            }.buttonStyle(.borderless)
                        } label: {
                            Label(path.split(separator: "/").last.map(String.init) ?? path, systemImage: "eye.slash")
                        }
                    }
                }
            }
        }
        .overlay {
            if loading && folders.isEmpty {
                ProgressView()
            } else if failed && picked.isEmpty && unreachable.isEmpty {
                StateView(mood: .trouble, title: Words.shared.strings.couldntLoadFolders, message: Words.shared.strings.wentWrongReadingFolders) {
                    Button(Words.shared.TRY_AGAIN) { Task { await load() } }.buttonStyle(.primaryAction)
                }
            } else if folders.isEmpty && picked.isEmpty && unreachable.isEmpty {
                StateView(mood: .noMatch, title: Words.shared.strings.noFoldersYet, message: Words.shared.strings.foldersAppearFiles)
            }
        }
        .navigationTitle(Words.shared.strings.folders)
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                Button(Words.shared.ADD_FOLDER, systemImage: "folder.badge.plus") { adding = true }
                    .labelStyle(.iconOnly)
            }
            ToolbarItem(placement: .topBarTrailing) {
                Menu {
                    Picker(Words.shared.strings.sortBy, selection: $sort) {
                        ForEach(Self.sorts, id: \.self) { Text(Self.label($0)).tag($0) }
                    }
                } label: {
                    Label(Words.shared.strings.sortMenu, systemImage: "arrow.up.arrow.down")
                }
            }
        }
        .task(id: Reload(excluded: excluded, sort: sort, revision: model.fileRevision)) { await load() }
        .fileImporter(isPresented: $adding, allowedContentTypes: [.folder], allowsMultipleSelection: true) { result in
            guard case .success(let urls) = result else { return }
            note = model.addFolders(urls).map(Copy.addFolderResult).joined(separator: "\n")
            Task { await load() }
        }
        .alert(note ?? "", isPresented: Binding(get: { note != nil }, set: { if !$0 { note = nil } })) {}
        .alert(
            Words.shared.strings.removeFolderAsk(name: removing?.name ?? ""),
            isPresented: Binding(get: { removing != nil }, set: { if !$0 { removing = nil } }), presenting: removing
        ) {
            f in
            Button(Words.shared.strings.removeFolder, role: .destructive) { remove(f) }
            Button(Words.shared.CANCEL, role: .cancel) {}
        } message: { _ in
            Text(Words.shared.strings.removeFolderMessage)
        }
    }

    private func load() async {
        guard let services else {
            loading = false
            return
        }
        loading = true
        picked = services.folders.folders.filter { $0.id != FolderSource.documentsId }
        unreachable = services.folders.unreachable
        do {
            folders = try await services.retriever.folderTree(parent: nil, sort: sort)
            failed = false
        } catch {
            failed = true
        }
        loading = false
    }

    /// What the folder list reloads for: a folder skipped or brought back, another order, or files changing.
    private struct Reload: Hashable {
        let excluded: Set<String>
        let sort: FolderSort
        let revision: Int
    }

    /// The orders the menu offers, the recommended one first.
    static let sorts: [FolderSort] = [.smart, .recent, .largest, .mostFiles, .name]

    static func label(_ sort: FolderSort) -> String {
        switch sort {
        case .recent: Words.shared.strings.sortRecent
        case .largest: Words.shared.strings.sortLargest
        case .mostFiles: Words.shared.strings.sortMostFiles
        case .name: Words.shared.strings.sortName
        default: Words.shared.strings.sortSmart
        }
    }

    private func prioritize(_ path: String) {
        guard let services else { return }
        Task {
            _ = try? await services.retriever.prioritizeFolder(folder: path)
            model.wake()
        }
    }

    private func remove(_ folder: FolderSource.Folder) {
        guard let services else { return }
        services.folders.removeFolder(folder.id)
        services.retriever.notifyChanged()
        model.wake()
        Task { await load() }
    }
}

/// A folder that opens its files and folders, with how many folders, files and bytes are in it and below. With
/// `exclude`, a swipe or its menu stops searching it, after asking; with `prioritize`, its files are read next.
struct FolderRow: View {
    let node: FolderNode
    var exclude: (() -> Void)?
    var prioritize: (() -> Void)?
    /// Outside a List (above a grid of photos) the row draws its own chevron.
    var inList = true
    @State private var asking = false
    @State private var prioritized = false

    /// Several joined parts ("media/com.whatsapp") read as one name; an app's media, the name core gave it; "" is files
    /// with no folder.
    static func name(_ node: FolderNode) -> String {
        node.name.isEmpty ? Words.shared.strings.topLevel : node.name
    }

    /// "3 folders · 120 files · 2.1 GB"; the size only when it is known.
    static func summary(_ node: FolderNode) -> String {
        Words.shared.strings.folderSummary(subfolders: node.subfolderCount, files: node.files, size: node.bytes > 0 ? Copy.bytes(node.bytes) : "")
    }

    var body: some View {
        NavigationLink(value: Route.files(.folder(node.path))) {
            HStack {
                VStack(alignment: .leading, spacing: 2) {
                    Label {
                        Text(Self.name(node)).fixedSize(horizontal: false, vertical: true)
                    } icon: {
                        Image(systemName: node.isMediaHeavy ? "photo.on.rectangle" : "folder")
                    }
                    Text(Self.summary(node))
                        .font(.footnote)
                        .foregroundStyle(Color.primary)
                        .fixedSize(horizontal: false, vertical: true)
                    if let path = node.subtitlePath, !path.isEmpty {
                        Text(path)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                            .truncationMode(.middle)
                    }
                }
                if !inList {
                    Spacer(minLength: 8)
                    Image(systemName: "chevron.right").font(.footnote.weight(.semibold)).foregroundStyle(.tertiary).accessibilityHidden(true)
                }
            }
            .frame(minHeight: 44)
            .contentShape(Rectangle())
            .accessibilityElement(children: .combine)
        }
        .swipeActions {
            if exclude != nil { Button(Words.shared.strings.stopSearching, systemImage: "eye.slash") { asking = true }.tint(.orange) }
            if prioritize != nil { Button(Words.shared.strings.processFolderFirst, systemImage: "bolt") { prioritizeNow() }.tint(.blue) }
        }
        .contextMenu {
            if prioritize != nil { Button(Words.shared.strings.processFolderFirst, systemImage: "bolt") { prioritizeNow() } }
            if exclude != nil { Button(Words.shared.strings.stopSearchingThisFolder, systemImage: "eye.slash") { asking = true } }
        }
        .alert(Words.shared.strings.stopSearchingAsk(name: Self.name(node)), isPresented: $asking) {
            Button(Words.shared.strings.stopSearching, role: .destructive) { exclude?() }
            Button(Words.shared.CANCEL, role: .cancel) {}
        } message: {
            Text(Words.shared.strings.stopSearchingForget(n: node.files, name: Self.name(node)))
        }
        .alert(Words.shared.strings.folderPrioritized, isPresented: $prioritized) { Button(Words.shared.strings.ok) {} }
    }

    private func prioritizeNow() {
        prioritize?()
        prioritized = true
    }
}

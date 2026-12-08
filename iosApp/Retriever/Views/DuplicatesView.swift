// Ported from Retriever's Android DuplicatesScreen.kt (same project). Modified for iOS: only files in added
// folders are compared (PhotoKit has no public byte size), they are removed, and the oldest copy is kept by default.
// Similar shots (bursts and retakes, by picture likeness) sit beside exact copies; none is picked until the person
// picks, and they go to the trash or Recently Deleted rather than for good, since they are not the same file.

import RetrieverCore
import SwiftUI

struct DuplicatesView: View {
    enum Tab: Hashable {
        case exact, similar
    }

    /// Smart select's rule: the one file kept in each group.
    enum Keep {
        case oldest, newest, largest
    }

    let model: AppModel
    @State private var tab = Tab.exact
    /// nil while looking.
    @State private var groups: [DuplicateGroup]?
    @State private var failed = false
    @State private var selected: Set<String> = []
    /// Looked for the first time Similar shots shows; nil until then and while looking.
    @State private var similar: [SimilarGroup]?
    @State private var similarFailed = false
    @State private var selectedSimilar: Set<String> = []
    @State private var keepOne = false
    @State private var confirming = false
    @State private var deleting = false
    @State private var notDeleted = 0
    @Environment(\.openFile) private var openFile

    private static let minSize: Int64 = 1_000_000

    init(model: AppModel, groups: [DuplicateGroup]? = nil) {
        self.model = model
        _groups = State(initialValue: groups)
        _selected = State(initialValue: Self.extraCopies(groups ?? []))
    }

    /// The files of the tab showing, group by group; nil while looking.
    private var shown: [[SourceFile]]? {
        switch tab {
        case .exact: groups?.map(\.files)
        case .similar: similar?.map(\.files)
        }
    }

    /// The tab showing's picked files.
    private var picked: Set<String> {
        get { tab == .exact ? selected : selectedSimilar }
        nonmutating set { if tab == .exact { selected = newValue } else { selectedSimilar = newValue } }
    }

    var body: some View {
        VStack(spacing: 0) {
            Picker(Words.shared.strings.duplicates, selection: $tab) {
                Text(Words.shared.strings.exactCopies).tag(Tab.exact)
                Text(Words.shared.strings.similarShots).tag(Tab.similar)
            }
            .pickerStyle(.segmented)
            .padding(.horizontal)
            .padding(.vertical, 8)
            Group {
                switch tab {
                case .exact: exact
                case .similar: similarShots
                }
            }
            .frame(maxHeight: .infinity)
        }
        .navigationTitle(Words.shared.strings.duplicates)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                Menu {
                    Button(Words.shared.strings.keepOldest) { smartSelect(.oldest) }
                    Button(Words.shared.strings.keepNewest) { smartSelect(.newest) }
                    Button(Words.shared.strings.keepLargest) { smartSelect(.largest) }
                    Divider()
                    Button(Words.shared.strings.clearSelection, role: .destructive) { picked = [] }
                } label: {
                    Label(Words.shared.strings.smartSelect, systemImage: "checklist")
                }
                .disabled(shown?.isEmpty ?? true)
            }
        }
        .safeAreaInset(edge: .bottom) {
            if let shown, !shown.isEmpty { bar(shown) }
        }
        .alert(Words.shared.strings.deleteFilesAsk(n: Int64(picked.count)), isPresented: $confirming) {
            Button(Words.shared.strings.delete_, role: .destructive) { Task { await delete() } }
            Button(Words.shared.CANCEL, role: .cancel) {}
        } message: {
            // Exact copies go for good; similar shots go where the system keeps deleted files.
            if tab == .exact { Text(Words.shared.strings.cantBeRecovered) }
        }
        .onChange(of: tab) {
            keepOne = false
            notDeleted = 0
        }
        .task {
            if groups == nil { await scan() }
        }
        .task(id: tab) {
            if tab == .similar, similar == nil, !similarFailed { await scanSimilar() }
        }
    }

    // MARK: Exact copies

    @ViewBuilder private var exact: some View {
        if failed {
            StateView(mood: .trouble, title: Words.shared.strings.couldntLookForDuplicates, message: Words.shared.strings.somethingWentWrongTryAgain) {
                Button(Words.shared.TRY_AGAIN) { Task { await scan() } }.buttonStyle(.primaryAction)
            }
        } else if let groups, groups.isEmpty {
            StateView(
                mood: .noMatch, title: Words.shared.strings.noDuplicatesFound,
                message: Words.shared.strings.noDuplicatesMessage)
        } else if let groups {
            List {
                Section {
                    Text(Words.shared.strings.couldBeFreed(size: Copy.bytes(groups.reduce(0) { $0 + $1.wastedBytes }))).font(.headline)
                } footer: {
                    Text(Words.shared.strings.comparesFilesNote)
                        .foregroundStyle(Color.primary).fixedSize(horizontal: false, vertical: true)
                }
                ForEach(groups, id: \.files.first!.uri) { group in
                    Section {
                        ForEach(group.files, id: \.uri) { file in row(file) }
                    } header: {
                        Text(Words.shared.strings.copiesEach(n: Int64(group.files.count), size: Copy.bytes(group.size)))
                            .foregroundStyle(Color.primary).fixedSize(horizontal: false, vertical: true)
                    }
                }
            }
        } else {
            StateView(mood: .walking, title: Words.shared.strings.lookingForCopies, message: Words.shared.strings.thisCanTakeAMinute) { ProgressView() }
        }
    }

    // MARK: Similar shots

    @ViewBuilder private var similarShots: some View {
        if similarFailed {
            StateView(mood: .trouble, title: Words.shared.strings.couldntLookForDuplicates, message: Words.shared.strings.somethingWentWrongTryAgain) {
                Button(Words.shared.TRY_AGAIN) { Task { await scanSimilar() } }.buttonStyle(.primaryAction)
            }
        } else if let similar, similar.isEmpty {
            StateView(mood: .noMatch, title: Words.shared.strings.noSimilarShotsFound, message: Words.shared.strings.similarShotsHint)
        } else if let similar {
            List {
                Section {
                    Text(Words.shared.strings.couldBeFreed(size: Copy.bytes(similar.reduce(0) { $0 + $1.wastedBytes }))).font(.headline)
                }
                ForEach(similar, id: \.files.first!.uri) { group in
                    Section {
                        ForEach(group.files, id: \.uri) { file in row(file) }
                    } header: {
                        Text(Words.shared.strings.similarShotsCount(n: Int64(group.files.count)))
                            .foregroundStyle(Color.primary).fixedSize(horizontal: false, vertical: true)
                    }
                }
            }
        } else {
            StateView(mood: .walking, title: Words.shared.strings.lookingForSimilarShots, message: Words.shared.strings.thisCanTakeAMinute) {
                ProgressView()
            }
        }
    }

    // MARK: Rows and the bar

    private func row(_ file: SourceFile) -> some View {
        let checked = picked.contains(file.uri)
        return HStack(spacing: 8) {
            Button {
                toggle(file.uri)
            } label: {
                HStack(spacing: 12) {
                    SelectionMark(on: checked)
                    FileRowView(file: file, subtitle: Words.shared.strings.folderAndDate(folder: file.folder, date: Format.date(Self.date(file))))
                }
            }
            .buttonStyle(.plain)
            .accessibilityElement(children: .combine)
            .accessibilityAddTraits(checked ? .isSelected : [])
            .accessibilityHint(checked ? Words.shared.strings.selectedToDeleteHint : Words.shared.strings.keptHint)
            // Look before deleting: copies often have identical thumbnails.
            Button {
                openFile(file)
            } label: {
                Image(systemName: "arrow.up.forward.square")
                    .frame(minWidth: 44, minHeight: 44).contentShape(Rectangle())
            }
            .buttonStyle(.borderless)
            .accessibilityLabel(Words.shared.strings.openNamed(name: file.name))
        }
    }

    private func bar(_ shown: [[SourceFile]]) -> some View {
        let chosen = picked
        let bytes = shown.joined().filter { chosen.contains($0.uri) }.reduce(Int64(0)) { $0 + max($1.size, 0) }
        return VStack(spacing: 8) {
            if keepOne { Text(Words.shared.strings.keepOneCopy).font(.footnote) }
            if notDeleted > 0 { Text(Words.shared.strings.filesWerentDeleted(n: Int64(notDeleted))).font(.footnote).foregroundStyle(.red) }
            Button {
                confirming = true
            } label: {
                Text(Words.shared.strings.deleteSelected(n: Int64(chosen.count), size: Copy.bytes(bytes))).frame(maxWidth: .infinity)
            }
            .buttonStyle(.primaryAction)
            .controlSize(.large)
            .disabled(chosen.isEmpty || deleting)
        }
        .padding()
        .background(.bar)
    }

    // MARK: Picking

    /// When a file was taken, else last changed.
    private static func date(_ file: SourceFile) -> Int64 { file.takenAt?.int64Value ?? file.modifiedAt }

    /// Every copy but the oldest; files arrive oldest first.
    private static func extraCopies(_ groups: [DuplicateGroup]) -> Set<String> {
        Set(groups.flatMap { $0.files.dropFirst().map(\.uri) })
    }

    /// Every file but the one `keep` chooses in each group, so no group is ever picked whole.
    static func smartPick(_ groups: [[SourceFile]], keep: Keep) -> Set<String> {
        var out = Set<String>()
        for files in groups where files.count > 1 {
            let kept: SourceFile? =
                switch keep {
                // Files arrive oldest first; min and max keep the first of a tie, so a tie keeps the oldest, or for
                // Keep newest the newest.
                case .oldest: files.min { date($0) < date($1) }
                case .newest: files.reversed().max { date($0) < date($1) }
                case .largest: files.max { $0.size < $1.size }
                }
            for file in files where file.uri != kept?.uri { out.insert(file.uri) }
        }
        return out
    }

    private func smartSelect(_ keep: Keep) {
        picked = Self.smartPick(shown ?? [], keep: keep)
        keepOne = false
    }

    /// Never selects the last kept file in a group: deleting every one would lose the picture or the file.
    private func toggle(_ uri: String) {
        var chosen = picked
        if chosen.remove(uri) != nil {
            picked = chosen
            keepOne = false
            return
        }
        let group = shown?.first { $0.contains { $0.uri == uri } }
        if let group, group.allSatisfy({ $0.uri == uri || chosen.contains($0.uri) }) {
            keepOne = true
        } else {
            chosen.insert(uri)
            picked = chosen
            keepOne = false
        }
    }

    // MARK: Looking and deleting

    private func scan() async {
        guard let retriever = model.services?.retriever else {
            groups = []
            return
        }
        failed = false
        groups = nil
        do {
            let found = try await retriever.duplicates(minSize: Self.minSize)
            selected = Self.extraCopies(found)
            groups = found
        } catch {
            failed = true
        }
    }

    private func scanSimilar() async {
        guard let retriever = model.services?.retriever else {
            similar = []
            return
        }
        similarFailed = false
        similar = nil
        do {
            let found = try await retriever.findSimilarPhotos()
            guard !Task.isCancelled else { return }
            selectedSimilar = []
            similar = found
        } catch {
            if !Task.isCancelled { similarFailed = true }
        }
    }

    private func delete() async {
        guard let services = model.services else { return }
        deleting = true
        let gone: Set<String>
        let asked: Int
        switch tab {
        case .exact:
            asked = selected.count
            // Only copies that still match the kept file go; the rest count as not deleted.
            let copies = (try? await services.retriever.verifiedCopies(groups: groups ?? [], selected: selected)) ?? []
            // For good, not to the trash: this screen is for freeing space.
            gone = await FileActions.remove(copies, folders: services.folders, permanently: true)
            groups = groups?
                .map { DuplicateGroup(size: $0.size, files: $0.files.filter { !gone.contains($0.uri) }) }
                .filter { $0.files.count >= 2 }
            selected.subtract(gone)
        case .similar:
            asked = selectedSimilar.count
            // Not the same file, so to the trash or Recently Deleted, where a wrong pick can still be undone.
            gone = await FileActions.remove(Array(selectedSimilar), folders: services.folders)
            similar = similar?
                .map { SimilarGroup(files: $0.files.filter { !gone.contains($0.uri) }, maxSimilarity: $0.maxSimilarity) }
                .filter { $0.files.count >= 2 }
            selectedSimilar.subtract(gone)
        }
        // The next reading round drops the deleted files from the index.
        services.retriever.notifyChanged()
        model.wake()
        notDeleted = asked - gone.count
        deleting = false
    }
}

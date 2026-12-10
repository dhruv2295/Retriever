import CoreSpotlight
import RetrieverCore
import SwiftUI
import UniformTypeIdentifiers

/// Pages pushed on Home's stack.
enum Route: Hashable {
    case status, setup, settings
    case files(FileQuery)
    case folders, duplicates
    case view(Viewing)
}

/// Setup until the person has given Retriever something to read and chosen to go on, then Home.
struct RootView: View {
    let model: AppModel
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    /// The pages over Home; the first one that has a sidebar item selects it.
    @State private var path: [Route]
    /// Home was shown this session; setup is decided once, not again when access changes.
    @State private var homeShown = false
    /// ⌘F asked for the search field and Home hasn't raised it yet.
    @State private var searchRequested = false
    /// A file another app opened in Retriever, readable while its page is on the stack.
    @State private var opened: Opened?

    private struct Opened {
        let url: URL
        let route: Route
        /// Opened in place: its security scope is ours to close.
        let scoped: Bool
    }

    init(model: AppModel) {
        self.model = model
        _path = State(initialValue: Self.initialPath)
    }

    var body: some View {
        content
            // Here, not on Home, so a file that launches the app isn't lost before Home shows; the stack shows it then.
            .onOpenURL(perform: openFromElsewhere)
            .onChange(of: path) { _, now in
                if let opened, !now.contains(opened.route) { close() }
            }
            .modifier(FileActionsHost(model: model))
            .environment(model)
            .environment(\.services, model.services)
            #if DEBUG
                .preferredColorScheme(
                    CommandLine.arguments.contains("-ui-testing") ? (DebugRoute.arg("-ui-appearance") == "dark" ? .dark : .light) : nil
                )
                .transaction {
                    if CommandLine.arguments.contains("-ui-testing") {
                        $0.animation = nil
                        $0.disablesAnimations = true
                    }
                }
            #endif
    }

    @ViewBuilder private var content: some View {
        #if DEBUG
            if let route = DebugRoute.current {
                route.screen(model, path: $path).readableSetup(route.rawValue.hasPrefix("setup."))
            } else if let route = DebugRoute.live {
                home { route.liveScreen(model) }
            } else {
                main
            }
        #else
            main
        #endif
    }

    @ViewBuilder private var main: some View {
        // Nil for the moment before core has read setup's state: neither screen is known yet. Once Home shows it stays
        // for the session, as on Android: access lost meanwhile is Home's status to explain, not a return to setup.
        let inHome = homeShown ? true : model.setup.map { !$0.showSetup }
        Group {
            if inHome == true {
                home { SearchView(model: model) }
                    // A search from Shortcuts or Siri shows over whatever page was open: back to Search first (on iPad
                    // the empty path selects it), where SearchView takes the words.
                    .onChange(of: LaunchQuery.shared.pending, initial: true) { _, pending in
                        if pending?.isEmpty == false { path = [] }
                    }
                    // So do "Find similar" from a photo and "Search in this folder".
                    .onChange(of: model.searchHandoff) { _, handoff in
                        if handoff != nil { path = [] }
                    }
                    // A starred file or saved search tapped in the system's Spotlight.
                    .onContinueUserActivity(CSSearchableItemActionType, perform: openFromSpotlight)
                    .transition(.opacity)
            } else if inHome == false {
                SetupView(model: model).readableSetup(true).transition(.opacity)
            } else {
                Color(.systemBackground).ignoresSafeArea()
            }
        }
        // Setup gives way to Home with a fade, or at once with Reduce Motion.
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.3), value: inHome)
        .onChange(of: inHome, initial: true) { _, now in
            if now == true { homeShown = true }
        }
    }

    /// "Open in Retriever" from another app or Files: the file alone, over whatever page was open, outside the index.
    private func openFromElsewhere(_ url: URL) {
        // The Search widget's link (Info.plist's URL type): Search, as the quick action opens it.
        if url.scheme == "app.retriever" {
            if url.host() == "search" { LaunchQuery.shared.quickAction = LaunchQuery.search }
            return
        }
        guard url.isFileURL else { return }
        if let opened { path.removeAll { $0 == opened.route } }
        close()
        let name = url.lastPathComponent
        let mime =
            UTType(filenameExtension: url.pathExtension)?.preferredMIMEType ?? FileRules.shared.mimeForExtension(ext: url.pathExtension)
            ?? "application/octet-stream"
        let kind = FileRules.shared.classify(mime: mime, relativePath: "", name: name)
        let file = SourceFile(uri: url.absoluteString, name: name, folder: "", mime: mime, kind: kind, size: 0, modifiedAt: 0, takenAt: nil)
        let route = Route.view(kind == .photo || kind == .screenshot ? .photos([file], index: 0) : viewing(file, locator: "", words: []))
        opened = Opened(url: url, route: route, scoped: url.startAccessingSecurityScopedResource())
        path.append(route)
    }

    private func close() {
        guard let opened else { return }
        self.opened = nil
        // A copy another app sent (AirDrop, Mail's "Open in") stays in Documents/Inbox: it's the only copy here, and
        // Retriever lists Documents as the person's own files.
        if opened.scoped { opened.url.stopAccessingSecurityScopedResource() }
    }

    private func openFromSpotlight(_ activity: NSUserActivity) {
        guard let id = activity.userInfo?[CSSearchableItemActivityIdentifier] as? String, let target = SpotlightIndex.target(id) else { return }
        switch target {
        case .search(let phrase):
            LaunchQuery.shared.pending = phrase
        case .file(let uri):
            guard let retriever = model.services?.retriever else { return }
            Task {
                guard let stored = try? await retriever.storedFile(uri: uri) else { return }
                path = [.view(viewing(stored.file, locator: "", words: []))]
            }
        }
    }

    /// Sidebar and detail when there is room; collapsed to Home's single stack on iPhone and in narrow windows.
    private func home<Root: View>(@ViewBuilder root: () -> Root) -> some View {
        SplitRoot(model: model, path: $path, home: root)
            .environment(\.searchRequest, $searchRequested)
            // The menu bar's and the keyboard's Search and Settings act on this window (RetrieverCommands).
            .focusedSceneValue(
                \.windowCommands,
                WindowCommands(
                    search: {
                        path = []
                        searchRequested = true
                    }, settings: { path = [.settings] })
            )
            // "Find photos like this" from Shortcuts; without search by meaning there is nothing to match it with.
            .onChange(of: LaunchQuery.shared.photo, initial: true) { _, photo in
                guard let photo else { return }
                LaunchQuery.shared.photo = nil
                if model.meaningSearch { model.searchHandoff = .photo(photo) } else { path = [] }
            }
            // A Home Screen quick action: Search with its field raised, or Starred, as Home's own section opens it.
            .onChange(of: LaunchQuery.shared.quickAction, initial: true) { _, action in
                guard let action else { return }
                LaunchQuery.shared.quickAction = nil
                if action == LaunchQuery.starred {
                    path = [.files(FileQuery(title: Words.shared.strings.starredSection, starredOnly: true))]
                } else {
                    path = []
                    searchRequested = true
                }
            }
    }

    private static var initialPath: [Route] {
        #if DEBUG
            if let route = DebugRoute.live, !route.path.isEmpty { return route.path }
            if let route = DebugRoute.openOnLaunch { return [route] }
        #endif
        return []
    }
}

extension View {
    /// Setup reads as a column, not a stretched phone screen, on an iPad.
    @ViewBuilder fileprivate func readableSetup(_ on: Bool) -> some View {
        if on {
            frame(maxWidth: 640).frame(maxWidth: .infinity).background(Color(.systemBackground))
        } else {
            self
        }
    }
}

/// Home's navigation stack: every page, plus opening files at their match.
struct AppStack<Root: View>: View {
    let model: AppModel
    @Binding var path: [Route]
    /// The first page, when the sidebar lists it: at regular width the sidebar is its way back, so it has no Back.
    private let sidebarPage: Route?
    @Environment(\.horizontalSizeClass) private var sizeClass
    private let root: Root

    init(model: AppModel, path: Binding<[Route]>, sidebarPage: Route? = nil, @ViewBuilder root: () -> Root) {
        self.model = model
        _path = path
        self.sidebarPage = sidebarPage
        self.root = root()
    }

    var body: some View {
        NavigationStack(path: $path) {
            pageEnvironment(root).navigationDestination(for: Route.self) { route in
                // Keyed by route: a file opened from another app replaces the page in one update, and the reused Quick
                // Look page kept showing the previous file.
                pageEnvironment(destination(route)).navigationBarBackButtonHidden(sizeClass == .regular && route == sidebarPage)
                    .id(route)
            }
        }
    }

    /// Set on each page, not on the stack: in a split view's detail column a pushed page doesn't inherit what is set
    /// around the stack, so a list pushed from the sidebar on iPad had the default, do-nothing openFile.
    private func pageEnvironment(_ page: some View) -> some View {
        page
            .environment(model)
            .environment(\.services, model.services)
            .environment(
                \.openFile,
                OpenFile { file, locator, words, among in
                    path.append(Route.view(viewing(file, locator: locator, words: words, among: among)))
                }
            )
            .environment(\.showFolder, ShowFolder { file in { path.append(.files(.folder(file.folder))) } })
            .environment(\.searchInFolder, SearchInFolder { folder in model.searchHandoff = .folder(folder) })
    }

    @ViewBuilder private func destination(_ route: Route) -> some View {
        switch route {
        case .status:
            StatusView(model: model)
        case .setup:
            SetupView(model: model) { path = [] }
                .navigationTitle(Words.shared.strings.setupTitle)
                .navigationBarTitleDisplayMode(.inline)
        case .settings:
            SettingsView(model: model)
        case .files(let query):
            FileListView(query: query, services: model.services)
        case .folders:
            FoldersView(model: model)
        case .duplicates:
            DuplicatesView(model: model)
        case .view(let v):
            viewer(v)
        }
    }
}

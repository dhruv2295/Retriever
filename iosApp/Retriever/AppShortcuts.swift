import AppIntents
import Observation

/// What Shortcuts, Siri or a Home Screen quick action handed in; Home takes each and clears it.
@Observable @MainActor
final class LaunchQuery {
    static let shared = LaunchQuery()
    var pending: String?
    /// An image to find photos like.
    var photo: Data?
    /// A quick action's type, from Info.plist's UIApplicationShortcutItems.
    var quickAction: String?
    /// The quick action, widget and control that open Search.
    static let search = "app.retriever.search"
    /// The quick action that opens Starred.
    static let starred = "app.retriever.starred"
}

struct SearchIntent: AppIntent {
    static let title: LocalizedStringResource = "Search Retriever"
    static let description = IntentDescription("Search your files and photos by what is inside them.")
    static let openAppWhenRun = true

    @Parameter(title: "Search for") var query: String

    @MainActor func perform() async throws -> some IntentResult {
        LaunchQuery.shared.pending = query.trimmingCharacters(in: .whitespacesAndNewlines)
        return .result()
    }
}

/// The Control Center button (iOS/Shared): Search with its field raised, as the Home Screen quick action opens it.
extension OpenSearchIntent {
    @MainActor func perform() async throws -> some IntentResult {
        LaunchQuery.shared.quickAction = LaunchQuery.search
        return .result()
    }
}

struct FindSimilarPhotosIntent: AppIntent {
    static let title: LocalizedStringResource = "Find Photos Like This"
    static let description = IntentDescription("Find the photos in Retriever that look like this one.")
    static let openAppWhenRun = true

    @Parameter(title: "Photo", supportedTypeIdentifiers: ["public.image"]) var photo: IntentFile

    @MainActor func perform() async throws -> some IntentResult {
        LaunchQuery.shared.photo = photo.data
        return .result()
    }
}

struct RetrieverShortcuts: AppShortcutsProvider {
    static var appShortcuts: [AppShortcut] {
        AppShortcut(
            intent: SearchIntent(),
            phrases: ["Search \(.applicationName)"],
            shortTitle: "Search",
            systemImageName: "magnifyingglass"
        )
        AppShortcut(
            intent: FindSimilarPhotosIntent(),
            phrases: ["Find photos like this in \(.applicationName)"],
            shortTitle: "Find Photos Like This",
            systemImageName: "photo.badge.magnifyingglass"
        )
    }
}

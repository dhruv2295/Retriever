import AppIntents

// In both the app and the widget extension: a control opens the app only when its intent is a member of both
// (WidgetKit, "Creating controls to perform actions across the system"). Each target supplies perform(): the app's
// raises Search, the extension's is never run, since the system runs an OpenIntent in the app.

/// Opens Retriever on Search, for the Control Center button.
struct OpenSearchIntent: OpenIntent {
    static let title: LocalizedStringResource = "Open Search"

    @Parameter(title: "Screen", default: .search) var target: RetrieverScreen
}

enum RetrieverScreen: String, AppEnum {
    case search

    static let typeDisplayRepresentation: TypeDisplayRepresentation = "Screen"
    static let caseDisplayRepresentations: [RetrieverScreen: DisplayRepresentation] = [.search: "Search"]
}

// Shapes follow Apple's WidgetKit articles "Creating a widget extension", "Linking to specific app scenes from your
// widget or Live Activity" and "Creating controls to perform actions across the system".
// Content-free on purpose: no App Group, no index, nothing from the library.

import AppIntents
import SwiftUI
import WidgetKit

@main
struct RetrieverWidgets: WidgetBundle {
    var body: some Widget {
        SearchWidget()
        if #available(iOS 18.0, *) { SearchControl() }
    }
}

/// A Home Screen widget that opens Retriever on Search.
struct SearchWidget: Widget {
    var body: some WidgetConfiguration {
        StaticConfiguration(kind: "app.retriever.search", provider: Provider()) { _ in
            VStack(alignment: .leading) {
                Image(systemName: "magnifyingglass").font(.title.weight(.semibold))
                Spacer()
                Text("Search").font(.headline)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .leading)
            .containerBackground(.fill.tertiary, for: .widget)
            // The app's URL type; RootView opens Search for it.
            .widgetURL(URL(string: "app.retriever://search"))
        }
        .configurationDisplayName("Search Retriever")
        .description("Open Retriever ready to search.")
        .supportedFamilies([.systemSmall])
    }

    struct Provider: TimelineProvider {
        func placeholder(in context: Context) -> Entry { Entry(date: .now) }
        func getSnapshot(in context: Context, completion: @escaping (Entry) -> Void) { completion(Entry(date: .now)) }
        func getTimeline(in context: Context, completion: @escaping (Timeline<Entry>) -> Void) {
            completion(Timeline(entries: [Entry(date: .now)], policy: .never))
        }
    }

    struct Entry: TimelineEntry {
        let date: Date
    }
}

/// A Control Center, Lock Screen and Action button control that opens Retriever on Search.
@available(iOS 18.0, *)
struct SearchControl: ControlWidget {
    var body: some ControlWidgetConfiguration {
        StaticControlConfiguration(kind: "app.retriever.search-control") {
            ControlWidgetButton(action: OpenSearchIntent()) {
                Label("Search Retriever", systemImage: "magnifyingglass")
            }
        }
        .displayName("Search Retriever")
        .description("Open Retriever ready to search.")
    }
}

extension OpenSearchIntent {
    /// Never runs here: the system opens the app and runs the app's copy.
    func perform() async throws -> some IntentResult { .result() }
}

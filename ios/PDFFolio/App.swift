import SwiftUI

@main
struct PDFFolioApp: App {
    @StateObject private var store = Store()
    @Environment(\.scenePhase) private var phase

    init() {
        #if DEBUG
        if Demo.on { Demo.fill() }
        #endif
        UIView.appearance(whenContainedInInstancesOf: [UIAlertController.self]).tintColor = UIColor(Color.brand)
        // The bookish title of the Android app; everything else uses the iOS system font.
        if let f = UIFont(name: "PTSerif-Bold", size: 34) {
            UINavigationBar.appearance().largeTitleTextAttributes = [.font: UIFontMetrics(forTextStyle: .largeTitle).scaledFont(for: f, maximumPointSize: 44)]
        }
    }

    var body: some Scene {
        WindowGroup {
            RootView()
                .environmentObject(store)
                .tint(.brand)
                #if DEBUG
                .preferredColorScheme(Demo.dark ? .dark : nil)
                #endif
                .onChange(of: phase) { _, p in if p == .active { store.refresh() } }
        }
    }
}

enum Route: Hashable {
    case reader(URL, page: Int?)
    case audiobook(URL)
}

struct EditTarget: Identifiable {
    let id = UUID()
    let source: URL
    /// Where Save writes to (a PDF opened from another app is saved into the library).
    let target: URL
    var ai = false
}

struct RootView: View {
    @EnvironmentObject var store: Store
    @State private var path: [Route] = []

    var body: some View {
        NavigationStack(path: $path) {
            HomeView(path: $path)
                .navigationDestination(for: Route.self) { r in
                    switch r {
                    case let .reader(url, page): ReaderView(url: url, startPage: page)
                    case let .audiobook(folder): AudiobookPlayerView(folder: folder, path: $path)
                    }
                }
        }
        .onOpenURL { url in if let f = store.receive(url) { path = [.reader(f, page: nil)] } }
        .alert("PDF Folio", isPresented: Binding(get: { store.message != nil }, set: { if !$0 { store.message = nil } })) {
            Button("OK", role: .cancel) {}
        } message: { Text(store.message ?? "") }
    }
}

extension Color {
    /// The Android app's indigo, lighter in dark mode.
    static let brand = Color(UIColor { $0.userInterfaceStyle == .dark ? UIColor(rgb: 0x9D96FF) : UIColor(rgb: 0x4338CA) })
    /// The warm coral accent of the Android app.
    static let coral = Color(red: 0xE2 / 255, green: 0x55 / 255, blue: 0x3F / 255)
}

extension UIColor {
    convenience init(rgb: Int, alpha: CGFloat = 1) {
        self.init(red: CGFloat((rgb >> 16) & 255) / 255, green: CGFloat((rgb >> 8) & 255) / 255, blue: CGFloat(rgb & 255) / 255, alpha: alpha)
    }
    var rgb: Int {
        var r: CGFloat = 0, g: CGFloat = 0, b: CGFloat = 0, a: CGFloat = 0
        getRed(&r, green: &g, blue: &b, alpha: &a)
        func c(_ v: CGFloat) -> Int { Int((min(max(v, 0), 1) * 255).rounded()) }
        return c(r) << 16 | c(g) << 8 | c(b)
    }
}

struct ShareSheet: UIViewControllerRepresentable {
    let items: [Any]
    func makeUIViewController(context: Context) -> UIActivityViewController { UIActivityViewController(activityItems: items, applicationActivities: nil) }
    func updateUIViewController(_ c: UIActivityViewController, context: Context) {}
}

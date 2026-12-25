import SwiftUI
import UIKit

final class AppDelegate: NSObject, UIApplicationDelegate {
    func application(
        _ application: UIApplication,
        handleEventsForBackgroundURLSession identifier: String,
        completionHandler: @escaping () -> Void
    ) {
        DownloadManager.shared.registerBackgroundCompletionHandler(completionHandler, for: identifier)
    }
}

@main
struct GoMusicApp: App {
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var appDelegate
    @StateObject private var store = AppStore()

    var body: some Scene {
        WindowGroup {
            RootView()
                .environmentObject(store)
                .environmentObject(store.player)
                .environmentObject(store.downloads)
                .environmentObject(store.localAudio)
                .task { store.bootstrap() }
                .preferredColorScheme(store.preferredColorScheme)
        }
    }
}

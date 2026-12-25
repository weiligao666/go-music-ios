import SwiftUI

/// 兼容旧入口的薄封装，统一委托至 `NowPlayingView`。
struct PlayerSheet: View {
    @EnvironmentObject private var store: AppStore
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NowPlayingView(
            onCollapse: {
                store.showPlayerSheet = false
                store.showNowPlaying = false
                dismiss()
            },
            onOpenSearch: {
                store.showPlayerSheet = false
                dismiss()
                store.showSearchPage = true
            }
        )
    }
}

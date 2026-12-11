import SwiftUI

struct RootView: View {
    @EnvironmentObject private var store: AppStore
    @EnvironmentObject private var player: PlayerEngine
    @EnvironmentObject private var downloads: DownloadManager
    @State private var selectedTab = 0

    var body: some View {
        ZStack(alignment: .bottom) {
            TabView(selection: $selectedTab) {
                SearchView()
                    .tabItem { Label("搜索", systemImage: "magnifyingglass") }
                    .tag(0)
                LibraryView()
                    .tabItem { Label("音乐库", systemImage: "heart.text.square") }
                    .tag(1)
                DownloadsView()
                    .tabItem { Label("下载", systemImage: "arrow.down.circle") }
                    .badge(downloads.activeCount)
                    .tag(2)
                SettingsView()
                    .tabItem { Label("设置", systemImage: "slider.horizontal.3") }
                    .tag(3)
            }
            .safeAreaInset(edge: .bottom) {
                if player.hasTrack { MiniPlayerBar().padding(.bottom, 4) }
            }
        }
        .sheet(isPresented: $store.showPlayerSheet) {
            PlayerSheet()
                .environmentObject(store)
                .environmentObject(player)
                .environmentObject(downloads)
                .presentationDragIndicator(.visible)
        }
    }
}

struct MiniPlayerBar: View {
    @EnvironmentObject private var player: PlayerEngine
    @EnvironmentObject private var store: AppStore

    var body: some View {
        Button {
            store.showPlayerSheet = true
        } label: {
            HStack(spacing: 12) {
                ArtworkView(url: player.currentSong?.cover ?? "", size: 40)
                VStack(alignment: .leading, spacing: 2) {
                    HStack(spacing: 6) {
                        Text(player.currentSong?.name ?? "未在播放")
                            .font(.subheadline.weight(.medium))
                            .lineLimit(1)
                        if !player.playbackSourceBadge.isEmpty {
                            Text(player.isPlayingOfflineLocal ? "离线" : "缓存")
                                .font(.system(size: 9, weight: .semibold))
                                .padding(.horizontal, 4)
                                .padding(.vertical, 1)
                                .background(
                                    (player.isPlayingOfflineLocal ? Color.green : Color.accentColor).opacity(0.16),
                                    in: Capsule()
                                )
                                .foregroundStyle(player.isPlayingOfflineLocal ? .green : Color.accentColor)
                        }
                    }
                    Text(player.activeLineText ?? player.currentSong?.artist ?? "")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                }
                Spacer()
                Button {
                    player.toggle()
                } label: {
                    Image(systemName: player.isPlaying ? "pause.fill" : "play.fill")
                        .font(.title3)
                        .frame(width: 36, height: 36)
                }
                .buttonStyle(.plain)
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 8)
            .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
            .overlay(alignment: .bottom) {
                if player.duration > 0 {
                    GeometryReader { geo in
                        Capsule()
                            .fill(Color.accentColor)
                            .frame(width: geo.size.width * min(1, max(0, player.position / player.duration)), height: 2)
                            .frame(maxHeight: .infinity, alignment: .bottom)
                    }
                }
            }
            .padding(.horizontal, 8)
        }
        .buttonStyle(.plain)
    }
}

struct ArtworkView: View {
    let url: String
    let size: CGFloat

    var body: some View {
        Group {
            if let link = URL(string: url), !url.isEmpty {
                AsyncImage(url: link) { phase in
                    switch phase {
                    case .success(let image):
                        image.resizable().scaledToFill()
                    default:
                        placeholder
                    }
                }
            } else {
                placeholder
            }
        }
        .frame(width: size, height: size)
        .clipShape(RoundedRectangle(cornerRadius: size * 0.2, style: .continuous))
    }

    private var placeholder: some View {
        ZStack {
            Color.secondary.opacity(0.15)
            Image(systemName: "music.note")
                .font(.system(size: size * 0.4))
                .foregroundStyle(.secondary)
        }
    }
}

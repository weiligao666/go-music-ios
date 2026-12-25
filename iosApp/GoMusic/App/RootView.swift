import SwiftUI

/// 疾风节拍（Pace）主导航壳（对齐安卓 v1.8.1 / v1.8.5 / v1.8.6）：
/// - 启动：Sonic Pulse 矢量开屏 → 自动续播 → 直达全屏播放页 `NowPlayingView`；
/// - 收起全屏播放页进入固定 4 标签底栏：**发现 / 下载 / 音乐库 / 设置** + 悬浮 `MiniPlayerBar`；
/// - 播放页右上角与发现页顶部均直达独立全屏搜索页，返回无缝回到播放页。
struct RootView: View {
    @EnvironmentObject private var store: AppStore
    @EnvironmentObject private var player: PlayerEngine
    @EnvironmentObject private var downloads: DownloadManager
    @EnvironmentObject private var localAudio: LocalAudioStore
    @Environment(\.colorScheme) private var colorScheme

    var body: some View {
        ZStack {
            // 1) 底层 4 标签主界（发现 / 下载 / 音乐库 / 设置）
            TabView(selection: $store.selectedTab) {
                DiscoverView()
                    .tabItem { Label("发现", systemImage: "sparkles") }
                    .tag(0)
                DownloadsView()
                    .tabItem { Label("下载", systemImage: "arrow.down.circle") }
                    .badge(downloads.activeCount)
                    .tag(1)
                LibraryView()
                    .tabItem { Label("音乐库", systemImage: "music.note.house") }
                    .tag(2)
                SettingsView()
                    .tabItem { Label("设置", systemImage: "slider.horizontal.3") }
                    .tag(3)
            }
            .tint(Pace.primary(for: colorScheme))
            .safeAreaInset(edge: .bottom) {
                if player.hasTrack && !store.showNowPlaying {
                    MiniPlayerBar()
                        .padding(.bottom, 54)
                }
            }

            // 2) 启动直达的全屏播放页（收起即露出 4 标签底栏）
            if store.showNowPlaying {
                NowPlayingView(
                    onCollapse: {
                        withAnimation(.spring(response: 0.34, dampingFraction: 0.88)) {
                            store.showNowPlaying = false
                        }
                    },
                    onOpenSearch: {
                        store.showSearchPage = true
                    }
                )
                .transition(.move(edge: .bottom))
                .zIndex(10)
            }

            // 3) 全局轻提示 Toast
            if let toast = store.statusText, !toast.isEmpty {
                VStack {
                    Text(toast)
                        .font(.caption.weight(.medium))
                        .foregroundStyle(.white)
                        .padding(.horizontal, 14)
                        .padding(.vertical, 9)
                        .background(Pace.ink.opacity(0.92), in: Capsule())
                        .shadow(radius: 8, y: 4)
                        .padding(.top, 56)
                        .padding(.horizontal, 20)
                        .onTapGesture { store.statusText = nil }
                    Spacer()
                }
                .transition(.opacity.combined(with: .move(edge: .top)))
                .zIndex(30)
            }

            // 4) Sonic Pulse 矢量声波开屏（结束后触发自动播放）
            if store.showLaunchSplash {
                LaunchSplashView {
                    store.onLaunchSplashFinished()
                }
                .zIndex(50)
            }
        }
        .animation(.easeInOut(duration: 0.22), value: store.statusText)
        .fullScreenCover(isPresented: $store.showSearchPage) {
            SearchView(onClose: { store.showSearchPage = false })
                .environmentObject(store)
                .environmentObject(player)
                .environmentObject(downloads)
                .environmentObject(localAudio)
        }
    }
}

struct MiniPlayerBar: View {
    @EnvironmentObject private var player: PlayerEngine
    @EnvironmentObject private var store: AppStore
    @Environment(\.colorScheme) private var colorScheme

    var body: some View {
        HStack(spacing: 10) {
            Button {
                withAnimation(.spring(response: 0.34, dampingFraction: 0.88)) {
                    store.showNowPlaying = true
                }
            } label: {
                HStack(spacing: 10) {
                    ArtworkView(url: player.currentSong?.cover ?? "", size: 42)
                    VStack(alignment: .leading, spacing: 2) {
                        HStack(spacing: 6) {
                            Text(player.currentSong?.name ?? "未在播放")
                                .font(.subheadline.weight(.semibold))
                                .foregroundStyle(.primary)
                                .lineLimit(1)
                            if let src = player.currentSong?.source, !src.isEmpty {
                                SourcePill(sourceId: src, compact: true)
                            }
                        }
                        Text(player.activeLineText ?? player.currentSong?.artist ?? "")
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                    }
                    Spacer(minLength: 4)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)

            Button {
                player.toggle()
            } label: {
                Image(systemName: player.isPlaying ? "pause.fill" : "play.fill")
                    .font(.headline)
                    .foregroundStyle(Pace.primary(for: colorScheme))
                    .frame(width: 34, height: 34)
                    .background(Pace.primary(for: colorScheme).opacity(0.12), in: Circle())
            }
            .buttonStyle(.plain)

            Button {
                player.next(userInitiated: true)
            } label: {
                Image(systemName: "forward.end.fill")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .frame(width: 30, height: 34)
            }
            .buttonStyle(.plain)
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 8)
        .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 16, style: .continuous)
                .stroke(Pace.primary(for: colorScheme).opacity(0.14), lineWidth: 0.8)
        )
        .overlay(alignment: .bottom) {
            if player.duration > 0 {
                GeometryReader { geo in
                    Capsule()
                        .fill(Pace.primary(for: colorScheme))
                        .frame(width: geo.size.width * min(1, max(0, player.position / player.duration)), height: 2.5)
                        .frame(maxHeight: .infinity, alignment: .bottom)
                }
                .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
            }
        }
        .shadow(color: .black.opacity(colorScheme == .dark ? 0.35 : 0.08), radius: 10, y: 4)
        .padding(.horizontal, 12)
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
        .clipShape(RoundedRectangle(cornerRadius: size * 0.18, style: .continuous))
    }

    private var placeholder: some View {
        ZStack {
            LinearGradient(
                colors: [Pace.cobalt.opacity(0.24), Pace.ink.opacity(0.18)],
                startPoint: .topLeading,
                endPoint: .bottomTrailing
            )
            Image(systemName: "music.note")
                .font(.system(size: size * 0.38, weight: .semibold))
                .foregroundStyle(Pace.cobalt.opacity(0.75))
        }
    }
}

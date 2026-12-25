import SwiftUI

/// 音乐库页（对齐安卓 v1.8.8）：
/// - 累计听歌卡片 + 我喜欢的音乐 + 自建歌单（支持新建/重命名/删除与完整详情页排序/批量）+ 订阅的英文播客与绑定歌单 + 最近播放；
/// - 本地音频已按 v1.8.8 规范统一合并至「下载 → 本地音频」标签页，此处不再重复罗列。
struct LibraryView: View {
    @EnvironmentObject private var store: AppStore
    @EnvironmentObject private var downloads: DownloadManager
    @Environment(\.colorScheme) private var colorScheme

    @State private var newCollectionName = ""
    @State private var showCreateAlert = false
    @State private var renamingCollection: CollectionDTO?
    @State private var renameText = ""
    @State private var navPath: [DetailPageTarget] = []

    var body: some View {
        NavigationStack(path: $navPath) {
            List {
                // 听歌统计 + 快捷入口卡片
                Section {
                    HStack(spacing: 12) {
                        ZStack {
                            RoundedRectangle(cornerRadius: 12, style: .continuous)
                                .fill(
                                    LinearGradient(
                                        colors: [Pace.cobalt, Pace.ink],
                                        startPoint: .topLeading,
                                        endPoint: .bottomTrailing
                                    )
                                )
                                .frame(width: 44, height: 44)
                            Image(systemName: "waveform.path.ecg")
                                .foregroundStyle(Pace.volt)
                                .font(.headline)
                        }
                        VStack(alignment: .leading, spacing: 2) {
                            Text("累计收听")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                            Text(listenSummary)
                                .font(.headline.monospacedDigit())
                        }
                        Spacer()
                        Button {
                            store.selectedTab = 1
                        } label: {
                            VStack(alignment: .trailing, spacing: 2) {
                                Text("本地音频")
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                                Text("\(store.localAudio.songs.count) 首 ›")
                                    .font(.caption.weight(.semibold))
                                    .foregroundStyle(Pace.primary(for: colorScheme))
                            }
                        }
                        .buttonStyle(.plain)
                    }
                    .padding(.vertical, 2)
                }

                // 我喜欢的音乐 + 最近播放快捷入口
                Section("常用曲库") {
                    Button {
                        navPath.append(.favorites)
                    } label: {
                        HStack(spacing: 12) {
                            Image(systemName: "heart.fill")
                                .font(.headline)
                                .foregroundStyle(.white)
                                .frame(width: 38, height: 38)
                                .background(Color(hex: 0xC8244D), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                            VStack(alignment: .leading, spacing: 2) {
                                Text("我喜欢的音乐").font(.subheadline.weight(.semibold)).foregroundStyle(.primary)
                                Text("\(store.favorites.count) 首收藏").font(.caption2).foregroundStyle(.secondary)
                            }
                            Spacer()
                            if !store.favorites.isEmpty {
                                Button {
                                    store.playQueue(store.favorites, startIndex: 0)
                                } label: {
                                    Image(systemName: "play.circle.fill")
                                        .font(.title3)
                                        .foregroundStyle(Pace.primary(for: colorScheme))
                                }
                                .buttonStyle(.plain)
                            }
                            Image(systemName: "chevron.right").font(.caption).foregroundStyle(.tertiary)
                        }
                    }

                    Button {
                        navPath.append(.recent)
                    } label: {
                        HStack(spacing: 12) {
                            Image(systemName: "clock.arrow.circlepath")
                                .font(.headline)
                                .foregroundStyle(.white)
                                .frame(width: 38, height: 38)
                                .background(Pace.cobalt, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                            VStack(alignment: .leading, spacing: 2) {
                                Text("最近播放").font(.subheadline.weight(.semibold)).foregroundStyle(.primary)
                                Text("\(store.recentPlayed.count) 首历史记录").font(.caption2).foregroundStyle(.secondary)
                            }
                            Spacer()
                            if !store.recentPlayed.isEmpty {
                                Button {
                                    store.playQueue(store.recentPlayed, startIndex: 0)
                                } label: {
                                    Image(systemName: "play.circle.fill")
                                        .font(.title3)
                                        .foregroundStyle(Pace.primary(for: colorScheme))
                                }
                                .buttonStyle(.plain)
                            }
                            Image(systemName: "chevron.right").font(.caption).foregroundStyle(.tertiary)
                        }
                    }
                }

                // 自建歌单
                Section {
                    ForEach(store.collections) { collection in
                        Button {
                            navPath.append(.collection(collection))
                        } label: {
                            HStack(spacing: 12) {
                                ArtworkView(url: collection.cover, size: 40)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(collection.name)
                                        .font(.subheadline.weight(.medium))
                                        .foregroundStyle(.primary)
                                    Text("\(collection.trackCount) 首")
                                        .font(.caption2)
                                        .foregroundStyle(.secondary)
                                }
                                Spacer()
                                Image(systemName: "chevron.right").font(.caption).foregroundStyle(.tertiary)
                            }
                        }
                        .swipeActions(edge: .trailing) {
                            Button(role: .destructive) {
                                store.deleteCollection(collection)
                            } label: {
                                Label("删除", systemImage: "trash")
                            }
                            Button {
                                renamingCollection = collection
                                renameText = collection.name
                            } label: {
                                Label("重命名", systemImage: "pencil")
                            }
                            .tint(.orange)
                        }
                    }
                    Button {
                        showCreateAlert = true
                    } label: {
                        Label("新建自建歌单", systemImage: "plus.circle.fill")
                            .foregroundStyle(Pace.primary(for: colorScheme))
                    }
                } header: {
                    Text("自建歌单（\(store.collections.count)）")
                }

                // 订阅的英文播客 & 绑定的平台歌单
                if !store.boundPlaylists.isEmpty {
                    Section("订阅的播客与绑定歌单（\(store.boundPlaylists.count)）") {
                        ForEach(store.boundPlaylists, id: \.uniqueKey) { pl in
                            Button {
                                navPath.append(.playlist(pl))
                            } label: {
                                HStack(spacing: 12) {
                                    ArtworkView(url: pl.cover, size: 42)
                                    VStack(alignment: .leading, spacing: 3) {
                                        HStack(spacing: 6) {
                                            Text(pl.name)
                                                .font(.subheadline.weight(.medium))
                                                .foregroundStyle(.primary)
                                                .lineLimit(1)
                                            SourcePill(sourceId: pl.source, compact: true)
                                        }
                                        Text(pl.creator.isEmpty ? pl.description : pl.creator)
                                            .font(.caption2)
                                            .foregroundStyle(.secondary)
                                            .lineLimit(1)
                                    }
                                    Spacer()
                                    Image(systemName: "chevron.right").font(.caption).foregroundStyle(.tertiary)
                                }
                            }
                            .swipeActions(edge: .trailing) {
                                Button(role: .destructive) {
                                    store.unsubscribeBoundPlaylist(sourceId: pl.source, playlistId: pl.id)
                                } label: {
                                    Label("取消订阅", systemImage: "trash")
                                }
                            }
                        }
                    }
                }
            }
            .listStyle(.insetGrouped)
            .navigationTitle("音乐库")
            .navigationDestination(for: DetailPageTarget.self) { target in
                DetailPageView(target: target)
                    .environmentObject(store)
                    .environmentObject(store.player)
                    .environmentObject(store.downloads)
            }
            .alert("新建歌单", isPresented: $showCreateAlert) {
                TextField("歌单名称", text: $newCollectionName)
                Button("取消", role: .cancel) { newCollectionName = "" }
                Button("创建") {
                    store.createCollection(named: newCollectionName)
                    newCollectionName = ""
                }
            }
            .alert("重命名歌单", isPresented: Binding(
                get: { renamingCollection != nil },
                set: { if !$0 { renamingCollection = nil } }
            )) {
                TextField("新歌单名称", text: $renameText)
                Button("取消", role: .cancel) { renamingCollection = nil }
                Button("保存") {
                    if let col = renamingCollection {
                        store.renameCollection(col, to: renameText)
                    }
                    renamingCollection = nil
                }
            }
        }
    }

    private var listenSummary: String {
        let raw = store.listeningStats["localTotalSeconds"]
        let seconds: Int64
        if let value = raw as? Int64 { seconds = value }
        else if let value = raw as? Int { seconds = Int64(value) }
        else if let value = raw as? Double { seconds = Int64(value) }
        else { return "0 分钟" }
        let hours = seconds / 3600
        let minutes = (seconds % 3600) / 60
        return hours > 0 ? "\(hours) 小时 \(minutes) 分" : "\(minutes) 分钟"
    }
}

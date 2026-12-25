import SwiftUI

enum DetailPageTarget: Identifiable, Hashable {
    case topList(TopListDTO)
    case playlist(PlaylistDTO)
    case album(PlaylistDTO)
    case collection(CollectionDTO)
    case favorites
    case recent

    var id: String {
        switch self {
        case .topList(let t): return "toplist::\(t.source)::\(t.id)"
        case .playlist(let p): return "playlist::\(p.source)::\(p.id)"
        case .album(let a): return "album::\(a.source)::\(a.id)"
        case .collection(let c): return "collection::\(c.id)"
        case .favorites: return "favorites"
        case .recent: return "recent"
        }
    }
}

/// 通用歌单 / 专辑 / 榜单 / 英文播客节目 / 自建歌单详情页（对齐安卓 `DetailPageScreen`）：
/// - 播放全部、全部下载、播客/歌单一键订阅、歌单内搜索、一键排序（自建歌单/收藏支持持久化）、批量多选操作。
struct DetailPageView: View {
    @EnvironmentObject private var store: AppStore
    @EnvironmentObject private var player: PlayerEngine
    @EnvironmentObject private var downloads: DownloadManager
    @Environment(\.colorScheme) private var colorScheme

    let target: DetailPageTarget

    @State private var title: String = ""
    @State private var subtitle: String = ""
    @State private var coverUrl: String = ""
    @State private var sourceId: String = ""
    @State private var resolvedPlaylist: PlaylistDTO?
    @State private var songs: [SongDTO] = []
    @State private var isLoading = true
    @State private var errorText: String?

    @State private var filterText: String = ""
    @State private var isSelecting = false
    @State private var selectedKeys: Set<String> = []
    @State private var showBatchCollectionSheet = false
    @State private var addToCollectionSong: SongDTO?

    private var displayedSongs: [SongDTO] {
        let trimmed = filterText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return songs }
        return (try? store.core.filterSongs(songs, query: trimmed)) ?? songs.filter {
            $0.name.localizedCaseInsensitiveContains(trimmed)
                || $0.artist.localizedCaseInsensitiveContains(trimmed)
                || $0.album.localizedCaseInsensitiveContains(trimmed)
        }
    }

    private var sortOptions: [SortOrderDTO] {
        let loaded = store.sortOrders.filter { $0.id != "DEFAULT" }
        if !loaded.isEmpty { return loaded }
        return [
            SortOrderDTO(id: "TITLE_ASC", label: "按歌名 A→Z"),
            SortOrderDTO(id: "TITLE_DESC", label: "按歌名 Z→A"),
            SortOrderDTO(id: "ARTIST_ASC", label: "按歌手"),
            SortOrderDTO(id: "ALBUM_ASC", label: "按专辑"),
            SortOrderDTO(id: "DURATION_ASC", label: "按时长升序"),
            SortOrderDTO(id: "DURATION_DESC", label: "按时长降序"),
            SortOrderDTO(id: "SOURCE_ASC", label: "按平台"),
            SortOrderDTO(id: "REVERSE", label: "倒序排列"),
            SortOrderDTO(id: "SHUFFLE", label: "随机打乱"),
        ]
    }

    private var subscribablePlaylist: PlaylistDTO? {
        if let resolvedPlaylist, !resolvedPlaylist.id.isEmpty, !resolvedPlaylist.source.isEmpty {
            return resolvedPlaylist
        }
        switch target {
        case .playlist(let p): return p
        case .topList(let t) where t.source == "podcast":
            return PlaylistDTO(
                id: t.id,
                name: t.name,
                cover: t.cover,
                trackCount: songs.count,
                playCount: t.playCount,
                creator: t.updateFrequency,
                description: t.description,
                source: t.source,
                link: t.link,
                isAlbum: false,
                extra: t.extra
            )
        default: return nil
        }
    }

    private var isSubscribableBound: Bool {
        guard let p = subscribablePlaylist else { return false }
        return store.isBoundPlaylist(sourceId: p.source, playlistId: p.id)
    }

    var body: some View {
        VStack(spacing: 0) {
            List {
                Section {
                    headerCard
                        .listRowInsets(EdgeInsets(top: 12, leading: 16, bottom: 12, trailing: 16))
                        .listRowBackground(Color.clear)
                }

                if !songs.isEmpty {
                    Section {
                        HStack(spacing: 8) {
                            Image(systemName: "magnifyingglass").foregroundStyle(.secondary)
                            TextField("在列表中筛选曲目 / 歌手", text: $filterText)
                                .textInputAutocapitalization(.never)
                                .autocorrectionDisabled()
                            if !filterText.isEmpty {
                                Button { filterText = "" } label: {
                                    Image(systemName: "xmark.circle.fill").foregroundStyle(.tertiary)
                                }
                                .buttonStyle(.plain)
                            }
                        }
                    }
                }

                if isLoading {
                    Section {
                        HStack {
                            Spacer()
                            VStack(spacing: 8) {
                                ProgressView()
                                Text(sourceId == "podcast" ? "正在拉取播客单集与文稿…" : "正在加载曲目列表…")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                            .padding(.vertical, 28)
                            Spacer()
                        }
                    }
                } else if let errorText {
                    Section {
                        VStack(spacing: 10) {
                            Image(systemName: "exclamationmark.triangle")
                                .font(.title2)
                                .foregroundStyle(.orange)
                            Text(errorText).font(.footnote).foregroundStyle(.secondary)
                            Button("重试") { Task { await loadContent() } }
                                .buttonStyle(.bordered)
                        }
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 20)
                    }
                } else if displayedSongs.isEmpty {
                    Section {
                        Text(songs.isEmpty ? "列表为空" : "没有匹配的曲目")
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                            .frame(maxWidth: .infinity, alignment: .center)
                            .padding(.vertical, 24)
                    }
                } else {
                    Section {
                        ForEach(displayedSongs, id: \.uniqueKey) { song in
                            HStack(spacing: 10) {
                                if isSelecting {
                                    Image(systemName: selectedKeys.contains(song.uniqueKey) ? "checkmark.circle.fill" : "circle")
                                        .font(.title3)
                                        .foregroundStyle(selectedKeys.contains(song.uniqueKey) ? Pace.primary(for: colorScheme) : .secondary)
                                }
                                SongRow(song: song)
                            }
                            .contentShape(Rectangle())
                            .onTapGesture {
                                if isSelecting {
                                    toggleSelection(song.uniqueKey)
                                } else {
                                    store.play(song, inQueue: displayedSongs)
                                }
                            }
                            .swipeActions(edge: .trailing) {
                                if case .collection(let col) = target {
                                    Button(role: .destructive) {
                                        try? store.core.removeSongFromCollection(collectionId: col.id, songKey: song.uniqueKey)
                                        songs.removeAll { $0.uniqueKey == song.uniqueKey }
                                        store.reloadLibrary()
                                    } label: {
                                        Label("移出", systemImage: "trash")
                                    }
                                } else if case .favorites = target {
                                    Button(role: .destructive) {
                                        store.toggleFavorite(song)
                                        songs.removeAll { $0.uniqueKey == song.uniqueKey }
                                    } label: {
                                        Label("取消收藏", systemImage: "heart.slash")
                                    }
                                }
                                if !song.isLocal {
                                    Button {
                                        store.download(song)
                                    } label: {
                                        Label("下载", systemImage: "arrow.down.circle")
                                    }
                                    .tint(Pace.cobalt)
                                }
                            }
                            .contextMenu {
                                Button {
                                    player.addToQueue(song, playNext: true)
                                    store.showToast("已设为下一首播放")
                                } label: {
                                    Label("下一首播放", systemImage: "text.insert")
                                }
                                if !song.isLocal {
                                    Button { store.download(song) } label: {
                                        Label("后台下载到本地", systemImage: "arrow.down.circle")
                                    }
                                }
                                Button { store.toggleFavorite(song) } label: {
                                    Label(
                                        store.isFavorite(song) ? "取消收藏" : "收藏",
                                        systemImage: store.isFavorite(song) ? "heart.slash" : "heart"
                                    )
                                }
                                Button { addToCollectionSong = song } label: {
                                    Label("加入自建歌单", systemImage: "text.badge.plus")
                                }
                            }
                        }
                    } header: {
                        Text("\(displayedSongs.count) 首曲目")
                    }
                }
            }
            .listStyle(.insetGrouped)

            if isSelecting {
                batchActionBar
            }
        }
        .navigationTitle(title.isEmpty ? "详情" : title)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItemGroup(placement: .topBarTrailing) {
                if !songs.isEmpty {
                    Menu {
                        ForEach(sortOptions) { option in
                            Button(option.label) {
                                applySort(orderId: option.id)
                            }
                        }
                    } label: {
                        Image(systemName: "arrow.up.arrow.down")
                    }

                    Button(isSelecting ? "完成" : "多选") {
                        withAnimation {
                            isSelecting.toggle()
                            if !isSelecting { selectedKeys.removeAll() }
                        }
                    }
                    .font(.footnote)
                }
            }
        }
        .sheet(item: $addToCollectionSong) { song in
            AddToCollectionSheet(song: song)
                .environmentObject(store)
                .presentationDetents([.medium])
        }
        .sheet(isPresented: $showBatchCollectionSheet) {
            BatchAddToCollectionSheet(songs: selectedSongList) {
                isSelecting = false
                selectedKeys.removeAll()
            }
            .environmentObject(store)
            .presentationDetents([.medium])
        }
        .task(id: target.id) {
            await loadContent()
        }
    }

    private var selectedSongList: [SongDTO] {
        displayedSongs.filter { selectedKeys.contains($0.uniqueKey) }
    }

    private var headerCard: some View {
        VStack(alignment: .leading, spacing: 14) {
            HStack(spacing: 14) {
                ArtworkView(url: coverUrl.isEmpty ? (songs.first?.cover ?? "") : coverUrl, size: 88)
                    .shadow(radius: 8, y: 4)

                VStack(alignment: .leading, spacing: 6) {
                    Text(title.isEmpty ? "加载中…" : title)
                        .font(.headline.weight(.bold))
                        .lineLimit(2)

                    if !subtitle.isEmpty {
                        Text(subtitle)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .lineLimit(2)
                    }

                    HStack(spacing: 6) {
                        if !sourceId.isEmpty {
                            SourcePill(sourceId: sourceId)
                        }
                        if !songs.isEmpty {
                            Text("\(songs.count) 首")
                                .font(.caption2.weight(.medium))
                                .foregroundStyle(.secondary)
                        }
                    }
                }
                Spacer(minLength: 0)
            }

            HStack(spacing: 10) {
                Button {
                    if !displayedSongs.isEmpty {
                        store.playQueue(displayedSongs, startIndex: 0)
                    }
                } label: {
                    Label("播放全部", systemImage: "play.fill")
                        .font(.subheadline.weight(.semibold))
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 10)
                        .background(Pace.primary(for: colorScheme), in: Capsule())
                        .foregroundStyle(colorScheme == .dark ? Pace.ink : .white)
                }
                .buttonStyle(.plain)
                .disabled(displayedSongs.isEmpty)

                if let sub = subscribablePlaylist {
                    Button {
                        if isSubscribableBound {
                            store.unsubscribeBoundPlaylist(sourceId: sub.source, playlistId: sub.id)
                        } else {
                            store.subscribeBoundPlaylist(sub)
                        }
                    } label: {
                        Label(
                            isSubscribableBound ? "已订阅" : (sub.source == "podcast" ? "订阅播客" : "收藏歌单"),
                            systemImage: isSubscribableBound ? "checkmark.circle.fill" : "plus.circle"
                        )
                        .font(.subheadline.weight(.semibold))
                        .padding(.horizontal, 14)
                        .padding(.vertical, 10)
                        .background(
                            isSubscribableBound
                                ? Pace.positive(for: colorScheme).opacity(0.16)
                                : Pace.surfaceContainer(for: colorScheme),
                            in: Capsule()
                        )
                        .foregroundStyle(isSubscribableBound ? Pace.positive(for: colorScheme) : .primary)
                    }
                    .buttonStyle(.plain)
                }

                Button {
                    store.downloadAll(displayedSongs)
                } label: {
                    Image(systemName: "arrow.down.circle")
                        .font(.title3)
                        .padding(9)
                        .background(Pace.surfaceContainer(for: colorScheme), in: Circle())
                }
                .buttonStyle(.plain)
                .disabled(displayedSongs.isEmpty)
            }
        }
        .padding(14)
        .background(Pace.surface(for: colorScheme), in: RoundedRectangle(cornerRadius: 18, style: .continuous))
    }

    private var batchActionBar: some View {
        HStack(spacing: 12) {
            Button {
                if selectedKeys.count == displayedSongs.count {
                    selectedKeys.removeAll()
                } else {
                    selectedKeys = Set(displayedSongs.map(\.uniqueKey))
                }
            } label: {
                Text(selectedKeys.count == displayedSongs.count ? "全不选" : "全选")
                    .font(.caption.weight(.semibold))
            }

            Spacer()

            Button {
                let added = (try? store.core.addFavoritesBatch(songs: selectedSongList)) ?? 0
                store.reloadLibrary()
                store.showToast("已批量收藏 \(added) 首")
                isSelecting = false
                selectedKeys.removeAll()
            } label: {
                Label("收藏", systemImage: "heart")
                    .font(.caption.weight(.semibold))
            }
            .disabled(selectedKeys.isEmpty)

            Button {
                showBatchCollectionSheet = true
            } label: {
                Label("加歌单", systemImage: "text.badge.plus")
                    .font(.caption.weight(.semibold))
            }
            .disabled(selectedKeys.isEmpty)

            Button {
                store.downloadAll(selectedSongList)
                isSelecting = false
                selectedKeys.removeAll()
            } label: {
                Label("下载(\(selectedKeys.count))", systemImage: "arrow.down.circle")
                    .font(.caption.weight(.semibold))
            }
            .disabled(selectedKeys.isEmpty)

            if case .collection(let col) = target {
                Button(role: .destructive) {
                    let removed = (try? store.core.removeSongsFromCollection(collectionId: col.id, songKeys: Array(selectedKeys))) ?? 0
                    songs.removeAll { selectedKeys.contains($0.uniqueKey) }
                    store.reloadLibrary()
                    store.showToast("已移出 \(removed) 首")
                    isSelecting = false
                    selectedKeys.removeAll()
                } label: {
                    Label("移出", systemImage: "trash")
                        .font(.caption.weight(.semibold))
                }
                .disabled(selectedKeys.isEmpty)
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 12)
        .background(.regularMaterial)
    }

    private func toggleSelection(_ key: String) {
        if selectedKeys.contains(key) { selectedKeys.remove(key) } else { selectedKeys.insert(key) }
    }

    private func applySort(orderId: String) {
        guard let sorted = try? store.core.sortSongs(songs, orderId: orderId) else { return }
        songs = sorted
        switch target {
        case .collection(let col):
            _ = try? store.core.reorderCollectionSongs(collectionId: col.id, songs: sorted)
            store.reloadLibrary()
        case .favorites:
            _ = try? store.core.reorderFavorites(songs: sorted)
            store.reloadLibrary()
        default:
            break
        }
    }

    private func loadContent() async {
        isLoading = true
        errorText = nil
        defer { isLoading = false }

        switch target {
        case .topList(let top):
            title = top.name
            subtitle = top.description.isEmpty ? top.updateFrequency : top.description
            coverUrl = top.cover
            sourceId = top.source
            do {
                if top.source == "podcast", let detail = try await store.core.playlistDetail(sourceId: top.source, playlistId: top.id) {
                    resolvedPlaylist = detail.playlist
                    if !detail.playlist.cover.isEmpty { coverUrl = detail.playlist.cover }
                    if !detail.playlist.description.isEmpty { subtitle = detail.playlist.description }
                    songs = detail.songs
                } else {
                    songs = try await store.core.topListSongs(sourceId: top.source, topListId: top.id, limit: 200)
                }
            } catch {
                errorText = error.localizedDescription
            }

        case .playlist(let pl):
            title = pl.name
            subtitle = pl.description.isEmpty ? pl.creator : pl.description
            coverUrl = pl.cover
            sourceId = pl.source
            resolvedPlaylist = pl
            do {
                if let detail = try await store.core.playlistDetail(sourceId: pl.source, playlistId: pl.id) {
                    resolvedPlaylist = detail.playlist
                    if !detail.playlist.name.isEmpty { title = detail.playlist.name }
                    if !detail.playlist.cover.isEmpty { coverUrl = detail.playlist.cover }
                    if !detail.playlist.description.isEmpty { subtitle = detail.playlist.description }
                    songs = detail.songs
                } else {
                    errorText = "未获取到歌单内容"
                }
            } catch {
                errorText = error.localizedDescription
            }

        case .album(let alb):
            title = alb.name
            subtitle = alb.creator.isEmpty ? alb.description : alb.creator
            coverUrl = alb.cover
            sourceId = alb.source
            resolvedPlaylist = alb
            do {
                if let detail = try await store.core.albumDetail(sourceId: alb.source, albumId: alb.id) {
                    resolvedPlaylist = detail.playlist
                    if !detail.playlist.cover.isEmpty { coverUrl = detail.playlist.cover }
                    songs = detail.songs
                } else {
                    errorText = "未获取到专辑内容"
                }
            } catch {
                errorText = error.localizedDescription
            }

        case .collection(let col):
            title = col.name
            subtitle = col.description.isEmpty ? "自建歌单" : col.description
            coverUrl = col.cover
            sourceId = ""
            songs = (try? store.core.collectionSongs(collectionId: col.id)) ?? []

        case .favorites:
            title = "我喜欢的音乐"
            subtitle = "收藏夹 · 支持本地离线与跨源无损播放"
            coverUrl = store.favorites.first?.cover ?? ""
            sourceId = ""
            songs = store.favorites

        case .recent:
            title = "最近播放"
            subtitle = "按最近收听时间倒序"
            coverUrl = store.recentPlayed.first?.cover ?? ""
            sourceId = ""
            songs = store.recentPlayed
        }
    }
}

private struct BatchAddToCollectionSheet: View {
    @EnvironmentObject private var store: AppStore
    @Environment(\.dismiss) private var dismiss

    let songs: [SongDTO]
    var onDone: () -> Void
    @State private var newName = ""

    var body: some View {
        NavigationStack {
            List {
                Section("新建歌单并加入 \(songs.count) 首") {
                    HStack {
                        TextField("输入新歌单名", text: $newName)
                        Button("创建") {
                            store.createCollection(named: newName, songs: songs)
                            onDone()
                            dismiss()
                        }
                        .disabled(newName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    }
                }
                Section("加入已有歌单") {
                    ForEach(store.collections) { col in
                        Button {
                            let added = (try? store.core.addSongsToCollection(collectionId: col.id, songs: songs)) ?? 0
                            store.reloadLibrary()
                            store.showToast("已加入「\(col.name)」(\(added) 首)")
                            onDone()
                            dismiss()
                        } label: {
                            HStack {
                                Text(col.name).foregroundStyle(.primary)
                                Spacer()
                                Text("\(col.trackCount) 首").font(.caption).foregroundStyle(.secondary)
                            }
                        }
                    }
                }
            }
            .navigationTitle("批量加入歌单")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) { Button("关闭") { dismiss() } }
            }
        }
    }
}

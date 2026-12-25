import SwiftUI
import UIKit

enum SearchResultTab: String, CaseIterable, Identifiable {
    case songs = "单曲"
    case playlists = "歌单/播客"
    case albums = "专辑"

    var id: String { rawValue }
}

/// 多源全网搜索页（对齐安卓 v1.8.1 ~ v1.8.7）：
/// - 单曲 / 歌单与播客节目 / 专辑三标签搜索 + 分页加载更多；
/// - 13 音源快捷勾选条（含「英文播客」Apple Podcasts 搜索）；
/// - 粘贴分享链接（音乐单曲/歌单或播客 RSS/Apple Podcasts）直达详情与订阅；
/// - 支持从全屏播放页右上角弹出，关闭后直接回到播放页。
struct SearchView: View {
    @EnvironmentObject private var store: AppStore
    @EnvironmentObject private var player: PlayerEngine
    @EnvironmentObject private var downloads: DownloadManager
    @Environment(\.colorScheme) private var colorScheme
    var onClose: (() -> Void)? = nil

    @State private var activeTab: SearchResultTab = .songs
    @State private var songResults: [SongDTO] = []
    @State private var playlistResults: [PlaylistDTO] = []
    @State private var albumResults: [PlaylistDTO] = []
    @State private var currentPage: Int = 0
    @State private var isLoading = false
    @State private var isLoadingMore = false
    @State private var searchError: String?

    @State private var pastedLink = ""
    @State private var parsedLink: ParsedLinkDTO?
    @State private var showParsedSheet = false
    @State private var navPath: [DetailPageTarget] = []
    @State private var addToCollectionSong: SongDTO?

    var body: some View {
        NavigationStack(path: $navPath) {
            VStack(spacing: 0) {
                // 顶部搜索框 + 三标签 + 音源快捷条
                VStack(spacing: 10) {
                    HStack(spacing: 8) {
                        Image(systemName: "magnifyingglass")
                            .foregroundStyle(Pace.primary(for: colorScheme))
                        TextField("搜歌名 / 歌手 / 英文播客 / Apple Podcasts", text: $store.searchText)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .submitLabel(.search)
                            .onSubmit {
                                Task { await runSearch(reset: true) }
                            }
                        if isLoading {
                            ProgressView().scaleEffect(0.8)
                        } else if !store.searchText.isEmpty {
                            Button {
                                store.searchText = ""
                                clearResults()
                            } label: {
                                Image(systemName: "xmark.circle.fill").foregroundStyle(.tertiary)
                            }
                            .buttonStyle(.plain)
                        }
                        if !store.searchText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                            Button("搜索") {
                                Task { await runSearch(reset: true) }
                            }
                            .font(.subheadline.weight(.semibold))
                            .foregroundStyle(Pace.primary(for: colorScheme))
                        }
                    }
                    .padding(.horizontal, 12)
                    .padding(.vertical, 10)
                    .background(Pace.surfaceContainer(for: colorScheme), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                    .padding(.horizontal, 16)

                    Picker("搜索类型", selection: $activeTab) {
                        ForEach(SearchResultTab.allCases) { tab in
                            Text(tab.rawValue).tag(tab)
                        }
                    }
                    .pickerStyle(.segmented)
                    .padding(.horizontal, 16)
                    .onChange(of: activeTab) { _ in
                        if !store.searchText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                            Task { await runSearch(reset: true) }
                        }
                    }

                    // 音源快捷勾选条（支持一键勾选/取消英文播客与 12 音乐平台）
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 6) {
                            ForEach(store.sources) { src in
                                let enabled = store.enabledSourceIds.contains(src.id)
                                Button {
                                    store.setSourceEnabled(src.id, enabled: !enabled)
                                } label: {
                                    Text(src.id == "podcast" ? "英文播客" : src.short)
                                        .font(.caption2.weight(enabled ? .bold : .medium))
                                        .padding(.horizontal, 10)
                                        .padding(.vertical, 5)
                                        .background(
                                            enabled
                                                ? Pace.sourceColor(src.id, dark: colorScheme == .dark).opacity(0.22)
                                                : Pace.surfaceContainer(for: colorScheme),
                                            in: Capsule()
                                        )
                                        .foregroundStyle(
                                            enabled
                                                ? Pace.sourceColor(src.id, dark: colorScheme == .dark)
                                                : .secondary
                                        )
                                }
                                .buttonStyle(.plain)
                            }
                        }
                        .padding(.horizontal, 16)
                    }
                }
                .padding(.vertical, 8)
                .background(Pace.background(for: colorScheme))

                List {
                    if let error = searchError {
                        Section {
                            Label(error, systemImage: "exclamationmark.triangle")
                                .foregroundStyle(.orange)
                                .font(.footnote)
                        }
                    }

                    if currentTabEmpty && !isLoading {
                        if !store.searchHistory.isEmpty {
                            Section {
                                ForEach(store.searchHistory.prefix(12), id: \.self) { keyword in
                                    Button {
                                        store.searchText = keyword
                                        Task { await runSearch(reset: true) }
                                    } label: {
                                        HStack {
                                            Image(systemName: "clock").font(.caption).foregroundStyle(.tertiary)
                                            Text(keyword).foregroundStyle(.primary)
                                            Spacer()
                                        }
                                    }
                                    .buttonStyle(.plain)
                                }
                            } header: {
                                HStack {
                                    Text("最近搜索")
                                    Spacer()
                                    Button("清空") { store.clearSearchHistory() }
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                }
                            }
                        }

                        Section {
                            TextField("网易云 / QQ / 酷狗 / 酷我 / Apple Podcasts / RSS 链接", text: $pastedLink)
                                .textInputAutocapitalization(.never)
                                .autocorrectionDisabled()
                            HStack {
                                Button("从剪贴板粘贴") {
                                    pastedLink = UIPasteboard.general.string ?? ""
                                }
                                .font(.caption)
                                Spacer()
                                Button("解析链接") {
                                    Task {
                                        parsedLink = await store.parseLink(pastedLink)
                                        showParsedSheet = parsedLink != nil
                                    }
                                }
                                .font(.subheadline.weight(.semibold))
                                .disabled(pastedLink.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                            }
                        } header: {
                            Text("直达链接 / RSS 解析")
                        }
                    }

                    // 单曲结果
                    if activeTab == .songs && !songResults.isEmpty {
                        Section("\(songResults.count) 首曲目") {
                            ForEach(songResults, id: \.uniqueKey) { song in
                                SongRow(song: song)
                                    .contentShape(Rectangle())
                                    .onTapGesture {
                                        store.play(song, inQueue: songResults)
                                        onClose?()
                                    }
                                    .swipeActions(edge: .trailing) {
                                        Button { store.download(song) } label: {
                                            Label("下载", systemImage: "arrow.down.circle")
                                        }
                                        .tint(Pace.cobalt)
                                    }
                                    .contextMenu {
                                        Button {
                                            player.addToQueue(song, playNext: true)
                                            store.showToast("已设为下一首播放")
                                        } label: {
                                            Label("下一首播放", systemImage: "text.insert")
                                        }
                                        Button { store.download(song) } label: {
                                            Label("后台下载到本地", systemImage: "arrow.down.circle")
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
                            loadMoreRow
                        }
                    }

                    // 歌单 / 播客节目结果
                    if activeTab == .playlists && !playlistResults.isEmpty {
                        Section("\(playlistResults.count) 个歌单 / 播客节目") {
                            ForEach(playlistResults, id: \.uniqueKey) { pl in
                                Button {
                                    navPath.append(.playlist(pl))
                                } label: {
                                    playlistResultRow(pl)
                                }
                                .buttonStyle(.plain)
                            }
                            loadMoreRow
                        }
                    }

                    // 专辑结果
                    if activeTab == .albums && !albumResults.isEmpty {
                        Section("\(albumResults.count) 张专辑") {
                            ForEach(albumResults, id: \.uniqueKey) { alb in
                                Button {
                                    navPath.append(.album(alb))
                                } label: {
                                    playlistResultRow(alb)
                                }
                                .buttonStyle(.plain)
                            }
                            loadMoreRow
                        }
                    }
                }
                .listStyle(.insetGrouped)
            }
            .navigationTitle("搜索")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                if let onClose {
                    ToolbarItem(placement: .topBarLeading) {
                        Button {
                            onClose()
                        } label: {
                            HStack(spacing: 4) {
                                Image(systemName: "chevron.left")
                                Text("返回")
                            }
                        }
                    }
                }
            }
            .navigationDestination(for: DetailPageTarget.self) { target in
                DetailPageView(target: target)
                    .environmentObject(store)
                    .environmentObject(player)
                    .environmentObject(downloads)
            }
            .sheet(isPresented: $showParsedSheet) {
                ParsedLinkSheet(parsed: parsedLink, onPlay: { onClose?() })
                    .environmentObject(store)
                    .environmentObject(downloads)
            }
            .sheet(item: $addToCollectionSong) { song in
                AddToCollectionSheet(song: song)
                    .environmentObject(store)
                    .presentationDetents([.medium])
            }
        }
    }

    private var currentTabEmpty: Bool {
        switch activeTab {
        case .songs: return songResults.isEmpty
        case .playlists: return playlistResults.isEmpty
        case .albums: return albumResults.isEmpty
        }
    }

    private var loadMoreRow: some View {
        Button {
            Task { await runSearch(reset: false) }
        } label: {
            HStack {
                Spacer()
                if isLoadingMore {
                    ProgressView().scaleEffect(0.85)
                } else {
                    Text("加载更多结果").font(.footnote.weight(.medium))
                }
                Spacer()
            }
        }
        .disabled(isLoadingMore)
    }

    private func playlistResultRow(_ pl: PlaylistDTO) -> some View {
        HStack(spacing: 12) {
            ArtworkView(url: pl.cover, size: 50)
            VStack(alignment: .leading, spacing: 3) {
                HStack(spacing: 6) {
                    Text(pl.name).font(.subheadline.weight(.semibold)).foregroundStyle(.primary).lineLimit(1)
                    SourcePill(sourceId: pl.source, compact: true)
                }
                Text(pl.creator.isEmpty ? pl.description : pl.creator)
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .lineLimit(1)
                if pl.trackCount > 0 {
                    Text("\(pl.trackCount) 首").font(.caption2).foregroundStyle(.tertiary)
                }
            }
            Spacer()
            Image(systemName: "chevron.right").font(.caption).foregroundStyle(.tertiary)
        }
        .padding(.vertical, 2)
    }

    private func clearResults() {
        songResults = []
        playlistResults = []
        albumResults = []
        searchError = nil
        currentPage = 0
    }

    private func runSearch(reset: Bool) async {
        let keyword = store.searchText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !keyword.isEmpty else { return }

        if reset {
            isLoading = true
            searchError = nil
            currentPage = 0
        } else {
            isLoadingMore = true
            currentPage += 1
        }
        defer {
            isLoading = false
            isLoadingMore = false
        }

        let ids = Array(store.enabledSourceIds)
        do {
            switch activeTab {
            case .songs:
                let batch = try await store.core.searchSongs(keyword: keyword, sources: ids, limitPerSource: 20, page: currentPage)
                if reset {
                    songResults = batch
                } else {
                    let existing = Set(songResults.map(\.uniqueKey))
                    songResults.append(contentsOf: batch.filter { !existing.contains($0.uniqueKey) })
                }
            case .playlists:
                let batch = try await store.core.searchPlaylists(keyword: keyword, sources: ids, limitPerSource: 16, page: currentPage)
                if reset {
                    playlistResults = batch
                } else {
                    let existing = Set(playlistResults.map(\.uniqueKey))
                    playlistResults.append(contentsOf: batch.filter { !existing.contains($0.uniqueKey) })
                }
            case .albums:
                let batch = try await store.core.searchAlbums(keyword: keyword, sources: ids, limitPerSource: 16, page: currentPage)
                if reset {
                    albumResults = batch
                } else {
                    let existing = Set(albumResults.map(\.uniqueKey))
                    albumResults.append(contentsOf: batch.filter { !existing.contains($0.uniqueKey) })
                }
            }
            if reset {
                _ = try? store.core.addSearchHistory(keyword)
            }
        } catch {
            searchError = error.localizedDescription
        }
    }
}

struct SongRow: View {
    @EnvironmentObject private var store: AppStore
    @EnvironmentObject private var downloads: DownloadManager
    @Environment(\.colorScheme) private var colorScheme
    let song: SongDTO

    private var matchedTask: DownloadTaskDTO? {
        downloads.tasks.first { $0.song.uniqueKey == song.uniqueKey }
    }

    var body: some View {
        HStack(spacing: 12) {
            ArtworkView(url: song.cover, size: 44)
            VStack(alignment: .leading, spacing: 3) {
                HStack(spacing: 6) {
                    Text(song.name)
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(.primary)
                        .lineLimit(1)
                    if song.isVip {
                        Text("VIP")
                            .font(.system(size: 9, weight: .bold))
                            .padding(.horizontal, 4)
                            .padding(.vertical, 1)
                            .background(Color.orange.opacity(0.18), in: Capsule())
                            .foregroundStyle(.orange)
                    }
                    if song.isLocal || (matchedTask?.isPlayable == true) {
                        Image(systemName: "checkmark.circle.fill")
                            .font(.caption2)
                            .foregroundStyle(Pace.positive(for: colorScheme))
                    }
                }
                HStack(spacing: 6) {
                    SourcePill(sourceId: song.source, compact: true)
                    Text(song.album.isEmpty ? song.artist : "\(song.artist) · \(song.album)")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                }
            }
            Spacer(minLength: 4)
            VStack(alignment: .trailing, spacing: 3) {
                Text(song.durationText)
                    .font(.caption2.monospacedDigit())
                    .foregroundStyle(.secondary)
                if !song.ext.isEmpty && song.isLocal {
                    Text(song.ext.uppercased())
                        .font(.system(size: 9, weight: .bold))
                        .foregroundStyle(.tertiary)
                }
            }
            if !song.isLocal {
                downloadActionButton
            }
        }
        .padding(.vertical, 2)
    }

    @ViewBuilder
    private var downloadActionButton: some View {
        if let task = matchedTask, task.isActive {
            ProgressView()
                .scaleEffect(0.72)
                .frame(width: 28, height: 28)
        } else if let task = matchedTask, task.isPlayable {
            Image(systemName: "arrow.down.circle.fill")
                .font(.subheadline)
                .foregroundStyle(Pace.positive(for: colorScheme))
                .frame(width: 28, height: 28)
        } else {
            Button {
                store.download(song)
            } label: {
                Image(systemName: "arrow.down.to.line")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .frame(width: 28, height: 28)
            }
            .buttonStyle(.plain)
        }
    }
}

struct ParsedLinkSheet: View {
    @EnvironmentObject private var store: AppStore
    @Environment(\.dismiss) private var dismiss

    let parsed: ParsedLinkDTO?
    var onPlay: (() -> Void)? = nil

    var body: some View {
        NavigationStack(path: $navPath) {
            List {
                if let parsed {
                    if let song = parsed.song {
                        Section("单曲") {
                            SongRow(song: song).onTapGesture {
                                store.play(song)
                                dismiss()
                                onPlay?()
                            }
                        }
                    }
                    if let playlist = parsed.playlist {
                        Section("歌单 / 播客") {
                            HStack {
                                VStack(alignment: .leading, spacing: 4) {
                                    Text(playlist.name).font(.headline)
                                    if !playlist.creator.isEmpty {
                                        Text(playlist.creator).font(.caption).foregroundStyle(.secondary)
                                    }
                                }
                                Spacer()
                                Button("订阅") {
                                    store.subscribeBoundPlaylist(playlist)
                                }
                                .buttonStyle(.borderedProminent)
                                .controlSize(.small)
                            }
                        }
                    }
                    if let songs = parsed.songs, !songs.isEmpty {
                        Section {
                            ForEach(songs, id: \.uniqueKey) { song in
                                SongRow(song: song).onTapGesture {
                                    store.play(song, inQueue: songs)
                                    dismiss()
                                    onPlay?()
                                }
                            }
                        } header: {
                            HStack {
                                Text("曲目（\(songs.count)）")
                                Spacer()
                                Button("播放全部") {
                                    store.playQueue(songs, startIndex: 0)
                                    dismiss()
                                    onPlay?()
                                }
                                .font(.caption)
                                Button("全部下载") {
                                    store.downloadAll(songs)
                                }
                                .font(.caption)
                            }
                        }
                    }
                    if parsed.song == nil && parsed.playlist == nil && (parsed.songs ?? []).isEmpty {
                        Text("没有解析出内容").foregroundStyle(.secondary)
                    }
                }
            }
            .navigationTitle("链接解析")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) { Button("关闭") { dismiss() } }
            }
        }
    }
}

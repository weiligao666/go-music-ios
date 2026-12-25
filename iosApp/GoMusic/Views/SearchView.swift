import SwiftUI

struct SearchView: View {
    @EnvironmentObject private var store: AppStore
    @EnvironmentObject private var downloads: DownloadManager
    var onClose: (() -> Void)? = nil

    @State private var pastedLink = ""
    @State private var parsedLink: ParsedLinkDTO?
    @State private var showParsedSheet = false

    var body: some View {
        NavigationStack {
            List {
                Section {
                    HStack(spacing: 8) {
                        Image(systemName: "magnifyingglass").foregroundStyle(.secondary)
                        TextField("歌名 / 歌手 / 专辑", text: $store.searchText)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .submitLabel(.search)
                            .onChange(of: store.searchText) { _ in store.scheduleSearch() }
                        if store.isSearching { ProgressView().scaleEffect(0.8) }
                        if !store.searchText.isEmpty {
                            Button {
                                store.searchText = ""
                            } label: {
                                Image(systemName: "xmark.circle.fill").foregroundStyle(.tertiary)
                            }
                            .buttonStyle(.plain)
                        }
                    }
                }

                if let status = store.statusText, !status.isEmpty {
                    Section {
                        HStack {
                            Text(status)
                                .font(.caption)
                                .foregroundStyle(.secondary)
                            Spacer()
                            Button {
                                store.statusText = nil
                            } label: {
                                Image(systemName: "xmark").font(.caption2).foregroundStyle(.tertiary)
                            }
                            .buttonStyle(.plain)
                        }
                    }
                }

                if store.searchResults.isEmpty && !store.isSearching {
                    if !store.searchHistory.isEmpty {
                        Section("最近搜索") {
                            ForEach(store.searchHistory, id: \.self) { keyword in
                                Button(keyword) {
                                    store.searchText = keyword
                                    Task { await store.runSearch(keyword) }
                                }
                                .buttonStyle(.plain)
                            }
                            Button("清空历史", role: .destructive) { store.clearSearchHistory() }
                        }
                    }
                    Section("粘贴分享链接") {
                        TextField("网易云 / QQ 音乐 / 酷狗 / 酷我 分享链接", text: $pastedLink)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                        Button("解析") {
                            Task {
                                parsedLink = await store.parseLink(pastedLink)
                                showParsedSheet = parsedLink != nil
                            }
                        }
                        .disabled(pastedLink.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    }
                }

                if let error = store.searchError {
                    Section {
                        Label(error, systemImage: "exclamationmark.triangle")
                            .foregroundStyle(.orange)
                            .font(.footnote)
                    }
                }

                Section {
                    ForEach(store.searchResults, id: \.uniqueKey) { song in
                        SongRow(song: song)
                            .contentShape(Rectangle())
                            .onTapGesture { store.play(song) }
                            .swipeActions(edge: .trailing) {
                                Button {
                                    store.download(song)
                                } label: {
                                    Label("下载", systemImage: "arrow.down.circle")
                                }
                                .tint(.accentColor)
                            }
                            .contextMenu {
                                Button {
                                    store.download(song)
                                } label: {
                                    Label("后台下载到本地", systemImage: "arrow.down.circle")
                                }
                                Button {
                                    store.toggleFavorite(song)
                                } label: {
                                    Label(store.isFavorite(song) ? "取消收藏" : "收藏",
                                          systemImage: store.isFavorite(song) ? "heart.slash" : "heart")
                                }
                                if !store.collections.isEmpty {
                                    Menu("加入歌单") {
                                        ForEach(store.collections) { collection in
                                            Button(collection.name) {
                                                store.addToCollection(song, collectionId: collection.id)
                                            }
                                        }
                                    }
                                }
                            }
                    }
                } header: {
                    if !store.searchResults.isEmpty {
                        Text("\(store.searchResults.count) 首结果")
                    }
                }
            }
            .listStyle(.insetGrouped)
            .navigationTitle("搜索")
            .toolbar {
                if let onClose {
                    ToolbarItem(placement: .topBarLeading) {
                        Button {
                            onClose()
                        } label: {
                            Image(systemName: "chevron.left")
                        }
                    }
                }
            }
            .sheet(isPresented: $showParsedSheet) {
                ParsedLinkSheet(parsed: parsedLink)
                    .environmentObject(store)
                    .environmentObject(downloads)
            }
        }
    }
}

struct SongRow: View {
    @EnvironmentObject private var store: AppStore
    @EnvironmentObject private var downloads: DownloadManager
    let song: SongDTO

    private var matchedTask: DownloadTaskDTO? {
        downloads.tasks.first { $0.song.uniqueKey == song.uniqueKey }
    }

    var body: some View {
        HStack(spacing: 12) {
            ArtworkView(url: song.cover, size: 44)
            VStack(alignment: .leading, spacing: 3) {
                HStack(spacing: 6) {
                    Text(song.name).font(.subheadline.weight(.medium)).lineLimit(1)
                    if song.isVip {
                        Text("VIP")
                            .font(.system(size: 9, weight: .bold))
                            .padding(.horizontal, 4).padding(.vertical, 1)
                            .background(Color.orange.opacity(0.18), in: Capsule())
                            .foregroundStyle(.orange)
                    }
                    if song.isLocal || (matchedTask?.isPlayable == true) {
                        Image(systemName: "checkmark.circle.fill")
                            .font(.caption2)
                            .foregroundStyle(.green)
                    }
                }
                Text("\(song.artist) · \(song.album)")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .lineLimit(1)
            }
            Spacer()
            VStack(alignment: .trailing, spacing: 3) {
                Text(song.durationText).font(.caption2.monospacedDigit()).foregroundStyle(.secondary)
                Text(song.source.uppercased()).font(.system(size: 9, weight: .semibold)).foregroundStyle(.tertiary)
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
                .foregroundStyle(.green.opacity(0.85))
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

    var body: some View {
        NavigationStack {
            List {
                if let parsed {
                    if let song = parsed.song {
                        Section("单曲") {
                            SongRow(song: song).onTapGesture {
                                store.play(song)
                                dismiss()
                            }
                        }
                    }
                    if let playlist = parsed.playlist {
                        Section("歌单") {
                            VStack(alignment: .leading, spacing: 4) {
                                Text(playlist.name).font(.headline)
                                if !playlist.creator.isEmpty {
                                    Text(playlist.creator).font(.caption).foregroundStyle(.secondary)
                                }
                            }
                        }
                    }
                    if let songs = parsed.songs, !songs.isEmpty {
                        Section {
                            ForEach(songs, id: \.uniqueKey) { song in
                                SongRow(song: song).onTapGesture {
                                    store.play(song)
                                    dismiss()
                                }
                            }
                        } header: {
                            HStack {
                                Text("歌曲（\(songs.count)）")
                                Spacer()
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

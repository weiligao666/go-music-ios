import SwiftUI

struct LibraryView: View {
    @EnvironmentObject private var store: AppStore
    @EnvironmentObject private var downloads: DownloadManager
    @State private var newCollectionName = ""
    @State private var showCreateAlert = false
    @State private var openedCollection: CollectionDTO?
    @State private var collectionSongs: [SongDTO] = []

    var body: some View {
        NavigationStack {
            List {
                Section {
                    HStack {
                        Label("累计收听", systemImage: "clock.arrow.circlepath")
                        Spacer()
                        Text(listenSummary).font(.footnote.monospacedDigit()).foregroundStyle(.secondary)
                    }
                }

                Section {
                    if store.favorites.isEmpty {
                        Text("还没有收藏").foregroundStyle(.secondary).font(.footnote)
                    }
                    ForEach(store.favorites, id: \.uniqueKey) { song in
                        SongRow(song: song)
                            .contentShape(Rectangle())
                            .onTapGesture { store.play(song) }
                            .swipeActions {
                                Button(role: .destructive) {
                                    store.toggleFavorite(song)
                                } label: { Label("取消收藏", systemImage: "heart.slash") }
                                Button {
                                    store.download(song)
                                } label: { Label("下载", systemImage: "arrow.down.circle") }
                                .tint(.accentColor)
                            }
                    }
                } header: {
                    HStack {
                        Text("收藏（\(store.favorites.count)）")
                        Spacer()
                        if !store.favorites.isEmpty {
                            Button("全部下载") {
                                store.downloadAll(store.favorites)
                            }
                            .font(.caption)
                        }
                    }
                }

                Section {
                    ForEach(store.collections) { collection in
                        Button {
                            openedCollection = collection
                            collectionSongs = (try? store.core.collectionSongs(collectionId: collection.id)) ?? []
                        } label: {
                            HStack {
                                Image(systemName: "music.note.list").foregroundStyle(.secondary)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(collection.name).foregroundStyle(.primary)
                                    Text("\(collection.trackCount) 首").font(.caption2).foregroundStyle(.secondary)
                                }
                                Spacer()
                                Image(systemName: "chevron.right").font(.caption).foregroundStyle(.tertiary)
                            }
                        }
                        .swipeActions {
                            Button(role: .destructive) {
                                store.deleteCollection(collection)
                            } label: { Label("删除", systemImage: "trash") }
                        }
                    }
                    Button {
                        showCreateAlert = true
                    } label: {
                        Label("新建歌单", systemImage: "plus.circle")
                    }
                } header: {
                    Text("自建歌单（\(store.collections.count)）")
                }

                Section("最近播放（\(store.recentPlayed.count)）") {
                    ForEach(store.recentPlayed.prefix(30), id: \.uniqueKey) { song in
                        SongRow(song: song)
                            .contentShape(Rectangle())
                            .onTapGesture { store.play(song) }
                    }
                }
            }
            .listStyle(.insetGrouped)
            .navigationTitle("音乐库")
            .alert("新建歌单", isPresented: $showCreateAlert) {
                TextField("歌单名", text: $newCollectionName)
                Button("取消", role: .cancel) { newCollectionName = "" }
                Button("创建") {
                    store.createCollection(named: newCollectionName)
                    newCollectionName = ""
                }
            }
            .sheet(item: $openedCollection) { collection in
                NavigationStack {
                    List {
                        if collectionSongs.isEmpty {
                            Text("歌单还是空的").foregroundStyle(.secondary).font(.footnote)
                        }
                        ForEach(collectionSongs, id: \.uniqueKey) { song in
                            SongRow(song: song)
                                .contentShape(Rectangle())
                                .onTapGesture { store.play(song) }
                        }
                    }
                    .navigationTitle(collection.name)
                    .navigationBarTitleDisplayMode(.inline)
                    .toolbar {
                        if !collectionSongs.isEmpty {
                            ToolbarItem(placement: .topBarTrailing) {
                                Button("全部下载") {
                                    store.downloadAll(collectionSongs)
                                }
                            }
                        }
                    }
                }
                .environmentObject(store)
                .environmentObject(downloads)
            }
        }
    }

    private var listenSummary: String {
        let raw = store.listeningStats["localTotalSeconds"]
        let seconds: Int64
        if let value = raw as? Int64 { seconds = value }
        else if let value = raw as? Int { seconds = Int64(value) }
        else if let value = raw as? Double { seconds = Int64(value) }
        else { return "—" }
        let hours = seconds / 3600
        let minutes = (seconds % 3600) / 60
        return hours > 0 ? "\(hours) 小时 \(minutes) 分" : "\(minutes) 分"
    }
}

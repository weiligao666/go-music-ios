import SwiftUI
import UIKit

/// 发现页（对齐安卓 v1.8.0 / v1.8.2 ~ v1.8.4）：
/// - 顶部直达全网搜索入口；
/// - 平台切换条（含 **英文播客** 精选 5 大分类 22 个秒开节目 + 网易云 / QQ / 酷狗 / 酷我 / 咪咕 / B站等）；
/// - 英文播客支持 Apple Podcasts / RSS 链接粘贴一键永久订阅、我的 RSS 订阅、TED 官方 HLS + 双语字幕精选；
/// - 音乐平台支持热门榜单、分类歌单与登录后的个人平台歌单。
struct DiscoverView: View {
    @EnvironmentObject private var store: AppStore
    @Environment(\.colorScheme) private var colorScheme

    @State private var selectedSourceId: String = "podcast"
    @State private var topLists: [TopListDTO] = []
    @State private var categories: [CategoryDTO] = []
    @State private var selectedCategoryId: String = ""
    @State private var categoryPlaylists: [PlaylistDTO] = []
    @State private var userPlaylists: [PlaylistDTO] = []
    @State private var isLoadingSource = false
    @State private var isLoadingPlaylists = false

    @State private var showBindLinkSheet = false
    @State private var bindLinkInput = ""
    @State private var isBindingLink = false
    @State private var navPath: [DetailPageTarget] = []

    private var discoverSources: [MusicSourceDTO] {
        let supported = store.sources.filter { $0.supportsTopList || $0.supportsCategories || $0.id == "podcast" }
        // 把「英文播客」「网易云」「QQ」「酷狗」「酷我」排在前面方便单手点按
        let priority = ["podcast", "netease", "qq", "kugou", "kuwo", "migu", "bilibili", "soda", "apple"]
        return supported.sorted { a, b in
            let ia = priority.firstIndex(of: a.id) ?? 99
            let ib = priority.firstIndex(of: b.id) ?? 99
            return ia < ib
        }
    }

    private var boundForCurrentSource: [PlaylistDTO] {
        store.boundPlaylists.filter { $0.source == selectedSourceId }
    }

    var body: some View {
        NavigationStack(path: $navPath) {
            ScrollView {
                VStack(alignment: .leading, spacing: 18) {
                    // 1) 顶部搜索入口
                    Button {
                        store.showSearchPage = true
                    } label: {
                        HStack(spacing: 10) {
                            Image(systemName: "magnifyingglass")
                                .foregroundStyle(Pace.primary(for: colorScheme))
                            Text("搜索 12 平台无损音乐 / Apple Podcasts / 粘贴链接")
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                                .lineLimit(1)
                            Spacer()
                        }
                        .padding(.horizontal, 14)
                        .padding(.vertical, 12)
                        .background(Pace.surface(for: colorScheme), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                        .overlay(
                            RoundedRectangle(cornerRadius: 14, style: .continuous)
                                .stroke(Pace.primary(for: colorScheme).opacity(0.12), lineWidth: 1)
                        )
                    }
                    .buttonStyle(.plain)
                    .padding(.horizontal, 16)

                    // 2) 平台切换条
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            ForEach(discoverSources) { src in
                                let active = src.id == selectedSourceId
                                Button {
                                    guard selectedSourceId != src.id else { return }
                                    selectedSourceId = src.id
                                    Task { await loadSourceData(src.id) }
                                } label: {
                                    HStack(spacing: 5) {
                                        if src.id == "podcast" {
                                            Image(systemName: "antenna.radiowaves.left.and.right")
                                                .font(.caption2)
                                        }
                                        Text(src.id == "podcast" ? "英文播客" : src.short)
                                            .font(.subheadline.weight(active ? .bold : .medium))
                                    }
                                    .padding(.horizontal, 14)
                                    .padding(.vertical, 8)
                                    .background(
                                        active ? Pace.primary(for: colorScheme) : Pace.surface(for: colorScheme),
                                        in: Capsule()
                                    )
                                    .foregroundStyle(active ? (colorScheme == .dark ? Pace.ink : Color.white) : Color.primary)
                                }
                                .buttonStyle(.plain)
                            }
                        }
                        .padding(.horizontal, 16)
                    }

                    // 3) 英文播客专属 RSS 订阅快捷条 / 平台歌单绑定入口
                    HStack(spacing: 10) {
                        Button {
                            bindLinkInput = ""
                            showBindLinkSheet = true
                        } label: {
                            HStack(spacing: 8) {
                                Image(systemName: selectedSourceId == "podcast" ? "dot.radiowaves.up.forward" : "link.badge.plus")
                                    .foregroundStyle(Pace.primary(for: colorScheme))
                                Text(selectedSourceId == "podcast" ? "粘贴 RSS / Apple Podcasts 链接订阅" : "粘贴平台歌单链接绑定")
                                    .font(.caption.weight(.semibold))
                                    .foregroundStyle(.primary)
                                Spacer()
                                Image(systemName: "plus.circle.fill")
                                    .foregroundStyle(Pace.primary(for: colorScheme))
                            }
                            .padding(.horizontal, 14)
                            .padding(.vertical, 10)
                            .background(Pace.surface(for: colorScheme), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                        }
                        .buttonStyle(.plain)
                    }
                    .padding(.horizontal, 16)

                    // 4) 我的 RSS 订阅 / 已绑定歌单
                    if !boundForCurrentSource.isEmpty {
                        VStack(alignment: .leading, spacing: 10) {
                            sectionTitle(selectedSourceId == "podcast" ? "我的 RSS 订阅（\(boundForCurrentSource.count)）" : "已绑定歌单")
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 12) {
                                    ForEach(boundForCurrentSource, id: \.uniqueKey) { pl in
                                        playlistCard(pl) {
                                            navPath.append(.playlist(pl))
                                        }
                                        .contextMenu {
                                            Button(role: .destructive) {
                                                store.unsubscribeBoundPlaylist(sourceId: pl.source, playlistId: pl.id)
                                            } label: {
                                                Label("取消订阅", systemImage: "trash")
                                            }
                                        }
                                    }
                                }
                                .padding(.horizontal, 16)
                            }
                        }
                    }

                    // 5) 登录后的个人平台歌单
                    if !userPlaylists.isEmpty {
                        VStack(alignment: .leading, spacing: 10) {
                            sectionTitle("我的平台歌单")
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 12) {
                                    ForEach(userPlaylists.prefix(15), id: \.uniqueKey) { pl in
                                        playlistCard(pl) {
                                            navPath.append(.playlist(pl))
                                        }
                                    }
                                }
                                .padding(.horizontal, 16)
                            }
                        }
                    }

                    if isLoadingSource {
                        HStack {
                            Spacer()
                            ProgressView().padding(.vertical, 32)
                            Spacer()
                        }
                    } else {
                        // 6) 分类 / 播客难度筛选 + 精选卡片
                        if !categories.isEmpty {
                            VStack(alignment: .leading, spacing: 10) {
                                sectionTitle(selectedSourceId == "podcast" ? "按难度与字幕筛选" : "歌单分类")
                                ScrollView(.horizontal, showsIndicators: false) {
                                    HStack(spacing: 8) {
                                        ForEach(categories) { cat in
                                            let active = cat.id == selectedCategoryId
                                            Button {
                                                selectedCategoryId = cat.id
                                                Task { await loadCategoryPlaylists(sourceId: selectedSourceId, categoryId: cat.id) }
                                            } label: {
                                                Text(cat.count > 0 ? "\(cat.name) (\(cat.count))" : cat.name)
                                                    .font(.caption.weight(active ? .bold : .medium))
                                                    .padding(.horizontal, 12)
                                                    .padding(.vertical, 6)
                                                    .background(
                                                        active ? Pace.primary(for: colorScheme).opacity(0.18) : Pace.surface(for: colorScheme),
                                                        in: Capsule()
                                                    )
                                                    .foregroundStyle(active ? Pace.primary(for: colorScheme) : .secondary)
                                            }
                                            .buttonStyle(.plain)
                                        }
                                    }
                                    .padding(.horizontal, 16)
                                }

                                if isLoadingPlaylists {
                                    HStack {
                                        Spacer()
                                        ProgressView().padding(.vertical, 20)
                                        Spacer()
                                    }
                                } else if !categoryPlaylists.isEmpty {
                                    LazyVGrid(
                                        columns: [GridItem(.adaptive(minimum: 156), spacing: 12)],
                                        spacing: 12
                                    ) {
                                        ForEach(categoryPlaylists, id: \.uniqueKey) { pl in
                                            Button {
                                                navPath.append(.playlist(pl))
                                            } label: {
                                                VStack(alignment: .leading, spacing: 6) {
                                                    ArtworkView(url: pl.cover, size: 156)
                                                        .frame(maxWidth: .infinity)
                                                    Text(pl.name)
                                                        .font(.subheadline.weight(.semibold))
                                                        .foregroundStyle(.primary)
                                                        .lineLimit(2)
                                                        .multilineTextAlignment(.leading)
                                                    Text(pl.creator.isEmpty ? pl.description : pl.creator)
                                                        .font(.caption2)
                                                        .foregroundStyle(.secondary)
                                                        .lineLimit(1)
                                                }
                                                .padding(10)
                                                .background(Pace.surface(for: colorScheme), in: RoundedRectangle(cornerRadius: 16, style: .continuous))
                                            }
                                            .buttonStyle(.plain)
                                        }
                                    }
                                    .padding(.horizontal, 16)
                                }
                            }
                        }

                        // 7) 热门榜单 / 全部精选播客
                        if !topLists.isEmpty && selectedSourceId != "podcast" {
                            VStack(alignment: .leading, spacing: 10) {
                                sectionTitle("热门榜单")
                                LazyVGrid(
                                    columns: [GridItem(.adaptive(minimum: 156), spacing: 12)],
                                    spacing: 12
                                ) {
                                    ForEach(topLists.prefix(24)) { top in
                                        Button {
                                            navPath.append(.topList(top))
                                        } label: {
                                            HStack(spacing: 10) {
                                                ArtworkView(url: top.cover, size: 54)
                                                VStack(alignment: .leading, spacing: 3) {
                                                    Text(top.name)
                                                        .font(.subheadline.weight(.semibold))
                                                        .foregroundStyle(.primary)
                                                        .lineLimit(2)
                                                        .multilineTextAlignment(.leading)
                                                    if !top.updateFrequency.isEmpty {
                                                        Text(top.updateFrequency)
                                                            .font(.caption2)
                                                            .foregroundStyle(.secondary)
                                                            .lineLimit(1)
                                                    }
                                                }
                                                Spacer(minLength: 0)
                                            }
                                            .padding(10)
                                            .background(Pace.surface(for: colorScheme), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                                        }
                                        .buttonStyle(.plain)
                                    }
                                }
                                .padding(.horizontal, 16)
                            }
                        }
                    }

                    Spacer().frame(height: 84)
                }
                .padding(.top, 8)
            }
            .background(Pace.background(for: colorScheme))
            .navigationTitle("发现")
            .navigationDestination(for: DetailPageTarget.self) { target in
                DetailPageView(target: target)
                    .environmentObject(store)
                    .environmentObject(store.player)
                    .environmentObject(store.downloads)
            }
            .sheet(isPresented: $showBindLinkSheet) {
                NavigationStack {
                    Form {
                        Section {
                            TextField(
                                selectedSourceId == "podcast"
                                    ? "粘贴 RSS Feed XML 或 Apple Podcasts 链接"
                                    : "粘贴网易云 / QQ / 酷狗 / 酷我 / B站 歌单链接",
                                text: $bindLinkInput
                            )
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            Button("从剪贴板粘贴") {
                                bindLinkInput = UIPasteboard.general.string ?? ""
                            }
                        } footer: {
                            Text("支持 RSS/Atom XML 地址、podcasts.apple.com 节目页、以及各大音乐平台歌单分享链接。")
                        }

                        Section {
                            Button {
                                Task {
                                    isBindingLink = true
                                    defer { isBindingLink = false }
                                    if let detail = await store.bindPlaylistFromLink(
                                        bindLinkInput,
                                        preferredSource: selectedSourceId == "podcast" ? "podcast" : ""
                                    ) {
                                        showBindLinkSheet = false
                                        navPath.append(.playlist(detail.playlist))
                                    }
                                }
                            } label: {
                                HStack {
                                    Spacer()
                                    if isBindingLink {
                                        ProgressView()
                                    } else {
                                        Text("解析并永久订阅").fontWeight(.semibold)
                                    }
                                    Spacer()
                                }
                            }
                            .disabled(isBindingLink || bindLinkInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                        }
                    }
                    .navigationTitle(selectedSourceId == "podcast" ? "订阅英文播客 RSS" : "绑定歌单链接")
                    .navigationBarTitleDisplayMode(.inline)
                    .toolbar {
                        ToolbarItem(placement: .topBarLeading) {
                            Button("取消") { showBindLinkSheet = false }
                        }
                    }
                }
                .presentationDetents([.medium])
            }
            .task {
                if topLists.isEmpty && categories.isEmpty {
                    await loadSourceData(selectedSourceId)
                }
            }
        }
    }

    private func sectionTitle(_ text: String) -> some View {
        Text(text)
            .font(.headline.weight(.bold))
            .padding(.horizontal, 16)
    }

    private func playlistCard(_ pl: PlaylistDTO, onTap: @escaping () -> Void) -> some View {
        Button(action: onTap) {
            VStack(alignment: .leading, spacing: 6) {
                ArtworkView(url: pl.cover, size: 112)
                Text(pl.name)
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.primary)
                    .lineLimit(2)
                    .frame(width: 112, alignment: .leading)
            }
        }
        .buttonStyle(.plain)
    }

    private func loadSourceData(_ sourceId: String) async {
        isLoadingSource = true
        topLists = []
        categories = []
        categoryPlaylists = []
        userPlaylists = []
        selectedCategoryId = ""
        defer { isLoadingSource = false }

        let hasCookie = !(store.cookies[sourceId] ?? "").isEmpty
        let coreRef = store.core
        async let topsTask = (try? coreRef.topLists(sourceId: sourceId)) ?? []
        async let catsTask = (try? coreRef.categories(sourceId: sourceId)) ?? []
        async let userPlTask: [PlaylistDTO] = {
            if hasCookie {
                return (try? await coreRef.userPlaylists(sourceId: sourceId)) ?? []
            }
            return []
        }()

        let (tops, cats, uPls) = await (topsTask, catsTask, userPlTask)
        guard selectedSourceId == sourceId else { return }
        topLists = tops
        categories = cats
        userPlaylists = uPls

        if let firstCat = cats.first {
            selectedCategoryId = firstCat.id
            await loadCategoryPlaylists(sourceId: sourceId, categoryId: firstCat.id)
        }
    }

    private func loadCategoryPlaylists(sourceId: String, categoryId: String) async {
        isLoadingPlaylists = true
        defer { isLoadingPlaylists = false }
        let list = (try? await store.core.categoryPlaylists(sourceId: sourceId, categoryId: categoryId, page: 1, limit: 30)) ?? []
        guard selectedSourceId == sourceId, selectedCategoryId == categoryId else { return }
        categoryPlaylists = list
    }
}

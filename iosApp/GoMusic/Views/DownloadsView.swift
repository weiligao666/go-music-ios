import SwiftUI

private enum DownloadsSubTab: String, CaseIterable, Identifiable {
    case localAudio = "本地音频"
    case tasks = "下载任务"

    var id: String { rawValue }
}

private enum DownloadTaskFilter: String, CaseIterable, Identifiable {
    case all = "全部"
    case active = "进行中"
    case completed = "已完成"
    case failed = "失败"

    var id: String { rawValue }
}

/// 下载与本地音频中心（对齐安卓 v1.8.8）：
/// - 顶部双标签：**「本地音频 / 下载任务」**（有活跃下载任务时默认进入下载任务，否则默认进入本地音频）；
/// - 本地音频支持扫描 `Documents/Music` 与 `Documents`（含从 Apple「文件」App 导入的音频）、筛选、排序、
///   单曲左滑/菜单删除与批量多选永久删除（确认后物理删除音频与同名 `.lrc`，联动清理播放队列/收藏/最近播放/歌单）；
/// - 下载任务支持状态筛选 Chip、真实音质角标（如 `无损 FLAC · 2000k`）、暂停/续传/全部重试与隔空投送分享。
struct DownloadsView: View {
    @EnvironmentObject private var store: AppStore
    @EnvironmentObject private var downloads: DownloadManager
    @EnvironmentObject private var localAudio: LocalAudioStore
    @Environment(\.colorScheme) private var colorScheme

    @State private var selectedSubTab: DownloadsSubTab = .localAudio
    @State private var didSelectInitialTab = false

    // 本地音频状态
    @State private var localFilterText = ""
    @State private var localSortOrderId = "DEFAULT"
    @State private var isSelectingLocal = false
    @State private var selectedLocalKeys: Set<String> = []
    @State private var pendingDeleteTargets: [SongDTO] = []
    @State private var showDeleteConfirmAlert = false

    // 下载任务状态
    @State private var taskFilter: DownloadTaskFilter = .all

    private var displayedLocalSongs: [SongDTO] {
        var list = localAudio.songs
        let trimmed = localFilterText.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmed.isEmpty {
            list = (try? store.core.filterSongs(list, query: trimmed)) ?? list.filter {
                $0.name.localizedCaseInsensitiveContains(trimmed)
                    || $0.artist.localizedCaseInsensitiveContains(trimmed)
            }
        }
        if localSortOrderId != "DEFAULT", let sorted = try? store.core.sortSongs(list, orderId: localSortOrderId) {
            list = sorted
        }
        return list
    }

    private var filteredTasks: [DownloadTaskDTO] {
        switch taskFilter {
        case .all: return downloads.tasks
        case .active: return downloads.tasks.filter(\.isActive)
        case .completed: return downloads.tasks.filter(\.isPlayable)
        case .failed: return downloads.tasks.filter { $0.statusKind == .failed || $0.statusKind == .cancelled }
        }
    }

    private var hasRetryableTasks: Bool {
        downloads.tasks.contains { $0.statusKind == .failed || $0.statusKind == .cancelled }
    }

    private var sortOptions: [SortOrderDTO] {
        let loaded = store.sortOrders
        if !loaded.isEmpty { return loaded }
        return [
            SortOrderDTO(id: "DEFAULT", label: "默认时间顺序"),
            SortOrderDTO(id: "TITLE_ASC", label: "按歌名 A→Z"),
            SortOrderDTO(id: "ARTIST_ASC", label: "按歌手"),
            SortOrderDTO(id: "DURATION_DESC", label: "按时长降序"),
        ]
    }

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                // 顶部双标签（本地音频 / 下载任务）
                Picker("下载分区", selection: $selectedSubTab) {
                    Text("本地音频 (\(localAudio.songs.count))").tag(DownloadsSubTab.localAudio)
                    Text(downloads.activeCount > 0 ? "下载任务 (\(downloads.activeCount) 进行中)" : "下载任务 (\(downloads.tasks.count))")
                        .tag(DownloadsSubTab.tasks)
                }
                .pickerStyle(.segmented)
                .padding(.horizontal, 16)
                .padding(.vertical, 10)
                .background(Pace.background(for: colorScheme))

                if selectedSubTab == .localAudio {
                    localAudioTabBody
                } else {
                    downloadTasksTabBody
                }
            }
            .navigationTitle("下载")
            .toolbar {
                ToolbarItemGroup(placement: .topBarTrailing) {
                    if selectedSubTab == .localAudio {
                        if !localAudio.songs.isEmpty {
                            Menu {
                                ForEach(sortOptions) { opt in
                                    Button(opt.label) { localSortOrderId = opt.id }
                                }
                            } label: {
                                Image(systemName: "arrow.up.arrow.down")
                            }

                            Button(isSelectingLocal ? "完成" : "管理") {
                                withAnimation {
                                    isSelectingLocal.toggle()
                                    if !isSelectingLocal { selectedLocalKeys.removeAll() }
                                }
                            }
                            .font(.footnote)
                        }
                        Button {
                            localAudio.refresh()
                        } label: {
                            Image(systemName: "arrow.clockwise")
                        }
                    } else {
                        if hasRetryableTasks {
                            Button("全部重试") { downloads.retryAllFailed() }
                                .font(.footnote)
                        }
                        if downloads.tasks.contains(where: { !$0.isActive }) {
                            Button("清记录") { downloads.clearFinishedRecordOnly() }
                                .font(.footnote)
                        }
                    }
                }
            }
            .onAppear {
                if !didSelectInitialTab {
                    didSelectInitialTab = true
                    selectedSubTab = downloads.activeCount > 0 ? .tasks : .localAudio
                }
                localAudio.refresh()
            }
            .alert("永久删除本地音频", isPresented: $showDeleteConfirmAlert) {
                Button("取消", role: .cancel) {
                    pendingDeleteTargets = []
                }
                Button("永久删除", role: .destructive) {
                    let targets = pendingDeleteTargets
                    pendingDeleteTargets = []
                    _ = store.deleteLocalSongs(targets)
                    isSelectingLocal = false
                    selectedLocalKeys.removeAll()
                }
            } message: {
                Text(localAudio.confirmMessage(for: pendingDeleteTargets))
            }
        }
    }

    // MARK: - 「本地音频」标签页（v1.8.8）

    private var localAudioTabBody: some View {
        VStack(spacing: 0) {
            List {
                Section {
                    HStack(spacing: 10) {
                        Image(systemName: "folder.badge.gearshape")
                            .foregroundStyle(Pace.primary(for: colorScheme))
                        VStack(alignment: .leading, spacing: 2) {
                            Text("目录：文件 → 我的 iPhone → Go Music → Music")
                                .font(.caption.weight(.medium))
                            Text("支持从「文件」App 拖入 MP3 / FLAC / M4A / WAV；删除会同步清理队列、收藏与歌单")
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                        }
                    }
                    .padding(.vertical, 2)
                }

                if !localAudio.songs.isEmpty {
                    Section {
                        HStack(spacing: 8) {
                            Image(systemName: "magnifyingglass").foregroundStyle(.secondary)
                            TextField("筛选本地音频 / 歌手", text: $localFilterText)
                                .textInputAutocapitalization(.never)
                                .autocorrectionDisabled()
                            if !localFilterText.isEmpty {
                                Button { localFilterText = "" } label: {
                                    Image(systemName: "xmark.circle.fill").foregroundStyle(.tertiary)
                                }
                                .buttonStyle(.plain)
                            }
                        }

                        if !isSelectingLocal {
                            Button {
                                store.playQueue(displayedLocalSongs, startIndex: 0)
                            } label: {
                                HStack {
                                    Image(systemName: "play.circle.fill")
                                        .foregroundStyle(Pace.primary(for: colorScheme))
                                    Text("播放全部本地音频（\(displayedLocalSongs.count) 首）")
                                        .font(.subheadline.weight(.semibold))
                                        .foregroundStyle(.primary)
                                    Spacer()
                                }
                            }
                        }
                    }
                }

                if localAudio.isScanning && localAudio.songs.isEmpty {
                    Section {
                        HStack {
                            Spacer()
                            ProgressView("扫描沙盒音频中…")
                                .padding(.vertical, 24)
                            Spacer()
                        }
                    }
                } else if displayedLocalSongs.isEmpty {
                    Section {
                        VStack(spacing: 10) {
                            Image(systemName: "waveform.badge.magnifyingglass")
                                .font(.system(size: 36))
                                .foregroundStyle(.tertiary)
                            Text(localAudio.songs.isEmpty ? "暂无本地音频" : "没有匹配的本地音频")
                                .font(.subheadline.weight(.medium))
                            Text("下载歌曲后会立即出现在这里，也可以通过 iOS「文件」App 将音频拷贝到 Go Music/Music 目录后点右上角刷新。")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                                .multilineTextAlignment(.center)
                        }
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 28)
                    }
                } else {
                    Section("共 \(displayedLocalSongs.count) 首本地音频") {
                        ForEach(displayedLocalSongs, id: \.uniqueKey) { song in
                            HStack(spacing: 10) {
                                if isSelectingLocal {
                                    let checked = selectedLocalKeys.contains(song.uniqueKey)
                                    Image(systemName: checked ? "checkmark.circle.fill" : "circle")
                                        .font(.title3)
                                        .foregroundStyle(checked ? Pace.primary(for: colorScheme) : .secondary)
                                }
                                SongRow(song: song)
                            }
                            .contentShape(Rectangle())
                            .onTapGesture {
                                if isSelectingLocal {
                                    toggleLocalSelection(song.uniqueKey)
                                } else {
                                    store.play(song, inQueue: displayedLocalSongs)
                                }
                            }
                            .swipeActions(edge: .trailing, allowsFullSwipe: false) {
                                Button(role: .destructive) {
                                    requestDelete([song])
                                } label: {
                                    Label("永久删除", systemImage: "trash.fill")
                                }
                            }
                            .contextMenu {
                                Button {
                                    store.player.addToQueue(song, playNext: true)
                                    store.showToast("已设为下一首播放")
                                } label: {
                                    Label("下一首播放", systemImage: "text.insert")
                                }
                                if !song.localFilePath.isEmpty, FileManager.default.fileExists(atPath: song.localFilePath) {
                                    ShareLink(item: URL(fileURLWithPath: song.localFilePath)) {
                                        Label("分享 / 导出文件", systemImage: "square.and.arrow.up")
                                    }
                                }
                                Button(role: .destructive) {
                                    requestDelete([song])
                                } label: {
                                    Label("永久删除本地文件", systemImage: "trash")
                                }
                            }
                        }
                    }
                }
            }
            .listStyle(.insetGrouped)

            // 批量管理底部操作条
            if isSelectingLocal {
                HStack(spacing: 14) {
                    Button {
                        if selectedLocalKeys.count == displayedLocalSongs.count {
                            selectedLocalKeys.removeAll()
                        } else {
                            selectedLocalKeys = Set(displayedLocalSongs.map(\.uniqueKey))
                        }
                    } label: {
                        Text(selectedLocalKeys.count == displayedLocalSongs.count ? "取消全选" : "全选 (\(displayedLocalSongs.count))")
                            .font(.subheadline.weight(.medium))
                    }

                    Spacer()

                    Button(role: .destructive) {
                        let targets = displayedLocalSongs.filter { selectedLocalKeys.contains($0.uniqueKey) }
                        requestDelete(targets)
                    } label: {
                        Label("永久删除 (\(selectedLocalKeys.count))", systemImage: "trash.fill")
                            .font(.subheadline.weight(.semibold))
                            .padding(.horizontal, 14)
                            .padding(.vertical, 8)
                            .background(Color.red.opacity(selectedLocalKeys.isEmpty ? 0.25 : 0.9), in: Capsule())
                            .foregroundStyle(.white)
                    }
                    .buttonStyle(.plain)
                    .disabled(selectedLocalKeys.isEmpty)
                }
                .padding(.horizontal, 16)
                .padding(.vertical, 12)
                .background(.regularMaterial)
            }
        }
    }

    // MARK: - 「下载任务」标签页

    private var downloadTasksTabBody: some View {
        VStack(spacing: 0) {
            // 状态筛选 Chip 条
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    ForEach(DownloadTaskFilter.allCases) { f in
                        let active = taskFilter == f
                        Button {
                            taskFilter = f
                        } label: {
                            Text(f.rawValue)
                                .font(.caption.weight(active ? .bold : .medium))
                                .padding(.horizontal, 12)
                                .padding(.vertical, 6)
                                .background(
                                    active ? Pace.primary(for: colorScheme) : Pace.surface(for: colorScheme),
                                    in: Capsule()
                                )
                                .foregroundStyle(active ? (colorScheme == .dark ? Pace.ink : Color.white) : .secondary)
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(.horizontal, 16)
                .padding(.bottom, 8)
            }
            .background(Pace.background(for: colorScheme))

            List {
                if filteredTasks.isEmpty {
                    Section {
                        VStack(spacing: 8) {
                            Image(systemName: "arrow.down.circle.dotted")
                                .font(.system(size: 36))
                                .foregroundStyle(.tertiary)
                            Text(downloads.tasks.isEmpty ? "暂无下载任务" : "当前筛选下暂无记录")
                                .font(.subheadline.weight(.medium))
                            Text("支持跨平台自动升级无损、试听拦截保护、主备 CDN 自动重试与双语歌词内嵌。")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                                .multilineTextAlignment(.center)
                        }
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 28)
                    }
                } else {
                    Section("\(filteredTasks.count) 条任务") {
                        ForEach(filteredTasks) { task in
                            DownloadTaskRow(task: task)
                                .contentShape(Rectangle())
                                .onTapGesture {
                                    if task.isPlayable {
                                        store.play(task.song)
                                    }
                                }
                                .swipeActions(edge: .trailing, allowsFullSwipe: false) {
                                    Button(role: .destructive) {
                                        downloads.removeTask(taskId: task.id, deleteLocalFile: true)
                                    } label: {
                                        Label("删文件", systemImage: "trash.fill")
                                    }
                                    Button {
                                        downloads.removeTask(taskId: task.id, deleteLocalFile: false)
                                    } label: {
                                        Label("仅移记录", systemImage: "xmark.bin")
                                    }
                                    .tint(.gray)
                                }
                        }
                    }
                }
            }
            .listStyle(.insetGrouped)
        }
    }

    private func toggleLocalSelection(_ key: String) {
        if selectedLocalKeys.contains(key) { selectedLocalKeys.remove(key) } else { selectedLocalKeys.insert(key) }
    }

    private func requestDelete(_ targets: [SongDTO]) {
        guard !targets.isEmpty else { return }
        pendingDeleteTargets = targets
        showDeleteConfirmAlert = true
    }
}

private struct DownloadTaskRow: View {
    @EnvironmentObject private var downloads: DownloadManager
    @Environment(\.colorScheme) private var colorScheme
    let task: DownloadTaskDTO

    private var localFileExists: Bool {
        !task.savedPath.isEmpty && FileManager.default.fileExists(atPath: task.savedPath)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 10) {
                ArtworkView(url: task.song.cover, size: 44)
                VStack(alignment: .leading, spacing: 3) {
                    HStack(spacing: 6) {
                        Text(task.song.name)
                            .font(.subheadline.weight(.medium))
                            .lineLimit(1)
                        if !task.displayQualityBadge.isEmpty {
                            Text(task.displayQualityBadge)
                                .font(.system(size: 9, weight: .bold))
                                .padding(.horizontal, 5)
                                .padding(.vertical, 1.5)
                                .background(Pace.primary(for: colorScheme).opacity(0.15), in: Capsule())
                                .foregroundStyle(Pace.primary(for: colorScheme))
                        }
                    }
                    HStack(spacing: 6) {
                        SourcePill(sourceId: task.resolvedSource.isEmpty ? task.song.source : task.resolvedSource, compact: true)
                        Text(task.song.artist)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                    }
                }
                Spacer(minLength: 4)
                trailingControls
            }

            if task.isActive || (task.progressFraction > 0 && !task.isPlayable) {
                ProgressView(value: task.progressFraction)
                    .progressViewStyle(.linear)
                    .tint(Pace.primary(for: colorScheme))
            }

            HStack {
                statusBadge
                if !task.message.isEmpty {
                    Text(task.message)
                        .font(.caption2)
                        .foregroundStyle(task.statusKind == .failed ? .red : .secondary)
                        .lineLimit(1)
                }
                Spacer()
                if !task.byteProgressText.isEmpty {
                    Text(task.byteProgressText)
                        .font(.caption2.monospacedDigit())
                        .foregroundStyle(.secondary)
                }
            }

            if !task.warning.isEmpty {
                Text(task.warning)
                    .font(.caption2)
                    .foregroundStyle(.orange)
                    .lineLimit(2)
            }
        }
        .padding(.vertical, 3)
    }

    @ViewBuilder
    private var trailingControls: some View {
        if task.isActive {
            Button {
                downloads.pause(taskId: task.id)
            } label: {
                Image(systemName: "pause.circle.fill")
                    .font(.title3)
                    .foregroundStyle(.secondary)
            }
            .buttonStyle(.plain)
        } else if task.statusKind == .failed || task.statusKind == .cancelled {
            Button {
                downloads.resumeOrRetry(taskId: task.id)
            } label: {
                Label(downloads.hasResumeData(for: task.id) ? "续传" : "重试", systemImage: "arrow.clockwise.circle.fill")
                    .font(.caption.weight(.semibold))
            }
            .buttonStyle(.bordered)
            .controlSize(.mini)
        } else if task.isPlayable && localFileExists {
            ShareLink(item: URL(fileURLWithPath: task.savedPath)) {
                Image(systemName: "square.and.arrow.up")
                    .font(.subheadline)
                    .foregroundStyle(Pace.primary(for: colorScheme))
                    .frame(width: 28, height: 28)
            }
            .buttonStyle(.plain)
        }
    }

    private var statusBadge: some View {
        let color: Color = {
            switch task.statusKind {
            case .completed, .skipped: return Pace.positive(for: colorScheme)
            case .completedWithWarning: return .orange
            case .failed: return .red
            case .cancelled: return .secondary
            default: return Pace.primary(for: colorScheme)
            }
        }()
        return Text(task.statusLabel)
            .font(.system(size: 10, weight: .semibold))
            .padding(.horizontal, 6)
            .padding(.vertical, 2)
            .background(color.opacity(0.14), in: Capsule())
            .foregroundStyle(color)
    }
}

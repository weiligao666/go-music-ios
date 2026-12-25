import Foundation

/// iOS 沙盒内本地音频索引与联动删除管理（对齐安卓 v1.8.8 本地音频合并至下载页能力）：
/// - 扫描 `Documents/Music/` 与 `Documents/`（支持用户在「文件」App 导入的音频）并与下载历史元数据融合；
/// - iOS 沙盒内拥有完全读写权限，单曲/批量删除无需系统分区授权弹窗，确认后由共享核心 `LocalAudioDeleter`
///   直接物理删除音频与同名 `.lrc`，并自动联动清理播放队列、收藏、最近播放、自建歌单与下载记录。
@MainActor
final class LocalAudioStore: ObservableObject {
    static let shared = LocalAudioStore()

    @Published private(set) var songs: [SongDTO] = []
    @Published private(set) var isScanning = false

    private let core = MusicCore.shared
    private var scanTask: Task<Void, Never>?

    private init() {}

    func refresh() {
        scanTask?.cancel()
        isScanning = true
        let dirs = core.offlineSearchDirectories
        let coreRef = core
        scanTask = Task { [weak self] in
            let scanned = await Task.detached(priority: .userInitiated) {
                (try? coreRef.scanLocalAudio(searchDirs: dirs)) ?? []
            }.value
            guard !Task.isCancelled else { return }
            self?.songs = scanned
            self?.isScanning = false
        }
    }

    func confirmMessage(for targets: [SongDTO]) -> String {
        core.buildLocalDeleteConfirmMessage(songs: targets)
    }

    @discardableResult
    func delete(
        songs targets: [SongDTO],
        player: PlayerEngine,
        downloads: DownloadManager,
        onLibraryMutated: () -> Void
    ) -> LocalDeleteResultDTO {
        guard !targets.isEmpty else {
            return LocalDeleteResultDTO(
                deletedKeys: [],
                deletedPaths: [],
                failedKeys: [],
                deletedCount: 0,
                failedCount: 0,
                toast: "未选择本地音频"
            )
        }
        do {
            let result = try core.deleteLocalSongs(songs: targets)
            let deletedKeySet = Set(result.deletedKeys)
            let deletedPathSet = Set(result.deletedPaths)
            if !deletedKeySet.isEmpty {
                player.removeSongsFromQueue(keys: deletedKeySet)
            }
            if !deletedKeySet.isEmpty || !deletedPathSet.isEmpty {
                downloads.purgeDeletedFiles(paths: deletedPathSet, keys: deletedKeySet)
            }
            onLibraryMutated()
            refresh()
            return result
        } catch {
            return LocalDeleteResultDTO(
                deletedKeys: [],
                deletedPaths: [],
                failedKeys: targets.map(\.uniqueKey),
                deletedCount: 0,
                failedCount: targets.count,
                toast: "删除失败：\(error.localizedDescription)"
            )
        }
    }
}

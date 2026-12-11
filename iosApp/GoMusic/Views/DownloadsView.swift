import SwiftUI

struct DownloadsView: View {
    @EnvironmentObject private var store: AppStore
    @EnvironmentObject private var downloads: DownloadManager

    private var activeTasks: [DownloadTaskDTO] {
        downloads.tasks.filter(\.isActive)
    }

    private var finishedTasks: [DownloadTaskDTO] {
        downloads.tasks.filter { !$0.isActive }
    }

    private var hasRetryableTasks: Bool {
        downloads.tasks.contains { $0.statusKind == .failed || $0.statusKind == .cancelled }
    }

    var body: some View {
        NavigationStack {
            List {
                Section {
                    HStack(spacing: 10) {
                        Image(systemName: "folder.badge.gearshape")
                            .foregroundStyle(Color.accentColor)
                        VStack(alignment: .leading, spacing: 2) {
                            Text("保存位置：文件 → 我的 iPhone → Go Music → Music")
                                .font(.caption.weight(.medium))
                            Text("已开启跳过 iCloud 备份，不会占用你的免费云空间")
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                        }
                    }
                    .padding(.vertical, 2)
                }

                if downloads.tasks.isEmpty {
                    Section {
                        VStack(spacing: 8) {
                            Image(systemName: "arrow.down.circle.dotted")
                                .font(.system(size: 36))
                                .foregroundStyle(.tertiary)
                            Text("暂无下载任务")
                                .font(.subheadline.weight(.medium))
                            Text("在搜索结果、歌单或播放页点击下载图标即可后台离线保存；已边听边存完的歌曲会直接秒拷写入标签。")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                                .multilineTextAlignment(.center)
                        }
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 28)
                    }
                }

                if !activeTasks.isEmpty {
                    Section("进行中（\(activeTasks.count)）") {
                        ForEach(activeTasks) { task in
                            DownloadTaskRow(task: task)
                        }
                    }
                }

                if !finishedTasks.isEmpty {
                    Section("记录（\(finishedTasks.count)）") {
                        ForEach(finishedTasks) { task in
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
                                        Label("移除记录", systemImage: "xmark.bin")
                                    }
                                    .tint(.gray)
                                }
                        }
                    }
                }
            }
            .listStyle(.insetGrouped)
            .navigationTitle("下载")
            .toolbar {
                ToolbarItemGroup(placement: .topBarTrailing) {
                    if hasRetryableTasks {
                        Button("全部重试") {
                            downloads.retryAllFailed()
                        }
                        .font(.footnote)
                    }
                    if !finishedTasks.isEmpty {
                        Button("清记录") {
                            downloads.clearFinishedRecordOnly()
                        }
                        .font(.footnote)
                    }
                }
            }
        }
    }
}

private struct DownloadTaskRow: View {
    @EnvironmentObject private var downloads: DownloadManager
    let task: DownloadTaskDTO

    private var localFileExists: Bool {
        !task.savedPath.isEmpty && FileManager.default.fileExists(atPath: task.savedPath)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 10) {
                ArtworkView(url: task.song.cover, size: 42)
                VStack(alignment: .leading, spacing: 2) {
                    HStack(spacing: 6) {
                        Text(task.song.name)
                            .font(.subheadline.weight(.medium))
                            .lineLimit(1)
                        if !task.ext.isEmpty {
                            Text(task.ext.uppercased())
                                .font(.system(size: 9, weight: .bold))
                                .padding(.horizontal, 4)
                                .padding(.vertical, 1)
                                .background(Color.accentColor.opacity(0.14), in: Capsule())
                                .foregroundStyle(Color.accentColor)
                        }
                    }
                    Text("\(task.song.artist) · \(task.song.source.uppercased())")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                }
                Spacer()
                trailingControls
            }

            if task.isActive || (task.progressFraction > 0 && !task.isPlayable) {
                ProgressView(value: task.progressFraction)
                    .progressViewStyle(.linear)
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
                    .foregroundStyle(Color.accentColor)
                    .frame(width: 28, height: 28)
            }
            .buttonStyle(.plain)
        }
    }

    private var statusBadge: some View {
        let color: Color = {
            switch task.statusKind {
            case .completed, .skipped: return .green
            case .completedWithWarning: return .orange
            case .failed: return .red
            case .cancelled: return .secondary
            default: return .accentColor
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

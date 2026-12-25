import SwiftUI

/// 播放队列独立排序与手动调序面板（对齐安卓 v1.8.9）：
/// - 支持一键按歌名/歌手/专辑/时长/平台/倒序/随机对当前队列独立排序；
/// - 支持原生拖拽排序与单行「置顶 / 上移 / 下移 / 移除」；
/// - 仅作用于当前播放队列，不中断当前播放且不改动原歌单次序。
struct PlayQueueSheet: View {
    @EnvironmentObject private var store: AppStore
    @EnvironmentObject private var player: PlayerEngine
    @Environment(\.dismiss) private var dismiss
    @Environment(\.colorScheme) private var colorScheme

    @State private var isReordering = false
    @State private var showClearConfirm = false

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

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                if !player.queue.isEmpty {
                    HStack(spacing: 8) {
                        Button {
                            player.cyclePlayMode()
                        } label: {
                            Label(player.playMode.label, systemImage: player.playMode.systemImage)
                                .font(.caption.weight(.semibold))
                                .padding(.horizontal, 10)
                                .padding(.vertical, 6)
                                .background(Pace.surfaceContainer(for: colorScheme), in: Capsule())
                        }
                        .buttonStyle(.plain)

                        Menu {
                            ForEach(sortOptions) { option in
                                Button(option.label) {
                                    player.sortQueue(orderId: option.id)
                                    store.showToast("播放队列已\(option.label)（不影响原歌单）")
                                }
                            }
                        } label: {
                            Label("一键排序", systemImage: "arrow.up.arrow.down")
                                .font(.caption.weight(.semibold))
                                .padding(.horizontal, 10)
                                .padding(.vertical, 6)
                                .background(Pace.primary(for: colorScheme).opacity(0.14), in: Capsule())
                                .foregroundStyle(Pace.primary(for: colorScheme))
                        }

                        Spacer()

                        Button {
                            withAnimation { isReordering.toggle() }
                        } label: {
                            Text(isReordering ? "完成" : "拖动调序")
                                .font(.caption.weight(.semibold))
                                .padding(.horizontal, 10)
                                .padding(.vertical, 6)
                                .background(
                                    isReordering ? Pace.primary(for: colorScheme) : Pace.surfaceContainer(for: colorScheme),
                                    in: Capsule()
                                )
                                .foregroundStyle(isReordering ? Color.white : Color.primary)
                        }
                        .buttonStyle(.plain)
                    }
                    .padding(.horizontal, 16)
                    .padding(.vertical, 10)

                    Text("仅调整当前播放队列次序，不中断当前播放，不修改原歌单")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(.horizontal, 16)
                        .padding(.bottom, 6)
                }

                if player.queue.isEmpty {
                    VStack(spacing: 10) {
                        Spacer()
                        Image(systemName: "music.note.list")
                            .font(.system(size: 40))
                            .foregroundStyle(.tertiary)
                        Text("播放队列为空")
                            .font(.subheadline.weight(.medium))
                        Text("从发现、搜索或歌单点击任意曲目即可加入播放队列")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                        Spacer()
                    }
                    .padding()
                } else {
                    ScrollViewReader { proxy in
                        List {
                            ForEach(Array(player.queue.enumerated()), id: \.offset) { idx, song in
                                let isCurrent = idx == player.currentIndex
                                HStack(spacing: 10) {
                                    if isCurrent {
                                        Image(systemName: player.isPlaying ? "waveform" : "play.fill")
                                            .font(.caption.weight(.bold))
                                            .foregroundStyle(Pace.primary(for: colorScheme))
                                            .frame(width: 22)
                                    } else {
                                        Text("\(idx + 1)")
                                            .font(.caption2.monospacedDigit())
                                            .foregroundStyle(.tertiary)
                                            .frame(width: 22)
                                    }

                                    VStack(alignment: .leading, spacing: 2) {
                                        HStack(spacing: 6) {
                                            Text(song.name)
                                                .font(.subheadline.weight(isCurrent ? .semibold : .regular))
                                                .foregroundStyle(isCurrent ? Pace.primary(for: colorScheme) : .primary)
                                                .lineLimit(1)
                                            SourcePill(sourceId: song.source, compact: true)
                                        }
                                        Text(song.artist)
                                            .font(.caption2)
                                            .foregroundStyle(.secondary)
                                            .lineLimit(1)
                                    }
                                    .contentShape(Rectangle())
                                    .onTapGesture {
                                        if !isReordering {
                                            player.playAt(index: idx)
                                        }
                                    }

                                    Spacer(minLength: 4)

                                    if !isReordering {
                                        HStack(spacing: 2) {
                                            Button {
                                                player.moveQueueItemToTop(index: idx)
                                            } label: {
                                                Image(systemName: "arrow.up.to.line")
                                                    .font(.caption2)
                                                    .frame(width: 26, height: 28)
                                            }
                                            .disabled(idx == 0)

                                            Button {
                                                player.moveQueueItem(fromIndex: idx, toIndex: idx - 1)
                                            } label: {
                                                Image(systemName: "chevron.up")
                                                    .font(.caption2)
                                                    .frame(width: 24, height: 28)
                                            }
                                            .disabled(idx == 0)

                                            Button {
                                                player.moveQueueItem(fromIndex: idx, toIndex: idx + 1)
                                            } label: {
                                                Image(systemName: "chevron.down")
                                                    .font(.caption2)
                                                    .frame(width: 24, height: 28)
                                            }
                                            .disabled(idx >= player.queue.count - 1)

                                            Button {
                                                player.removeFromQueue(at: idx)
                                            } label: {
                                                Image(systemName: "xmark")
                                                    .font(.caption2)
                                                    .foregroundStyle(.secondary)
                                                    .frame(width: 24, height: 28)
                                            }
                                        }
                                        .buttonStyle(.plain)
                                        .foregroundStyle(.secondary)
                                    }
                                }
                                .id(idx)
                            }
                            .onMove { source, destination in
                                guard let from = source.first else { return }
                                let to = destination > from ? destination - 1 : destination
                                player.moveQueueItem(fromIndex: from, toIndex: to)
                            }
                        }
                        .listStyle(.plain)
                        .environment(\.editMode, .constant(isReordering ? .active : .inactive))
                        .onAppear {
                            if player.currentIndex >= 0 && player.currentIndex < player.queue.count {
                                proxy.scrollTo(player.currentIndex, anchor: .center)
                            }
                        }
                    }
                }
            }
            .navigationTitle("播放队列（\(player.queue.count)）")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    if !player.queue.isEmpty {
                        Button("清空", role: .destructive) {
                            showClearConfirm = true
                        }
                        .font(.footnote)
                    }
                }
                ToolbarItem(placement: .topBarTrailing) {
                    Button("关闭") { dismiss() }
                }
            }
            .alert("清空当前播放队列？", isPresented: $showClearConfirm) {
                Button("取消", role: .cancel) {}
                Button("清空", role: .destructive) {
                    player.clearQueue()
                }
            }
        }
    }
}

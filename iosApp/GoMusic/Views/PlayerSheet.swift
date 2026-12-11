import SwiftUI
import UIKit

struct PlayerSheet: View {
    @EnvironmentObject private var player: PlayerEngine
    @EnvironmentObject private var store: AppStore
    @EnvironmentObject private var downloads: DownloadManager
    @Environment(\.dismiss) private var dismiss

    @State private var draggingPosition: Double?

    private var currentDownloadTask: DownloadTaskDTO? {
        guard let song = player.currentSong else { return nil }
        return downloads.tasks.first { $0.song.uniqueKey == song.uniqueKey }
    }

    private var badgeText: String {
        if !player.playbackSourceBadge.isEmpty {
            return player.playbackSourceBadge
        }
        return player.currentStream?.ext.uppercased() ?? "—"
    }

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                Button {
                    dismiss()
                } label: {
                    Image(systemName: "chevron.down").font(.title3)
                }
                Spacer()
                Text(badgeText)
                    .font(.caption2.weight(.semibold))
                    .padding(.horizontal, 10)
                    .padding(.vertical, 3)
                    .background(
                        (player.isPlayingOfflineLocal ? Color.green : Color.secondary).opacity(0.15),
                        in: Capsule()
                    )
                    .foregroundStyle(player.isPlayingOfflineLocal ? .green : .secondary)
                Spacer()
                Button {
                    store.showPlayerSheet = false
                    dismiss()
                } label: {
                    Image(systemName: "list.bullet")
                }
            }
            .padding(.horizontal, 20)
            .padding(.top, 12)

            Spacer(minLength: 8)

            ArtworkView(url: player.currentSong?.cover ?? "", size: 260)
                .shadow(radius: 16, y: 8)
                .padding(.vertical, 8)

            VStack(spacing: 4) {
                Text(player.currentSong?.name ?? "未在播放")
                    .font(.title3.weight(.semibold))
                    .lineLimit(1)
                Text(player.currentSong?.artist ?? "")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .lineLimit(1)
                if let error = player.errorText {
                    Text(error).font(.caption2).foregroundStyle(.orange).lineLimit(2)
                }
            }
            .padding(.horizontal, 24)
            .padding(.top, 12)

            LyricsView()
                .frame(maxHeight: .infinity)

            VStack(spacing: 8) {
                Slider(
                    value: Binding(
                        get: { draggingPosition ?? player.position },
                        set: { draggingPosition = $0 }
                    ),
                    in: 0...max(1, player.duration),
                    onEditingChanged: { editing in
                        if !editing, let target = draggingPosition {
                            player.seek(to: target)
                            draggingPosition = nil
                        }
                    }
                )
                HStack {
                    Text(timeText(draggingPosition ?? player.position))
                    Spacer()
                    Text(timeText(player.duration))
                }
                .font(.caption2.monospacedDigit())
                .foregroundStyle(.secondary)

                HStack(spacing: 44) {
                    if let song = player.currentSong {
                        Button {
                            store.toggleFavorite(song)
                        } label: {
                            Image(systemName: store.isFavorite(song) ? "heart.fill" : "heart")
                                .font(.title2)
                                .foregroundStyle(store.isFavorite(song) ? .red : .secondary)
                        }
                        .buttonStyle(.plain)
                    }

                    Button {
                        player.isPlaying ? player.pause() : player.resume()
                    } label: {
                        if player.isLoading {
                            ProgressView()
                                .frame(width: 64, height: 64)
                        } else {
                            Image(systemName: player.isPlaying ? "pause.circle.fill" : "play.circle.fill")
                                .font(.system(size: 64))
                        }
                    }
                    .buttonStyle(.plain)

                    if let song = player.currentSong {
                        Button {
                            store.download(song)
                        } label: {
                            if currentDownloadTask?.isActive == true {
                                ProgressView()
                                    .frame(width: 28, height: 28)
                            } else if player.isPlayingOfflineLocal || currentDownloadTask?.isPlayable == true {
                                Image(systemName: "checkmark.circle.fill")
                                    .font(.title2)
                                    .foregroundStyle(.green)
                            } else {
                                Image(systemName: "arrow.down.circle")
                                    .font(.title2)
                                    .foregroundStyle(.secondary)
                            }
                        }
                        .buttonStyle(.plain)
                        .disabled(currentDownloadTask?.isActive == true)
                    }
                }
                .padding(.top, 4)
            }
            .padding(.horizontal, 24)
            .padding(.bottom, 24)
        }
        .background(Color(.systemBackground))
    }

    private func timeText(_ seconds: Double) -> String {
        guard seconds.isFinite, seconds >= 0 else { return "0:00" }
        let total = Int(seconds)
        return String(format: "%d:%02d", total / 60, total % 60)
    }
}

struct LyricsView: View {
    @EnvironmentObject private var player: PlayerEngine

    var body: some View {
        if let lyrics = player.lyrics, !lyrics.isEmpty {
            ScrollViewReader { proxy in
                ScrollView {
                    LazyVStack(spacing: 14) {
                        ForEach(Array(lyrics.lines.enumerated()), id: \.offset) { index, line in
                            VStack(spacing: 2) {
                                Text(line.text)
                                    .font(index == player.activeLineIndex ? .body.weight(.semibold) : .body)
                                    .foregroundStyle(index == player.activeLineIndex ? Color.primary : Color.secondary)
                                    .multilineTextAlignment(.center)
                                if !line.translation.isEmpty {
                                    Text(line.translation)
                                        .font(.caption)
                                        .foregroundStyle(.tertiary)
                                        .multilineTextAlignment(.center)
                                }
                            }
                            .frame(maxWidth: .infinity)
                            .id(index)
                        }
                    }
                    .padding(.horizontal, 24)
                    .padding(.vertical, 12)
                }
                .onChange(of: player.activeLineIndex) { newValue in
                    guard newValue >= 0 else { return }
                    withAnimation(.easeInOut(duration: 0.25)) {
                        proxy.scrollTo(newValue, anchor: .center)
                    }
                }
            }
        } else {
            VStack(spacing: 6) {
                Image(systemName: "text.alignleft").font(.title2).foregroundStyle(.tertiary)
                Text("没有歌词").font(.caption).foregroundStyle(.secondary)
            }
            .frame(maxHeight: .infinity)
        }
    }
}

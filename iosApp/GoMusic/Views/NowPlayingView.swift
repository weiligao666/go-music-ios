import SwiftUI

/// 全屏播放页（对齐安卓 v1.8.0 / v1.8.1 / v1.8.3 / v1.8.4 / v1.8.6 / v1.8.9）：
/// - 启动直达全屏播放页（空状态显示「随时开听」引导）；
/// - 顶栏左上角收起进入 4 标签主界、居中音质/来源胶囊（可点切音质）、右上角一键「运动模式」+「🔍 搜索直达」；
/// - 封面主色氛围背景 + 封面/双语歌词切换 + 自由滑动看词（4 秒后自动回跟）+ 点击时间行跳播；
/// - 两阶段双语歌词展示（词辅四态循环 译/音/全/原 + 偏移微调 + 搜词换词）；
/// - 运动模式（超大防误触按钮 + 荧光青柠高对比度 + ±15s 播客快进退）；
/// - 播放队列独立排序/调序面板、倍速、睡眠定时、加入自建歌单与后台离线下载。
struct NowPlayingView: View {
    @EnvironmentObject private var store: AppStore
    @EnvironmentObject private var player: PlayerEngine
    @EnvironmentObject private var downloads: DownloadManager
    @Environment(\.colorScheme) private var colorScheme

    var onCollapse: () -> Void
    var onOpenSearch: () -> Void

    @StateObject private var coverAccent = CoverAccentExtractor()
    @State private var sportMode = false
    @State private var showLyricsStage = false
    @State private var lyricMode: LyricDisplayMode = .translation
    @State private var draggingPosition: Double?

    @State private var showQueueSheet = false
    @State private var showQualitySheet = false
    @State private var showSpeedSheet = false
    @State private var showSleepTimerSheet = false
    @State private var showLyricToolsSheet = false
    @State private var showCollectionSheet = false

    private var currentDownloadTask: DownloadTaskDTO? {
        guard let song = player.currentSong else { return nil }
        return downloads.tasks.first { $0.song.uniqueKey == song.uniqueKey }
    }

    private var qualityBadgeText: String {
        if !player.playbackSourceBadge.isEmpty {
            return player.playbackSourceBadge
        }
        if let q = player.qualityOverride {
            return store.qualities.first { $0.id == q }?.label ?? q.uppercased()
        }
        return player.currentStream?.ext.uppercased() ?? "自动音质"
    }

    var body: some View {
        ZStack {
            ambientBackground
                .ignoresSafeArea()

            VStack(spacing: 0) {
                topBar
                    .padding(.horizontal, 16)
                    .padding(.top, 8)
                    .padding(.bottom, 6)

                if let song = player.currentSong {
                    if sportMode {
                        sportModeBody(song: song)
                    } else {
                        standardModeBody(song: song)
                    }
                } else {
                    emptyReadyToListenBody
                }
            }
        }
        .onAppear {
            coverAccent.update(urlString: player.currentSong?.cover ?? "")
        }
        .onChange(of: player.currentSong?.cover ?? "") { newCover in
            coverAccent.update(urlString: newCover)
        }
        .sheet(isPresented: $showQueueSheet) {
            PlayQueueSheet()
                .environmentObject(store)
                .environmentObject(player)
                .presentationDetents([.medium, .large])
        }
        .sheet(isPresented: $showQualitySheet) {
            QualityPickerSheet()
                .environmentObject(store)
                .environmentObject(player)
                .presentationDetents([.medium])
        }
        .sheet(isPresented: $showSpeedSheet) {
            SpeedPickerSheet()
                .environmentObject(player)
                .presentationDetents([.height(260)])
        }
        .sheet(isPresented: $showSleepTimerSheet) {
            SleepTimerSheet()
                .environmentObject(player)
                .presentationDetents([.height(300)])
        }
        .sheet(isPresented: $showLyricToolsSheet) {
            LyricToolsSheet()
                .environmentObject(store)
                .environmentObject(player)
                .presentationDetents([.medium, .large])
        }
        .sheet(isPresented: $showCollectionSheet) {
            if let song = player.currentSong {
                AddToCollectionSheet(song: song)
                    .environmentObject(store)
                    .presentationDetents([.medium])
            }
        }
    }

    // MARK: - 氛围背景

    @ViewBuilder
    private var ambientBackground: some View {
        if sportMode {
            LinearGradient(
                colors: [Pace.ink, Color(hex: 0x060C1A), Color(hex: 0x0B1936)],
                startPoint: .top,
                endPoint: .bottom
            )
        } else {
            let base = Pace.background(for: colorScheme)
            ZStack {
                base
                LinearGradient(
                    colors: [
                        coverAccent.accentColor.opacity(colorScheme == .dark ? 0.42 : 0.20),
                        coverAccent.accentColor.opacity(colorScheme == .dark ? 0.14 : 0.06),
                        base
                    ],
                    startPoint: .top,
                    endPoint: .bottom
                )
            }
        }
    }

    // MARK: - 顶栏（左上角收起 + 音质胶囊 + 运动模式 + 右上角搜索直达）

    private var topBar: some View {
        HStack(spacing: 10) {
            Button(action: onCollapse) {
                Image(systemName: "chevron.down")
                    .font(.system(size: 18, weight: .semibold))
                    .foregroundStyle(sportMode ? Color.white : Color.primary)
                    .frame(width: 38, height: 38)
                    .background((sportMode ? Color.white.opacity(0.12) : Pace.surfaceContainer(for: colorScheme).opacity(0.8)), in: Circle())
            }
            .buttonStyle(.plain)

            Spacer()

            if player.hasTrack {
                Button {
                    showQualitySheet = true
                } label: {
                    HStack(spacing: 5) {
                        if player.isPlayingOfflineLocal {
                            Image(systemName: "checkmark.seal.fill")
                                .font(.caption2)
                                .foregroundStyle(sportMode ? Pace.volt : Pace.positive(for: colorScheme))
                        }
                        Text(qualityBadgeText)
                            .font(.caption2.weight(.semibold))
                            .lineLimit(1)
                        Image(systemName: "chevron.down")
                            .font(.system(size: 9, weight: .bold))
                    }
                    .padding(.horizontal, 12)
                    .padding(.vertical, 6)
                    .background(
                        (sportMode ? Color.white.opacity(0.14) : Pace.surfaceContainer(for: colorScheme).opacity(0.88)),
                        in: Capsule()
                    )
                    .foregroundStyle(sportMode ? .white : .primary)
                }
                .buttonStyle(.plain)
            } else {
                Text("Go Music")
                    .font(.headline.weight(.bold))
                    .foregroundStyle(sportMode ? .white : .primary)
            }

            Spacer()

            if player.hasTrack {
                Button {
                    withAnimation(.spring(response: 0.32, dampingFraction: 0.85)) {
                        sportMode.toggle()
                    }
                } label: {
                    HStack(spacing: 4) {
                        Image(systemName: "figure.run")
                            .font(.system(size: 14, weight: .bold))
                        if sportMode {
                            Text("退出")
                                .font(.caption2.weight(.bold))
                        }
                    }
                    .padding(.horizontal, sportMode ? 10 : 0)
                    .frame(minWidth: 38, minHeight: 38)
                    .background(
                        sportMode ? Pace.volt : Pace.surfaceContainer(for: colorScheme).opacity(0.8),
                        in: Capsule()
                    )
                    .foregroundStyle(sportMode ? Pace.ink : Color.primary)
                }
                .buttonStyle(.plain)
            }

            Button(action: onOpenSearch) {
                Image(systemName: "magnifyingglass")
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(sportMode ? Color.white : Color.primary)
                    .frame(width: 38, height: 38)
                    .background((sportMode ? Color.white.opacity(0.12) : Pace.surfaceContainer(for: colorScheme).opacity(0.8)), in: Circle())
            }
            .buttonStyle(.plain)
        }
    }

    // MARK: - 空状态「随时开听」（v1.8.1）

    private var emptyReadyToListenBody: some View {
        VStack(spacing: 22) {
            Spacer()

            ZStack {
                Circle()
                    .fill(
                        LinearGradient(
                            colors: [Pace.cobalt, Pace.ink],
                            startPoint: .topLeading,
                            endPoint: .bottomTrailing
                        )
                    )
                    .frame(width: 132, height: 132)
                    .shadow(color: Pace.cobalt.opacity(0.35), radius: 22, y: 10)

                HStack(spacing: 8) {
                    RoundedRectangle(cornerRadius: 4).fill(.white.opacity(0.9)).frame(width: 10, height: 28)
                    RoundedRectangle(cornerRadius: 4).fill(.white).frame(width: 10, height: 60)
                    RoundedRectangle(cornerRadius: 4).fill(Pace.volt).frame(width: 10, height: 44)
                    RoundedRectangle(cornerRadius: 4).fill(Pace.ice).frame(width: 10, height: 22)
                }
                .rotationEffect(.degrees(18.8))
            }

            VStack(spacing: 8) {
                Text("随时开听")
                    .font(.title2.weight(.bold))
                Text("12 平台无损跨源 · 精选英文播客双语字幕 · 离线自由畅听")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
                    .padding(.horizontal, 28)
            }

            VStack(spacing: 12) {
                HStack(spacing: 12) {
                    quickStartCard(title: "发现榜单", subtitle: "精选与播客", icon: "sparkles", tint: Pace.cobalt) {
                        store.selectedTab = 0
                        onCollapse()
                    }
                    quickStartCard(title: "全网搜索", subtitle: "13 音源直达", icon: "magnifyingglass", tint: Color(hex: 0x0A6B5C)) {
                        onOpenSearch()
                    }
                }
                HStack(spacing: 12) {
                    quickStartCard(title: "本地音频", subtitle: "\(store.localAudio.songs.count) 首离线", icon: "folder.fill", tint: Color(hex: 0x6E4D00)) {
                        store.selectedTab = 1
                        onCollapse()
                    }
                    quickStartCard(title: "我的音乐库", subtitle: "\(store.favorites.count) 首收藏", icon: "heart.fill", tint: Color(hex: 0x9F193C)) {
                        store.selectedTab = 2
                        onCollapse()
                    }
                }
            }
            .padding(.horizontal, 24)

            if !store.recentPlayed.isEmpty || !store.favorites.isEmpty || !store.localAudio.songs.isEmpty {
                Button {
                    _ = player.resumeOrAutoStartIfIdle(
                        fallbackCandidates: [store.recentPlayed, store.favorites, store.localAudio.songs]
                    )
                } label: {
                    Label("一键继续上次播放", systemImage: "play.fill")
                        .font(.subheadline.weight(.semibold))
                        .padding(.horizontal, 24)
                        .padding(.vertical, 12)
                        .background(Pace.cobalt, in: Capsule())
                        .foregroundStyle(.white)
                }
                .buttonStyle(.plain)
                .padding(.top, 4)
            }

            Spacer()
        }
    }

    private func quickStartCard(title: String, subtitle: String, icon: String, tint: Color, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 10) {
                Image(systemName: icon)
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(tint)
                    .frame(width: 34, height: 34)
                    .background(tint.opacity(0.14), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                VStack(alignment: .leading, spacing: 2) {
                    Text(title).font(.subheadline.weight(.semibold)).foregroundStyle(.primary)
                    Text(subtitle).font(.caption2).foregroundStyle(.secondary)
                }
                Spacer()
            }
            .padding(12)
            .background(Pace.surface(for: colorScheme).opacity(0.9), in: RoundedRectangle(cornerRadius: 16, style: .continuous))
        }
        .buttonStyle(.plain)
    }

    // MARK: - 标准全屏模式

    private func standardModeBody(song: SongDTO) -> some View {
        VStack(spacing: 0) {
            // 居中主舞台：点击封面切换大歌词视图
            if showLyricsStage {
                VStack(spacing: 6) {
                    HStack(spacing: 10) {
                        ArtworkView(url: song.cover, size: 42)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(song.name).font(.subheadline.weight(.semibold)).lineLimit(1)
                            HStack(spacing: 6) {
                                Text(song.artist).font(.caption).foregroundStyle(.secondary).lineLimit(1)
                                SourcePill(sourceId: song.source, compact: true)
                            }
                        }
                        Spacer()
                        Button {
                            lyricMode = lyricMode.next
                        } label: {
                            Text(lyricMode.label)
                                .font(.caption.weight(.bold))
                                .frame(width: 28, height: 28)
                                .background(Pace.primary(for: colorScheme).opacity(0.16), in: Circle())
                                .foregroundStyle(Pace.primary(for: colorScheme))
                        }
                        .buttonStyle(.plain)
                        Button {
                            showLyricToolsSheet = true
                        } label: {
                            Image(systemName: "slider.horizontal.3")
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                                .frame(width: 30, height: 30)
                        }
                        .buttonStyle(.plain)
                        Button {
                            withAnimation(.easeInOut(duration: 0.25)) { showLyricsStage = false }
                        } label: {
                            Image(systemName: "photo")
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                                .frame(width: 30, height: 30)
                        }
                        .buttonStyle(.plain)
                    }
                    .padding(.horizontal, 20)
                    .padding(.top, 4)

                    if player.isTranslatingLyrics {
                        HStack(spacing: 6) {
                            ProgressView().scaleEffect(0.65)
                            Text("正在补齐英译中双语译文…")
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                        }
                    }

                    InteractiveLyricsView(
                        lyricMode: lyricMode,
                        compact: false,
                        onTapBackground: {
                            withAnimation(.easeInOut(duration: 0.25)) { showLyricsStage = false }
                        }
                    )
                }
                .frame(maxHeight: .infinity)
            } else {
                VStack(spacing: 14) {
                    Spacer(minLength: 4)

                    ArtworkView(url: song.cover, size: 268)
                        .shadow(color: coverAccent.accentColor.opacity(0.32), radius: 24, y: 12)
                        .onTapGesture {
                            withAnimation(.easeInOut(duration: 0.25)) { showLyricsStage = true }
                        }

                    // 标题 + 歌手 + 收藏/下载快捷按钮
                    HStack(alignment: .center, spacing: 12) {
                        VStack(alignment: .leading, spacing: 4) {
                            HStack(spacing: 6) {
                                Text(song.name)
                                    .font(.title3.weight(.bold))
                                    .lineLimit(1)
                                SourcePill(sourceId: song.source, compact: true)
                            }
                            Text(song.album.isEmpty ? song.artist : "\(song.artist) · \(song.album)")
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                                .lineLimit(1)
                        }
                        Spacer()

                        Button {
                            store.toggleFavorite(song)
                        } label: {
                            Image(systemName: store.isFavorite(song) ? "heart.fill" : "heart")
                                .font(.title3)
                                .foregroundStyle(store.isFavorite(song) ? .red : .secondary)
                                .frame(width: 36, height: 36)
                        }
                        .buttonStyle(.plain)

                        if !song.isLocal {
                            downloadButton(song: song)
                        }
                    }
                    .padding(.horizontal, 24)

                    if let error = player.errorText {
                        Text(error)
                            .font(.caption2)
                            .foregroundStyle(.orange)
                            .lineLimit(2)
                            .padding(.horizontal, 24)
                    }

                    // 迷你双语歌词预览区（轻点展开全屏双语歌词）
                    InteractiveLyricsView(
                        lyricMode: lyricMode,
                        compact: true,
                        onTapBackground: {
                            withAnimation(.easeInOut(duration: 0.25)) { showLyricsStage = true }
                        }
                    )
                    .frame(minHeight: 74, maxHeight: 112)
                }
                .frame(maxHeight: .infinity)
            }

            // 进度条 + 播放控制 + 底部工具栏
            VStack(spacing: 10) {
                progressSlider(tint: Pace.primary(for: colorScheme), textColor: .secondary)

                // 主播控区：播放模式 / 上一首 / 播放暂停 / 下一首 / 队列
                HStack(spacing: 0) {
                    Button {
                        player.cyclePlayMode()
                        store.showToast(player.playMode.label)
                    } label: {
                        Image(systemName: player.playMode.systemImage)
                            .font(.title3)
                            .foregroundStyle(player.playMode == .order ? Color.secondary : Pace.primary(for: colorScheme))
                            .frame(width: 44, height: 44)
                    }
                    .buttonStyle(.plain)

                    Spacer()

                    Button {
                        player.previous()
                    } label: {
                        Image(systemName: "backward.end.fill")
                            .font(.title2)
                            .foregroundStyle(.primary)
                            .frame(width: 48, height: 48)
                    }
                    .buttonStyle(.plain)

                    Spacer()

                    Button {
                        player.toggle()
                    } label: {
                        ZStack {
                            Circle()
                                .fill(Pace.primary(for: colorScheme))
                                .frame(width: 68, height: 68)
                                .shadow(color: Pace.primary(for: colorScheme).opacity(0.35), radius: 12, y: 6)
                            if player.isLoading {
                                ProgressView().tint(colorScheme == .dark ? Pace.ink : .white)
                            } else {
                                Image(systemName: player.isPlaying ? "pause.fill" : "play.fill")
                                    .font(.system(size: 28, weight: .bold))
                                    .foregroundStyle(colorScheme == .dark ? Pace.ink : .white)
                                    .offset(x: player.isPlaying ? 0 : 2)
                            }
                        }
                    }
                    .buttonStyle(.plain)

                    Spacer()

                    Button {
                        player.next(userInitiated: true)
                    } label: {
                        Image(systemName: "forward.end.fill")
                            .font(.title2)
                            .foregroundStyle(.primary)
                            .frame(width: 48, height: 48)
                    }
                    .buttonStyle(.plain)

                    Spacer()

                    Button {
                        showQueueSheet = true
                    } label: {
                        ZStack(alignment: .topTrailing) {
                            Image(systemName: "list.bullet")
                                .font(.title3)
                                .foregroundStyle(.primary)
                                .frame(width: 44, height: 44)
                            if player.queue.count > 1 {
                                Text("\(min(99, player.queue.count))")
                                    .font(.system(size: 9, weight: .bold))
                                    .padding(.horizontal, 4)
                                    .padding(.vertical, 1)
                                    .background(Pace.primary(for: colorScheme), in: Capsule())
                                    .foregroundStyle(colorScheme == .dark ? Pace.ink : .white)
                                    .offset(x: 2, y: 4)
                            }
                        }
                    }
                    .buttonStyle(.plain)
                }

                // 底部辅助条：词辅模式 / 倍速 / 睡眠定时 / 加歌单 / 调词
                HStack {
                    utilityChip(label: "词:\(lyricMode.label)", icon: "captions.bubble") {
                        lyricMode = lyricMode.next
                    }
                    Spacer()
                    utilityChip(
                        label: player.playbackSpeed == 1.0 ? "倍速" : String(format: "%.2gx", player.playbackSpeed),
                        icon: "speedometer"
                    ) {
                        showSpeedSheet = true
                    }
                    Spacer()
                    utilityChip(
                        label: player.sleepTimerRemainingSec > 0 ? player.sleepTimerLabel : "定时",
                        icon: "moon.zzz"
                    ) {
                        showSleepTimerSheet = true
                    }
                    Spacer()
                    utilityChip(label: "歌单", icon: "text.badge.plus") {
                        showCollectionSheet = true
                    }
                    Spacer()
                    utilityChip(label: "调词", icon: "text.magnifyingglass") {
                        showLyricToolsSheet = true
                    }
                }
                .padding(.top, 2)
            }
            .padding(.horizontal, 24)
            .padding(.bottom, 18)
        }
    }

    // MARK: - 运动模式（v1.8.0 高对比防误触）

    private func sportModeBody(song: SongDTO) -> some View {
        VStack(spacing: 18) {
            Spacer(minLength: 6)

            // 顶部歌曲与当前双语大字歌词
            VStack(spacing: 8) {
                HStack(spacing: 8) {
                    ArtworkView(url: song.cover, size: 46)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(song.name)
                            .font(.headline.weight(.bold))
                            .foregroundStyle(.white)
                            .lineLimit(1)
                        Text(song.artist)
                            .font(.caption)
                            .foregroundStyle(Pace.frost.opacity(0.75))
                            .lineLimit(1)
                    }
                    Spacer()
                    Button {
                        store.toggleFavorite(song)
                    } label: {
                        Image(systemName: store.isFavorite(song) ? "heart.fill" : "heart")
                            .font(.title2)
                            .foregroundStyle(store.isFavorite(song) ? Pace.alert : Pace.frost)
                    }
                    .buttonStyle(.plain)
                }
                .padding(.horizontal, 24)

                VStack(spacing: 6) {
                    if let lyrics = player.lyrics,
                       player.activeLineIndex >= 0,
                       player.activeLineIndex < lyrics.lines.count {
                        let line = lyrics.lines[player.activeLineIndex]
                        Text(line.text)
                            .font(.title3.weight(.bold))
                            .foregroundStyle(Pace.volt)
                            .multilineTextAlignment(.center)
                            .lineLimit(3)
                        if !line.translation.isEmpty {
                            Text(line.translation)
                                .font(.subheadline.weight(.medium))
                                .foregroundStyle(Pace.frost.opacity(0.9))
                                .multilineTextAlignment(.center)
                                .lineLimit(2)
                        }
                    } else {
                        Text("疾风节拍 · 运动模式")
                            .font(.headline.weight(.bold))
                            .foregroundStyle(Pace.volt)
                        Text("超大触控区防误触，专心奔跑")
                            .font(.caption)
                            .foregroundStyle(Pace.frost.opacity(0.7))
                    }
                }
                .frame(minHeight: 88)
                .padding(.horizontal, 24)
            }

            Spacer(minLength: 4)

            // 超大防误触播控按钮
            VStack(spacing: 20) {
                Button {
                    player.toggle()
                } label: {
                    ZStack {
                        RoundedRectangle(cornerRadius: 34, style: .continuous)
                            .fill(Pace.volt)
                            .frame(maxWidth: .infinity)
                            .frame(height: 112)
                            .shadow(color: Pace.volt.opacity(0.28), radius: 18, y: 8)
                        if player.isLoading {
                            ProgressView().tint(Pace.ink).scaleEffect(1.3)
                        } else {
                            HStack(spacing: 12) {
                                Image(systemName: player.isPlaying ? "pause.fill" : "play.fill")
                                    .font(.system(size: 38, weight: .black))
                                Text(player.isPlaying ? "暂停" : "播放")
                                    .font(.title2.weight(.black))
                            }
                            .foregroundStyle(Pace.ink)
                        }
                    }
                }
                .buttonStyle(.plain)

                HStack(spacing: 16) {
                    Button {
                        player.previous()
                    } label: {
                        VStack(spacing: 4) {
                            Image(systemName: "backward.end.fill").font(.title)
                            Text("上一首").font(.caption.weight(.bold))
                        }
                        .foregroundStyle(.white)
                        .frame(maxWidth: .infinity)
                        .frame(height: 82)
                        .background(Color.white.opacity(0.12), in: RoundedRectangle(cornerRadius: 24, style: .continuous))
                    }
                    .buttonStyle(.plain)

                    Button {
                        player.next(userInitiated: true)
                    } label: {
                        VStack(spacing: 4) {
                            Image(systemName: "forward.end.fill").font(.title)
                            Text("下一首").font(.caption.weight(.bold))
                        }
                        .foregroundStyle(.white)
                        .frame(maxWidth: .infinity)
                        .frame(height: 82)
                        .background(Color.white.opacity(0.12), in: RoundedRectangle(cornerRadius: 24, style: .continuous))
                    }
                    .buttonStyle(.plain)
                }

                // 播客/长音频快退快进 + 队列按钮
                HStack(spacing: 12) {
                    Button { player.skipBy(seconds: -15) } label: {
                        Label("-15s", systemImage: "gobackward.15")
                            .font(.subheadline.weight(.semibold))
                            .foregroundStyle(Pace.frost)
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 12)
                            .background(Color.white.opacity(0.08), in: Capsule())
                    }
                    .buttonStyle(.plain)

                    Button { showQueueSheet = true } label: {
                        Label("队列 \(player.queue.count)", systemImage: "list.bullet")
                            .font(.subheadline.weight(.semibold))
                            .foregroundStyle(Pace.frost)
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 12)
                            .background(Color.white.opacity(0.08), in: Capsule())
                    }
                    .buttonStyle(.plain)

                    Button { player.skipBy(seconds: 15) } label: {
                        Label("+15s", systemImage: "goforward.15")
                            .font(.subheadline.weight(.semibold))
                            .foregroundStyle(Pace.frost)
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 12)
                            .background(Color.white.opacity(0.08), in: Capsule())
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(.horizontal, 22)

            progressSlider(tint: Pace.volt, textColor: Pace.frost.opacity(0.75))
                .padding(.horizontal, 24)
                .padding(.bottom, 18)
        }
    }

    // MARK: - 辅助组件

    private func progressSlider(tint: Color, textColor: Color) -> some View {
        VStack(spacing: 4) {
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
            .tint(tint)

            HStack {
                Text(timeText(draggingPosition ?? player.position))
                Spacer()
                Text(timeText(player.duration))
            }
            .font(.caption2.monospacedDigit())
            .foregroundStyle(textColor)
        }
    }

    private func utilityChip(label: String, icon: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            VStack(spacing: 3) {
                Image(systemName: icon).font(.system(size: 14, weight: .medium))
                Text(label).font(.system(size: 10, weight: .medium)).lineLimit(1)
            }
            .foregroundStyle(.secondary)
            .frame(minWidth: 46)
        }
        .buttonStyle(.plain)
    }

    @ViewBuilder
    private func downloadButton(song: SongDTO) -> some View {
        Button {
            store.download(song)
        } label: {
            if currentDownloadTask?.isActive == true {
                ProgressView().frame(width: 36, height: 36)
            } else if player.isPlayingOfflineLocal || currentDownloadTask?.isPlayable == true {
                Image(systemName: "checkmark.circle.fill")
                    .font(.title3)
                    .foregroundStyle(Pace.positive(for: colorScheme))
                    .frame(width: 36, height: 36)
            } else {
                Image(systemName: "arrow.down.circle")
                    .font(.title3)
                    .foregroundStyle(.secondary)
                    .frame(width: 36, height: 36)
            }
        }
        .buttonStyle(.plain)
        .disabled(currentDownloadTask?.isActive == true)
    }

    private func timeText(_ seconds: Double) -> String {
        guard seconds.isFinite, seconds >= 0 else { return "0:00" }
        let total = Int(seconds)
        let h = total / 3600
        let m = (total % 3600) / 60
        let s = total % 60
        return h > 0 ? String(format: "%d:%02d:%02d", h, m, s) : String(format: "%d:%02d", m, s)
    }
}

// MARK: - 自由滑动 + 点击跳播交互式双语歌词视图

struct InteractiveLyricsView: View {
    @EnvironmentObject private var player: PlayerEngine
    @Environment(\.colorScheme) private var colorScheme

    let lyricMode: LyricDisplayMode
    let compact: Bool
    var onTapBackground: () -> Void

    @State private var userScrollingUntil: Date = .distantPast

    var body: some View {
        if let lyrics = player.lyrics, !lyrics.isEmpty {
            ScrollViewReader { proxy in
                ScrollView(showsIndicators: false) {
                    LazyVStack(spacing: compact ? 8 : 16) {
                        if !compact {
                            Spacer().frame(height: 60)
                        }
                        ForEach(Array(lyrics.lines.enumerated()), id: \.offset) { index, line in
                            let isActive = lyrics.isTimed && index == player.activeLineIndex
                            VStack(spacing: 3) {
                                Text(line.text)
                                    .font(
                                        compact
                                            ? (isActive ? .subheadline.weight(.semibold) : .footnote)
                                            : (isActive ? .title3.weight(.bold) : .body)
                                    )
                                    .foregroundStyle(
                                        isActive
                                            ? Pace.primary(for: colorScheme)
                                            : (lyrics.isTimed ? Color.secondary : Color.primary.opacity(0.88))
                                    )
                                    .multilineTextAlignment(lyrics.isTimed ? .center : .leading)

                                if shouldShowTranslation(line) {
                                    Text(line.translation)
                                        .font(compact ? .caption2 : .subheadline)
                                        .foregroundStyle(isActive ? Color.primary.opacity(0.85) : Color.secondary.opacity(0.82))
                                        .multilineTextAlignment(lyrics.isTimed ? .center : .leading)
                                }

                                if shouldShowRomaji(line) {
                                    Text(line.romaji)
                                        .font(.caption)
                                        .foregroundStyle(.tertiary)
                                        .multilineTextAlignment(lyrics.isTimed ? .center : .leading)
                                }
                            }
                            .frame(maxWidth: .infinity, alignment: lyrics.isTimed ? .center : .leading)
                            .contentShape(Rectangle())
                            .onTapGesture {
                                if compact {
                                    onTapBackground()
                                } else if lyrics.isTimed && line.startMs >= 0 {
                                    let targetSec = max(0, Double(line.startMs - player.lyricOffsetMs) / 1000.0)
                                    player.seek(to: targetSec)
                                    userScrollingUntil = .distantPast
                                }
                            }
                            .id(index)
                        }
                        if !compact {
                            Spacer().frame(height: 120)
                        }
                    }
                    .padding(.horizontal, 24)
                    .padding(.vertical, compact ? 4 : 12)
                }
                .simultaneousGesture(
                    DragGesture(minimumDistance: 10).onChanged { _ in
                        if !compact {
                            userScrollingUntil = Date().addingTimeInterval(4.0)
                        }
                    }
                )
                .onChange(of: player.activeLineIndex) { newValue in
                    guard lyrics.isTimed, newValue >= 0, Date() >= userScrollingUntil else { return }
                    withAnimation(.easeInOut(duration: 0.25)) {
                        proxy.scrollTo(newValue, anchor: .center)
                    }
                }
                .onAppear {
                    if lyrics.isTimed && player.activeLineIndex >= 0 {
                        proxy.scrollTo(player.activeLineIndex, anchor: .center)
                    }
                }
            }
        } else {
            VStack(spacing: 6) {
                if player.isTranslatingLyrics {
                    ProgressView().scaleEffect(0.85)
                    Text("正在加载双语歌词…").font(.caption).foregroundStyle(.secondary)
                } else {
                    Image(systemName: "text.alignleft").font(compact ? .body : .title2).foregroundStyle(.tertiary)
                    Text("暂无歌词 / 文稿").font(.caption).foregroundStyle(.secondary)
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .contentShape(Rectangle())
            .onTapGesture(perform: onTapBackground)
        }
    }

    private func shouldShowTranslation(_ line: LyricLineDTO) -> Bool {
        guard !line.translation.isEmpty else { return false }
        return lyricMode == .translation || lyricMode == .both
    }

    private func shouldShowRomaji(_ line: LyricLineDTO) -> Bool {
        guard !line.romaji.isEmpty else { return false }
        return lyricMode == .romaji || lyricMode == .both
    }
}

// MARK: - 辅助弹窗：音质 / 倍速 / 睡眠定时 / 歌词微调与换词 / 加入歌单

private struct QualityPickerSheet: View {
    @EnvironmentObject private var store: AppStore
    @EnvironmentObject private var player: PlayerEngine
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                Button {
                    player.setQualityOverride(nil)
                    dismiss()
                } label: {
                    HStack {
                        Text("跟随全局默认设置（推荐）")
                        Spacer()
                        if player.qualityOverride == nil {
                            Image(systemName: "checkmark").foregroundStyle(Color.accentColor)
                        }
                    }
                }
                ForEach(store.qualities.filter(\.userSelectable)) { q in
                    Button {
                        player.setQualityOverride(q.id)
                        store.showToast("已切换至 \(q.label)")
                        dismiss()
                    } label: {
                        HStack {
                            Text(q.label)
                            Spacer()
                            if player.qualityOverride == q.id {
                                Image(systemName: "checkmark").foregroundStyle(Color.accentColor)
                            }
                        }
                    }
                }
            }
            .navigationTitle("切换本曲音质")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) { Button("关闭") { dismiss() } }
            }
        }
    }
}

private struct SpeedPickerSheet: View {
    @EnvironmentObject private var player: PlayerEngine
    @Environment(\.dismiss) private var dismiss

    private let presets: [Float] = [0.5, 0.75, 1.0, 1.25, 1.5, 1.75, 2.0]

    var body: some View {
        NavigationStack {
            VStack(spacing: 18) {
                Text(String(format: "%.2gx", player.playbackSpeed))
                    .font(.largeTitle.weight(.bold).monospacedDigit())
                    .padding(.top, 8)
                LazyVGrid(columns: [GridItem(.adaptive(minimum: 72), spacing: 10)], spacing: 10) {
                    ForEach(presets, id: \.self) { rate in
                        let selected = abs(player.playbackSpeed - rate) < 0.01
                        Button {
                            player.setPlaybackSpeed(rate)
                        } label: {
                            Text(String(format: "%.2gx", rate))
                                .font(.subheadline.weight(.semibold))
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 10)
                                .background(selected ? Color.accentColor : Color.secondary.opacity(0.14), in: Capsule())
                                .foregroundStyle(selected ? .white : .primary)
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(.horizontal, 20)
                Spacer()
            }
            .navigationTitle("播放倍速")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) { Button("完成") { dismiss() } }
            }
        }
    }
}

private struct SleepTimerSheet: View {
    @EnvironmentObject private var player: PlayerEngine
    @Environment(\.dismiss) private var dismiss

    private let options = [0, 10, 15, 30, 45, 60, 90]

    var body: some View {
        NavigationStack {
            List {
                ForEach(options, id: \.self) { min in
                    Button {
                        player.setSleepTimer(minutes: min)
                        dismiss()
                    } label: {
                        HStack {
                            Text(min == 0 ? "关闭定时" : "\(min) 分钟后暂停播放")
                            Spacer()
                            if min == 0 && player.sleepTimerRemainingSec == 0 {
                                Image(systemName: "checkmark").foregroundStyle(Color.accentColor)
                            }
                        }
                    }
                }
            }
            .navigationTitle(player.sleepTimerRemainingSec > 0 ? "剩余 \(player.sleepTimerLabel)" : "睡眠定时")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) { Button("关闭") { dismiss() } }
            }
        }
    }
}

private struct LyricToolsSheet: View {
    @EnvironmentObject private var store: AppStore
    @EnvironmentObject private var player: PlayerEngine
    @Environment(\.dismiss) private var dismiss

    @State private var query: String = ""
    @State private var candidates: [SongDTO] = []
    @State private var searching = false

    var body: some View {
        NavigationStack {
            List {
                Section("时间轴偏移微调") {
                    HStack {
                        Button("-0.5s") { player.adjustLyricOffset(deltaMs: -500) }
                            .buttonStyle(.bordered)
                        Spacer()
                        Text(String(format: "%+.1fs", Double(player.lyricOffsetMs) / 1000.0))
                            .font(.headline.monospacedDigit())
                        Spacer()
                        Button("+0.5s") { player.adjustLyricOffset(deltaMs: 500) }
                            .buttonStyle(.bordered)
                    }
                    if player.lyricOffsetMs != 0 {
                        Button("重置偏移为 0.0s") { player.resetLyricOffset() }
                    }
                }

                Section("跨平台搜词换词") {
                    HStack {
                        TextField("输入歌名 / 歌手搜词", text: $query)
                            .submitLabel(.search)
                            .onSubmit { runCandidateSearch() }
                        if searching {
                            ProgressView().scaleEffect(0.8)
                        } else {
                            Button("搜索") { runCandidateSearch() }
                        }
                    }
                    if player.hasCustomLyricOverride {
                        Button("恢复默认原曲歌词", role: .destructive) {
                            player.clearLyricOverride()
                            dismiss()
                        }
                    }
                    ForEach(candidates, id: \.uniqueKey) { cand in
                        Button {
                            player.applyLyricOverride(targetSong: cand)
                            store.showToast("已更换歌词：\(cand.name)")
                            dismiss()
                        } label: {
                            HStack {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(cand.name).font(.subheadline).foregroundStyle(.primary)
                                    Text(cand.artist).font(.caption2).foregroundStyle(.secondary)
                                }
                                Spacer()
                                SourcePill(sourceId: cand.source, compact: true)
                            }
                        }
                    }
                }
            }
            .navigationTitle("歌词调整与换词")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) { Button("完成") { dismiss() } }
            }
            .onAppear {
                if query.isEmpty, let s = player.currentSong {
                    query = "\(s.name) \(s.artist)".trimmingCharacters(in: .whitespaces)
                }
            }
        }
    }

    private func runCandidateSearch() {
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty else { return }
        searching = true
        Task {
            defer { searching = false }
            candidates = (try? await store.core.lyricCandidates(keyword: q, limitPerSource: 6)) ?? []
        }
    }
}

struct AddToCollectionSheet: View {
    @EnvironmentObject private var store: AppStore
    @Environment(\.dismiss) private var dismiss

    let song: SongDTO
    @State private var newName = ""

    var body: some View {
        NavigationStack {
            List {
                Section("新建歌单并加入") {
                    HStack {
                        TextField("输入新歌单名", text: $newName)
                        Button("创建") {
                            store.createCollection(named: newName, songs: [song])
                            dismiss()
                        }
                        .disabled(newName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    }
                }
                Section("已有自建歌单") {
                    if store.collections.isEmpty {
                        Text("暂无自建歌单").foregroundStyle(.secondary).font(.footnote)
                    }
                    ForEach(store.collections) { col in
                        Button {
                            store.addToCollection(song, collectionId: col.id)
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
            .navigationTitle("加入自建歌单")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) { Button("关闭") { dismiss() } }
            }
        }
    }
}

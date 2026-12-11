import SwiftUI
import UIKit

struct SettingsView: View {
    @EnvironmentObject private var store: AppStore

    @State private var loginSource: MusicSourceDTO?
    @State private var backupJson: String = ""
    @State private var showBackupSheet = false
    @State private var restoreText: String = ""
    @State private var showRestoreSheet = false
    @State private var cacheSizeBytes: Int64 = 0
    @State private var message: String?

    private let cacheQuotaOptions = [128, 256, 512, 1024, 2048]

    var body: some View {
        NavigationStack {
            Form {
                Section("音质与播放") {
                    Picker("默认音质", selection: Binding(
                        get: { store.defaultQuality },
                        set: { store.setDefaultQuality($0) }
                    )) {
                        ForEach(store.qualities.filter(\.userSelectable)) { quality in
                            Text(quality.label).tag(quality.id)
                        }
                    }
                    Toggle("优先播放本地已下载歌曲（免流量）", isOn: Binding(
                        get: { store.preferLocalDownloadedPlayback },
                        set: { store.updateSettings(["preferLocalDownloadedPlayback": $0]) }
                    ))
                }

                Section {
                    HStack {
                        Text("当前边听边存占用")
                        Spacer()
                        Text(formatByteSize(cacheSizeBytes))
                            .font(.footnote.monospacedDigit())
                            .foregroundStyle(.secondary)
                    }
                    Picker("边听边存上限", selection: Binding(
                        get: {
                            cacheQuotaOptions.contains(store.audioCacheMaxMb) ? store.audioCacheMaxMb : 256
                        },
                        set: {
                            store.setAudioCacheMaxMb($0)
                            refreshCacheSize()
                        }
                    )) {
                        ForEach(cacheQuotaOptions, id: \.self) { mb in
                            Text(mb >= 1024 ? "\(mb / 1024) GB (\(mb) MB)" : "\(mb) MB").tag(mb)
                        }
                    }
                    Button(role: .destructive) {
                        AudioCacheStore.shared.clearAll()
                        refreshCacheSize()
                        message = "已清空边听边存缓存"
                    } label: {
                        Label("清空边听边存缓存", systemImage: "trash")
                    }
                } header: {
                    Text("边听边存")
                } footer: {
                    Text("在线听歌时自动把音频分片写入本地缓存池，超过上限按最近最少播放（LRU）自动清理；已缓存完的歌曲点下载会直接秒拷打标。")
                }

                Section {
                    Toggle("仅在 Wi-Fi 下执行后台下载", isOn: Binding(
                        get: { store.wifiOnlyDownload },
                        set: { store.updateSettings(["wifiOnlyDownload": $0]) }
                    ))
                    Stepper(
                        "最大同时下载数：\(store.maxConcurrentDownloads)",
                        value: Binding(
                            get: { store.maxConcurrentDownloads },
                            set: { store.updateSettings(["maxConcurrentDownloads": $0]) }
                        ),
                        in: 1...5
                    )
                    Toggle("写入音频封面与内嵌歌词标签", isOn: Binding(
                        get: { store.embedMetadata },
                        set: { store.updateSettings(["embedMetadata": $0]) }
                    ))
                    Toggle("同时导出同名 .lrc 歌词文件", isOn: Binding(
                        get: { store.exportLyricsLrc },
                        set: { store.updateSettings(["exportLyricsLrc": $0]) }
                    ))
                    Toggle("跳过本地已存在的同名歌曲", isOn: Binding(
                        get: { store.skipExistingFiles },
                        set: { store.updateSettings(["skipExistingFiles": $0]) }
                    ))
                } header: {
                    Text("后台下载与打标")
                } footer: {
                    Text("下载文件保存在「文件 → 我的 iPhone → Go Music → Music」，支持 MP3(ID3v2.3)、FLAC(Vorbis+Picture)、M4A(ilst) 标签与咪咕/汽水加密流自动解密。")
                }

                Section {
                    ForEach(store.sources) { source in
                        Toggle(isOn: Binding(
                            get: { store.enabledSourceIds.contains(source.id) },
                            set: { store.setSourceEnabled(source.id, enabled: $0) }
                        )) {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(source.name)
                                Text(source.short).font(.caption2).foregroundStyle(.secondary)
                            }
                        }
                    }
                } header: {
                    Text("搜索源")
                } footer: {
                    Text("每次搜索按顺序向每个源各取一批结果再交错合并，源越多越慢。")
                }

                Section {
                    ForEach(store.sources.filter { !$0.loginUrl.isEmpty }) { source in
                        Button {
                            loginSource = source
                        } label: {
                            HStack {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(source.name).foregroundStyle(.primary)
                                    if let cookie = store.cookies[source.id], !cookie.isEmpty {
                                        Text("已登录").font(.caption2).foregroundStyle(.green)
                                    } else {
                                        Text(source.cookieHint.isEmpty ? "未登录" : source.cookieHint)
                                            .font(.caption2).foregroundStyle(.secondary)
                                    }
                                }
                                Spacer()
                                Image(systemName: "chevron.right").font(.caption).foregroundStyle(.tertiary)
                            }
                        }
                    }
                } header: {
                    Text("登录")
                } footer: {
                    Text("登录页跑在应用内的 WKWebView 里，只把 cookie 存进本机沙盒，不上传任何服务器。")
                }

                Section("数据") {
                    Button {
                        backupJson = (try? store.core.exportBackup(includeSensitive: true)) ?? ""
                        showBackupSheet = true
                    } label: {
                        Label("导出备份 JSON", systemImage: "square.and.arrow.up")
                    }
                    Button {
                        restoreText = ""
                        showRestoreSheet = true
                    } label: {
                        Label("从 JSON 恢复", systemImage: "square.and.arrow.down")
                    }
                    NavigationLink {
                        ListenStatsView()
                    } label: {
                        Label("听歌统计", systemImage: "chart.bar")
                    }
                }

                Section("关于") {
                    HStack {
                        Text("版本")
                        Spacer()
                        Text("1.0.0 (M3)").foregroundStyle(.secondary)
                    }
                    HStack {
                        Text("共享核心")
                        Spacer()
                        Text("GoMusicCore (KMP)").foregroundStyle(.secondary)
                    }
                    HStack {
                        Text("下载目录")
                        Spacer()
                        Text("Documents/Music").foregroundStyle(.secondary)
                    }
                }

                if let message {
                    Section { Text(message).font(.footnote).foregroundStyle(.secondary) }
                }
            }
            .navigationTitle("设置")
            .onAppear { refreshCacheSize() }
            .sheet(item: $loginSource) { source in
                WebLoginView(source: source) { cookieHeader in
                    store.setCookie(sourceId: source.id, cookie: cookieHeader)
                    store.reloadLibrary()
                }
            }
            .sheet(isPresented: $showBackupSheet) {
                NavigationStack {
                    ScrollView {
                        Text(backupJson)
                            .font(.system(.caption, design: .monospaced))
                            .textSelection(.enabled)
                            .padding()
                    }
                    .navigationTitle("备份 JSON")
                    .navigationBarTitleDisplayMode(.inline)
                    .toolbar {
                        ToolbarItem(placement: .topBarTrailing) {
                            Button("复制") {
                                UIPasteboard.general.string = backupJson
                                message = "已复制到剪贴板"
                            }
                        }
                        ToolbarItem(placement: .topBarLeading) {
                            Button("关闭") { showBackupSheet = false }
                        }
                    }
                }
            }
            .sheet(isPresented: $showRestoreSheet) {
                NavigationStack {
                    VStack(spacing: 12) {
                        TextEditor(text: $restoreText)
                            .font(.system(.caption, design: .monospaced))
                            .frame(maxHeight: .infinity)
                            .overlay(RoundedRectangle(cornerRadius: 8).stroke(Color.secondary.opacity(0.3)))
                        Button("从剪贴板粘贴") {
                            restoreText = UIPasteboard.general.string ?? ""
                        }
                    }
                    .padding()
                    .navigationTitle("恢复备份")
                    .navigationBarTitleDisplayMode(.inline)
                    .toolbar {
                        ToolbarItem(placement: .topBarLeading) {
                            Button("关闭") { showRestoreSheet = false }
                        }
                        ToolbarItem(placement: .topBarTrailing) {
                            Button("恢复") {
                                do {
                                    let summary = try store.core.restoreBackup(restoreText, overwrite: false, restoreCookies: true)
                                    message = "已恢复 \(summary.favoritesCount) 首收藏 / \(summary.collectionsCount) 个歌单"
                                    store.reloadLibrary()
                                    showRestoreSheet = false
                                } catch {
                                    message = error.localizedDescription
                                }
                            }
                            .disabled(restoreText.isEmpty)
                        }
                    }
                }
            }
        }
    }

    private func refreshCacheSize() {
        cacheSizeBytes = AudioCacheStore.shared.currentSizeBytes()
    }

    private func formatByteSize(_ bytes: Int64) -> String {
        if bytes <= 0 { return "0 MB" }
        let mb = Double(bytes) / 1024.0 / 1024.0
        if mb >= 1.0 {
            return String(format: "%.1f MB", mb)
        }
        return String(format: "%.0f KB", Double(bytes) / 1024.0)
    }
}

struct ListenStatsView: View {
    @EnvironmentObject private var store: AppStore
    @State private var syncing = false

    var body: some View {
        List {
            Section("本地") {
                LabeledContent("本地累计", value: formatSeconds(store.listeningStats["localTotalSeconds"]))
                LabeledContent("今日", value: formatSeconds(store.listeningStats["todayLocalSeconds"]))
            }
            Section("平台") {
                ForEach(store.sources.filter { ["netease", "qq", "kugou", "kuwo"].contains($0.id) }) { source in
                    LabeledContent(source.name, value: "—")
                }
            }
            Button {
                syncing = true
                Task {
                    _ = try? await store.core.syncListenStats()
                    store.reloadLibrary()
                    syncing = false
                }
            } label: {
                HStack {
                    Label("同步各平台听歌时长", systemImage: "arrow.triangle.2.circlepath")
                    Spacer()
                    if syncing { ProgressView().scaleEffect(0.8) }
                }
            }
            .disabled(syncing)
        }
        .navigationTitle("听歌统计")
        .navigationBarTitleDisplayMode(.inline)
    }

    private func formatSeconds(_ raw: Any?) -> String {
        let seconds: Int64
        if let value = raw as? Int64 { seconds = value }
        else if let value = raw as? Int { seconds = Int64(value) }
        else if let value = raw as? Double { seconds = Int64(value) }
        else { return "—" }
        let h = seconds / 3600
        let m = (seconds % 3600) / 60
        return h > 0 ? "\(h) 小时 \(m) 分" : "\(m) 分"
    }
}

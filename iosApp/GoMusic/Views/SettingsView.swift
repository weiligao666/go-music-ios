import SwiftUI
import UIKit

/// 设置页（对齐安卓 v1.8.0 ~ v1.8.9，按 iOS 原生语义精简系统权限项）：
/// - 外观与启动：浅色/深色/跟随系统主题、Sonic Pulse 声波开屏开关、开屏结束自动播放开关（v1.8.6）；
/// - 音质与跨源：默认音质、Wi-Fi/蜂窝网络分离音质、自动跨平台升无损换源、本地已下载优先；
/// - 后台下载与音质保护：允许下载试听片段开关（v1.8.7 默认关闭）、仅 Wi-Fi 下载、并发度、封面双语歌词打标；
/// - 边听边存缓存管理、13 音源配置（含英文播客）、WKWebView 内置登录、JSON 备份与 WebDAV 云同步。
struct SettingsView: View {
    @EnvironmentObject private var store: AppStore

    @State private var loginSource: MusicSourceDTO?
    @State private var backupJson: String = ""
    @State private var showBackupSheet = false
    @State private var restoreText: String = ""
    @State private var showRestoreSheet = false
    @State private var showWebDavSheet = false
    @State private var cacheSizeBytes: Int64 = 0
    @State private var message: String?

    private let cacheQuotaOptions = [128, 256, 512, 1024, 2048]

    var body: some View {
        NavigationStack {
            Form {
                Section("外观与启动") {
                    Picker("主题外观", selection: Binding(
                        get: { store.themeMode.lowercased() },
                        set: { store.updateSettings(["themeMode": $0]) }
                    )) {
                        Text("跟随系统").tag("system")
                        Text("疾风浅色").tag("light")
                        Text("深空深色").tag("dark")
                    }
                    Toggle("Sonic Pulse 矢量声波开屏", isOn: Binding(
                        get: { store.splashAnimationEnabled },
                        set: { store.setSplashAnimationEnabled($0) }
                    ))
                    Toggle("开屏结束后自动播放", isOn: Binding(
                        get: { store.autoPlayOnLaunch },
                        set: { store.updateSettings(["autoPlayOnLaunch": $0]) }
                    ))
                }

                Section {
                    Picker("默认音质", selection: Binding(
                        get: { store.defaultQuality },
                        set: { store.setDefaultQuality($0) }
                    )) {
                        ForEach(store.qualities.filter(\.userSelectable)) { quality in
                            Text(quality.label).tag(quality.id)
                        }
                    }

                    Toggle("Wi-Fi 与蜂窝分别设置音质", isOn: Binding(
                        get: { store.separateNetworkQuality },
                        set: { store.updateSettings(["separateNetworkQuality": $0]) }
                    ))

                    if store.separateNetworkQuality {
                        Picker("Wi-Fi 下音质", selection: Binding(
                            get: { store.wifiQuality },
                            set: { store.updateSettings(["wifiPlayQuality": $0]) }
                        )) {
                            ForEach(store.qualities.filter(\.userSelectable)) { quality in
                                Text(quality.label).tag(quality.id)
                            }
                        }
                        Picker("蜂窝移动网络音质", selection: Binding(
                            get: { store.cellularQuality },
                            set: { store.updateSettings(["cellularPlayQuality": $0]) }
                        )) {
                            ForEach(store.qualities.filter(\.userSelectable)) { quality in
                                Text(quality.label).tag(quality.id)
                            }
                        }
                    }

                    Toggle("最高音质自动跨平台换源（无损竞速）", isOn: Binding(
                        get: { store.autoSwitchSource },
                        set: { store.updateSettings(["autoSwitchSource": $0]) }
                    ))

                    Toggle("优先播放本地已下载歌曲（免流量）", isOn: Binding(
                        get: { store.preferLocalDownloadedPlayback },
                        set: { store.updateSettings(["preferLocalDownloadedPlayback": $0]) }
                    ))
                } header: {
                    Text("音质与跨源引擎")
                } footer: {
                    Text("开启跨平台换源后，若原平台仅返回 128k 或试听片段，核心会自动竞速其余 11 个音乐平台升级为无损/高品音质（播客与 B 站视频自动豁免）。")
                }

                Section {
                    Toggle("允许下载试听片段（默认关闭以保护音质）", isOn: Binding(
                        get: { store.allowPreviewDownload },
                        set: { store.updateSettings(["allowPreviewDownload": $0]) }
                    ))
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
                    Toggle("写入音频封面与双语内嵌歌词标签", isOn: Binding(
                        get: { store.embedMetadata },
                        set: { store.updateSettings(["embedMetadata": $0]) }
                    ))
                    Toggle("同时导出同名 .lrc 双语歌词文件", isOn: Binding(
                        get: { store.exportLyricsLrc },
                        set: { store.updateSettings(["exportLyricsLrc": $0]) }
                    ))
                    Toggle("跳过本地已存在的同名歌曲", isOn: Binding(
                        get: { store.skipExistingFiles },
                        set: { store.updateSettings(["skipExistingFiles": $0]) }
                    ))
                } header: {
                    Text("后台下载与音质保护")
                } footer: {
                    Text("下载文件保存在「文件 → 我的 iPhone → Go Music → Music」，自动拦截异常损坏小包与试听片段，支持主备 CDN 容错、咪咕/汽水加密流解密与 ID3/FLAC/M4A 打标。")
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
                }

                Section {
                    ForEach(store.sources) { source in
                        Toggle(isOn: Binding(
                            get: { store.enabledSourceIds.contains(source.id) },
                            set: { store.setSourceEnabled(source.id, enabled: $0) }
                        )) {
                            HStack(spacing: 8) {
                                SourcePill(sourceId: source.id, compact: true)
                                Text(source.name)
                            }
                        }
                    }
                } header: {
                    Text("默认搜索音源（含英文播客）")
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
                    Text("平台内置网页登录")
                } footer: {
                    Text("登录页运行在应用内 WKWebView，仅把 Cookie 保存在本机沙盒内，不上传任何第三方服务器。")
                }

                Section("数据同步与统计") {
                    Button {
                        showWebDavSheet = true
                    } label: {
                        Label("WebDAV 云端备份与恢复", systemImage: "icloud.and.arrow.up")
                    }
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
                    LabeledContent("版本", value: "1.8.9 (iOS)")
                    LabeledContent("包名", value: "com.gomusic.ios")
                    LabeledContent("共享核心", value: "GoMusicCore (KMP v1.8.9)")
                    LabeledContent("下载目录", value: "Documents/Music")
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
            .sheet(isPresented: $showWebDavSheet) {
                WebDavSyncSheet()
                    .environmentObject(store)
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
                                    message = "已恢复 \(summary.favoritesCount) 首收藏 / \(summary.collectionsCount) 个歌单 / \(summary.boundPlaylistsCount) 个订阅"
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

private struct WebDavSyncSheet: View {
    @EnvironmentObject private var store: AppStore
    @Environment(\.dismiss) private var dismiss

    @State private var url: String = ""
    @State private var username: String = ""
    @State private var password: String = ""
    @State private var remoteDir: String = "GoMusic"
    @State private var includeSensitive = true
    @State private var busy = false
    @State private var statusText: String?

    var body: some View {
        NavigationStack {
            Form {
                Section("WebDAV 服务器配置") {
                    TextField("服务器地址（如 https://dav.jianguoyun.com/dav/）", text: $url)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    TextField("用户名", text: $username)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    SecureField("应用密码", text: $password)
                    TextField("远程子目录", text: $remoteDir)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    Toggle("包含平台登录 Cookie", isOn: $includeSensitive)
                }

                Section("同步操作") {
                    Button {
                        saveConfig()
                        Task {
                            busy = true
                            defer { busy = false }
                            do {
                                let msg = try await store.core.webDavUpload(includeSensitive: includeSensitive)
                                statusText = msg
                            } catch {
                                statusText = "上传失败：\(error.localizedDescription)"
                            }
                        }
                    } label: {
                        HStack {
                            Label("保存配置并上传备份", systemImage: "icloud.and.arrow.up")
                            Spacer()
                            if busy { ProgressView().scaleEffect(0.8) }
                        }
                    }
                    .disabled(busy || url.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)

                    Button {
                        saveConfig()
                        Task {
                            busy = true
                            defer { busy = false }
                            do {
                                let summary = try await store.core.webDavRestore(overwrite: false, restoreCookies: includeSensitive)
                                store.reloadLibrary()
                                statusText = "已合并恢复 \(summary.favoritesCount) 首收藏 / \(summary.collectionsCount) 个歌单 / \(summary.boundPlaylistsCount) 个订阅"
                            } catch {
                                statusText = "恢复失败：\(error.localizedDescription)"
                            }
                        }
                    } label: {
                        Label("从 WebDAV 合并恢复", systemImage: "icloud.and.arrow.down")
                    }
                    .disabled(busy || url.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }

                if let statusText {
                    Section {
                        Text(statusText).font(.footnote).foregroundStyle(.secondary)
                    }
                }
            }
            .navigationTitle("WebDAV 云同步")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("完成") {
                        saveConfig()
                        dismiss()
                    }
                }
            }
            .onAppear {
                let dav = (store.settings["webDav"] as? [String: Any]) ?? [:]
                url = (dav["url"] as? String) ?? ""
                username = (dav["username"] as? String) ?? ""
                password = (dav["password"] as? String) ?? ""
                let dir = (dav["remoteDir"] as? String) ?? ""
                remoteDir = dir.isEmpty ? "GoMusic" : dir
            }
        }
    }

    private func saveConfig() {
        var dav: [String: Any] = (store.settings["webDav"] as? [String: Any]) ?? [:]
        let cleanUrl = url.trimmingCharacters(in: .whitespacesAndNewlines)
        dav["enabled"] = !cleanUrl.isEmpty
        dav["url"] = cleanUrl
        dav["username"] = username.trimmingCharacters(in: .whitespacesAndNewlines)
        if !password.isEmpty {
            dav["password"] = password
        }
        dav["remoteDir"] = remoteDir.trimmingCharacters(in: .whitespacesAndNewlines)
        store.updateSettings(["webDav": dav])
    }
}

struct ListenStatsView: View {
    @EnvironmentObject private var store: AppStore
    @State private var syncing = false
    @State private var syncedStats: [ListenStatDTO] = []

    var body: some View {
        List {
            Section("本地统计") {
                LabeledContent("本地累计", value: formatSeconds(store.listeningStats["localTotalSeconds"]))
                LabeledContent("今日收听", value: formatSeconds(store.listeningStats["todayLocalSeconds"]))
            }
            Section("平台统计") {
                ForEach(store.sources.filter { ["netease", "qq", "kugou", "kuwo"].contains($0.id) }) { source in
                    let stat = syncedStats.first { $0.sourceId == source.id }
                    LabeledContent(source.name) {
                        if let stat, stat.syncedSeconds > 0 {
                            Text(formatSeconds(stat.syncedSeconds))
                        } else if let stat, !stat.message.isEmpty {
                            Text(stat.message).font(.caption2).foregroundStyle(.secondary)
                        } else {
                            Text("—").foregroundStyle(.secondary)
                        }
                    }
                }
            }
            Button {
                syncing = true
                Task {
                    syncedStats = (try? await store.core.syncListenStats()) ?? []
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

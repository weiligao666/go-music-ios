# Go Music iOS

把 `go-music-android` 的那套「12 平台搜索 / 解析 / 解密 / 打标 + 英文播客 + 跨源无损」搬到 iPhone 上。
做法是 **KMP 共享核心 + SwiftUI 原生壳**：协议、签名、AES/RSA、MP4/CENC 解密、ID3/FLAC/MP4 打标这些一次都不重写，直接复用已有的 Kotlin 实现，iOS 侧只负责播放、界面和系统集成。

```
go-music-ios/
├── shared/                    # KMP 模块，唯一的业务真相
│   ├── src/commonMain/        # 12 个 Provider、加解密、打标、仓库、门面、IosBridge
│   ├── src/jvmMain/           # JVM 实现（Windows 上跑单测就靠它）
│   ├── src/iosMain/           # iOS 实现（CommonCrypto / Security / zlib / OkHttp 之外的 NSURLSession）
│   └── src/commonTest|jvmTest # 58 个测试，含跨端加解密固定向量
├── iosApp/                    # SwiftUI 壳
│   ├── GoMusic/Bridge/        # IosBridge → DTO 的包一层
│   ├── GoMusic/Player/        # AVPlayer + AVAssetResourceLoader（防盗链头注入）
│   ├── GoMusic/Views/         # 搜索 / 音乐库 / 设置 / 登录 / 播放页
│   └── project.yml            # XcodeGen 描述，.xcodeproj 不入库
└── .github/workflows/ios.yml  # macOS 上出未签名 ipa
```

## 为什么核心不重写

Android 那份代码里真正难的不是 UI，而是这些：

| 能力 | 实现位置 |
| --- | --- |
| 网易 weapi / eapi 双加密 + RSA | `shared/.../engine/CryptoUtils.kt` |
| QQ `hash33` / `gtk` 签名 | 同上 |
| 酷狗签名三套 + KRC 歌词解密 + 设备 RSA | 同上 |
| 酷我 `yeelion` zlib 歌词包 | 同上 |
| 咪咕 Z3D 头解密（流式） | 同上 |
| B 站 / 汽水 CENC（`senc`+`tenc`+`stsz` 逐 subsample CTR） | 同上 |
| MP3/FLAC/MP4 打标（含 stco 偏移修正） | `data/AudioMetadataTagger.kt` |

这些全部落在 `commonMain`，iOS 与 JVM 共用同一份字节级实现。加解密这种地方「两边各写一遍」必然会出漂移，所以 `CrossPlatformCryptoVectorsTest` 与 `JvmJceEquivalenceTest` 把固定向量和 JCE 对照都钉死了。

## Windows 上怎么验

```powershell
$env:KONAN_DATA_DIR = "D:\gradle-cache\konan"
cd "D:\artical download\deepseek-harness\REA\go-music-ios"
.\gradlew.bat ":shared:jvmTest" ":shared:compileKotlinIosArm64" "-Pkonan.data.dir=D:/gradle-cache/konan"
```

或者直接 `.\build-check.ps1`（它把 konan 重定向、单测、iOS 编译、klib 导出检查一次跑完）。

- `:shared:jvmTest` → 80 个测试全绿（协议签名、解密、打标、跨源无损、英文播客与 TED HLS/双语字幕、队列排序/本地音频删除、备份、M3U8、登录判定、IosBridge JSON 契约）
- `:shared:compileKotlinIosArm64` → klib 编译通过（`klib dump-metadata` 能查到 `IosBridge` 的导出签名）
- **出不了 ipa**：K/N 只到 klib，`linkReleaseFrameworkIosArm64` 需要 macOS 工具链（ld64 / Xcode SDK）

## 出 ipa 的两种路

### 1. GitHub Actions（推荐，不用 Mac）

推上去 → Actions 里跑 `iOS unsigned ipa` → 下载 `GoMusic-unsigned.ipa` → 用 **Sideloadly / AltStore** 配免费 Apple ID 自签装机。

免费账号限制：7 天要重签一次、最多 3 个 App、不能开特权 entitlement。所以桌面歌词走的是 **画中画**（`AVPictureInPictureController`），不是 Android 那种悬浮窗 —— 那条路在免费签名下根本起不来。

### 2. 本地 Mac

```bash
./gradlew :shared:linkReleaseFrameworkIosArm64 :shared:linkReleaseFrameworkIosSimulatorArm64
xcodebuild -create-xcframework \
  -framework shared/build/bin/iosArm64/releaseFramework/GoMusicCore.framework \
  -framework shared/build/bin/iosSimulatorArm64/releaseFramework/GoMusicCore.framework \
  -output iosApp/Frameworks/GoMusicCore.xcframework
cd iosApp && xcodegen generate && open GoMusic.xcodeproj
```

模拟器上跑就把 scheme 的 destination 换成 iPhone 模拟器；真机跑要在 Signing 里选自己的 Team。

## 当前版本（v1.8.9，与安卓 v1.8.9 对齐）

- **12 平台解析修复 + 跨平台最高音质竞速换源 + CDN 容错 + 下载音质保护**（拦截试听/假无损小包、真实音质角标）
- **英文播客音源 + Apple Podcasts 搜索 + RSS 永久订阅 + TED 官方 HLS 与双语 VTT 字幕 + 两阶段英译中双语歌词**
- **疾风节拍（Pace）深浅色视觉主题 + Sonic Pulse 图标与动态矢量开屏 + 开屏结束自动播放**
- **启动直达全屏播放页 + 右上角搜索直达 + 一键运动模式 + 4 标签底栏（发现 / 下载 / 音乐库 / 设置）**
- **下载页双标签（本地音频 / 下载任务）**：扫描沙盒 `Documents/Music` 与 `Documents`，支持单曲与批量永久删除并联动清理播放队列/收藏/历史/歌单
- **播放队列独立排序与手动调序**：支持 9 种一键排序与拖拽/置顶/上下移调序，仅作用于当前播放队列，不中断播放且不改动原歌单
- **iOS 原生集成**：`AVAudioSession(.playback)` 后台播放与锁屏切歌、`URLSessionConfiguration.background` 后台下载与边听边存、WKWebView 内置登录、JSON 与 WebDAV 云同步

## 一些实现上的取舍

- **不把 Kotlin 的 `data class` / `enum` / 泛型暴露给 Swift**。K/N 生成的 ObjC 头里这些东西要么退化、要么没法映射，所以 `IosBridge` 一律收字符串、吐字符串（`{"ok":true,"data":…}` 信封）。好处是这套 JSON 契约能在 Windows 上先用 JVM 单测锁死，不用等 Mac 才发现对不上。
- **`PlatformLock` 用 `lock()/unlock()` + 顶层 `inline withLock`**。非 inline 的 `withLock` 会让 lambda 里的 `return` 直接编译失败（Kotlin 的 non-local return 只在 inline 里合法）。
- **AES-CTR 自己实现**（ECB 批量出密钥流 + 大端 128 位计数器）。JCE 与 CommonCrypto 对 CTR 的 subsample 边界处理细节不同，跨端要么自己写，要么就等着解出来的汽水文件头 16 字节是花的。

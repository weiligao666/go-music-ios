import SwiftUI
import UIKit

/// 疾风节拍（Pace）设计系统（对齐安卓 v1.8.0 / v1.8.5）：
/// 冰白 / 墨蓝 `#0C1834` / 钴蓝 `#1546CA` / 荧光青柠 `#C4FA59` / 冰青 `#78E5F7`。
enum Pace {
    static let ink = Color(hex: 0x0C1834)
    static let track = Color(hex: 0x1C45AA)
    static let cobalt = Color(hex: 0x1546CA)
    static let cobaltDark = Color(hex: 0xA8C5FF)
    static let volt = Color(hex: 0xC4FA59)
    static let frost = Color(hex: 0xE0EBFF)
    static let ice = Color(hex: 0x78E5F7)
    static let alert = Color(hex: 0xFFBAC0)

    static let sonicBlueLight = Color(hex: 0x093EE5)
    static let sonicBlueDark = Color(hex: 0x2B64FF)

    static let backgroundLight = Color(hex: 0xF3F6FC)
    static let backgroundDark = Color(hex: 0x090F1C)
    static let surfaceLight = Color.white
    static let surfaceDark = Color(hex: 0x121C2E)
    static let surfaceContainerLight = Color(hex: 0xEDF2FA)
    static let surfaceContainerDark = Color(hex: 0x152136)

    static func primary(for scheme: ColorScheme) -> Color {
        scheme == .dark ? cobaltDark : cobalt
    }

    static func background(for scheme: ColorScheme) -> Color {
        scheme == .dark ? backgroundDark : backgroundLight
    }

    static func surface(for scheme: ColorScheme) -> Color {
        scheme == .dark ? surfaceDark : surfaceLight
    }

    static func surfaceContainer(for scheme: ColorScheme) -> Color {
        scheme == .dark ? surfaceContainerDark : surfaceContainerLight
    }

    static func positive(for scheme: ColorScheme) -> Color {
        scheme == .dark ? Color(hex: 0x71E8BD) : Color(hex: 0x006447)
    }

    static func sourceColor(_ sourceId: String, dark: Bool) -> Color {
        switch sourceId.lowercased() {
        case "netease": return Color(hex: dark ? 0xFFA7B3 : 0x9F193C)
        case "qq": return Color(hex: dark ? 0x96E3AD : 0x126035)
        case "kugou": return Color(hex: dark ? 0x9DCEFF : 0x26559A)
        case "kuwo": return Color(hex: dark ? 0xFFD88C : 0x6E4D00)
        case "migu": return Color(hex: dark ? 0xFFA9C6 : 0x942854)
        case "bilibili": return Color(hex: dark ? 0xFFB6D9 : 0x8D3265)
        case "soda", "qishui": return Color(hex: dark ? 0x90E4D5 : 0x005E52)
        case "fivesing": return Color(hex: dark ? 0xA3E0BC : 0x166047)
        case "qianqian": return Color(hex: dark ? 0xADBFFF : 0x3C4D9B)
        case "jamendo": return Color(hex: dark ? 0xFFBF9E : 0x8D381D)
        case "joox": return Color(hex: dark ? 0xB3E39B : 0x3D601A)
        case "apple": return Color(hex: dark ? 0xFFAAB2 : 0x9D2537)
        case "podcast": return Color(hex: dark ? 0x7CE8C8 : 0x0A6B5C)
        case "local": return Color(hex: dark ? 0xC6CDDD : 0x4B5568)
        default: return dark ? cobaltDark : cobalt
        }
    }

    static func sourceShortLabel(_ sourceId: String) -> String {
        switch sourceId.lowercased() {
        case "netease": return "网易云"
        case "qq": return "QQ"
        case "kugou": return "酷狗"
        case "kuwo": return "酷我"
        case "migu": return "咪咕"
        case "bilibili": return "B站"
        case "soda", "qishui": return "汽水"
        case "fivesing": return "5sing"
        case "qianqian": return "千千"
        case "jamendo": return "Jamendo"
        case "joox": return "JOOX"
        case "apple": return "Apple"
        case "podcast": return "播客"
        case "local": return "本地"
        default: return sourceId.uppercased()
        }
    }
}

extension Color {
    init(hex: UInt32, alpha: Double = 1.0) {
        let r = Double((hex >> 16) & 0xFF) / 255.0
        let g = Double((hex >> 8) & 0xFF) / 255.0
        let b = Double(hex & 0xFF) / 255.0
        self.init(.sRGB, red: r, green: g, blue: b, opacity: alpha)
    }
}

/// 14 音源彩色胶囊标签（对齐安卓 `SourcePill`）
struct SourcePill: View {
    @Environment(\.colorScheme) private var colorScheme
    let sourceId: String
    var compact: Bool = false

    var body: some View {
        let color = Pace.sourceColor(sourceId, dark: colorScheme == .dark)
        Text(Pace.sourceShortLabel(sourceId))
            .font(.system(size: compact ? 9 : 10, weight: .semibold))
            .padding(.horizontal, compact ? 5 : 6)
            .padding(.vertical, compact ? 1.5 : 2)
            .background(color.opacity(colorScheme == .dark ? 0.22 : 0.12), in: Capsule())
            .foregroundStyle(color)
    }
}

/// 封面主色提取器：异步加载封面缩略图并采样平均高饱和色，驱动全屏播放页动态氛围背景。
@MainActor
final class CoverAccentExtractor: ObservableObject {
    @Published private(set) var accentColor: Color = Pace.cobalt
    private var currentURL: String = ""
    private var task: Task<Void, Never>?

    func update(urlString: String) {
        guard urlString != currentURL else { return }
        currentURL = urlString
        task?.cancel()
        guard !urlString.isEmpty, let url = URL(string: urlString) else {
            accentColor = Pace.cobalt
            return
        }
        task = Task { [weak self] in
            guard let (data, _) = try? await URLSession.shared.data(from: url),
                  !Task.isCancelled,
                  let image = UIImage(data: data),
                  let extracted = Self.extractDominantColor(from: image) else {
                return
            }
            guard !Task.isCancelled else { return }
            withAnimation(.easeInOut(duration: 0.45)) {
                self?.accentColor = extracted
            }
        }
    }

    private static func extractDominantColor(from image: UIImage) -> Color? {
        guard let cgImage = image.cgImage else { return nil }
        let width = 16
        let height = 16
        let colorSpace = CGColorSpaceCreateDeviceRGB()
        var raw = [UInt8](repeating: 0, count: width * height * 4)
        guard let ctx = CGContext(
            data: &raw,
            width: width,
            height: height,
            bitsPerComponent: 8,
            bytesPerRow: width * 4,
            space: colorSpace,
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ) else { return nil }
        ctx.interpolationQuality = .low
        ctx.draw(cgImage, in: CGRect(x: 0, y: 0, width: width, height: height))

        var bestR: Double = 0.08
        var bestG: Double = 0.27
        var bestB: Double = 0.79
        var bestScore: Double = -1

        var rSum: Double = 0, gSum: Double = 0, bSum: Double = 0
        let count = Double(width * height)
        for i in stride(from: 0, to: raw.count, by: 4) {
            let r = Double(raw[i]) / 255.0
            let g = Double(raw[i + 1]) / 255.0
            let b = Double(raw[i + 2]) / 255.0
            rSum += r; gSum += g; bSum += b
            let maxC = max(r, max(g, b))
            let minC = min(r, min(g, b))
            let sat = maxC > 0.01 ? (maxC - minC) / maxC : 0
            let lum = 0.299 * r + 0.587 * g + 0.114 * b
            if lum > 0.18 && lum < 0.85 {
                let score = sat * 1.4 + (1.0 - abs(lum - 0.5)) * 0.4
                if score > bestScore {
                    bestScore = score
                    bestR = r; bestG = g; bestB = b
                }
            }
        }
        if bestScore < 0.15 {
            bestR = rSum / count
            bestG = gSum / count
            bestB = bSum / count
        }
        return Color(.sRGB, red: bestR, green: bestG, blue: bestB, opacity: 1.0)
    }
}

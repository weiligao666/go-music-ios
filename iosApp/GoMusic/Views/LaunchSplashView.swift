import SwiftUI

/// Sonic Pulse 矢量声波开屏（对齐安卓 v1.8.5）：
/// 4 根 18.8° 倾斜圆角声波柱弹性起振 + 扩散脉冲环 + 品牌字标，轻点任意位置跳过，结束后触发自动续播。
struct LaunchSplashView: View {
    @Environment(\.colorScheme) private var colorScheme
    var onFinished: () -> Void

    @State private var startDate = Date()
    @State private var fadeOut = false
    @State private var finished = false

    private let durationSec: Double = 1.15

    private struct WaveBar {
        let lx: CGFloat
        let ly: CGFloat
        let lengthRatio: CGFloat
        let delaySec: Double
        let phase: Double
    }

    private let bars: [WaveBar] = [
        WaveBar(lx: -2.35, ly: 0.16, lengthRatio: 2.17, delaySec: 0.000, phase: 0.00),
        WaveBar(lx: -0.68, ly: 0.06, lengthRatio: 4.93, delaySec: 0.048, phase: 0.90),
        WaveBar(lx:  0.94, ly: -0.04, lengthRatio: 3.52, delaySec: 0.096, phase: 1.80),
        WaveBar(lx:  2.48, ly: -0.13, lengthRatio: 1.78, delaySec: 0.144, phase: 2.70),
    ]

    var body: some View {
        let isDark = colorScheme == .dark
        ZStack {
            LinearGradient(
                colors: isDark
                    ? [Pace.backgroundDark, Pace.ink, Color(hex: 0x102552)]
                    : [Pace.backgroundLight, Color(hex: 0xE7EFFD), Color(hex: 0xD7E4FF)],
                startPoint: .top,
                endPoint: .bottom
            )
            .ignoresSafeArea()

            VStack(spacing: 24) {
                Spacer()

                TimelineView(.animation) { timeline in
                    let elapsed = max(0, timeline.date.timeIntervalSince(startDate))
                    Canvas { ctx, size in
                        let cx = size.width / 2
                        let cy = size.height / 2
                        let unit: CGFloat = min(size.width, size.height) / 11.5

                        // 扩散脉冲环
                        let ringProgress = min(1.0, elapsed / 0.95)
                        let ringRadius = unit * (2.6 + 2.8 * CGFloat(easeOutCubic(ringProgress)))
                        let ringAlpha = max(0, (1.0 - ringProgress) * 0.36)
                        let ringRect = CGRect(
                            x: cx - ringRadius,
                            y: cy - ringRadius,
                            width: ringRadius * 2,
                            height: ringRadius * 2
                        )
                        ctx.stroke(
                            Path(ellipseIn: ringRect),
                            with: .color((isDark ? Pace.ice : Pace.cobalt).opacity(ringAlpha)),
                            lineWidth: 2.5
                        )

                        // 核心电蓝徽章圆底
                        let badgeRadius = unit * 3.55
                        let badgeScale = CGFloat(0.84 + 0.16 * springOvershoot(min(1.0, elapsed / 0.55)))
                        let r = badgeRadius * badgeScale
                        let badgeRect = CGRect(x: cx - r, y: cy - r, width: r * 2, height: r * 2)
                        ctx.fill(
                            Path(ellipseIn: badgeRect),
                            with: .linearGradient(
                                Gradient(colors: [
                                    isDark ? Pace.sonicBlueDark : Pace.sonicBlueLight,
                                    Pace.ink
                                ]),
                                startPoint: CGPoint(x: badgeRect.minX, y: badgeRect.minY),
                                endPoint: CGPoint(x: badgeRect.maxX, y: badgeRect.maxY)
                            )
                        )

                        // 18.8° 倾斜的 4 根 Sonic Pulse 弹性声波柱
                        ctx.translateBy(x: cx, y: cy)
                        ctx.rotate(by: .degrees(18.8))

                        let strokeWidth = unit * 0.68
                        for (idx, bar) in bars.enumerated() {
                            let localT = max(0, (elapsed - bar.delaySec) / 0.52)
                            let grow = springOvershoot(min(1.0, localT))
                            let wave = localT > 0.35
                                ? 1.0 + 0.08 * sin((elapsed * 9.5) + bar.phase)
                                : 1.0
                            let halfLen = (bar.lengthRatio * unit * 0.5) * CGFloat(max(0.08, grow * wave)) * 0.85
                            let x = bar.lx * unit * 0.72
                            let y = bar.ly * unit * 0.72

                            var path = Path()
                            path.move(to: CGPoint(x: x, y: y - halfLen))
                            path.addLine(to: CGPoint(x: x, y: y + halfLen))

                            let barColor: Color = {
                                switch idx {
                                case 2: return Pace.volt
                                case 3: return Pace.ice
                                default: return .white
                                }
                            }()
                            ctx.stroke(
                                path,
                                with: .color(barColor),
                                style: StrokeStyle(lineWidth: strokeWidth * 0.75, lineCap: .round)
                            )
                        }
                    }
                    .frame(width: 220, height: 220)
                }

                VStack(spacing: 6) {
                    Text("Go Music")
                        .font(.system(size: 30, weight: .bold, design: .rounded))
                        .foregroundStyle(isDark ? .white : Pace.ink)
                    Text("疾风节拍 · 多源无损与双语播客")
                        .font(.footnote.weight(.medium))
                        .foregroundStyle(isDark ? Pace.frost.opacity(0.72) : Pace.ink.opacity(0.62))
                }

                Spacer()

                Text("轻点跳过")
                    .font(.caption2)
                    .foregroundStyle(.secondary.opacity(0.7))
                    .padding(.bottom, 28)
            }
        }
        .opacity(fadeOut ? 0 : 1)
        .contentShape(Rectangle())
        .onTapGesture {
            triggerFinish()
        }
        .task {
            startDate = Date()
            try? await Task.sleep(nanoseconds: UInt64(durationSec * 1_000_000_000))
            triggerFinish()
        }
    }

    private func triggerFinish() {
        guard !finished else { return }
        finished = true
        withAnimation(.easeOut(duration: 0.2)) {
            fadeOut = true
        }
        Task {
            try? await Task.sleep(nanoseconds: 200_000_000)
            onFinished()
        }
    }

    private func easeOutCubic(_ t: Double) -> Double {
        let u = 1.0 - min(1.0, max(0.0, t))
        return 1.0 - u * u * u
    }

    private func springOvershoot(_ t: Double) -> Double {
        if t <= 0 { return 0 }
        if t >= 1 { return 1 }
        return 1.0 - exp(-5.6 * t) * cos(10.8 * t)
    }
}

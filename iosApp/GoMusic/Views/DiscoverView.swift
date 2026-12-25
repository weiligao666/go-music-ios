import SwiftUI

/// 发现页入口（阶段 3 先接入顶栏搜索 + 平台切换框架，阶段 4 补齐完整英文播客分类、榜单与歌单详情页）。
struct DiscoverView: View {
    @EnvironmentObject private var store: AppStore
    @Environment(\.colorScheme) private var colorScheme

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 16) {
                    Button {
                        store.showSearchPage = true
                    } label: {
                        HStack(spacing: 10) {
                            Image(systemName: "magnifyingglass")
                                .foregroundStyle(Pace.primary(for: colorScheme))
                            Text("搜索 12 平台无损歌曲 / 英文播客 / 粘贴链接")
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                            Spacer()
                        }
                        .padding(.horizontal, 14)
                        .padding(.vertical, 12)
                        .background(Pace.surfaceContainer(for: colorScheme), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                    }
                    .buttonStyle(.plain)
                    .padding(.horizontal, 16)
                }
                .padding(.top, 8)
            }
            .background(Pace.background(for: colorScheme))
            .navigationTitle("发现")
        }
    }
}

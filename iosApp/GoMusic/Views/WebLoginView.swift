import SwiftUI
import WebKit
import UIKit

/// 应用内登录页：WKWebView 打开平台登录页，登录结束后把 cookie 交给核心。
/// 关键点：
/// - 只在 `cookieUrls` 命中时收集，避免把广告域名的 cookie 也吞进来；
/// - 用 `WKHTTPCookieStore` 读，HttpOnly 的 cookie 也能拿到（JS 读不到的那种）；
/// - 每次导航前先问核心「这个 URL 该放行、该外部打开、还是该拦」，防止被拖去应用商店。
struct WebLoginView: View {
    let source: MusicSourceDTO
    var onCookie: (String) -> Void

    @EnvironmentObject private var store: AppStore
    @Environment(\.dismiss) private var dismiss

    @State private var spec: WebLoginSpecDTO?
    @State private var loadError: String?
    @State private var capturedHeaders: [String] = []
    @State private var statusText: String = "等待登录…"

    var body: some View {
        NavigationStack {
            Group {
                if let spec {
                    LoginWebView(
                        spec: spec,
                        onCookieHeaders: { headers in
                            capturedHeaders = headers
                            statusText = headers.isEmpty ? "还没抓到登录 cookie" : "已抓到 \(headers.count) 条 cookie"
                        },
                        onBlocked: { url in
                            statusText = "已拦截跳转：\(url)"
                        },
                        onError: { loadError = $0 }
                    )
                } else if let loadError {
                    VStack(spacing: 12) {
                        Image(systemName: "exclamationmark.triangle").font(.largeTitle).foregroundStyle(.orange)
                        Text(loadError).font(.footnote).multilineTextAlignment(.center)
                    }
                    .padding()
                } else {
                    ProgressView()
                }
            }
            .navigationTitle(source.name)
            .navigationBarTitleDisplayMode(.inline)
            .safeAreaInset(edge: .bottom) {
                VStack(spacing: 8) {
                    Text(statusText).font(.caption2).foregroundStyle(.secondary)
                    Button {
                        commit()
                    } label: {
                        Text("完成登录").frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent)
                    .disabled(capturedHeaders.isEmpty)
                }
                .padding()
                .background(.regularMaterial)
            }
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button("取消") { dismiss() }
                }
                ToolbarItem(placement: .topBarTrailing) {
                    if let spec, !spec.alternateUrl.isEmpty {
                        Button(spec.alternateLabel.isEmpty ? "换个入口" : spec.alternateLabel) {
                            self.spec = WebLoginSpecDTO(
                                sourceId: spec.sourceId,
                                loginUrl: spec.alternateUrl,
                                alternateUrl: spec.loginUrl,
                                alternateLabel: "默认入口",
                                preferDesktopUa: spec.preferDesktopUa,
                                mobileUserAgent: spec.mobileUserAgent,
                                desktopUserAgent: spec.desktopUserAgent,
                                loginHint: spec.loginHint,
                                authKeyDescription: spec.authKeyDescription,
                                cookieUrls: spec.cookieUrls
                            )
                            capturedHeaders = []
                        }
                    }
                }
            }
            .task {
                do {
                    spec = try store.core.webLoginSpec(sourceId: source.id)
                    if spec == nil { loadError = "这个平台没有内置登录页，请手动粘贴 cookie" }
                } catch {
                    loadError = error.localizedDescription
                }
            }
        }
    }

    private func commit() {
        do {
            guard let result = try store.core.commitWebLoginCookies(
                sourceId: source.id,
                cookieHeaders: capturedHeaders
            ) else {
                statusText = "cookie 提交失败"
                return
            }
            if result.authenticated {
                onCookie(result.cookieHeader)
                dismiss()
            } else {
                statusText = "cookie 已保存，但核心判定还没登录成功，再走一遍登录流程"
                onCookie(result.cookieHeader)
            }
        } catch {
            statusText = error.localizedDescription
        }
    }
}

private struct LoginWebView: UIViewRepresentable {
    let spec: WebLoginSpecDTO
    var onCookieHeaders: ([String]) -> Void
    var onBlocked: (String) -> Void
    var onError: (String) -> Void

    func makeCoordinator() -> Coordinator {
        Coordinator(spec: spec, onCookieHeaders: onCookieHeaders, onBlocked: onBlocked, onError: onError)
    }

    func makeUIView(context: Context) -> WKWebView {
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = .default()

        let webView = WKWebView(frame: .zero, configuration: configuration)
        webView.navigationDelegate = context.coordinator
        webView.allowsBackForwardNavigationGestures = true
        webView.customUserAgent = spec.preferDesktopUa ? spec.desktopUserAgent : spec.mobileUserAgent
        context.coordinator.webView = webView

        if let url = URL(string: spec.loginUrl) {
            webView.load(URLRequest(url: url))
        } else {
            onError("登录地址无效：\(spec.loginUrl)")
        }
        return webView
    }

    func updateUIView(_ uiView: WKWebView, context: Context) {}

    final class Coordinator: NSObject, WKNavigationDelegate {
        let spec: WebLoginSpecDTO
        let onCookieHeaders: ([String]) -> Void
        let onBlocked: (String) -> Void
        let onError: (String) -> Void
        weak var webView: WKWebView?

        init(
            spec: WebLoginSpecDTO,
            onCookieHeaders: @escaping ([String]) -> Void,
            onBlocked: @escaping (String) -> Void,
            onError: @escaping (String) -> Void
        ) {
            self.spec = spec
            self.onCookieHeaders = onCookieHeaders
            self.onBlocked = onBlocked
            self.onError = onError
        }

        private func cookieHeader(for cookie: HTTPCookie) -> String {
            "\(cookie.name)=\(cookie.value)"
        }

        private func matchingCookies(completion: @escaping ([String]) -> Void) {
            guard let store = webView?.configuration.websiteDataStore.httpCookieStore else {
                completion([])
                return
            }
            store.getAllCookies { [weak self] cookies in
                guard let self else {
                    completion([])
                    return
                }
                let matched = cookies.filter { cookie in
                    self.spec.cookieUrls.contains { pattern in
                        cookie.domain.contains(pattern) || pattern.contains(cookie.domain)
                    }
                }
                completion(matched.map { self.cookieHeader(for: $0) })
            }
        }

        func webView(
            _ webView: WKWebView,
            decidePolicyFor navigationAction: WKNavigationAction,
            decisionHandler: @escaping (WKNavigationActionPolicy) -> Void
        ) {
            let url = navigationAction.request.url?.absoluteString ?? ""
            guard let action = try? MusicCore.shared.classifyWebLoginUrl(url) else {
                decisionHandler(.allow)
                return
            }
            if action.shouldBlock {
                onBlocked(url)
                decisionHandler(.cancel)
                return
            }
            if action.shouldOpenExternal {
                if let target = navigationAction.request.url {
                    UIApplication.shared.open(target)
                }
                decisionHandler(.cancel)
                return
            }
            decisionHandler(action.shouldLoad ? .allow : .cancel)
        }

        func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
            matchingCookies { headers in
                self.onCookieHeaders(headers)
            }
        }

        func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
            onError(error.localizedDescription)
        }

        func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
            onError(error.localizedDescription)
        }
    }
}

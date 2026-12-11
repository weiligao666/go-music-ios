import Foundation
@preconcurrency import GoMusicCore

/// Kotlin 侧所有 `IosBridge` 调用都返回同一个信封：
/// `{"ok":true,"data":...}` / `{"ok":false,"error":"..."}`
/// 因此 Swift 端只需要一个解包入口，不用为每个方法写 try/catch。
enum BridgeError: LocalizedError {
    case unreadable
    case notUtf8
    case kotlin(String)
    case emptyResult

    var errorDescription: String? {
        switch self {
        case .unreadable: return "核心返回了无法解析的内容"
        case .notUtf8: return "核心返回的文本不是 UTF-8"
        case .kotlin(let message): return message
        case .emptyResult: return "核心没有返回数据"
        }
    }
}

enum Bridge {
    /// 解包信封并把 `data` 还原成 Foundation 对象（字典 / 数组 / 标量 / NSNull）
    static func payload(_ raw: String) throws -> Any? {
        guard let data = raw.data(using: .utf8) else { throw BridgeError.notUtf8 }
        let object: Any
        do {
            object = try JSONSerialization.jsonObject(with: data, options: [])
        } catch {
            throw BridgeError.unreadable
        }
        guard let dict = object as? [String: Any] else { throw BridgeError.unreadable }
        let ok = (dict["ok"] as? Bool) ?? false
        if !ok {
            throw BridgeError.kotlin((dict["error"] as? String) ?? "core_error")
        }
        guard let value = dict["data"], !(value is NSNull) else { return nil }
        return value
    }

    /// 解包并解码成 DTO；`data` 缺失视为错误
    static func decode<T: Decodable>(_ raw: String, as type: T.Type) throws -> T {
        guard let payload = try payload(raw) else { throw BridgeError.emptyResult }
        let data = try JSONSerialization.data(withJSONObject: payload, options: [])
        return try JSONDecoder().decode(T.self, from: data)
    }

    /// 解包并解码成 DTO；`data` 缺失返回 nil（用于「查不到」这类正常空结果）
    static func decodeOptional<T: Decodable>(_ raw: String, as type: T.Type) throws -> T? {
        guard let payload = try payload(raw) else { return nil }
        let data = try JSONSerialization.data(withJSONObject: payload, options: [])
        return try JSONDecoder().decode(T.self, from: data)
    }

    static func optionalArray<T: Decodable>(_ raw: String, as type: T.Type) throws -> [T] {
        guard let payload = try payload(raw) else { return [] }
        let data = try JSONSerialization.data(withJSONObject: payload, options: [])
        return try JSONDecoder().decode([T].self, from: data)
    }

    static func optionalString(_ raw: String) throws -> String? {
        guard let payload = try payload(raw) else { return nil }
        return payload as? String
    }

    static func settingsDictionary(_ raw: String) throws -> [String: Any] {
        guard let payload = try payload(raw), let dict = payload as? [String: Any] else {
            throw BridgeError.unreadable
        }
        return dict
    }
}

/// Kotlin `suspend` 函数在 Swift 里是 `(T?, Error?) -> Void` 回调。
/// 这里统一转成 `async throws`，让 UI 层可以 `await`。
func kotlinAwait<T>(_ body: (@escaping (T?, Error?) -> Void) -> Void) async throws -> T {
    try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<T, Error>) in
        body { value, error in
            if let error {
                continuation.resume(throwing: error)
            } else if let value {
                continuation.resume(returning: value)
            } else {
                continuation.resume(throwing: BridgeError.emptyResult)
            }
        }
    }
}

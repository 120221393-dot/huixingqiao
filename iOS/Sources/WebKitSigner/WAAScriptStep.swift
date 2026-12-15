import Foundation

/// The script, its callback timeout and WebKit's outer watchdog are distinct.
enum WAAScriptStep: String {
    case initialize = "WAA VM 初始化"
    case renew = "WAA 续签快照计算"
    case sign = "WAA 签名计算"

    func failure(in result: Any?) -> String? {
        guard let fields = result as? [String: Any], let reason = fields["ggWAAError"] as? String else { return nil }
        switch reason {
        case "timeout": return "\(rawValue)超时（15 秒内未收到脚本回调）"
        case "missingEntry": return "缺少 WAA 全局入口名"
        case "emptySource": return "WAA 解释器源码为空"
        case "missingInitializer": return "WAA 解释器未提供初始化函数"
        case "missingSnapshot": return "WAA 解释器未提供签名函数"
        case "notReady": return "WAA VM 尚未就绪"
        default:
            var message = "\(rawValue)时发生 JavaScript 异常"
            if let name = fields["name"] as? String,
               ["Error", "TypeError", "RangeError", "ReferenceError", "SyntaxError", "EvalError",
                "URIError", "SecurityError", "InvalidStateError", "NotSupportedError"].contains(name) {
                message += " \(name)"
            }
            return message + Self.location(line: fields["line"], column: fields["column"])
        }
    }

    func webKitFailure(_ error: NSError) -> String {
        let location = Self.location(
            line: error.userInfo["WKJavaScriptExceptionLineNumber"],
            column: error.userInfo["WKJavaScriptExceptionColumnNumber"]
        )
        return "\(rawValue)时 WebKit 执行失败（错误码 \(error.code)）" + location
    }

    private static func location(line: Any?, column: Any?) -> String {
        guard let line = line as? Int, line > 0 else { return "" }
        var result = "，第 \(line) 行"
        if let column = column as? Int, column > 0 { result += "第 \(column) 列" }
        return result
    }
}

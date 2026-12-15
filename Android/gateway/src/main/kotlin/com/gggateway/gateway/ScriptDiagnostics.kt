package com.gggateway.gateway

/** Only fixed error codes, built-in exception names and numeric locations cross the JS bridge. */
object ScriptDiagnostics {
    private val names = setOf("Error", "TypeError", "SyntaxError", "ReferenceError", "RangeError", "EvalError",
        "URIError", "SecurityError", "InvalidStateError", "NotSupportedError")

    // A thrown value may be null or have hostile getters. Always wake the waiting Kotlin coroutine.
    val failureHandler = """
        const info = { requestId, error: "exception" };
        try {
            const message = error && error.message;
            switch (message) {
                case "WAA VM 初始化超时": info.error = "initTimeout"; break;
                case "WAA snapshot 计算超时": info.error = "signTimeout"; break;
                case "缺少 WAA 全局入口名": info.error = "entry"; break;
                case "WAA 解释器源码为空": info.error = "source"; break;
                case "WAA 解释器未返回 snapshot 函数": info.error = "snapshot"; break;
                case "WAA VM 尚未就绪": info.error = "notReady"; break;
                case "签名函数已失效": info.error = "expired"; break;
                case "签名结果格式无效": info.error = "invalid"; break;
                default:
                    if (typeof message === "string" && message.startsWith("WAA 解释器未暴露初始化函数:")) {
                        info.error = "initializer";
                    }
            }
            const name = error && error.name;
            if ([__NAMES__].includes(name)) info.name = name;
            for (const key of ["line", "column"]) {
                const value = error && error[key];
                if (Number.isSafeInteger(value) && value > 0) info[key] = value;
            }
        } catch (_) {}
        window.androidPG.postMessage(JSON.stringify(info));
    """.trimIndent().replace("__NAMES__", names.joinToString { "'$it'" })

    fun describe(code: String, name: String, line: Int, column: Int): String = when (code) {
        "initTimeout", "signTimeout" -> "脚本回调超时（15 秒）"
        "entry" -> "缺少 WAA 全局入口名"
        "source" -> "WAA 解释器源码为空"
        "snapshot" -> "WAA 解释器未提供签名函数"
        "notReady" -> "WAA VM 尚未就绪"
        "initializer" -> "WAA 解释器未提供初始化函数"
        "expired" -> "签名函数已失效"
        "invalid" -> "签名结果格式无效"
        else -> buildString {
            append("JavaScript 异常")
            if (name in names) append(" ").append(name)
            if (line > 0) {
                append("，第 ").append(line).append(" 行")
                if (column > 0) append("第 ").append(column).append(" 列")
            }
        }
    }
}

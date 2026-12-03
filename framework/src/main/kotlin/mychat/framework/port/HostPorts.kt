package mychat.framework.port

// [SKELETON]

/**
 * 模块网络能力的代理端口（依赖倒置）。
 *
 * framework 不依赖 OkHttp/Android 网络栈，真实请求由 App 层实现并注入。
 * 域名白名单在 framework 侧（GatedHostBridge）先过一道，这里只跑放行的请求。
 */
interface HttpGateway {

    /**
     * 同步发起一次 HTTP 请求，返回响应体纯文本（失败抛异常，由调用方决定 fail-open 语义）。
     *
     * @param moduleId 发起请求的模块（用于日志）
     * @param url      完整 URL
     * @param method   GET / POST / …
     * @param headers  请求头（模块提供）
     * @param body     请求体（GET 时可为 null）
     */
    fun callApi(moduleId: String, url: String, method: String, headers: Map<String, String>, body: String?): String
}

/** UI 能力（Toast）端口。真实弹窗由 App 层实现。 */
interface HostToastPort {
    fun showToast(message: String)
}

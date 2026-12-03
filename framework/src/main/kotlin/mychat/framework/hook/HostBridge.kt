package mychat.framework.hook

// [SKELETON]

import mychat.framework.json.JsonValue
import mychat.framework.json.parseJson
import mychat.framework.port.HostToastPort
import mychat.framework.port.HttpGateway

/**
 * 模块只能通过 host 拿能力；拿不到文件系统、registry 或 API Key。
 *
 * 能力按 manifest.permissions 动态暴露：无权限的方法在沙箱里是 undefined，
 * 调用即抛异常（fail-open 由调用方决定是否吞掉）。
 */
interface HostBridge {
    /** 同步调用 —— 模块无法 await。 */
    fun requestLocalAction(action: String, payloadJson: String): String

    /** UI 能力：弹 Toast。未声明 ui_toast 权限时调用抛 HostException。 */
    fun showToast(message: String)

    /**
     * 网络能力：经 App 层 OkHttp 发起真实请求，返回响应体纯文本。
     * 未声明 network 权限，或域名不在 allowed_domains 内，抛 SecurityException。
     */
    fun callApi(url: String, method: String, headers: Map<String, String>, body: String?): String
}

fun interface HostBridgeFactory {
    fun create(pkg: ModulePackage): HostBridge
}

/** JS 模块执行器。ref 形如 `pkg_id/script/main.js` 或只给 `pkg_id`。 */
fun interface JsExecutor {
    fun execute(scriptRef: String, inputJson: String, host: HostBridge): String?
}

class HostException(message: String) : Exception(message)

data class AuditEntry(
    val module: String,
    val action: String,
    val ok: Boolean,
    val error: String?,
    val at: Long,
    /** 操作对象（如 skill.read 的目标模块 id）。 */
    val target: String? = null
)

/** 全局审计，等价于 magisk.log。 */
class AuditLog(private val limit: Int = 200) {
    private val entries = ArrayDeque<AuditEntry>()

    @Synchronized
    fun record(entry: AuditEntry) {
        entries.addLast(entry)
        while (entries.size > limit) entries.removeFirst()
    }

    @Synchronized
    fun snapshot(): List<AuditEntry> = entries.toList()

    @Synchronized
    fun clear() = entries.clear()
}

/** 带能力闸门与配额的 HostBridge。未声明 = 抛异常 = fail-open 当 pass。 */
class GatedHostBridge(
    private val pkg: ModulePackage,
    private val source: ModuleSource,
    private val audit: AuditLog,
    private val sessionData: () -> SessionData?,
    private val clock: () -> String = { java.time.Instant.now().toString() },
    private val now: () -> Long = { System.currentTimeMillis() },
    private val httpGateway: HttpGateway = NO_GATEWAY,
    private val toast: HostToastPort = NO_TOAST,
    private val onSecurity: (String) -> Unit = {}
) : HostBridge {

    private val used = HashMap<String, Int>()

    /** 本次执行内 callApi 已用次数（WebView 接口可能并发进入，Atomic）。 */
    private val apiCalls = java.util.concurrent.atomic.AtomicInteger(0)

    override fun requestLocalAction(action: String, payloadJson: String): String {
        val quota = pkg.manifest.capabilities[action]
            ?: throw fail(action, "not_declared", "capability_not_declared: $action")
        val n = (used[action] ?: 0) + 1
        used[action] = n
        if (n > quota) throw fail(action, "quota_exceeded", "quota_exceeded: $action ($quota)")

        return when (action) {
            Caps.RESOURCE_READ -> {
                val name = parseJson(payloadJson)?.str("name")
                val content = name?.let { source.getReference(pkg.id, it) }
                if (content == null) throw fail(action, "not_found", "resource_not_found: $name")
                ok(action)
                content
            }
            Caps.CLOCK_NOW -> {
                ok(action)
                clock()
            }
            Caps.DATA_SESSION -> {
                val data = sessionData() ?: throw fail(action, "no_session", "no_session")
                ok(action)
                JsonValue.of(
                    "session" to data.session.toJson(),
                    "messages" to JsonValue.array(
                        data.messages.takeLast(SESSION_MESSAGE_LIMIT).map { it.toJson() }
                    )
                ).encode()
            }
            Caps.SKILL_READ -> {
                val target = parseJson(payloadJson)?.str("id")
                val content = target?.let { source.getReference(it, SKILL_FILE) }
                if (content == null) {
                    throw fail(action, "not_found", "skill_not_found: $target", target)
                }
                ok(action, target)
                content
            }
            else -> throw fail(action, "not_implemented", "capability_not_implemented: $action")
        }
    }

    override fun showToast(message: String) {
        if (!pkg.manifest.permissions.contains(PERM_UI_TOAST)) {
            throw fail("ui_toast", "permission_denied", "permission_denied: ui_toast")
        }
        ok("ui_toast")
        toast.showToast(message)
    }

    override fun callApi(url: String, method: String, headers: Map<String, String>, body: String?): String {
        if (!pkg.manifest.permissions.contains(PERM_NETWORK)) {
            throw fail("network", "permission_denied", "permission_denied: network")
        }
        // 防刷：单次模块执行内的 callApi 次数上限（Rhino 有 3s 墙钟上限，但阻塞的
        // HTTP 不产生 JS 指令，死循环 callApi 不会触发指令观察点，只能靠计数拦）。
        val n = apiCalls.incrementAndGet()
        if (n > MAX_API_CALLS_PER_INVOCATION) {
            throw fail("network", "api_quota_exceeded", "api_quota_exceeded: $n")
        }
        val domain = extractDomain(url)
        if (domain == null || !pkg.manifest.allowedDomains.contains(domain)) {
            val msg = "[Security] 模块 ${pkg.id} 越权请求域名 $domain，已阻断！"
            audit.record(AuditEntry(pkg.id, "network", false, "domain_blocked", now(), domain))
            onSecurity(msg)
            throw SecurityException("domain_blocked: $domain")
        }
        ok("network")
        return httpGateway.callApi(pkg.id, url, method, headers, body)
    }

    /** "https://api.example.com/v1" → "api.example.com"。解析失败返回 null（按阻断处理）。 */
    private fun extractDomain(url: String): String? {
        val idx = url.indexOf("://")
        if (idx < 0) return null
        val rest = url.substring(idx + 3)
        val end = rest.indexOf('/').takeIf { it >= 0 } ?: rest.length
        val host = rest.substring(0, end).trim()
        return host.takeIf { it.isNotEmpty() }
    }

    private fun ok(action: String, target: String? = null) {
        audit.record(AuditEntry(pkg.id, action, true, null, now(), target))
    }

    private fun fail(action: String, code: String, message: String): HostException {
        audit.record(AuditEntry(pkg.id, action, false, code, now()))
        return HostException(message)
    }

    private fun fail(
        action: String,
        code: String,
        message: String,
        target: String? = null
    ): HostException {
        audit.record(AuditEntry(pkg.id, action, false, code, now(), target))
        return HostException(message)
    }

    companion object {
        const val SESSION_MESSAGE_LIMIT = 20

        /** 单次模块执行允许的 callApi 上限：正常模块个位数，防刷靠它兜底。 */
        const val MAX_API_CALLS_PER_INVOCATION = 30

        /** 只能读这一个文件，别的 reference / script 一律不给。 */
        const val SKILL_FILE = "SKILL.md"

        const val PERM_UI_TOAST = "ui_toast"
        const val PERM_NETWORK = "network"

        /** 未注入网关时：模块不该走到这里（权限闸门先拦），走到即配置错误。 */
        private object NO_GATEWAY : HttpGateway {
            override fun callApi(
                moduleId: String,
                url: String,
                method: String,
                headers: Map<String, String>,
                body: String?
            ): String = error("http_gateway_not_installed: $moduleId $url")
        }

        private object NO_TOAST : HostToastPort {
            override fun showToast(message: String) {}
        }

        fun factory(
            source: ModuleSource,
            audit: AuditLog,
            sessionData: () -> SessionData?,
            clock: () -> String = { java.time.Instant.now().toString() },
            httpGateway: HttpGateway = NO_GATEWAY,
            toast: HostToastPort = NO_TOAST,
            onSecurity: (String) -> Unit = {}
        ): HostBridgeFactory = HostBridgeFactory { pkg ->
            GatedHostBridge(
                pkg, source, audit, sessionData, clock,
                { System.currentTimeMillis() },
                httpGateway, toast, onSecurity
            )
        }
    }
}

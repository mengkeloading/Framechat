package mychat.framework.hook

import mychat.framework.entity.InputReport
import mychat.framework.port.HostToastPort
import mychat.framework.port.HttpGateway
import mychat.framework.port.InputStoragePort

/**
 * 一轮对话里的钩子入口。
 *
 * 每个 dispatcher 都会捕获当轮的会话快照（bridge 要靠它回答 data.session），
 * 所以这里按轮新建、但把 traces 累积下来 —— 诊断面板要能看到跨轮的记录。
 */
class HookRunner(
    private val source: ModuleSource,
    private val executors: ExecutorRegistry,
    private val audit: AuditLog = AuditLog(),
    private val maxInvokeDepth: Int = 3,
    /** 格式检查回调（App 层写日志用）。 */
    private val onFormatCheck: ((FormatCheckResult) -> Unit)? = null,
    /** 调试日志回调。 */
    private val onDebug: ((String) -> Unit)? = null,
    /** A 侧输入明细存储端口（依赖倒置；未注入时 recordProcessingIfNeeded 为空操作）。 */
    private val inputStorage: InputStoragePort? = null,
    /** 模块网络请求的网关（真实 OkHttp 由 App 层注入；测试用默认 no-op）。 */
    private val httpGateway: HttpGateway = NO_GATEWAY,
    /** 模块 Toast 能力（App 层注入）。 */
    private val toast: HostToastPort = NO_TOAST,
    /** 越权阻断回调（App 层写 Dev Console 日志）。 */
    private val onSecurity: (String) -> Unit = {},
) {

    /** 兼容入口：只给一个 JsExecutor 时，等价于只注册了 js 引擎。 */
    constructor(
        source: ModuleSource,
        executor: JsExecutor,
        audit: AuditLog = AuditLog(),
        maxInvokeDepth: Int = 3,
        onFormatCheck: ((FormatCheckResult) -> Unit)? = null,
        onDebug: ((String) -> Unit)? = null,
    ) : this(
        source = source,
        executors = ExecutorRegistry(listOf(JsExecutorAdapter(executor))),
        audit = audit,
        maxInvokeDepth = maxInvokeDepth,
        onFormatCheck = onFormatCheck,
        onDebug = onDebug,
    )

    private val traceLog = mutableListOf<Trace>()

    /** 没有启用任何模块时直接放行：不建 dispatcher、不碰执行器。 */
    fun input(
        session: HookSession,
        text: String,
        history: List<Message> = emptyList(),
        attachments: List<Attachment> = emptyList(),
        /** 调用方（路由）算出的选中集合；前缀强制时会覆盖它。 */
        selected: Set<String> = emptySet(),
        /** 类型片段（【对话类型】）；空则不加。 */
        intentText: String? = null,
        /** 回忆块（【回忆】）；空则不加。放在类型片段之前 —— 先给"相关旧内容"，再定调。 */
        memoryText: String? = null,
        profileText: String? = null,
        personaText: String? = null,
    ): HookAResult {
        // 没有启用任何模块也要给类型片段：闲聊唯一拿到的就是它
        if (session.activeHardModules.isEmpty()) {
            return withBlocks(HookAResult.Pass(text), text, intentText, memoryText, profileText, personaText)
        }

        /*
         * 前缀强制：启用范围内的模块若声明了 `prefix`，输入以「词：」开头就直接用它，
         * 跳过路由判断。前缀只有一个（第一个匹配的模块），且**不进信封**。
         */
        val enabled = session.activeHardModules.mapNotNull { source.getPackage(it) }
        val forced = PrefixRouter.resolve(text, enabled)
        val chain = if (forced == null) {
            session.activeHardModules
        } else {
            listOf(forced.module) + session.activeHardModules.filter { it != forced.module }
        }
        val hookSession = if (forced == null) session else session.copy(activeHardModules = chain)
        val hookText = forced?.text ?: text

        // 前缀没命中却长得像前缀：用户会以为"我明明打了前缀"，必须留痕
        if (forced == null && looksLikePrefix(text)) {
            onDebug?.invoke("prefix:miss \"" + text.take(30) + "\"")
        }

        val dispatcher = dispatcherFor(hookSession, history)
        val result = dispatcher.dispatchInput(
            session = hookSession,
            rawInput = hookText,
            history = history,
            attachments = attachments,
            selected = if (forced == null) selected else setOf(forced.module),
            forced = forced != null
        )
        synchronized(traceLog) {
            if (forced != null) {
                traceLog += Trace("prefix", forced.module, "forced by ${forced.prefix}")
            }
            traceLog += dispatcher.traces
        }
        return withBlocks(result, text, intentText, memoryText, profileText, personaText)
    }

    /**
     * A 侧处理报告：本轮启用模块的调度轨迹按模块聚合成段。
     * 不落库 —— App 侧持有内存实例，重启后明细显示「未记录」。
     */
    fun inputReport(session: HookSession): InputReport {
        val traces = synchronized(traceLog) {
            traceLog.filter { it.module in session.activeHardModules }.takeLast(50)
        }
        val sections = traces
            .groupBy { it.module ?: "未记录" }
            .entries
            .sortedBy { it.key }
            .map { (module, hits) ->
                InputReport.Section(
                    name = module,
                    text = hits.joinToString("\n") { it.tag + ": " + it.message },
                )
            }
        return InputReport(turnId = session.id, sections = sections, suppressed = sections.isEmpty())
    }

    /**
     * A 侧落库骨架：处理明细经 [InputStoragePort] 写入（真实落库由 App 侧实现）。
     * 仅当处理结果与原文不同时记录 —— 没变化就没有折叠可言。
     */
    fun recordProcessingIfNeeded(messageId: String, original: String, processed: String?) {
        if (processed.isNullOrBlank() || processed == original) return
        inputStorage?.saveProcessing(messageId, original, processed)
    }

    /**
     * 把类型片段插到最前面。
     *
     * 顺序是刻意的：先定调（这段是什么类型的对话），再给规范（这个领域怎么做）。
     * 反过来模型会先被规范带偏，把闲聊也答成分级清单。
     */
    private fun withBlocks(
        result: HookAResult,
        text: String,
        intentText: String?,
        memoryText: String?,
        profileText: String? = null,
        personaText: String? = null,
    ): HookAResult {
        val parts = buildList {
            // 人格最先：它定的是「助手怎么说话」，比「用户是谁」更靠前
            personaText?.takeIf { it.isNotBlank() }?.let { add(it) }
            profileText?.takeIf { it.isNotBlank() }?.let { add(it) }
            memoryText?.takeIf { it.isNotBlank() }?.let { add(it) }
            intentText?.takeIf { it.isNotBlank() }?.let { add("【对话类型】\n" + it) }
        }
        if (parts.isEmpty()) return result
        val block = parts.joinToString("\n\n")
        return when (result) {
            is HookAResult.Local -> result
            is HookAResult.Pass -> HookAResult.Context(text, block)
            is HookAResult.Context ->
                if (result.extra.isBlank()) {
                    HookAResult.Context(result.text, block)
                } else {
                    HookAResult.Context(result.text, block + "\n\n" + result.extra)
                }
        }
    }

    fun output(
        session: HookSession,
        rawText: String,
        input: String? = null,
        history: List<Message> = emptyList(),
        attachments: List<Attachment> = emptyList(),
        selected: Set<String> = emptySet(),
    ): HookBResult {
        if (session.activeHardModules.isEmpty()) return HookBResult.Pass(rawText)
        onDebug?.invoke(
            "hookB:in selected=" + selected.joinToString(",") + " textLen=" + rawText.length
        )
        val dispatcher = dispatcherFor(session, history)
        val result = dispatcher.dispatchOutput(session, rawText, input, history, attachments, selected)
        synchronized(traceLog) { traceLog += dispatcher.traces }
        return result
    }

    /** 最近若干条调度轨迹，按发生顺序。 */
    fun lastTrace(limit: Int = 40): List<Trace> = synchronized(traceLog) {
        traceLog.takeLast(limit)
    }

    /** 选中的模块里，各自的格式检查结果（只含声明了 format_marks 的模块）。 */
    fun checkFormats(selected: Set<String>, text: String): List<FormatCheckResult> =
        selected.mapNotNull { id ->
            val manifest = source.getPackage(id)?.manifest
            FormatCheckResult.of(
                id,
                manifest?.formatMarks.orEmpty(),
                text,
                manifest?.formatRequired.orEmpty()
            )
        }

    /** 只返回缺标记的那些模块。 */
    fun missingFormats(selected: Set<String>, text: String): List<FormatCheckResult> =
        checkFormats(selected, text).filterNot { it.ok }

    /** 从模块的 SKILL.md 里取「输出格式/结构」节，给补救提示用。 */
    fun formatStructureOf(id: String): String? {
        val skill = source.getPackage(id)?.reference("SKILL.md") ?: return null
        for (heading in FORMAT_HEADINGS) {
            val section = mychat.framework.embedding.ModuleDocuments.sectionOf(skill, heading)
            if (section.isNotEmpty()) return section
        }
        return null
    }

    private companion object {
        val FORMAT_HEADINGS = listOf("输出格式", "输出结构")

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
    }

    /**
     * 需要补救时返回 (模块 id, 输出结构)；不需要补救返回 null。
     * 需要补救但拿不到结构时记一行 skip —— 静默跳过最难查。
     */
    fun remediationTarget(selected: Set<String>, text: String): Pair<FormatCheckResult, String>? {
        val check = missingFormats(selected, text).firstOrNull() ?: return null
        val id = check.moduleId
        val structure = formatStructureOf(id)
        if (structure.isNullOrBlank()) {
            onDebug?.invoke("remediate:skip " + id + " reason=no_structure")
            return null
        }
        return check to structure
    }

    fun clearTrace() = synchronized(traceLog) { traceLog.clear() }

    /** 「词：」或「词:」开头、且冒号前有字 —— 用户在试图用前缀。 */
    private fun looksLikePrefix(text: String): Boolean {
        val idx = text.indexOfFirst { it == '：' || it == ':' }
        return idx in 1..12 && text.length > idx + 1
    }

    /**
     * Agent Loop 模块工具：事件式派发，只跑指定模块，返回模块正文。
     * 模块拿不到改写权限（事件式入口），与反射弧同一道闸。
     */
    suspend fun dispatchEvent(moduleId: String, envelope: String): String? {
        val session = HookSession(id = "agent-tool", activeHardModules = listOf(moduleId))
        val dispatcher = dispatcherFor(session, emptyList())
        return (dispatcher.dispatchInput(session, envelope) as? HookAResult)?.text
    }

    private fun dispatcherFor(session: HookSession, history: List<Message>): ModuleDispatcher =
        ModuleDispatcher(
            source = source,
            executors = executors,
            bridges = GatedHostBridge.factory(
                source = source,
                audit = audit,
                sessionData = { SessionData(session, history) },
                httpGateway = httpGateway,
                toast = toast,
                onSecurity = onSecurity,
            ),
            maxInvokeDepth = maxInvokeDepth,
            onFormatCheck = onFormatCheck,
            onDebug = onDebug
        )
}

package mychat.framework.memory.compress

// [SKELETON]

/**
 * 把记忆往下压一层。
 *
 * 框架只做「决策 + 组装 + 日志」，取数与落库都通过 [CompressionSource] 端口 ——
 * 所以这里不含任何 Android 类型，纯 JVM 可测。
 */
/**
 * 一次压缩的结果。
 *
 * 为什么不是 Boolean：`already_short` 是"本来就够短，不用压"，和"模型调用失败"
 * 混成同一个数字后，报告里满屏 already_short 和"每次模型都挂了"看起来一模一样。
 */
sealed interface CompressResult {
    /** 压成功：摘要已落库，层指针已前移。 */
    data class Done(val level: Int) : CompressResult

    /** 不该压或压不了（already_short / no_source / already_at_level…）。 */
    data class Skipped(val reason: String) : CompressResult

    /** 该压但没压成（模型空、写库失败、异常）。 */
    data class Failed(val reason: String) : CompressResult
}

interface Compressor {
    /**
     * 把 [tagId] 压到 [toLevel]。
     *
     * 成功：写摘要 + 更新 tags 的 summary/currentLevel/lastCompressedAt
     * 没压：不改任何状态，返回带原因的 [CompressResult]
     */
    suspend fun compress(tagId: String, toLevel: Int): CompressResult
}

/** 压缩需要知道的最小标签信息。 */
data class CompressionTag(val id: String, val currentLevel: Int)

/** 原文消息：只要"谁说的"和内容。 */
data class CompressionMessage(val id: String, val role: String, val content: String)

/** 已经存在的下一层摘要（作为上一层的输入）。 */
data class CompressionSummary(val id: String, val text: String)

/** 一次压缩的落库请求。 */
data class CompressionWrite(
    val tagId: String,
    val level: Int,
    val summaryId: String,
    val text: String,
    /** `["msg:<id>", …]` 或 `["sum:<id>"]` */
    val sources: List<String>,
    val now: Long,
    /** JSON `mentions` 字段解析出的其他话题名。 */
    val mentions: List<String> = emptyList(),
    /** 摘要置信度（强/中/弱），弱置信召回时加 [存疑] 前缀。 */
    val confidence: String = "中",
)

/** 取数与落库。App 侧用 Room 实现，测试用内存实现。 */
interface CompressionSource {
    // 积木法则：入参出参全是纯数据类（CompressionTag 等），零 Android 对象。
    suspend fun tag(tagId: String): CompressionTag?
    suspend fun messagesOf(tagId: String): List<CompressionMessage>
    suspend fun summaryOf(tagId: String, level: Int): CompressionSummary?
    /** 写摘要并把 tags 的指针前移；返回 false 表示没写成功。 */
    suspend fun write(write: CompressionWrite): Boolean
}

/** 只要一个"给输入、要摘要"的能力，不涉及流式 / 工具 / 多轮。 */
interface Summarizer {
    suspend fun summarize(prompt: String): String?
}

class DefaultCompressor(
    private val source: CompressionSource,
    private val summarizer: Summarizer,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val newId: () -> String = { java.util.UUID.randomUUID().toString() },
    private val log: (String) -> Unit = {},
) : Compressor {

    override suspend fun compress(tagId: String, toLevel: Int): CompressResult {
        val tag = source.tag(tagId)
            ?: return skip(tagId, toLevel, "tag_not_found")
        if (toLevel !in 1..4) return skip(tagId, toLevel, "bad_level")
        if (toLevel <= tag.currentLevel) return skip(tagId, toLevel, "already_at_level")

        // 输入与来源：L0 用原文，L1+ 用下一层的摘要
        val input: String
        val sources: List<String>
        if (tag.currentLevel == 0) {
            /*
             * user + assistant 一起压。
             *
             * 只用 user 会丢掉真正有价值的那半：结论、代码、定下来的方案都在助手的回答里，
             * 只压用户原话会让摘要变成一串没有结果的诉求（「想要一个协程版本」）。
             * 代价是要靠提示词把「推测」挡在外面 —— 比丢掉结论便宜。
             */
            val msgs = source.messagesOf(tagId)
            if (msgs.isEmpty()) return skip(tagId, toLevel, "no_source")
            input = msgs.joinToString("\n") { "[${it.role}] ${it.content}" }
            sources = msgs.map { "msg:${it.id}" }
        } else {
            val prev = source.summaryOf(tagId, tag.currentLevel)
                ?: return skip(tagId, toLevel, "prev_summary_missing")
            input = prev.text
            sources = listOf("sum:${prev.id}")
        }

        val target = LevelPolicy.targetLength(toLevel)
        // 已经比目标还短：再压只会丢信息，还白花一次模型调用
        if (input.length <= target) {
            return skip(tagId, toLevel, "already_short")
        }

        log("compress:start tag=$tagId from=${tag.currentLevel} to=$toLevel inLen=${input.length}")

        val out = runCatching { summarizer.summarize(buildPrompt(input, target, toLevel)) }
            .getOrElse { error ->
                log("compress:fail tag=$tagId to=$toLevel err=${error.javaClass.simpleName}")
                return CompressResult.Failed(error.javaClass.simpleName)
            }
        if (out.isNullOrBlank()) return fail(tagId, toLevel, "llm_empty")

        // 摘要正文与 mentions 分开：正文落摘要，话题名落 tags.mentions
        val parsed = parseOutput(out)
        val text = parsed.text.ifBlank { out.trim() }
        val mentions = parsed.mentions
        if (mentions.isNotEmpty()) {
            log(
                "compress:mentions tag=" + tagId + " count=" + mentions.size +
                    " names=" + mentions.joinToString(",")
            )
        }
        val summaryId = newId()
        val ok = runCatching {
            source.write(
                CompressionWrite(
                    tagId = tagId,
                    level = toLevel,
                    summaryId = summaryId,
                    text = text,
                    sources = sources,
                    now = clock(),
                    mentions = parsed.mentions,
                    confidence = parsed.confidence,
                )
            )
        }.getOrElse { error ->
            log("compress:fail tag=$tagId to=$toLevel err=${error.javaClass.simpleName}")
            return CompressResult.Failed(error.javaClass.simpleName)
        }
        if (!ok) return fail(tagId, toLevel, "write_failed")

        log("compress:done tag=$tagId level=$toLevel outLen=${text.length} sumId=$summaryId")
        return CompressResult.Done(toLevel)
    }

    /** 该压但没压成：进 failed 统计。 */
    private fun fail(tagId: String, toLevel: Int, reason: String): CompressResult {
        log("compress:fail tag=$tagId to=$toLevel err=$reason")
        return CompressResult.Failed(reason)
    }

    /** 不该压：进 skipped，不算失败。每次调用都必须留下一条终态日志，不许静默返回。 */
    private fun skip(tagId: String, toLevel: Int, reason: String): CompressResult {
        log("compress:skip tag=$tagId to=$toLevel reason=$reason")
        return CompressResult.Skipped(reason)
    }

    companion object {

        /** mentions 最多留几个：再多就不是"提到过"，是"什么都提到了"。 */
        private const val MAX_MENTIONS = 5

        /**
         * 压缩提示词：按目标层拼不同指令，统一要求 JSON 输出。
         *
         * 为什么分三层而不是一个 Prompt 加一句"更短"：深层要的是抽象
         * （L4 提炼成事件短语），浅层要的是细节（决定/待办/原话措辞），
         * 指令混在一个大杂烩里会让模型两头都做不到。
         */
        fun buildPrompt(input: String, maxLen: Int, level: Int): String {
            val task = when (level) {
                1 ->
                    "把下面的对话压缩成 $maxLen 字以内的纪要。" +
                        "必须保留：决定、待办、未决、事实。" +
                        "保留用户原话措辞。只记录用户明确说过的事和给出的代码。" +
                        "丢弃：寒暄、过程描述、废话。"
                2, 3 ->
                    "把下面的对话压缩成 $maxLen 字以内的极其精简的摘要。" +
                        "优先保留：核心事实、未决问题。" +
                        "丢弃：所有修饰词、解释性内容、寒暄。直接给出核心结论。"
                else ->
                    "把这段对话提炼成一个 $maxLen 字以内的核心事件短语。" +
                        "放弃保留原话措辞，要求极高抽象化（例如：\"用户学Kotlin协程\"）。" +
                        "只输出这个短语，不要解释。"
            }
            return """
                $task

                只输出 JSON，不要输出别的：
                {"summary": "这里写摘要内容", "mentions": ["话题1", "话题2"], "confidence": "强"}

                summary 写摘要正文；mentions 提取这段对话里提到过的其他话题名，最多 $MAX_MENTIONS 个，没有就空数组。
                confidence 写这份摘要的可信程度，只能是 强 / 中 / 弱 三选一：信息明确无矛盾=强，部分推断或细节有缺失=中，与原对话矛盾或来源不明=弱。
                summary 正文里必须包含两行标注：[生效条件] 这份结论在什么前提下成立；[不适用条件] 什么情况下不适用。没有就写「无」。

                对话：
                $input
            """.trimIndent()
        }

        /**
         * 解析模型返回的 JSON：`{"summary": "...", "mentions": [...]}`。
         *
         * 为什么手写而不用 JSON 库：framework 是纯脚本构建（见 build.sh），不引
         * 第三方依赖；格式被提示词钉死成这一个形状，手写解析足够。
         *
         * 模型偶尔不守约（包了 ```json 围栏、字段缺失、括号没闭合）→ 整段兜底当
         * summary，mentions 置空。压缩链路不该因为模型抽风而失败。
         */
        /** 解析结果：摘要正文 + 提及话题 + 置信度（强/中/弱，缺省中）。 */
        data class ParsedOutput(
            val text: String,
            val mentions: List<String>,
            val confidence: String,
        )

        fun parseOutput(raw: String): ParsedOutput {
            val text = raw.trim()
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
            if (text.isEmpty()) return ParsedOutput("", emptyList(), "中")
            return runCatching {
                val summary = readString(text, "summary")
                    ?: return@runCatching ParsedOutput(text, emptyList(), "中")
                val mentions = readStringArray(text, "mentions").orEmpty()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && it.length <= 20 }
                    .distinct()
                    .take(MAX_MENTIONS)
                ParsedOutput(summary, mentions, normalizeConfidence(readString(text, "confidence")))
            }.getOrElse { ParsedOutput(text, emptyList(), "中") }
        }

        /** 置信度归一到 强/中/弱；模型不守约时按中处理。 */
        private fun normalizeConfidence(raw: String?): String = when {
            raw == null -> "中"
            "强".contains(raw) || "高".contains(raw) || "high".contains(raw, ignoreCase = true) -> "强"
            "弱".contains(raw) || "低".contains(raw) || "low".contains(raw, ignoreCase = true) -> "弱"
            else -> "中"
        }

        /** 读 `"key": "value"` 里的字符串值；形状不对返回 null。 */
        private fun readString(text: String, key: String): String? {
            val k = text.indexOf("\"$key\"")
            if (k < 0) return null
            val colon = text.indexOf(':', k + key.length + 2)
            if (colon < 0) return null
            val open = text.indexOf('"', colon)
            if (open < 0) return null
            val sb = StringBuilder()
            var i = open + 1
            while (i < text.length) {
                val c = text[i]
                if (c == '\\') {
                    // 宽松处理：未知转义按字面字符落下，宁可留下残字也不让整段摘要作废
                    val n = text.getOrNull(i + 1) ?: return null
                    sb.append(
                        when (n) {
                            'n' -> '\n'
                            't' -> '\t'
                            'r' -> '\r'
                            else -> n
                        },
                    )
                    i += 2
                } else if (c == '"') {
                    return sb.toString()
                } else {
                    sb.append(c)
                    i++
                }
            }
            return null
        }

        /** 读 `"key": ["a", "b"]`；形状不对返回 null（调用方按空数组处理）。 */
        private fun readStringArray(text: String, key: String): List<String>? {
            val k = text.indexOf("\"$key\"")
            if (k < 0) return null
            val b = text.indexOf('[', k)
            if (b < 0) return null
            val e = text.indexOf(']', b)
            if (e < 0) return null
            val inner = text.substring(b + 1, e)
            if (inner.isBlank()) return emptyList()
            return inner.split(',').map { it.trim().trim('"') }.filter { it.isNotEmpty() }
        }

        /** sourceRefs 的 JSON 形态：`["msg:a","msg:b"]`。 */
        fun sourcesToJson(sources: List<String>): String =
            sources.joinToString(separator = ",", prefix = "[", postfix = "]") {
                "\"" + it.replace("\"", "\\\"") + "\""
            }
    }
}

package mychat.framework.memory

import kotlin.system.exitProcess

private var passed = 0
private val failures = mutableListOf<String>()

private fun check(name: String, cond: Boolean, detail: String? = null) {
    if (cond) {
        passed++
    } else {
        failures += name
        println("FAIL  $name" + (detail?.let { "  ($detail)" } ?: ""))
    }
}

private fun vec(vararg xs: Float): FloatArray {
    val v = floatArrayOf(*xs)
    val norm = Math.sqrt(v.sumOf { it.toDouble() * it.toDouble() }).toFloat()
    if (norm > 0f) for (i in v.indices) v[i] = v[i] / norm
    return v
}

private fun tag(id: String, vararg xs: Float, strength: Float = TagStrength.INITIAL) =
    TagRecord(id, id, null, vec(*xs), strength = strength)

fun main() {
    archivedExactTests()
    sameNameMergeTests()

    if (failures.isEmpty()) {
        println("PASS $passed / $passed")
        exitProcess(0)
    }
    failures.forEach { println("FAILED: $it") }
    exitProcess(1)
}

/** 归档标签精确召回：人类特权，无视洋葱分层强制给详情。 */
private fun archivedExactTests() {
    // 归档线以下（< 0.08）的标签：精确命中也强制给摘要与原文（人类特权）
    val archived = tag("archived-1", 1f, strength = 0.05f)
    val result = LayeredRecall.recall(
        text = "聊聊 archived-1 的历史",
        query = vec(1f),
        tags = listOf(archived),
        summaryOf = { "这段摘要该出现" },
        recentOf = { listOf(MemoryItem("user", "这条原文该出现")) },
    )
    check("archived exact still hits", result.reason == LayeredRecall.EXACT)
    val hit = result.first!!
    check("archived hit depth exact", hit.depth == "exact", "depth=${hit.depth}")
    check("archived hit has summary", hit.summary == "这段摘要该出现", "summary=${hit.summary}")
    check("archived hit has text", hit.text.contains("这段摘要该出现"), "text=${hit.text}")

    val block = Recall.formatBlock(hit)
    check("archived block has name", block.contains("「archived-1」"), block)
    check("archived block has summary", block.contains("这段摘要该出现"), block)

    // 无摘要无原话时给「暂无细节」
    val bare = tag("bare-1", 1f, strength = 0.05f)
    val bareResult = LayeredRecall.recall(
        text = "聊聊 bare-1 的历史",
        query = vec(1f),
        tags = listOf(bare),
        summaryOf = { null },
        recentOf = { emptyList() },
    )
    check("bare exact depth exact", bareResult.first!!.depth == "exact")
    check("bare exact text not blank", bareResult.first!!.text.isNotBlank(), "text=${bareResult.first!!.text}")

    // 未归档的精确命中照旧给详情（回归保护）
    val live = tag("live-1", 1f)
    val liveResult = LayeredRecall.recall(
        text = "聊聊 live-1 的历史",
        query = vec(1f),
        tags = listOf(live),
        summaryOf = { null },
        recentOf = { emptyList() },
    )
    val liveHit = liveResult.first!!
    check("live exact depth not archived", liveHit.depth != "archived", "depth=${liveHit.depth}")
    check("live exact still gives detail", liveHit.text.isNotBlank(), "text=${liveHit.text}")
}

/** 同名忽略大小写合并：Kotlin 与 kotlin 只留一个标签。 */
private fun sameNameMergeTests() {
    val stored = tag("t1", 1f) // 库里的名字统一小写入库
    val plan = Tagger.plan(
        inputText = "聊聊 Kotlin 的协程",
        outputText = "",
        query = vec(1f),
        subQuery = null,
        prevInput = null,
        tags = listOf(stored),
    )
    check("case-differing name merges into existing tag", plan.main is TagDecision.Assign, "main=$plan.main")
    check("merged tag id is single", (plan.main as TagDecision.Assign).tagId == "t1")
}

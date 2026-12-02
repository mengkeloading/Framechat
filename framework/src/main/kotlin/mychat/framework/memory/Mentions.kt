package mychat.framework.memory

object Mentions {

    /** 存库用：逗号分隔（和 profile 的列表列一样）。 */
    fun join(mentions: List<String>): String = mentions.joinToString(",")

    private val SEPARATORS = Regex("[,，、;；]+")

    fun split(raw: String?): List<String> =
        raw.orEmpty().split(SEPARATORS).map { it.trim() }.filter { it.isNotEmpty() }
}

/**
 * 标签的质心向量：新消息归入时把标签的向量往它那边挪一点。
 *
 * 为什么只挪前 10 条：标签刚建时向量就是"第一条消息"，太窄；挪着挪着会变成
 * 整个话题的平均。但如果一直挪，一个聊了半年的宽泛标签会漂到"什么都像"，召回就开始乱给 —— 10 条之后固定，保住它的语义中心。
 */
/**
 * 「相关内容」的门槛：淡到 0.2 以下的话题不该再出现在「还记着别的什么」里。
 *
 * 过滤放在 Kotlin 而不是 SQL：强度是随时间衰减算出来的，落库那一列只是
 * 上次写入时的快照，在 SQL 里比会用到过期值。
 */
object RelatedNames {

    const val MIN_STRENGTH = 0.2f

    /** pairs = (名字, 强度)。只筛不排，保持调用方给的顺序。 */
    fun filter(pairs: List<Pair<String, Float>>, min: Float = MIN_STRENGTH): List<String> =
        pairs.filter { it.second >= min }.map { it.first }
}

object TagCentroid {

    const val MAX_MESSAGES = 10

    /** 返回更新后的单位向量；已经够了就返回 null（调用方不该写库）。 */
    fun updated(vector: FloatArray, msgCount: Int, next: FloatArray): FloatArray? {
        if (msgCount >= MAX_MESSAGES) return null
        val n = minOf(vector.size, next.size)
        if (n == 0) return null
        val out = FloatArray(n)
        val weight = msgCount.coerceAtLeast(0).toFloat()
        for (i in 0 until n) {
            out[i] = (vector[i] * weight + next[i]) / (weight + 1f)
        }
        return normalize(out)
    }

    fun normalize(v: FloatArray): FloatArray {
        var norm = 0f
        for (x in v) norm += x * x
        norm = kotlin.math.sqrt(norm)
        if (norm == 0f) return v
        val out = FloatArray(v.size)
        for (i in v.indices) out[i] = v[i] / norm
        return out
    }
}

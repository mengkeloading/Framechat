package mychat.framework.memory

// [SKELETON]

/**
 * 标签名提取器：规则、端侧小模型、任何策略都可替换的挂载点。
 *
 * Tagger 只依赖这个接口，不直接依赖任何具体实现 ——
 * 以后接 ONNX 端侧模型时换一个实现即可，无需改动打标决策逻辑。
 *
 * 积木法则：接口即插槽，签名冻结；换提取策略只换实现实例。
 */
interface TagNameExtractor {

    /** 主标签候选；提不出返回 null。 */
    fun extract(text: String): String?

    /**
     * 兜底名：主提取返回 null 且输入够长时用；纯语气词句返回 null。
     * minLength 由调用方按场景给（打标用 6）。
     */
    fun fallbackName(text: String, minLength: Int = 6): String?
}

/** 正则实现：现有规则路径的封装，默认兜底。 */
object RegexTagNameExtractor : TagNameExtractor {
    override fun extract(text: String): String? = TagNameSanitizer.extract(text)

    override fun fallbackName(text: String, minLength: Int): String? =
        TagNameSanitizer.fallbackName(text, minLength)
}

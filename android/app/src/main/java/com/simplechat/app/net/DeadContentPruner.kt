package com.simplechat.app.net

/**
 * §14 死内容确定性净化（DeadContentPruner）。
 *
 * 纯函数：输入 [blocks]，输出**同序列、同原文**的新列表，仅把判定的死块打上
 * [ReplyBlock.SearchResult.isTrash] / [ReplyBlock.FetchResult.isTrash] 标记。
 * 可逆账本：块原文全量保留，标记只影响渲染（默认折叠），点开即见原文（B11）。
 * **绝不改原文、不截断、不改数据类型。**
 *
 * 判定（确定性、不调模型）：
 * - [ReplyBlock.SearchResult] 失败且无结果（[ReplyBlock.SearchResult.failed] && results 空）→ 折叠；
 * - [ReplyBlock.FetchResult] 失败（[ReplyBlock.FetchResult.failed]）→ 折叠。
 *
 * 不判 [ReplyBlock.ToolUse]：它只是调用记录（`id/name/kind/action/queries/url/pattern`），
 * 没有 `isError`/结果正文；"报错" 落在其结果块（SearchResult/FetchResult.failed）上——见
 * OUTPUT.md §14.1。[TOOL_USE_LONG_CHARS] 是将来 ToolUse 若携带结果正文时判"报错且超长"的预留阈值。
 *
 * 正文套话（[ReplyBlock.Text]）归 §2.1 的 HIDE（记账），不在这里判；本仓没有"500 行报错堆栈"块。
 */
object DeadContentPruner {

    /** 预留：将来 ToolUse 携带结果正文且"报错且超长"时的字符阈值（当前 ToolUse 无正文载体，未启用）。 */
    const val TOOL_USE_LONG_CHARS = 500

    /** 纯函数：给判定的死块打 [ReplyBlock.isTrash] 标记，不删、不截断、不改原文。 */
    fun prune(blocks: List<ReplyBlock>): List<ReplyBlock> = blocks.map { block ->
        when (block) {
            is ReplyBlock.SearchResult ->
                if (block.failed && block.results.isEmpty()) block.copy(isTrash = true) else block

            is ReplyBlock.FetchResult ->
                if (block.failed) block.copy(isTrash = true) else block

            else -> block
        }
    }
}

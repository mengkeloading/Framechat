# 网络与通道契约 · 初版

状态：初版，待评审。补齐 `OUTPUT.md` 反复引用但未定义的下半段："流是怎么来的"。
范围：双通道（OpenAI 兼容 / Anthropic 兼容）、SSE 事件、工具循环、错误分类、`is_error` 的通道差异。

---

## 1. 两条通道，一套语义

| | OpenAI 兼容 | Anthropic 兼容 |
|---|---|---|
| 请求组装 | `framework/core/RequestBuilder.build`（`RequestBuilder.kt:36`） | `ChatViewModel.buildAnthropicRequestNow`（VM 内，100 行） |
| 流解析 | 扁平 delta（`SseParser.extractDelta/extractReasoning/extractToolCall`） | 块式生命周期（`net/anthropic/AnthropicStreamParser.kt`） |
| 客户端工具 | 执行（`ToolRunner`） | **不执行、不存**（`AnthropicStreamParser.kt:157`） |
| `is_error` | 无此字段，靠 `content` 结构表达 | `tool_result.is_error` 一等字段 |

**语义统一在 `StreamEvent`（11 种）**：上层不关心通道，只消费 `StreamEvent`。

**已知债（CC4）**：两通道的请求组装位置不对称——OpenAI 在框架（`RequestBuilder`），Anthropic 在 VM（`buildAnthropicRequestNow`）。这是历史遗留，本文件**只记录、不改**；收敛方案（把 Anthropic 组装下沉到框架或统一 `RequestBuilder`）单列提案。在此之前，任何"改请求形状"的改动都要同时核对两处。

```
Content / Reasoning / ToolCallDelta
BlockStart / TextDelta / ThinkingDelta / SignatureDelta / CitationDelta / BlockStop
Title / Stopped
```

---

## 2. 两种 delta 形状

### OpenAI（扁平，无 index 归属）

```
choices[0].delta.content          → Content
choices[0].delta.reasoning_content → Reasoning
choices[0].delta.tool_calls[{index,id,function.name,function.arguments}]
                                   → ToolCallDelta（index 分片，拼完再解析）
```

### Anthropic（块式，index 必须归属）

```
content_block_start  → BlockStart
content_block_delta:
    text_delta        → TextDelta
    thinking_delta    → ThinkingDelta
    signature_delta   → SignatureDelta（续写凭据，原样保存，不回传上游）
    input_json_delta  → ToolCallDelta（碎片拼 JSON）
content_block_stop   → BlockStop
message_delta        → Stopped(reason) + usage
```

**铁律**（回扣 `OUTPUT.md` §2.2）：

- 一切按 `index` 归属，禁止"当前块"隐式状态。
- `input_json_delta` 碎片**不解析**，`BlockStop` 后整体解析；空 args 归一为 `{}`。
- 工具参数非法 JSON → 回传 `{"INVALID_JSON": raw}`。**`is_error`：OpenAI 不发（协议无此字段），Anthropic 发**（**与 §5 一致**，见下）。

**`is_error` 的通道差异在这里先点破，§5 再展开**：OpenAI 兼容协议**不发** `is_error`，错误只能靠 `content` 里的 `INVALID_JSON` 结构表达；Anthropic 有一等字段 `tool_result.is_error=true`。两者不能混用——给 OpenAI 通道发 `is_error` 会被自建网关当未知字段拒掉（400）。

**"Anthropic 发"是谁发（EE2）**：构造 `tool_result` 块的是 **App 层的 `buildAnthropicRequestNow`**（把 `ToolRunner` 结果包成 `tool_result`，错误时加 `is_error: true`），**不是框架**——框架的 `Message`/`toJson()` 是 OpenAI 形状，永远不会产出 `is_error`。今天没有这个构造点，是因为客户端 `tool_use` 不执行不存（§1）；一旦接入客户端工具，就在此处补，且必须与 OpenAI 通道共用同一份 `INVALID_JSON` 的判定（谁产生失败的那一层），两个通道只是**序列化字段不同**。

---

## 3. 工具循环（`ChatEngine.runTurn`）

```
while round < session.maxToolRounds(默认 3):
    发请求 → 收集流
    toolCalls 为空 → 结束，跑 B 侧管线
    否则:
        对每个 call: ToolRunner.execute(name, argsJson)
        结果追加为 role=tool 消息（携带 call.id）
        round += 1
超过 → TurnResult.Truncated(text, rounds)

**`Truncated.text` 是什么（撞车点 #5）**：最后一轮助手**正文**（已累积的 Text 块），**不含**工具结果/思考。即"模型最后说了什么"，不是"工具回了什么"。`rounds` = 实际跑的工具轮数。
```

**当前缺口（B3 要补）**：`TurnResult` 没有"本轮是否发生过 tool_calls"，B 侧只能靠 `pendingImageTool` 三个标志猜。B3 改为 `ChatEngine` 直接回报。

---

## 4. 错误分类（`ErrorMapper`）

| 类型 | 例 | `retryable` |
|---|---|---|
| 网络 | 超时、连接重置、5xx | true |
| 协议 | 4xx（400/401/403/404/409） | **false**（参数或鉴权错，重试无用） |
| 内容 | 模型空回、`content_filter` | 视情况 |

**B 侧的失败三分类**（`OUTPUT.md` §8）建立在此之上：

- `retryable=true` → 可恢复（提示 + 有限重试）
- `retryable=false` → 可降级（回原文 + `RemediationFailed`）
- 原文也没有 → 不可降级（必须显式告知）

---

## 5. `is_error` 跨通道差异（必须写死）

| 通道 | 载体 | 现状 |
|---|---|---|
| OpenAI 兼容 | **不发** `is_error`；错误只靠 `content` 里的 `{"INVALID_JSON": raw}` 表达 | 实现即如此 |
| Anthropic | `tool_result.is_error: true`（一等字段），`content` 仍放 `INVALID_JSON` | **暂无消费点**（客户端 `tool_use` 不执行不存），接入时由组装点输出 |

**"非法 JSON"的判定在哪一层（GG2）**：

| 层 | 做什么 |
|---|---|
| 框架 `ReplyCollector` | 只**拼** `arguments` 碎片，**不校验** JSON 合法性（收完再解析的契约在 §2） |
| **App 层各 `ToolRunner` 实现** | 拿到 `argsJson` 后 `try-parse`；失败 → 构造含 `{"INVALID_JSON": raw}` 的失败结果，置 `is_error`（Anthropic）/ 靠 content 表达（OpenAI） |

即判定**不下沉到框架**：框架不知道某个工具的参数 schema，只有工具实现知道什么算合法。两通道共享同一份"谁产生失败就谁判"的判定，序列化字段不同（回扣 §5 的约束）。

**这是有意的分散，不是遗漏**：非法 JSON 的判定没有固定落点（各 `ToolRunner` 自己判，框架不统一）——因为"什么算合法参数"只有工具实现知道。凡需要统一的地方（`INVALID_JSON` 的 content 结构）是共享的，判定动作是分散的。

**两条约束**：

1. `Message.toJson()`（OpenAI 形状）**永不输出 `is_error`**——自建网关遇到未知字段直接 400，不是忽略。
2. 断言只能测"状态位 + content 结构"，不能声称"Anthropic 序列化已测"。

---

## 6. 搜索与生图（服务端工具，Anthropic 专属）

```
server_tool_use            → 服务端工具（web_search / web_fetch）
web_search_tool_result     → SearchResult
web_fetch_tool_result      → FetchResult
```

B 侧把 `SearchResult` / `FetchResult` 归为**过程块**（`OUTPUT.md` §4.4），默认折叠。
生图轮次会**过滤掉 Text 块**（`ChatViewModel` 的 `timeline.filterNot { it is Text }`）——这是现状行为，B 侧不改它，但必须在文档里承认它是"有损"的（原文仍在 DB）。

---

## 7. 待定

1. **`TurnResult.hadToolCalls`**：B3 落地，本文件只引用不实现。
2. **Anthropic 客户端工具**：当前不执行。要接 `is_error` 输出，必须先接客户端工具，再进 `buildAnthropicRequestNow`。
3. **usage / token 统计**：`Stopped` 事件带 usage，**明确不入 `OutputReport`**（GG3）。
   `OutputReport` 属输出域（"这条回复被怎么处理"），usage 属传输域（"花了多少 token"），跨域混入会破坏它的字段边界。
   usage 归**日志 / 成本面板**：随 `Stopped` 打 `usage:prompt=<n> completion=<n> cache=<n>`，成本面板只读日志，不进报告。

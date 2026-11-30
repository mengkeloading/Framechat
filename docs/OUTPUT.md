# 输出侧（B 侧）设计

状态：设计稿，未实现。
适用范围：`framework/hook` 的输出链路、`framework/directive`、`framework/entity/Notice`，以及 `ChatViewModel` 中"展示 + 落库"的那一份文本。
上位文档：`docs/ARCHITECTURE.md`（分层）、`docs/ROUTING.md`（A 侧 / 输入侧，已完成）。

---

## 0. 一句话

**A 侧把人的意图翻译成模型能消化的上下文；B 侧把模型的原始输出翻译成人能验的形态。**

"能验"是判据：一条回复必须能回答三个问题——**用了什么技能、为什么用它、被框架改写过什么**。今天只答得出第三个的一半。

---

## 1. 现状盘点（事实）

| 能力 | 现状 | 代码事实 |
|---|---|---|
| B 钩子改写 | ✅ 有 | `HookBResult`：`Pass` / `Rewrite` / `Invoke`；`ModuleDispatcher.dispatchOutput` |
| 工具轮次跳过 B | ✅ 有，但脆弱 | `ChatViewModel` 的 `toolTurn = pendingImageTool \|\| generatedImageAttached \|\| imageToolFailed`，注释写明"依赖「生图是当前唯一工具」这一事实" |
| 指令处理 | ✅ 有 | `HIDE`（包裹删除）、`USED`（收进 meta，受 `UsageWhitelist` 约束）、`EXPAND`（最多 2 个） |
| 格式检查 | 🟡 只记录 | `FormatCheckResult(marks, required, missing, anyUsed, ok, noFormatAtAll)`；`dispatchOutput` 里 `checkFormats` 之后**不做任何事** |
| 输出质检 | 🟡 只记日志 | `OutputJudge` 三条规则：`repeat`（15 字窗口复述）、`vague`（需模块声明 `no_vague`）、`boilerplate`；结果只进 `onDebug` |
| 格式补救 | 🟡 在 VM 里、且只在 DEBUG 有日志 | `FormatRemediation`（`MAX_ATTEMPTS = 1`，四段消息）由 VM 直接调 `chatApi.streamChat`；`remediate:*` 日志全在 `BuildConfig.DEBUG` 内 |
| 使用声明 | 🔴 声明被丢弃 | 模型写的 `[[!USED:…]]` 进 meta 后**忽略**；实际用 `UsageInference.infer(loaded)`，且只在 DEBUG 打印 |
| 用户可见提示 | 🔴 `Notice` 零引用 | `entity/Notice.kt` 只有 `AttachmentsSkipped` / `NoSendableMessages`，全仓库无人构造 |
| 思考内容呈现 | ✅ 有（Android 侧） | `ReplyBlock` 时间线（Text / Thinking / Search…）；`reasoning_content` 不回传上游（硬约束 2） |
| 错误映射 | ✅ 有 | `ErrorMapper.map` / `retryable` |

**结论**：B 侧的"机械部分"齐了，缺的是**语义闭环**——检查结果不参与决策、提示不进 UI、声明不可信、可解释性只存在于日志里。

---

## 2. 边界：B 侧做什么、不做什么

做：

1. 把模块产出的原始文本变成展示/落库的那一份（**改写**）
2. 把框架自己的判断变成用户能读的一行话（**提示**）
3. 把已有材料整理成可追溯的结构（**注解**：用了什么、为什么、改了什么）
4. 在"格式不达标"时做**有上限的补救**（不重答，只重排）

不做：

| 不做 | 理由 |
|---|---|
| 判断回答正确性 | 没有 ground truth；判断正确性等于再问一次模型，成本与不确定性都更高 |
| 重写内容、补事实 | 那是重新生成，属于 A 侧新一轮输入，不是 B 侧 |
| 在有 `tool_calls` 的轮次改写 | 硬约束 4：会断工具回环 |
| 修改落库的历史消息之外的东西 | 历史是事实，B 只作用于"这一次的展示 + 落库" |
| 让模型自己声明用了什么 | `[[!USED]]` 实测 0/6，已进负面清单；改为框架侧推断 |
| 让指令走 B 钩子 | B 是模块内容变换（可替换），指令是框架控制流（协议）。模块能看到/删除协议标记会破坏契约 |
| 把过程块拆成独立消息 | 会波及排序、分支 fork、编辑重发、压缩覆盖 slot；本轮目标是「正文正常显示、过程折叠」，留在同一条消息内就够 |

### 2.1 内容与过程分层（同一条消息内）

三层，缺一不可：

| 层 | 内容 | 默认状态 | 是否落库 | 渲染位置 |
|---|---|---|---|---|
| **内容** | `ReplyBlock.Text`（正文、引用角标、代码块） | 展开 | 是 | 气泡主体 |
| **过程** | `Thinking`、`ToolUse`、`SearchResult`、`FetchResult`、文件处理 | 折叠（一行摘要，可展开） | 是，**原文不截断** | 气泡下方折叠行 |
| **诊断** | judge / 格式检查 / `OutputReport` | 不进主 UI | 否 | 长按菜单 |

**不提升为独立消息**：过程块仍在同一条消息的 `timeline` 里，只改渲染（折叠行），不动数据结构。这样排序、分支、重发、压缩覆盖全部不受影响。

**文件处理复用 `ToolUse`，不新增块类型**：

```kotlin
ToolUse(kind = "tool" | "file_op" | "export", ...)
```

`ReplyBlock` 是 `@Serializable` 且已落库，新增类型要处理旧消息反序列化；加一个枚举字段则零迁移。

**三条硬规则**：

1. **折叠 ≠ 删除**。过程块原文长度 = 收到长度；`HIDE` 只允许删除正文里的套话，且必须记账（`hidden=<n>`）。
2. **过程块不得被正文改写污染**。B 钩子只改 `ReplyBlock.Text`，不得动 `Thinking` / `ToolUse` 的原文。
3. **`HIDE` 不能删过程块**。它只作用于正文；对过程块执行 `HIDE` 应记 `ignored`。

### 2.2 增量契约（delta → 块）

三条基本流，按 `index` 归属到具体块：

| 块类型 | 增量事件 | 处理 | UI | 收尾条件 |
|---|---|---|---|---|
| `Text` | `text_delta` | 逐字追加到同 index 的块 | 打字机（增量渲染） | `block_stop` 或流结束 |
| `Thinking` | `thinking_delta` | **单独累加**，不混入正文 | 折叠展示，默认收起 | `block_stop` |
| `ToolUse` | `input_json_delta` | 按 `index` 拼 JSON 碎片 | 折叠行（一行摘要） | 收完再解析 |

**三条扩展（现有 `StreamEvent` 已经定义，文档里不能只写三条）**：

| 事件 | 处理 |
|---|---|
| `SignatureDelta(index, signature)` | 原文保存，续写时原样回传；**不得拼进正文或思考文本** |
| `CitationDelta(index, citation)` | 挂到当前 `Text` 块；挂过引用后后续正文**另起新块**（已有规则） |
| `BlockStart` / `BlockStop` | 下一条 `Stop` 不得再写入该 index；跨块 `index` 不得合并 |
| `Stopped(reason)` | `stop_reason` / usage 只进报告，不进正文 |

**五条硬规则**：

1. **一切按 `index` 归属**。OpenAI 通道是扁平 delta（`ToolCallDelta.index`），Anthropic 通道是块式（`BlockStart/TextDelta/BlockStop`）；两套解析器各自拼，**不得用「当前块」这种隐式状态**——并发工具调用就是靠这个错。
2. **JSON 碎片不解析**。`input_json_delta` 拼出的是非法 JSON 片段，必须在 `block_stop` 后整体解析；空 args 归一为 `{}`（现有 `ReplyCollector.toolCalls()` 已如此）。
3. **思考与正文永不混**。`thinking_delta` 只能进 `Thinking` 块；`reasoning_content` 永不回传上游（硬约束 2）。
4. **B 钩子不作用于增量**。B 在流结束后对组装结果执行一次；**流式过程中不存在「部分改写」**。
5. **改写导致正文跳变（已知 UX 代价）**：用户已经看到流式正文，B 改写后要整体替换，视觉上会“跳”。可选缓解：改写发生后给一条 `Notice`（「已整理格式」）并在折叠区保留原文。**不做**：流式期间不显示文本（首字延迟不可接受）。
6. **`HIDE` 同样会跳变，而且更明显（V2）**：改写是「文字变了」，`HIDE` 是「文字消失」——用户刚看到的一段套话突然没了。两者的处理不同：
   - 本轮：保持「删除」语义，但必须记 `output:hide segments=<n>`，并在 `OutputReport.hidden` 里留数；若要告知用户，用 `Notice`（优先级最低）。
   - 后续可选增强：把 `HIDE` 改成「移入折叠区」（`ToolUse(kind="hidden")` 或新块类型），这样名字（hide = 隐藏）与行为一致，且不丢数据。代价：落库内容与现有行为不同，需迁移判定。
7. **工具参数非法 JSON 必须做失败回传（P0）**。这是下行方向唯一一条不可绕过的失败路径：

```
工具参数解析失败（非合法 JSON）
  → 必须向模型回传一条 tool 结果：
       content = {"INVALID_JSON": "<原始字符串>"}
       is_error = true
  → 禁止：静默丢弃该调用、跳过回传、把 args 归零为 {}
  → 禁止：把异常抛到上层中断整轮管线
  → 记 output:tool_error id=<id> name=<name> raw_len=<n>
```

**职责边界（X2 / X4）**——三处分工，不得混写：

| 角色 | 位置 | 做什么 | 不做什么 |
|---|---|---|---|
| 产出 | `framework/core/ChatEngine.kt` 工具轮 | 解析失败时置 `isError = true`，并回传 `INVALID_JSON` | 不拼通道字段 |
| 承载 | `framework/hook/Session.kt` 的 `Message.isError` | 只是状态位 | 不负责序列化 |
| 序列化 | OpenAI：`Message.toJson()`；Anthropic：`tool_result` 组装处 | OpenAI **绝不输出** `is_error`；Anthropic 输出 `is_error: true` | 不在两处重复判断 |

**当前现实（必须写清）**：Anthropic 通道**目前不执行也不存客户端 `tool_use`**（见 `AnthropicStreamParser.kt:157`），所以根本不存在 `tool_result` 组装点。这意味着：

1. `is_error` 现在只有「状态位 + `INVALID_JSON` 文本」两条路径生效；
2. 等将来接入客户端工具时，才在组装点输出 `is_error`；
3. 因此断言只能测**状态位与 content 结构**，不能声称「Anthropic 序列化已测」。

**现状缺口**：`Message` 目前只有 `role / content / toolCallId / toolCalls`，没有 `isError`。需加 `isError: Boolean = false`，且 `toJson()` 永不输出它。

---

## 3. 固定管线（顺序不可换）

```
上游流结束
  → ① 工具轮次判定（有 tool_calls：跳过 ②④⑤，**仍做 ③⑥⑦**）
  → ② B 钩子（模块改写：Rewrite 替换正文；Invoke 转调）
  → ③ 指令处理（HIDE / USED / EXPAND，剥标记、取 meta）
  → ④ 格式检查（逐模块：marks / required / missing）
  → ⑤ 格式补救（仅当 ④ 不达标，最多 1 次模型调用；失败保留原文）
  → ⑥ 组装输出报告 + 内容/过程分层（§2.1）
  → ⑦ 展示 + 落库（两者同一份文本，除 HIDE 掉的套话）
```

**为什么 ④ 必须在 ② 之后**：模块改写可能引入或破坏格式标记，检查必须针对最终正文。今天的实现顺序正是如此（`computeOutput` → `checkFormats`），但 ⑤ 在 VM 里，与 ⑥ 脱节。

**为什么工具轮次只跳过 ②④⑤（V1）**：③ 不能跳。模型在工具轮次也可能写 `[[!USED:…]]` / `[[!EXPAND:…]]`；跳过指令处理会让协议标记直接漏到用户眼前。所以工具轮次是「不改写、不检查、不补救，但照样剥标记、照样生成报告」。

**为什么 ⑤ 在一次调用封顶**：`FormatRemediation.MAX_ATTEMPTS = 1`。两次补救的边际收益远低于成本，且会拉长首字到终稿的延迟。

---

## 4. 三类产物

### 4.1 正文（改写）

沿用 `HookBResult`。不新增返回类型——模块契约已经稳定，加类型会波及 19 个模块、`ModuleDispatcher`、`HookRunner` 与 1037 条断言。

### 4.2 提示（Notice）

`Notice` 是内层唯一允许产出的"用户可见文字"，只给原因，措辞由外层 `Res.get` 决定。

现有两项（零引用）：

```kotlin
AttachmentsSkipped(reason, count)   // UNSUPPORTED / UNREADABLE / NO_VISION
NoSendableMessages
```

B 侧要新增（按需，不全做）：

| Notice | 触发 | 用户可见文案（示例，资源里写） |
|---|---|---|
| `FormatNotMet(moduleName)` | ⑤ 之后仍缺格式 | "《代码审查》要求的输出格式未完全满足" |
| `RemediationFailed(reason)` | 补救调用失败/超时 | "格式整理失败，已显示原始回答" |
| `ToolTurnRewritten` | 理论上不出现（工具轮跳过） | 仅诊断，不上 UI |
| `OutputDegraded(reason)` | 见 §8 | "当前采用更稳妥的处理方式" |
| `OutputFallback` | 正文被 HIDE 删光且无过程块 → 回落原文 | "已恢复原始回答" |

**Notice 按消息归属分侧，不做跨侧合并（BB2）**：

| 归属 | 候选 | 挂在 | 每侧上限 |
|---|---|---|---|
| 输入侧 | `AttachmentsSkipped` | **用户消息** | 1 条 |
| 输出侧 | `OutputDegraded` / `RemediationFailed` / `FormatNotMet` / `OutputFallback` | **助手消息** | 1 条 |

输出侧优先级：

```
OutputDegraded（A 侧熔断位）
  > RemediationFailed（补救失败）
  > FormatNotMet（格式不达标）
  > OutputFallback（回落原文）
```

**为什么不再合并成一条（BB2）**：`AttachmentsSkipped` 说的是"你发的附件有 N 个没发出去"，属于**用户输入的事实**；`FormatNotMet` / `OutputFallback` 说的是"这条回答的处理方式"。合成一条必然丢掉一方——比如"附件跳过 + 格式未满足"同时成立时，用户只会看到其中一句。

分侧之后每侧仍只有一条，UI 不会被撑爆：用户消息下最多一行、助手消息下最多一行。`OutputDegraded` 归助手消息，因为它描述的是"本轮回答的处理方式"，不是输入缺陷。

**`OutputDegraded` 的触发条件（缝 1 / AA3）**——接口定义在 `ROUTING.md` §8.2，本节只留约定：

```
HookSession.degraded == true    ← A 侧熔断器置位（计数、阈值、半开均归 A 侧）
  → 本轮输出 OutputDegraded，文案「当前采用更稳妥的处理方式」
  → B 侧不改该位、不累加、不写入任何持久化
HookSession.degraded == false / 无此位
  → B 侧永不产出 OutputDegraded
```

**单轮失败不用它**：格式不达标 / 补救失败 / 回落全文分别用 `FormatNotMet` / `RemediationFailed` / `OutputFallback`。`OutputDegraded` 只表达“跨轮不可靠”（已熔断），判断权全在 A 侧。

### 4.3 注解（OutputReport）

这是 B 侧的核心新增，且**不进模块契约**：

```kotlin
data class OutputReport(
    val turnId: String,               // 取自 HookSession.turnId（SESSION.md §3.2）
    val rewritten: Boolean,          // ② 是否发生改写
    val rewriteModule: String?,      // 哪个模块改的
    val hidden: Int,                 // ③ HIDE 删掉的段数
    val expands: List<String>,       // ③ 请求展开的标签
    val usedDeclared: List<String>,  // ③ 模型自称用了什么（仅记录，不采信）
    val usedInferred: String?,       // 推断结果：UsageInference 优先，回退 route.selected
    val usedSource: String,          // inference / route / none（缝 2）
    val formatMissing: List<String>, // ④ 缺的 required（按模块）
    val remediated: String?,         // ⑤ ok / replaced / still_missing / error
    val remediateCalls: Int,
    val notice: Notice?,
    val judge: List<String>,         // repeat / vague / boilerplate
)
```

它由 `HookRunner` 产出，`ChatViewModel` 只负责展示与落库外的副作用（记忆负反馈、日志）。**注解不是给用户的，是给"下一步"的**：用户看一行提示，调试看全量。

**`usedInferred` 的取值规则（缝 2）**——两个来源不能混用，必须带出处：

| 优先级 | 来源 | `usedSource` | 何时用 |
|---|---|---|---|
| 1 | `Butler.similarity(回答, 技能 when/examples)` 最高余弦 ≥ 阈值 | `similarity` | 有 embedder 且得分过线 |
| 2 | `UsageInference.infer(loaded)` | `inference` | 启发式得出非空结果 |
| 3 | A 侧 `route:turn` 的 `selected`（多个时取 top1） | `route` | 前两者都不可用 |
| 4 | — | `none` | 都无 → UI 显示“未记录” |

为何不能直接用 `top1`：A 侧选的是“路由认为该用”，推断的是“模型实际用了”。两者可不一致（选了 A 但模型用了 B），合并展示会骗人。

**`similarity` 这一档的约束**（管家在 B 侧的第一个用途）：

- 只用 `Butler.similarity`（`SemanticButler` 已有 embedder 实现），**不新增接口、不复活 `Butler.judge`**（它三个实现都返回 null，是死方法）。
- 比较对象是**回答正文**与**各已启用技能的 `when` + `examples`**，取最高余弦；阈值建议 0.55，先只打标不判定（与 A 侧阈值纪律一致）。
- 记录 `usedScore`（浮点）便于事后定阈值；日志 `output:used source=similarity score=<f>`。
- 未启用模块 / embedder 不可用 → 直接跳过该档，落回 `inference`。

**为什么它不违反分层**：`similarity` 是框架已有的纯函数，输入是文本，输出是浮点，不引入 Android、不发请求、不改正文。

### 4.4 过程块摘要行

折叠状态下用户看到的一行字，由过程块自身派生，不再调模型：

| 过程块 | 折叠行文本 |
|---|---|
| `Thinking` | 已思考 · N 秒（现有行为） |
| `ToolUse(kind=tool)` | 调用了 <工具名> · <结果一行> |
| `ToolUse(kind=file_op)` | 已处理 <文件名> · <解析结果> |
| `ToolUse(kind=export)` | 已导出 <文件名> |
| `SearchResult` | 搜索 <N> 次 · <结果数> 条 |
| `FetchResult` | 读取 <域名> |

约束：摘要行 ≤ 40 字；展开后原文完整展示。摘要行不落库，渲染时由原文派生（避免两处不一致）。

---

### 4.5 与 A 侧注入的边界（`withBlocks`）

B 侧与记忆注入**在时间上不重叠**，这是两条独立的路径：

```
用户消息
  → A 侧：HookRouter.prepare → HookRunner.withBlocks(人格/画像/记忆目录/回忆/展开/类型/技能)
  → RequestBuilder.build(...) → 请求体 → 模型
  → 流式回复
  → B 侧：①②③④⑤⑥ 管线（本文件 §3）
  → 展示 + 落库
```

| 关系 | 结论 |
|---|---|
| B 能否改注入块 | **不能**。注入块在请求发出前已是文本，B 在流结束后才运行 |
| B 能否看到注入块 | 能（作为 input 上下文），但只读 |
| 记忆召回是否经过 B | **不经过**。召回属于 A 侧，产物是 `formatBlock` 的文本 |
| `OutputReport` 与注入块的关系 | 无关。前者描述输出侧的改写/格式/提示，后者是输入侧上下文 |

写这条是为了堵一个容易犯的错：把"记忆注入"当成 B 的一部分，或在 B 里重算召回。两者都会让 A/B 的职责重新搅在一起。

## 5. 可解释性：三个问题与数据来源

| 问题 | 数据来源 | 当前可用性 |
|---|---|---|
| 用了什么技能 | `OutputReport.usedInferred` + `usedSource`（inference 优先，回退 route；见 §4.3）；路由侧原始数据在 A 侧 `route:turn` | ✅ 日志有，UI 无 |
| 为什么用它 | `route:turn` 的 `confidence` / `gap` / `reason` / `card` 状态 | ✅ ROUTING 设计已定义，尚未实现 |
| 改写了什么 | `OutputReport.rewritten` / `hidden` / `remediated` | 🟡 只有 DEBUG 日志 |

落地形态（**只做一处入口，不铺开**）：回复气泡长按菜单里加一行"这条回复是怎么来的"，展开显示：

```
技能：代码审查（置信度 HIGH，margin 0.21）
改写：no_fluff 隐藏 1 段套话
格式：满足（3 项标记）
声明：模型未声明（未采信）        ← usedDeclared
推断：used=skill_code            ← usedInferred（框架推断）
```

**`usedDeclared` 与 `usedInferred` 必须分两行展示，不合并（V4）**：

| 情况 | 声明行 | 推断行 |
|---|---|---|
| 模型写了 `[[!USED:x]]` | `声明：x（未采信）` | `推断：used=y` |
| 模型没写 | `声明：无` | `推断：used=y` / `推断：未知` |
| 推断不可用（未启用模块） | 同上 | `推断：未记录` |

绝不允许把 `usedDeclared` 直接当成结论展示——`[[!USED]]` 实测 0/6，它只能作为“模型自己怎么说”的旁证。

拿不到的数据**必须显示"未记录"**，不能编。这是这条链路唯一的可靠性底线。

### 5.1 管家（butler）在 B 侧能用什么

管家在 A 侧负责“选哪个技能”；在 B 侧只剩**判断“模型到底用了什么”**这一件事。逐项定论：

| 能力 | 做不做 | 理由 | 何时 |
|---|---|---|---|
| `UsageInference` 补 `similarity` 信号 | **做** | 推断更准，且只用已有纯函数，不违反分层 | 现在（B0/B6），需改 `usedSource` 取值（§4.3） |
| `OutputJudge.vague` 用 `not_when` 增强 | **做** | `not_when` 的第二用途：卡片写了“不该用时”，回答若踩上就该提示 | B7（等有负反馈消费方） |
| `OutputJudge.repeat` 用相似度增强 | **可做可不做** | 比 15 字窗口更准，但可能误判（正常引用用户原话） | B7，且先看实测误判率 |
| `FormatNotMet` 时重选模块名 | **不做** | 显示名会与 A 侧 `route:turn` 的结论不一致，用户看到两套说法 | — |
| 折叠区生成摘要 | **不做** | 规则派生已够（`§4.4`），模型生成引入成本与不确定性 | — |
| 管家改写正文 | **不做** | 管家无生成能力；`Butler.judge` 是死方法，不复活 | — |
| 管家重选模块 | **不做** | B 侧不改路由结论（A/B 分工，且 `route:turn` 已定稿） | — |

**边界一句话**：管家在 B 侧是**取证工具**，不是决策者。它能回答“模型用了什么”，不能回答“应该用什么”。

---

## 6. 与既有硬约束的关系

| 约束 | B 侧如何遵守 |
|---|---|
| 4 有 tool_calls 的轮次禁止 B 改写 | `toolTurn` 判定必须在 ①；**并修掉它今天"只认生图"的假设**（已定为 B3，见 §11 已定 1） |
| 2 `reasoning_content` 不回传 | 思考内容只进 `ReplyBlock`，永不进 `OutputReport` 的上行字段 |
| 8 用户输入 `[[` 转义 | 落库保持原文；`OutputReport` 里的任何文本在注入下一轮前都要转义（尤其 `FormatNotMet` 带模块名） |
| 16 不允许静默失败 | 每个分支都要有 `output:*` 日志；补救失败必须有 Notice |
| 5 工具只来自 manifest | B 侧不发起工具调用；⑤ 的补救请求**不带 tools** |
| 11 一份快照一轮 | `OutputReport` 绑 `turnId`，一轮一份，不跨轮复用 |

---

## 7. 日志

现有（保留）：

```
remediate:start / remedy:before / remediate:done / remediate:cost / remediate:applied / remedy:after
```

问题：以上全部在 `BuildConfig.DEBUG` 内，**线上无观测**。

新增（线上也打，走 UsageLog）：

```
output:rewrite id=<id> module=<id> len_before=<n> len_after=<n>
output:hide id=<id> segments=<n>
output:expand id=<id> names=[...]
output:format id=<id> module=<id> missing=[...] any_used=<0|1>
output:tool_error id=<id> name=<name> raw_len=<n>
output:remediate id=<id> status=<ok|replaced|still_missing|error> calls=<0|1>
output:notice id=<id> kind=<...>
output:fallback id=<id> reason=<hided_all_no_blocks>
output:used id=<id> inferred=<id|unknown> declared=[...] source=<inference|route|none>
```

`remediate:*` 与 `output:remediate` 的重复关系：前者保留为 DEBUG 细粒度，后者是线上单行汇总。

---

## 8. 降级与失败

| 情况 | 行为 | 用户可见 |
|---|---|---|
| B 钩子抛异常 | fail-open 当 pass（与 A 一致），记 `hook` trace | 无 |
| 指令删光全文 | 先看 §2.1 的分层结果：有过程块或纯协议消息 → **允许空正文**；都没有 → 回到改写前的原文，记 `output:fallback` | 有过程块时显示折叠行；回落时给 `OutputFallback`（最低优先级） |
| 格式不达标且补救失败 | 保留原文，记 `still_missing` | `FormatNotMet` 或 `RemediationFailed` |
| 补救调用超时 | 同失败；补救请求不重试 | `RemediationFailed(timeout)` |
| 工具轮次 | 跳过 ②④⑤；**③⑥⑦ 照做**（否则 `[[!USED]]` 会漏到屏幕上） | 无 |
| 会话处于降级模式（A 侧置 `degraded=true`） | 正常输出；附一条 `OutputDegraded` | 气泡下方一行小字（具体文案见 §4.2） |
| `Notice` 组装失败 | 不允许：Notice 是纯值对象，构造即成功 | — |

**原则**：B 侧任何失败都不许让正文变空或变短。

**术语边界（W5）**：本节的「回落原文」属于理论里的**可降级**（原文必在内存）；「不可降级」只对应流式中断、或原文未保存两种情形，定义见 `B-DESIGN.md` §7，不在这里重复展开。

---

## 9. 与 UI 的契约

| 数据 | 形态 | 备注 |
|---|---|---|
| 正文 | `String` | 改写 + 指令处理后的最终文本 |
| 提示 | `Notice?` | 一条，渲染成气泡下方小字 |
| 注解 | `OutputReport` | 不进主 UI，长按菜单展开 |
| 思考/工具 | `ReplyBlock` 时间线 | 与 `OutputReport` 分离，避免渲染态污染报告 |

**落库只存正文**；`Notice` 与 `OutputReport` 不落库（重启后长按菜单显示"未记录"）。理由：落库结构一改就要迁移，而这两个都是可再生的诊断信息。

**例外：空正文必须落标记（已决定）**

`MessageEntity` 增一列 `content_kind`（`text` / `protocol_only`），默认 `text`，迁移 25 → 26（一条 `ALTER TABLE … DEFAULT 'text'`）。

| 值 | 含义 | 渲染 |
|---|---|---|
| `text` | 正常正文（含改写后） | 气泡主体 |
| `protocol_only` | 正文被指令消费完且无可见内容 | 不渲染正文区；若无过程块可渲染则显示一行“本条为协议消息”占位 |

**为什么要打标记**：零迁移省的是今天一条 `ALTER`，赔的是未来某次序列化变更后的静默空白——空白气泡用户看得见，而“过程块解析失败”在日志里看不见，两者叠起来就是“用户看到空白，日志查不到原因”。标记把“看不见”变成“看得见”：渲染时若 `protocol_only` 却无过程块且无 report，打 `output:render_blank` 并显示占位行。

渲染与标记必须对得上（见 B24）。

---

## 10. CI 断言

| # | 断言 | 位置 |
|---|---|---|
| B1 | 工具轮次（`toolTurn=true`）不调用 B 钩子，且正文不变 | 框架/VM 逻辑（可纯逻辑测） |
| B2 | 正文被指令删光时：有过程块 / 纯协议消息 → 正文为空且保留折叠行；都没有 → 回落原文（不得出现空白气泡） | 框架 |
| B3 | `EXPAND` 超过 2 个 → 只保留前 2，其余记 `ignored` | 框架 |
| B4 | `USED` 里出现白名单外的 id → 丢弃并记 trace | 框架 |
| B5 | 格式缺失 → `FormatCheckResult.missing` 正确；`anyUsed=false` 时 `noFormatAtAll=true` | 框架 |
| B6 | 补救返回 `replaced` → 正文变长/变短都允许，但不得为空；`still_missing` → 正文不变 | 框架 |
| B7 | `OutputReport` 字段完整性：`rewritten=true` 时必有 `rewriteModule` | 框架 |
| B8 | 输出侧 Notice 优先级：多条件同时成立时只留一条，按 `OutputDegraded > RemediationFailed > FormatNotMet > OutputFallback`；输入侧 `AttachmentsSkipped` 不影响这一条 | 框架 |
| B9 | `OutputReport` 里不含 `reasoning_content` 的任何片段 | 框架 |
| B10 | 任何 `OutputReport` 文本字段在进入下一轮前被转义（`[[` → `[\[`） | 框架 |
| B11 | 折叠不截断：过程块原文长度 = 收到长度 | 框架 |
| B12 | 空正文三条准入：有过程块 / 纯协议消息 / 否则回落原文；三者互斥且有优先级 | 框架 |
| B13 | 空正文的 assistant 消息不进入下一轮 history | 框架 |
| B14 | 指令处理不经过 B 钩子（模块看不到 `USED` / `HIDE` 的 meta） | 框架 |
| B15 | B 钩子改写只作用于 `Text` 块，`Thinking` / `ToolUse` 原文不变 | 框架 |
| B16 | 两个并发工具调用（不同 index）不会互相拼接，且各自 args 完整 | 框架 |
| B16b | 非法工具 JSON：管线不中断；回传内容含 `INVALID_JSON` 与原始字符串；支持 `is_error` 的通道带 `is_error=true` | 框架 |
| B17 | 空 `args` 归一为 `{}`；**非法 args 不归零、不丢弃**（走 B16b 回传路径）；模型名缺失的调用被丢弃 | 框架 |
| B18 | `thinking_delta` 不进正文；`reasoning` 永不出现在上行请求里 | 框架 |
| B19 | `SignatureDelta` 原文保留，且不污染任何文本块 | 框架 |
| B20 | 改写后展示文本必须整体替换（不得与已流式渲染的内容拼接） | VM 逻辑（可纯逻辑测） |
| B21 | `HIDE` 作用于过程块 → 记 `ignored`，过程块原文不变（与 B11 分开测） | 框架 |
| B22 | 回落原文时记 `output:fallback`，且 Notice 按 `OutputDegraded > RemediationFailed > FormatNotMet > OutputFallback` 取一条 | 框架 |
| B23 | 长按菜单展示两行：`声明`（标未采信）与 `推断`，不得合并成一行 | VM 逻辑 |
| B26 | `usedInferred` 带 `usedSource`：inference 优先，回退 route.selected，都无则 `none` + “未记录” | 框架 |
| B27 | 输入侧与输出侧各最多一条 Notice，互不挤占；两侧同时成立时两条都要能显示 | 框架 |

**两侧同时成立时 UI 怎么排（撞车点 #8）**：两侧挂在**不同消息容器**上（输入侧在用户气泡下、输出侧在助手气泡下，§4.2），"同时"指跨两条消息，不需要在一个列表里排序——各自一行。唯一需要排序的是"同一条助手消息内多个输出侧 Notice"，已被 B8 优先级规则消成一条。所以不存在两条 Notice 挤在同容器里的情况。
| B28 | `HookSession.degraded=true` 时输出 `OutputDegraded`；B 侧不修改该位（只读断言） | 框架 |
| B29 | `usedSource` 四值优先级：similarity > inference > route > none；`usedScore` 有值时必为 `similarity` | 框架 |
| B30 | `similarity` 档未启用模块或 embedder 不可用时被跳过，不抛异常、不阻塞报告 | 框架 |
| B24 | `content_kind=protocol_only` 必有过程块或 report；渲染空白时必须打 `output:render_blank`，不得静默 | VM + 框架 |
| B25 | 迁移 25→26：旧消息全部为 `text`；新增列默认值生效 | Room（Robolectric） |

---

## 11. 已在施工单定下的事项（不再是待定）

1. **`toolTurn` 判据**：已定为「由 `ChatEngine` 回报本轮是否发生过 tool_calls」（施工单 B3）。不再讨论“要不要改”，只讨论实现细节。
2. **空正文落库形态**：已定为打 `content_kind` 标记（迁移 25 → 26，B5）。
3. **非法工具 JSON**：已定为回传 `INVALID_JSON` + `is_error`（B0，规则见 §2.2 第 7 条）。

## 11.1 仍待定

1. **补救是否值得花一次调用**：实测频率未知（线上没日志）。建议先上线 `output:format` 观测两周，再决定 `MAX_ATTEMPTS` 保持 1 还是降为 0（只提示不补救）。
2. **`judge` 的负反馈要不要接**：`vague` / `repeat` 目前只写日志。接上意味着要 `onJudge` 回调 → 记忆惩罚，但误判会误伤记忆强度。建议先统计误判率。
3. **"这条回复是怎么来的"入口放哪**：长按菜单 vs 气泡角标。前者不打扰，后者更易发现。
4. **`OutputReport` 是否落库**：当前决定不落。若用户反馈"重启后看不到解释"，再考虑存 JSON 到消息表（需要迁移）。
5. **`USED` 声明彻底删除还是保留记录**：现在保留 meta 但忽略。建议保留——它是免费的诊断信号，只是不能用于判断。
6. **改写引起的正文跳变**：见 §2.2 第 5 条（不再重复描述）。

---

## 12. 实施顺序

**单一出处是 `B-PLAN.md` §2 与 §3**（阶段内容、改动文件、验收、风险都在那里）。本节只留一张对账表，避免两处各写一套：

| 阶段 | 内容 | 行为变化 |
|---|---|---|
| B0 | `OutputReport` + 管线收口 + 非法工具 JSON 回传 | **有**（仅工具失败路径） |
| B1 | 线上日志 `output:*` | **无用户可见变化；新增线上日志（属可观测行为变更）** |
| B2 | `Notice` 接线 | 有 |
| B3 | `toolTurn` 改由 `ChatEngine` 回报 | 有（修漏洞） |
| B4 | 内容/过程分层 + 折叠行 | 有（展示） |
| B5 | `content_kind` + 迁移 25→26 | 有（落库） |
| B6 | 长按菜单“这条回复是怎么来的” | 有（新入口） |
| B7 | 补救策略 / `judge` 负反馈（数据驱动） | 可能无 |

---

## 13. 与 A 侧的不对称（写在这里，避免以后误解）

| | A 侧 | B 侧 |
|---|---|---|
| 设计文档 | `docs/ROUTING.md`（含状态机、卡片、阈值） | 本文 |
| 主要成本 | 一次性索引（模型调用） | 补救调用（每次最多 1 次） |
| 失败容忍 | 低置信 = 不注入 | 任何失败 = 保留原文 |
| 可解释性 | 已有日志，缺 UI | 有零碎材料，缺汇总 |
| 成熟度 | 高（打标待落地） | 中低（按能力面加权：机械 8/10、语义闭环 3/10、可解释性 2/10、可观测 2/10） |

---

## 14. 死内容确定性净化（DeadContentPruner · 校准版）

> 本节是 `OUTPUT-PATCH`（借鉴 CREMATOR「确定性减法 + 可逆账本」）的**校准版**：
> 原稿伪代码基于一个不存在的工具生态（`ToolUse.output/isError/args`、`HookRunner.outputTurn`、
> 「把规则器放 framework」），与本仓真实数据模型对不上。这里按真实结构重写，**只做设计、不写码**。
> 定位更正：原稿说给「§2.3（内容净化）」——本仓「内容与过程分层 / 折叠」实为 **§2.1**。

### 14.1 原稿假设 vs 本仓事实（已逐条核实）

| 原稿假设 | 本仓事实 | 校准 |
|---|---|---|
| 规则器放 `framework/hook/`（纯 JVM） | `ReplyBlock` 在 **app** `com.simplechat.app.net`，framework 看不到 | 规则器放 **app 层**（`net` 包），纯函数、零 Room/UI |
| `ToolUse.isError` / `output` / `args` | `ToolUse(id,name,kind,action,queries,url,pattern)`，**没有** isError/output/args | 「失败」读 `SearchResult.failed` / `FetchResult.failed`（结果块），不是调用块 |
| 标记 `kind="trash"` | `ToolUse.kind` 是工具类别（搜索/图搜/读链接） | **不复用 kind**。trash = 已有「过程折叠」（§2.1），块留在 timeline、只改渲染 |
| `HookRunner.outputTurn(rawBlocks)` | 不存在；真入口 `HookRunner.output(session, rawText:String, …)` 是**文本**、在 framework | 净化是 **app 侧对 timeline 块的判定**，不塞进 framework 的文本钩子 |
| 记忆打标时「排除 timeline 里 trash」 | `TagMemoryService` 吃的是**纯文本 content**，不走 timeline | 记忆天然免疫时间线噪声；净化只做「防将来把 timeline 喂给模型」的护栏 |
| `isBoilerplate`（`startsWith("好的")` / `len<5` → 丢） | 撞 §5「事实不可改」、§8「正文不可变短」、§2.1「折叠≠删除」 | **删掉**这套粗规则；正文套话交给已有 HIDE（记账），不自动删正文 |

### 14.2 它其实是已有设计的显式化

§2.1 已把「过程折叠（B11 原文不截断）+ HIDE 记账」定好，§4.4 已定「折叠行文本由规则派生、不调模型」。
CREMATOR 的「确定性减法 + 可逆」落下来就是：**决定哪些过程块自动折叠 + 记账，不删除、不调模型**。
不是新增机制，是给 §2.1/§4.4 补一个「判定器」。

### 14.3 真实内核（app 层纯函数）

`com.simplechat.app.net.DeadContentPruner`（纯函数，不碰 Room/UI，只处理 `List<ReplyBlock>`）：

- **判定（只标、不删、不截断）**：`SearchResult.failed && results.isEmpty()`、`FetchResult.failed`、
  以及「超长但无成功产物」的块 → 归入「自动折叠」集合。
- **不碰**：`Text`（正文套话走 §2.1 HIDE，不在这里判）、`Thinking`（已有 auto-collapse）。
- **不新增持久化字段**：折叠是**渲染态**，判定可重算；「可逆账本」= timeline JSON 本就全量存块（B11 不截断），点开即见原文。所以**不动 `ReplyBlock` 的序列化结构**（避免迁移）。
- **产出** `PruneReport(prunedCount: Int, reasons: List<String>, autoCollapseIndexes: Set<Int>)`；
  前两项喂给 `OutputReport`（framework 实体加 `prunedCount`/`prunedReasons` 两个**加性**默认字段），
  `autoCollapseIndexes` 交给 UI 的折叠渲染（§2.1/§4.4）。
- **保底**：若判定导致把全部 `Text` 都折叠掉 → 不折叠正文，走 §8 `output:fallback`（正文不可变空）。

```kotlin
// app 层：com.simplechat.app.net.DeadContentPruner（纯函数，真类型）
object DeadContentPruner {
    fun prune(blocks: List<ReplyBlock>): PruneReport {
        val reasons = mutableListOf<String>()
        val collapse = mutableSetOf<Int>()
        blocks.forEachIndexed { i, b -> when (b) {
            is ReplyBlock.SearchResult -> if (b.failed && b.results.isEmpty()) {
                collapse += i; reasons += "折叠 1 段失败搜索（" + b.kind + "）"
            }
            is ReplyBlock.FetchResult -> if (b.failed) {
                collapse += i; reasons += "折叠 1 段失败读页（" + b.url + "）"
            }
            else -> Unit
        }}
        return PruneReport(collapse.size, reasons, collapse)
    }
}
```

### 14.4 记忆联动（护栏，不是新数据路径）

`TagMemoryService` 现在吃 content、不吃 timeline，**当前无需改**。
护栏（B34）：将来任何「把 timeline/正文喂给打标或摘要」的新代码路径，输入必须
`filter { 不在 autoCollapseIndexes 且非 pruned }`——防接了时间线又忘了过滤。

### 14.5 CI 断言（B31–B34，落在 **app 层测试**，不进 framework build.sh）

| 断言 | 内容 | 落点 |
|---|---|---|
| B31 | 失败 `SearchResult`/`FetchResult`（failed 且 results 空）被判入 `autoCollapseIndexes`，且 timeline 原文保留（可逆） | app |
| B32 | 判定器**不截断**任何块（块原文长度 = 收到长度，与 B11 一致） | app |
| B33 | 判定后正文不会变空：Text 全被误判时回落 §8 `output:fallback`，不产生空白气泡 | app |
| B34 | 记忆/摘要的 prompt 输入不含被判 pruned 的内容 | app |

### 14.6 真机验收（按本 App 现实调过）

1. 让模型跑一次**失败的网页搜索/读页**（如无效 URL → `FetchResult.failed`）。
2. 模型输出最终结论。
3. 用户视角：正文只见结论；下方折叠行 `[已折叠 1 段失败读页]`（默认折叠态）。
4. 点开 → 原始块全量在（B11，不截断）。
5. 记忆打标只用最终结论，**不**把失败块内容记进标签（B34）。

> 与原稿的唯一实质区别：本 App 里的「垃圾」主要是**失败的搜/读块**，不是 CREMATOR 那个世界的
> 「500 行报错堆栈」（本仓没有这种块）；正文套话仍归 HIDE，不新增自动删正文的粗规则。

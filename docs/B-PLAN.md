# B 侧施工单

状态：实施计划，未动代码。
依据：`docs/OUTPUT.md`（B 侧设计，含 B1–B25 断言）。

## 本文被谁引用

| 引用方 | 位置 | 用途 |
|---|---|---|
| `B-DESIGN.md` | §12 | 指到施工单 |
| `OUTPUT.md` | §12 | 落地顺序与断言基线 |
| `MEMORY-PLAN.md` | §2 迁移 | `content_kind` 与 `message_tags` 的编号对调 |
适用范围：`framework/hook` 输出链路、`framework/directive`、`framework/entity`、`ChatViewModel` 的展示与落库段。

---

## 0. 目的与不变量

按 B0 → B7 顺序推进，每阶段一次提交、CI 绿再进下一步。

四条不变量（任何一步都不许破）：

1. **正文不会变空**：允许空正文的唯一条件是 `protocol_only`，且必须有过程块或 report。
   - **边界情况（X5）**：**流式中断/出错不算违反本不变量**。此时正文 = 已收到的部分（允许为空），消息状态为 `ERROR`/`STOPPED`，**必须显式告知（`Notice` 或错误条，告知形式见 `B-DESIGN.md` §7）**；**不得**因此写成 `protocol_only`（那是「指令消费完」的意思，不是「流断了」）。
   - 也就是说：`protocol_only` 只描述一种原因，不能当垃圾桶。
2. **过程块只折叠不删除**：原文长度 = 收到长度。
3. **B 不碰增量**：改写只在流结束后对组装结果做一次。
4. **工具轮次不改写**：跳过 ②④⑤，但仍做 ③⑥⑦（剥标记、生成报告、落库）。

---

## 1. 先看清可复用的既有机制（别重复造）

| 已有 | 位置 | 本计划怎么用 |
|---|---|---|
| `MessageEntity.originalContent` | `db/Entities.kt:157` | **改写前的原文**。现在只给补救用；B 钩子发生 `Rewrite` 时也写它，复用现成折叠 UI（`MessageList.kt:1107` 的"查看原回答"）。**注意：这是消息级折叠**（整条原回答），与 B4 的**块级折叠**（单个 Thinking / ToolUse）是两套 UI，不要混用 |
| `MessageEntity.receipt` | `db/Entities.kt:166` | 调试回执，已排除出上下文（`ChatViewModel.kt:1062`）。**不复用**给协议消息——语义不同，见 §4 |
| `ReplyBlock`（Text/Thinking/ToolUse/SearchResult/FetchResult） | `net/ReplyBlock.kt` | 过程块分层的载体；文件处理用 `ToolUse.kind` 扩展，不新增块类型 |
| `StreamEvent`（11 种） | `net/StreamEvent.kt` | 增量契约已有事件；B 侧不改它 |
| `FormatCheckResult` | `hook/FormatCheck.kt:13` | ④ 的输入，已有 `missing` / `anyUsed` / `noFormatAtAll` |
| `FormatRemediation` | `hook/FormatRemediation.kt` | ⑤ 的唯一实现，`MAX_ATTEMPTS = 1` 不变 |
| `OutputJudge` | `hook/OutputJudge.kt` | 诊断层，只进 report，不改正文 |
| `UsageInference` | `hook/UsageInference.kt` | `usedInferred` 来源 |
| `DirectiveEngine`（`HIDE` / `USED` / `EXPAND`） | `directive/Directive.kt` | ③ 的唯一实现 |
| `Notice` | `entity/Notice.kt` | 目前零引用，B2 开始接线 |

**结论**：B 侧不需要新框架层，只需要**把已有零件串成一条管线 + 加观测 + 加落库标记**。

---

## 2. 阶段总览

| 阶段 | 内容 | 行为变化 | 依赖 |
|---|---|---|---|
| B0 | `OutputReport` + 管线收口到 `HookRunner` + 非法工具 JSON 失败回传 | **有**（仅工具失败路径） | — |
| B1 | 线上日志 `output:*` | **无用户可见变化；新增线上日志（属可观测行为变更）** | B0 |
| B2 | `Notice` 接线（含 `OutputFallback`） | 有（气泡下方小字） | B0 |
| B3 | `toolTurn` 改由 `ChatEngine` 回报 | 有（修漏洞） | B0 |
| B4 | 内容/过程分层 + 折叠行（`ToolUse.kind`） | 有（展示） | B0 |
| B5 | `content_kind` 标记 + 迁移 25→26 | 有（落库/渲染） | B0 |
| B6 | 长按菜单"这条回复是怎么来的" | 有（新入口） | B0、A 侧 `route:turn` |
| B7 | 补救策略按数据调整 / `judge` 负反馈（可选） | 可能无 | B1 |

---

## 3. 各阶段细则

### B0 管线收口 + 非法工具 JSON 回传（本阶段唯一的行为变更）

**行为变更范围（必须只看这一段）**：工具轮里参数解析失败时，从「`ErrorMapper` 映射成一段错误字符串」改为「回传 `{"INVALID_JSON": raw}` + `isError=true`」。除此之外 B0 不改任何展示与落库分支。

**改动**

| 文件 | 动作 |
|---|---|
| `framework/hook/OutputReport.kt`（新增） | 值对象，字段见 `OUTPUT.md` §4.3 |
| `framework/hook/HookRunner.kt` | 新增 `outputTurn(...)`：内部依次做 ②③④⑤⑥，返回 `(HookBResult, OutputReport)` |
| `framework/hook/ModuleDispatcher.kt` | 把 `checkFormats` / `judgeOutput` 的返回值暴露出来（现在是 `onFormatCheck` 回调 + 日志） |
| `framework/hook/Session.kt` | `Message` 加 `isError: Boolean = false`（**只做状态位**）；`toJson()`（OpenAI 形状）**永不输出该字段**。Anthropic 的 `is_error` 由 `tool_result` 组装点输出——该组装点**当前不存在**（见下一行） |
| `framework/core/ChatEngine.kt` | 工具轮：解析失败的调用返回 `{"INVALID_JSON": raw}` + `isError=true`，不抛、不丢；记 `output:tool_error` |
| `framework/hook/UsageInference.kt` | 增加可选的 similarity 信号：构造参数 `similarity: ((String, String) -> Float)? = null`，为 null 时行为不变；产出 `usedSource` 四值（similarity / inference / route / none）与 `usedScore` |
| `ChatViewModel.kt` 的 Anthropic 组装（`buildAnthropicRequestNow`） | **待接入点，当前不存在**：本项目不执行也不存客户端 `tool_use`，因此没有 `tool_result` 组装点。接入时在此处按 `Message.isError` 输出 `is_error: true` |
| `ChatViewModel.kt`（B 段，约 3186–3213） | 改为调 `hookRunner.outputTurn(...)`，拿报告；补救调用暂留 VM |

**注意**：B0 只搬结构，不改展示分支。`FormatRemediation` 仍在 VM 里调（⑤ 的搬迁放 B7 之外单独评估）。但 **非法工具 JSON 的失败回传属于 B0**：它不需要新架构，只是现在出错会被 `ErrorMapper` 映射成一段错误字符串，模型分不清是「参数解析失败」还是「工具自己拒绝」。

**验收**：既有框架断言 **1037 条中除 B17 外不得减少或修改**；B17 的修改理由见 §5；新增断言（B16b 等）单列计数，总数 = 1037 + 新增。若其它旧断言因行为变更而失败，先确认它是不是在断言错误行为（例如旧断言期望“出错被映射成错误字符串”），改断言必须在提交信息里写明理由，不得静默调整。

**风险**：`HookRunner` 与 `ModuleDispatcher` 的构造参数会变（`onFormatCheck` 的去留）。改签名要同步 `App.kt:276` 的装配。

**回滚**：单提交，`git revert` 即可。

---

### B1 线上日志

**改动**

| 文件 | 动作 |
|---|---|
| `framework/hook/OutputReport.kt` | 提供 `summaryLine()`（一行 `output:*` 便于打点） |
| `android/.../log/UsageLog.kt` | 已有 `AppendLog` 封装，直接复用 |
| `ChatViewModel.kt` | 把 `remediate:*` 的 DEBUG 日志替换为 `output:*`（DEBUG 细粒度保留） |

**日志清单**（`OUTPUT.md` §7）：`output:rewrite` / `hide` / `expand` / `format` / `remediate` / `notice` / `used` / `fallback` / `render_blank`。

**验收**：真机跑 5 轮，`Download/mychat/usage-*.log` 里能看到 `output:format`（格式缺失率从此可算）。

**风险**：日志量。老规则是"一次安装多次追加"，单行即可，不要打全文。

---

### B2 Notice 接线

**改动**

| 文件 | 动作 |
|---|---|
| `framework/entity/Notice.kt` | 新增 `FormatNotMet` / `RemediationFailed` / `OutputFallback` / `OutputDegraded` |
| `OutputReport` | 带 `notice: Notice?`（组装时按优先级取一条） |
| `android/.../res/values/strings.xml` | 四条文案（不出现内部术语） |
| `MessageList.kt` | 气泡下方一行小字；`Notice` 为 null 不占位 |

**优先级**：`OutputDegraded > RemediationFailed > FormatNotMet > OutputFallback`。

**验收**：B8、B22、B27；真机可见。Notice 按归属分侧（输入侧挂用户消息、输出侧挂助手消息，各最多一条），不做跨侧合并；输出侧按 `OUTPUT.md` §4.2 优先级取一条。

**风险**：文案位置挤压正文。建议沿用 `processText` 样式，字号 `labelSmall`。

---

### B3 `toolTurn` 改由 `ChatEngine` 回报

**改动**

| 文件 | 动作 |
|---|---|
| `framework/core/ChatEngine.kt` | `TurnResult` 增加 `toolRounds: Int`（或 `hadToolCalls: Boolean`） |
| `ChatViewModel.kt` | `toolTurn = turnResult.hadToolCalls`，删掉 `pendingImageTool \|\| generatedImageAttached \|\| imageToolFailed` 手工枚举 |

**为什么必须做**：现在的判据注释自己写着"依赖生图是当前唯一工具"。新增任何工具都会让 B 在工具轮次被触发，静默破坏硬约束 4，而且**不会报错**。

**验收**：B1；另加一条回归：构造"有工具调用但非生图"的假 `TurnResult`，断言 B 钩子未被调用。

---

### B4 内容/过程分层

**改动**

| 文件 | 动作 |
|---|---|
| `net/ReplyBlock.kt` | `ToolUse` 加 `kind: String = "tool"`（`tool` / `file_op` / `export`） |
| `net/anthropic/AnthropicStreamParser.kt` | 解析时填 `kind` |
| `ui/chat/MessageList.kt` | 过程块统一渲染为折叠行（`Thinking` 已是；`ToolUse` / `SearchResult` / `FetchResult` 补齐） |
| `ui/chat/MessageList.kt` | 折叠行文本按 `OUTPUT.md` §4.4 派生（≤40 字） |

**不做**：不改 `Text` 块的渲染，不动排序。

**验收**：B11、B15；真机看一次生图轮次与一次搜索轮次。

**风险**：`ToolUse` 是 `@Serializable`，加带默认值的字段向后兼容（旧 JSON 缺字段 → 默认 `tool`）。**不要**改字段顺序或删字段。

---

### B5 `content_kind` + 迁移 25→26

**迁移编号归属（跨文档约定）**：

| 事项 | 版本号 |
|---|---|
| 本单 `messages.content_kind` | **25 → 26**（B0–B5 排在记忆 P0-1 之前） |
| 记忆单 `message_tags`（`MEMORY-PLAN.md` §2） | **26 → 27** |

若记忆单 P0-1 意外先落地：本单改为 **26 → 27**，且需在同一次提交里把 `MEMORY-PLAN.md` 改成 25 → 26 并登记"编号对调"。
不允许两边都写 25 → 26，也不允许留空号。不变式见 `MEMORY-PLAN.md` §1。

**改动**

| 文件 | 动作 |
|---|---|
| `db/Entities.kt` | `MessageEntity` 加 `contentKind: String = "text"` |
| `db/AppDatabase.kt` | `version = 26`；新增 `MIGRATION_25_26`：`ALTER TABLE messages ADD COLUMN contentKind TEXT NOT NULL DEFAULT 'text'` |
| `db/ChatDao.kt` / `db/Mappers.kt` | 读写透传 |
| `ChatViewModel.kt` | 落库时按 `OutputReport` 判定 `protocol_only` |
| `MessageList.kt` | `protocol_only` 不渲染正文区；无过程块时显示占位行 + `output:render_blank` |

**与 `receipt` 的关系**：不复用。`receipt` = 调试命令回执（`debug:memory` 等）；`content_kind` = 正文为空的原因。两者**都要**排除出上下文（`ChatViewModel.kt:1062` 那处 `!it.receipt` 改为 `!it.receipt && it.contentKind != "protocol_only"`）。

**验收**：B24、B25；Room 迁移测试（Robolectric，现有 `MIGRATION_24_25` 的测试写法可照抄）。

**风险**：迁移写错会被 Room 的 schema 校验直接拦下（好事）。旧消息全部 `text`，不会出现空白气泡。

---

### B6 长按菜单"这条回复是怎么来的"

**改动**

| 文件 | 动作 |
|---|---|
| `MessageList.kt` | 消息长按菜单加一项；面板读 `OutputReport` |
| `OutputReport` | 需要能重建：**不落库**则只能在当前会话内存里；跨会话显示"未记录" |
| `ChatViewModel.kt` | 维护 `turnId → OutputReport` 的最近 N 条内存表（N=20） |

**验收**：B23、B26、B29、B30；四行信息齐全，缺数据显示"未记录"；`推断`行须带 `usedSource`（similarity / inference / route / none）与 `usedScore`，不得只显示一个技能名。

**风险**：依赖 A 侧 `route:turn`。A 侧未落地时，前两行显示"未记录"，不影响功能。

---

### B7 补救策略与 judge 负反馈（数据驱动，可选）

- 看 `output:format` 两周数据：缺失率 <5% → `MAX_ATTEMPTS` 降为 0（只提示不补救）；≥15% → 保持 1。
- `judge` 的 `vague` / `repeat` 接 `MemoryStore.penalize` 属**行为变更**，必须单开一阶段，且先统计误判率。

**B7 里的管家增强（按 `OUTPUT.md` §5.1 的定论）**：

| 项 | 做法 | 前置 |
|---|---|---|
| `vague` + `not_when` | 卡片 `not_when` 的短句转成词表补充，命中则记 `judge:vague src=not_when` | 卡片已落地（P3/P5）且有消费方 |
| `repeat` + 相似度 | 用 `Butler.similarity(用户输入, 回答)` 替代 15 字窗口；**先只打标** | 先跑两周 `output:judge` 看误判率 |
| 重选模块 / 重写正文 / 折叠摘要 | 不做，理由见 `OUTPUT.md` §5.1 | — |

---

## 4. 数据迁移细则（25 → 26）

```sql
ALTER TABLE messages ADD COLUMN contentKind TEXT NOT NULL DEFAULT 'text'
```

- 只有一列，非空带默认值，SQLite 允许在 `ALTER TABLE` 上加。
- 不建索引：渲染按消息 id 取，不按 `contentKind` 查询。
- 迁移测试：插入一条旧结构消息 → 迁移后 `contentKind == "text"`。

---

## 5. 测试映射（B1–B25）

编号约定：**`B16b` 是 B16 的补充条目，不是独立编号**（插在 B16 与 B17 之间），其余断言均为纯数字编号。

| 断言 | 落在哪 | 阶段 |
|---|---|---|
| B1（工具轮不调 B） | VM 逻辑 | B3 |
| B2（空正文准入） | 框架 | B0/B5 |
| B3–B6（指令、格式、补救） | 框架 | B0 |
| B7、B9（report 完整性） | 框架 | B0 |
| B8、B22（Notice 优先级） | 框架 | B2 |
| B10（转义） | 框架 | B2 |
| B11、B15、B21（折叠/改写边界） | 框架 | B4 |
| B12、B24（空正文与标记一致） | VM + 框架 | B5 |
| B13（空正文不进 history） | VM 逻辑 | B5 |
| B14（指令不经 B） | 框架 | B0 |
| B16–B19（增量契约） | 框架 | 已有实现，补断言 |
| B16b（新增）、B17（**修改**：原有“空 args → {}”保留，新增“非法 args 不归零”） | 框架 | B0 |
| B20（改写整体替换） | VM 逻辑 | B0 |
| B23（两行分列） | VM 逻辑 | B6 |
| B26、B29、B30（usedSource 四值 / similarity 降级） | 框架 | B0、B6 |
| B27（Notice 分侧） | 框架 | B2 |
| B28（降级位只读） | 框架 | B2 |
| B25（迁移） | Room | B5 |

---

## 6. 依赖与顺序

```
B0 ─┬─ B1（日志）
    ├─ B2（Notice）
    ├─ B3（toolTurn）
    ├─ B4（分层）──┐
    └─ B5（标记）──┴─ B6（解释入口，还需 A 侧 route:turn）─ B7（数据驱动）
```

B3 建议在 B4 之前：`toolTurn` 判据是安全阀，先修漏洞再看展示。

---

## 7. 不做

- 不给 `HookBResult` 加返回类型（会波及 19 个模块与既有断言）
- 不把过程块提升为独立消息（波及排序/分支/重发/压缩覆盖）
- 不在流式期间改写（B 后置，这是架构事实）
- 不判断回答正确性（无 ground truth）
- 不把 `usedDeclared` 当结论（实测 0/6）

---

## 8. 完成定义（DoD）

一个阶段算完成，需同时满足：

1. CI 绿，框架断言数只增不减（当前 1037 + 本单新增）
2. `docs/OUTPUT.md` 中对应断言有测试落点（§5 映射表无空行）
3. 真机日志里能查到本阶段新增的 `output:*` 行
4. 若涉及行为变化，`docs/OUTPUT.md` 的 §8 降级表与 §9 契约同步更新

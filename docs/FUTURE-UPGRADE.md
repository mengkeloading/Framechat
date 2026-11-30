# FUTURE-UPGRADE · 面向 Agent 的 A/B 侧演进蓝图（预留）

> **纯预留 / 纸面规划，不写码。** 目标：让 v1.x 稳定主干之外的升级**有处可挂**，且绝不破坏
> 「依赖由外向内」的 Clean Architecture 铁律（`ARCHITECTURE.md` §2）。
>
> **校准说明（已核对真实代码）**：文中引用的端口/类均为**现存真实符号**（标 ✓）；标 `[预留]` 的
> 是**尚未实现**的新接口，默认空实现、不激活。与早期草案的几处偏差已在此订正：
> - `Butler.route(query, modules: List<ModuleMeta>)`（✓ `Butler.kt`），不是 `List<Module>`；
> - A 侧组装入口是 `HookRunner.withBlocks`（✓ `HookRunner.kt:102`）；B 侧是 `HookRunner.output`（**不是** `outputTurn`）；
> - 记忆压缩是 `Compressor`（✓ `framework/memory/compress/`，L0–L4 `LevelPolicy`），**无** `CompressionMode` 枚举；
> - `PruneMode` 挂在 `HookSession`（✓ 现载体），无 `TurnParams`。

**核心原则**：小模型跑本地、数据不出端（脱敏 + 路由 + 相似度）；大模型走云端、只做高质量生成。
本地管家在 **A 侧（输入侧）拼 `ChatRequest` 之前**动手，云端只见到脱敏后的干净上下文。

---

## 1. 双脑架构：本地管家 + 云端大脑（Local-Orchestrator）

- **现状**：`SemanticButler`（✓ `framework/butler/SemanticButler.kt`，bge-small 嵌入）已经在手机上做
  **本地路由 + 相似度**——这就是本地小模型的雏形。
- **预想**：升级为更强的本地分类器/小模型（Qwen-1.5B 级），零延迟、零成本做意图 + 相似度；云端专心生成。
- **新增预留接口 `[预留]`**（`framework/butler/Butler.kt`，默认空实现，不破坏现有三个 Butler）：

```kotlin
data class SanitizeResult(val cleanedText: String, val mapping: Map<String, String>)
// 默认实现：cleanedText = text、mapping 空（不做任何脱敏）
fun sanitize(text: String): SanitizeResult
```

- **脱敏管线（P7 落地时）**：
  1. 用户 raw text → `Butler.sanitize()` 扫敏感词（API Key / 身份证 / 公司名…）→ 换成 `[MASKED:TOKEN_i]`，
     生成**倒排映射表**（token → 真值）；
  2. 拿脱敏后的文本去 `Butler.route(...)`、打标、经 `HookRunner.withBlocks`（✓）组上下文 → `LlmPort` 上云；
  3. 云端回复里若含 `[MASKED:TOKEN_i]`，展示/落库前**本地回填**真值（de-sanitize）。
- **降级兜底**：本地小模型不可用/崩溃 → 回退 `SemanticButler`（✓）+ 正则脱敏，L0 链路不断。
- **为什么现在不做**：端侧推理（ONNX/量化/MNN/llama.cpp）发热掉电、只适合高端机/特定设置；主干（B2/B3）优先。

## 2. 状态压缩：从"记忆摘要"到"任务契约（Goal Contract）"

- **现状**：`Compressor`（✓ L0–L4 逐层摘要，`LevelPolicy` 控制强度×粒度）随会话变长会丢执行细节。
- **预想**：用户从闲聊切到"开发复杂功能"时，把历史上下文提炼成一份高保真 **JSON 契约**
  （Goal / Constraints / Attempts / State），塞进 System Prompt 头部，历史消息打 `archived`（✓ 复用现有归档）不再占窗口。
- **预留落点 `[预留]`**：`Compressor` 增加一种**契约式压缩**（区别于 L0–L4 逐层，产出结构化契约）；
  触发 = 全局指令 `[[!GOAL:...]]` 或跨域意图（由 Butler 识别）。

## 3. 上下文隔离：Fork 与子智能体（Sub-Agent）

- **痛点**：繁重工具调用（几十页网页、全量文件扫描）在主会话做会污染主上下文、爆 token、卡顿。
- **预留落点 `[预留]`**：`ChatEngine` 跑长耗时 `ToolCall` 时开一个 **ForkSession**：
  独立请求（可不同 System Prompt）→ 只回一行精炼 `ToolResult`；主会话只收那一行。
  过程里的中间报错/试错，在 Fork 内部由 §5 的 `DeadContentPruner`（`OUTPUT.md` §14，预留）消化。

## 4. 输出控制：JSON IR 渲染协议

- **痛点**：模型格式幻觉（未闭合代码块、乱用标题）。
- **预留落点 `[预留]`**：让 `skill_code` 等技能声明输出 JSON Schema；B 侧（`HookRunner.output`，✓）
  不再只信纯文本，尝试解析 JSON：成功 → Compose 原生组件渲染（卡片/高亮代码区）；
  失败 → 回落 `FormatRemediation`（✓）重排，或原样渲染纯文本。

## 5. 终极折叠：全自动死内容清除（CREMATOR 完整版）

- **现状**：`OUTPUT.md` §14 已把 `DeadContentPruner`（app 层纯函数）校准成"判定失败/冗长块进折叠 + 记账"，
  **未落码**。
- **预留落点 `[预留]`**：补齐 §14 的 B31–B34 断言；在 App 侧拦截所有 failed 的
  `SearchResult`/`FetchResult`（✓ `ReplyBlock`，`failed` 位），向云端发新请求前在本地数组物理剔除被折叠块、
  只留摘要标记；`TagMemoryService`（✓ 吃 content 不吃 timeline）天然免疫。

## 6. 自动化校验与自修复循环

- **现状**：`OutputJudge`（✓ `framework/hook/OutputJudge.kt`）已能判 repeat/vague/boilerplate；
  `FormatCheck`/`FormatRemediation`（✓）已做格式补救。`Butler.judge` 三实现均返 null（死方法，勿复活，见 `Butler.kt`）。
- **预留落点 `[预留]`**：B 侧检测到连续格式失败/严重废话时，**后台静默重试一次**：把失败输出 + 校验结果
  打包成一个 `Notice`（✓ §4.2）塞回模型"你没满足格式 X，请修正"；只有重试也失败才向用户显 `RemediationFailed`。

---

## 附录 · 死内容净化的"三档开关"（用户可控）

> 记录 B 侧"死内容剔除 / 活内容提纯"的用户交互形态。**核心：不做智能判断，把控制权还给用户。**

- **UI**：输入框工具栏一个可循环切换的档位按钮：
  - `RAW`（原始）：不删改，全量展示（报错堆栈完整保留）；
  - `PRUNE`（净化）：剔除死内容（报错/废弃长文）进折叠区，正文保留分析过程与结论；
  - `COMPACT`（精简）：死内容 + 剥离开头废话套话，正文直奔主题。
- **数据**：`HookSession`（✓ 现载体）加 `enum class PruneMode { RAW, PRUNE, COMPACT }` + `val pruneMode`（默认 `RAW`），
  从 UI 透传到 B 侧管线。
- **执行**：`HookRunner.output`（✓，B 侧，**非** `outputTurn`）末尾按 `pruneMode` 决定是否调 `DeadContentPruner`（§14）。
- **记忆联动（关键不变量）**：无论 UI 选哪一档展示，**进数据库 + 进记忆打标/摘要的文本永远按 `PRUNE` 及以上净化**——
  用户可在 UI 选 `RAW` 看 500 行报错，但那 500 行**绝不**进 `TagMemoryService`（✓）打标库。
- **为何这么设计**：不用小模型判意图；`RAW` 可一键找回所有被删事实（可复原）；闲聊选 `RAW`、写码选 `COMPACT`。

---

**总纪律**：以上每项在现有结构里都有插槽（`Butler` 接口、`Compressor` 层级、`HookRunner.withBlocks/output`、
`ReplyBlock` 折叠、`Notice`），**切勿在 v1.x 提前引入**——等主干稳定后按需逐个激活，且每次只加 `[预留]` 接口 + 空实现，
不改变任何现有行为。

# 标签记忆系统：现状总结与技术问题

状态：现状审计（按代码为准，不是设计稿）。
范围：`framework/src/main/kotlin/mychat/framework/memory/`（1,979 行）+ `android/app/src/main/java/com/simplechat/app/memory/`（906 行）+ `db/`（tags / tag_summaries / tag_links）。
关联文档：`ROUTING.md`（技能卡片索引，另一套索引）、`OUTPUT.md`（B 侧）。

---

## 1. 它解决什么问题

模型没有跨会话记忆。本系统的目标不是"存聊天记录"，而是**把对话蒸馏成可检索、会淡忘的标签**：

```
对话消息 ──打标──▶ 标签（名字 + 强度 + 摘要层级） ──召回──▶ 注入块
                        ▲                              │
                        └──── 压缩 L0→L4 / 整理 ────────┘
```

三条设计取向（从代码可读出）：

1. **记忆是概率性的**：强度会衰减，低了自动归档，不追求精确。
2. **记忆要可解释**：每个标签能追到原文与摘要，注入块带"正在淡化"这类标记。
3. **记忆不许静默**：每个分支都有 `mem:*` / `tag:*` / `recall:*` 日志。

---

## 2. 数据模型

| 表 | 作用 | 关键字段 |
|---|---|---|
| `tags` | 标签主体 | `name`、`strength`、`readCount`、`lastDecayAt`、`depth`、`summary`、`currentLevel`、`mentions`、`msgCount`、`recentMessages`（JSON，最多 2 条）、`lastSeenAt` |
| `tag_summaries` | 分层摘要 L0–L4 | `tagId`（**无外键**）、`level`、`text`、`sourceRefs`（JSON） |
| `tag_links` | 共现 | 标签对 + 计数 |
| `messages.tagId` | 消息归属 | 单选（一条消息一个标签） |

**层级与强度的映射**（`LevelPolicy.displayLevel`）：

| 强度 | 显示层 | 含义 |
|---|---|---|
| ≥1.5 | L1 | 强记忆，给摘要 |
| ≥0.5 | L2 | 中 |
| ≥0.2 | L3 | 弱，通常只给名字 |
| <0.2 | L4 | 接近归档 |

**归档线** `ARCHIVE_BELOW = 0.08`。

**衰减（归档）与压缩（层级）是两套独立的时间，正交（撞车点 #6）**：衰减的 `strength` 决定"还能不能看见"（<0.08 归档，只给名字）；压缩的 `displayLevel`（L1–L4）决定"存多细"（摘要字数档位）。一个标签可同时"仍可见（L1 摘要）"但"强度已很低（接近归档线）"。两者机制不同（衰减每轮按时间衰减；压缩按双锚点：时间锚点 + 数据锚点，见 §5），不要用一个去改另一个。

---

## 3. 写入路径（打标）

`Tagger.plan(text, outputText, query, subVec, prevInputVector, candidates, extractor)`（纯函数；`candidates` 是 `ActivePool.of` 取出的活跃候选池，前 50 个）：

```
1. 短句否定（≤15 字且含否定）→ Skip("negative_statement")
2. 寒暄/超短句（你好、在吗、谢谢、好的、嗯… 或长度 ≤2）→ Skip("no_info")
3. 主候选与现有标签最高余弦 ≥ MAIN_MERGE_MIN(0.80) → Assign(tagId)
4. 副候选与主标签向量 ≥ SUB_MAIN_MIN(0.50) → 副候选并入主标签话题，不产生关联
5. 副候选与某个现有标签 ≥ SUB_EXISTING_MIN(0.60) → 主标签与之建立 tag_links
6. 本轮 Input 与上一轮 Input 余弦 < MUTATE_MIN(0.45) → 话题突变，切断对上一轮标签的继承
7. 其余 → Create
```

约束：标签上限 `MAX_TAGS = 200`；名字上限 `NAME_LIMIT = 20`。候选池之外的老标签不参与本轮打标比较（活跃池 top-50，按热度 = 当前强度 + 7 天内 +1 / 30 天内 +0.5）。

落库（`TagMemoryService.Turn.tag`）：写 `messages.tagId`、更新 `recentMessages`（最多 2 条）、`lastSeenAt`、`msgCount` 与 `totalChars`，并按需更新质心（`msgCount < 10` 才更新）。

---

## 4. 读取路径（三层召回）

`LayeredRecall.recall`，顺序不可换：

```
① 精确：标签名切词命中，不看强度（归档也认）
② 模糊：cos ≥ Recall.MIN(0.68) 且 strength ≥ 0.22
③ 提及：strength ≥ 0.08（与归档线对齐），只列名字
```

**时间词短路**（`RecentMemory.TimeWords`）：命中时间词时在 ①②③ 之前直接给原文，**不提升强度**，且**不受滑动窗口去重限制**：

- 最近类（刚才|刚刚|最近|上次|之前|前面|上一次）→ 最近两个标签的原文
- 时段类（昨天|前天|上周|上个月|上月|前年|半年前|三个月前|一个月前|一年前）→ `periodOf` 折算成日历日或滚动窗，`buildInPeriod` 取该时段内出现过的标签（摘要优先，回落最近一条原文）

**精确命中的特权**：① 命中即强制给摘要+原文，无视归档与分层（归档标签只列名字的分支已删）——用户自己说出名字，说明这事还在他心里。

**注入顺序**（`HookRunner.withBlocks`）：

```
【助手风格】→【关于你】→【记忆目录】→【回忆】→【展开】→【对话类型】→【已加载技能】
```

记忆目录仅当标签 ≥2 时注入，最多 10 条，`strength < 0.5` 标"正在淡化"。

---

## 5. 压缩链与整理

**逐层压缩**（`Compressor`）：`goalLevel = currentLevel + 1`，不跳层。目标长度 L1/L2/L3/L4 = 200/100/40/12 字。输入是**该标签下全部 user + assistant 消息**（`[role] content` 拼接），`sourceRefs` 含全部消息 id。prompt 按层分三段（L1 保细节/四要素/原话措辞，L2-L3 提炼骨架/优先核心事实与未决，L4 提炼成核心事件短语），统一要求 JSON 输出。

**间隔**（`LevelPolicy`，双锚点）：时间锚点 = `lastSeenAt>0 ? lastSeenAt : createdAt`，每闲置满 `LAYER_DAYS = 7` 天剥一层，夹在 0..4，一次只压一层；数据锚点 = `totalChars > 2000` 或 `messageCount > 15`——只有时间到但数据太少 → `DATA_POOR` 保持全量不压。`force` 路径无视数据锚点。

**mention 提取**：模型输出 JSON `{"summary": ..., "mentions": [...]}`（最多 5 个），`parseOutput` 解析，解析失败整段兜底当 summary、mentions 置空。

**整理**（`Consolidator`）：每 12 小时一次，`maxPerRun = 5`，报告 `scanned / compressed / notDueWindow(=DATA_POOR) / notDueStrength(=AT_LEVEL) / noSource / compressSkipped / failed / capped / durationMs`。

---

## 6. 参数总表

| 参数 | 值 | 位置 |
|---|---:|---|
| 主合并门槛 `MAIN_MERGE_MIN` | 0.80 | Tagger |
| 副并入门槛 `SUB_MAIN_MIN` | 0.50 | Tagger |
| 副关联门槛 `SUB_EXISTING_MIN` | 0.60 | Tagger |
| 话题突变门槛 `MUTATE_MIN` | 0.45 | Tagger |
| 标签上限 | 200 | TagMemory |
| 名字长度 | 20 | TagMemory |
| 召回相似度 `Recall.MIN` | 0.68 | TagMemory |
| 模糊强度门槛 | 0.22 | TagMemory |
| 提及门槛（=归档线） | 0.08 | LayeredRecall |
| 强度上限/初值/提升 | 5.0 / 1.0 / +0.3 | TagStrength |
| 惩罚（否定/评审/删除） | 0.5 / 0.2 / 0.3 | TagStrength |
| 归档线 | 0.08 | TagStrength |
| 压缩目标长度 | 200/100/40/12 | LevelPolicy |
| 洋葱分层周期 | 7 天/层 | LevelPolicy |
| 数据锚点 | 2000 字或 15 条 | LevelPolicy |
| 活跃候选池 | top-50 | ActivePool |
| 整理周期 / 单次上限 | 12h / 5 | Consolidator |
| 最近原文条数 | 2 | RecentMemory |

---

## 7. 技术问题

分级：**P0 正确性**（会导致错的行为）、**P1 一致性**（两处说法/状态不一致）、**P2 性能与规模**、**P3 可测性**。

### P0-1 消息与标签是"一对一"，但召回按"标签"聚

`messages.tagId` 单选，一条消息只能属于一个标签。四轮对话里既聊代码又聊旅行，只能二选一，另一半信息丢失，且质心会被拉偏。

建议：改为 `message_tags` 关联表（多对多），或至少允许"主标签 + 次标签"两列。代价：迁移 + 打标结果结构变化。

### P0-2 归档标签仍参与"精确召回"——已按设计定案

精确命中不看强度（归档也认）且**强制给摘要+原文**。这是有意的人类特权：用户自己说出名字，说明这事还在他心里，装失忆比召回错的更糟。归档标签在模糊/提及层仍不参与。行为可观测（`recall:exact` 日志）。

### P0-3 压缩来源只有"当前标签下的消息"，跨标签内容会丢

`CompressionSource.messagesOf(tagId)` 只取该标签的消息。若某段关键信息被打到别的标签（或因 P0-1 被挤走），压缩后它就永久消失。

建议：压缩时把 `tag_links` 的共现标签作为"参考上下文"（只读不写），或在 prompt 里附上共现标签的名字，至少让模型知道"还有别的相关话题"。

### P1-1 `ASSIGN_MIN` 的注释与常量不一致——已修

常量已改名 `Tagger.MAIN_MERGE_MIN = 0.80`，注释改为引用常量名（`TagMemory.kt:289`）。旧值 0.65/0.55 的漂移已消除。

### P1-2 两套层级命名并存

`TagStrength.depthOf` 返回 `archived / name_only / summary / full`；`LevelPolicy.displayLevel` 返回 `1/2/3/4`。两者阈值也不同（`0.5/1.5` 与 `0.2/0.5/1.5`）。

后果：日志、UI、压缩决策可能各说一套。建议保留一套（`displayLevel`），把 `depthOf` 标为 deprecated 或删掉。

### P1-3 `setStrength` 不写 `depth`

强度更新时不维护 `depth` 列，UI 按 `depth` 显示会滞后到下次召回。要么让 `depth` 变成派生值（永远从 `strength` 算），要么每次写强度都同步写 `depth`。**建议前者**：冗余列迟早不同步。

### P1-4 judge 的负反馈没有消费方

`OutputJudge` 能报 `vague` / `repeat`，但没有任何地方把它接到 `MemoryStore.penalize`（`PENALTY_JUDGE = 0.2` 定义了却无人使用）。断点：`ModuleDispatcher.judgeOutput` 只写 `onDebug`。

要么接上（需先量误判率），要么删掉常量，避免"看起来有这个能力"。

### P2-1 `IN (:ids)` 有 999 绑定上限

`TagDao` 用 `WHERE id IN (:ids)`（`tags` 批量查、`messages` 反查）。标签上限 200 时没问题，但**消息 id 列表**没有上限（压缩一个标签可能几千条）。超限时 SQLite 直接抛错，现有路径被 `runCatching` 吞掉。

建议：分批（每批 ≤ 500）查询，并在日志里记批次数。

### P2-2 打标要跟全部标签比余弦，缓存策略未明确

`Tagger.plan` 与活跃候选池（top-50）比余弦，单轮最多 50 次比较；池外的老标签不参与。若每次都重算向量，成本随标签数线性上升。

建议：标签向量按 `(tagId, name)` 缓存（与 `SemanticButler.sampleVector` 同思路），名字改了才重算。

### P2-3 整理任务与前台生成抢资源

`Consolidator` 每 12 小时跑一次，`maxPerRun=5`，但要调 `Summarizer`（一次模型请求）。若在用户发消息时触发，会与主请求争带宽/配额。

建议：整理只在"应用空闲且前台无流式生成"时跑；或改成用户可点的"整理一次"（与上下文压缩的手动口径一致）。

### P3-1 压缩质量只能靠提示词，没有后置校验

prompt 写了"不要记录推测"，但没有后置过滤。断言只能验"prompt 含禁止语句"，验不了输出。

建议：加一条**廉价**的后置规则（词表命中 → `compress:flag`，不重试，只计数），两周后看比例再决定是否拦。

### P3-2 `mentions` 只在生成摘要时写入

没有摘要的标签 `mentions` 恒空，提及层召回对它们永远无效。这解释了"为什么某些标签从不出现在相关内容里"。

建议：打标时就按名字切词写 `mentions`（成本几乎为零），摘要生成时再覆盖为更准的版本。

### P3-3 压力测试只覆盖"理想分布"

`StressTest` 测了 1000 标签召回（2.18 ms）、100 条消息聚类（40 个话题）。但没测：`IN` 超限、归档标签精确召回、并发整理 + 前台打标。

建议：补三条针对上述 P0/P2 的用例，否则这些问题只有在真机上才暴露。

---

## 8. 与技能卡片索引的关系（别混）

| | 标签记忆 | 技能卡片（`ROUTING.md`） |
|---|---|---|
| 索引对象 | 用户说过的话 | 模块的适用场景 |
| 生长方式 | 每轮自动生长、会衰减 | 一次性生成、版本化 |
| 存储 | Room（tags/summaries/links） | 文件 `route-card/<id>.json` |
| 失效 | 强度衰减 → 归档 | `source_hash` 变化 → STALE |
| 召回 | 三层 + 时间词 | 向量 + intent 过滤 |

两者都叫"索引"，但**生命周期完全不同**：记忆是活的，卡片是死的。实现时不要共用一套缓存或阈值。

---

## 9. 结论

**能用的部分**：打标准入、三层召回、时间词短路、逐层压缩、整理报告，都有日志可追，压力测试有基线。

**必须修的**：P0-1（一标签对多消息）、P2-1（`IN` 上限）。P0-2（归档精确召回）与 P1-1（注释漂移）已定案/已修。

**可以先记账的**：P1-2 / P1-3（两套命名、`depth` 冗余）、P3-1（压缩后置校验）、P3-2（mentions 时机）。

**不建议现在动的**：P0-3（压缩参考共现）——它依赖共现质量，而共现只在打标时累加，样本不足时改反而更差。


---

## 10. 上下文滑动窗口（10 轮）

**本系统采用 10 轮滑动窗口机制，滑动边缘触发记忆归档，以保证 Token 恒定与前缀缓存命中。**

与常规软件不同 —— 常规做法是全量历史带入、满了才压缩、从压缩处往后算；
本系统的策略是：**只保留最近 10 轮，超过 10 轮的旧消息立刻触发打标，
并在历史上下文队列中用极简占位符替换。**

```
用户消息 + 其回复 = 一轮
轮数 ≤ 10        → 全量原样发送
轮数 > 10        → 最早的那轮立刻归档：
  1. 走 TagMemoryService.archiveRound()（begin + tag）归档为标签
  2. 该轮在请求历史里替换为一条 user 占位符：[早前对话已归档为标签: xxx]
  3. 占位符文本稳定（标签名落库后不再变）→ 前缀缓存持续命中
```

实现位置：`ChatViewModel.contextHistory()` —— 两个发送通道
（`buildAnthropicRequestNow` / `buildRequestMessages`）共用，
作为 `orderedOutgoingMessages` 的输入。只改发给 API 的队列，
本地消息一条不动（与压缩摘要同一条原则）。归档 fail-open：
打标失败时占位符不带名字，对话不受影响。

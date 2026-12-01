# 标签记忆系统：现状总结与技术问题

状态：现状审计（按代码为准，不是设计稿）。
范围：`framework/src/main/kotlin/mychat/framework/memory/`（1,624 行）+ `android/app/src/main/java/com/simplechat/app/memory/`（664 行）+ `db/`（tags / tag_summaries / tag_links）。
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

**衰减（归档）与压缩（层级）是两套独立的时间，正交（撞车点 #6）**：衰减的 `strength` 决定"还能不能看见"（<0.08 归档，只给名字）；压缩的 `displayLevel`（L1–L4）决定"存多细"（摘要字数档位）。一个标签可同时"仍可见（L1 摘要）"但"强度已很低（接近归档线）"。两者阈值不同（0.08 vs 0.5/1.5/2.0）、周期不同（衰减每轮、压缩按巩固窗口），不要用一个去改另一个。

---

## 3. 写入路径（打标）

`Tagger.decide(text, existingTags, embedder)`：

```
1. 短句否定（≤15 字且含否定）→ Skip("negative_statement")
2. 寒暄/超短句（你好、在吗、谢谢、好的、嗯… 或长度 ≤2）→ Skip("no_info")
3. 与现有标签最高余弦 ≥ ASSIGN_MIN(0.65) → Assign(tagId)
4. 余弦 ≥ NEW_MAX(0.40) 但 < ASSIGN_MIN → Create(reason="ambiguous_new")
5. 否则 → Create
```

约束：标签上限 `MAX_TAGS = 200`；名字上限 `NAME_LIMIT = 20`。

落库（`TagMemoryService.Turn.tag`）：写 `messages.tagId`、更新 `recentMessages`（最多 2 条）、`lastSeenAt`、`msgCount`，并按需更新质心（`msgCount < 10` 才更新）。

---

## 4. 读取路径（三层召回）

`LayeredRecall.recall`，顺序不可换：

```
① 精确：标签名切词命中，不看强度（归档也认）
② 模糊：cos ≥ Recall.MIN(0.68) 且 strength ≥ 0.22
③ 提及：strength ≥ 0.05，只列名字
```

**时间词短路**（`RecentMemory.TimeWords`）：`刚才|刚刚|最近|上次|之前|前面|上一次` 命中时，在 ①②③ 之前直接给最近两个标签的原文，**不提升强度**。

**注入顺序**（`HookRunner.withBlocks`）：

```
【助手风格】→【关于你】→【记忆目录】→【回忆】→【展开】→【对话类型】→【已加载技能】
```

记忆目录仅当标签 ≥2 时注入，最多 10 条，`strength < 0.5` 标"正在淡化"。

---

## 5. 压缩链与整理

**逐层压缩**（`Compressor`）：`goalLevel = currentLevel + 1`，不跳层。目标长度 L1/L2/L3/L4 = 200/100/40/12 字。输入是**该标签下全部 user + assistant 消息**（`[role] content` 拼接），`sourceRefs` 含全部消息 id。prompt 明确要求"只记录用户明确说过的事、你给出的代码和方案，不记录推测/寒暄"。

**间隔**（`LevelPolicy`）：巩固窗口 48h；L0→L1 0 天、L1→L2 7 天、L2→L3 14 天、L3→L4 30 天，从 `lastCompressedAt` 起算。

**mention 提取**：摘要末尾 `MENTIONS: A, B`（最多 5 个），正文剥掉该行。

**整理**（`Consolidator`）：每 12 小时一次，`maxPerRun = 5`，报告 `scanned / compressed / notDueWindow / notDueStrength / noSource / compressSkipped / failed / capped / durationMs`。

---

## 6. 参数总表

| 参数 | 值 | 位置 |
|---|---:|---|
| 归入门槛 `ASSIGN_MIN` | 0.65 | TagMemory |
| 新建上限 `NEW_MAX` | 0.40 | TagMemory |
| 标签上限 | 200 | TagMemory |
| 名字长度 | 20 | TagMemory |
| 召回相似度 `Recall.MIN` | 0.68 | TagMemory |
| 模糊强度门槛 | 0.22 | TagMemory |
| 提及门槛 | 0.05 | LayeredRecall |
| 强度上限/初值/提升 | 3.0 / 1.0 / +0.3 | TagStrength |
| 惩罚（否定/评审/删除） | 0.5 / 0.2 / 0.3 | TagStrength |
| 归档线 | 0.08 | TagStrength |
| 压缩目标长度 | 200/100/40/12 | LevelPolicy |
| 巩固窗口 | 48h | LevelPolicy |
| 整理周期 / 单次上限 | 12h / 5 | Consolidator |
| 最近原文条数 | 2 | RecentMemory |

---

## 7. 技术问题

分级：**P0 正确性**（会导致错的行为）、**P1 一致性**（两处说法/状态不一致）、**P2 性能与规模**、**P3 可测性**。

### P0-1 消息与标签是"一对一"，但召回按"标签"聚

`messages.tagId` 单选，一条消息只能属于一个标签。四轮对话里既聊代码又聊旅行，只能二选一，另一半信息丢失，且质心会被拉偏。

建议：改为 `message_tags` 关联表（多对多），或至少允许"主标签 + 次标签"两列。代价：迁移 + 打标结果结构变化。

### P0-2 归档标签仍参与"精确召回"

`LayeredRecall` 注释写明"精确命中不看强度（归档也认）"。后果：一个已被判定为"可以忘掉"的标签，只要用户恰好说出它的名字，就会连摘要带原文一起注入。

这是有意的（名字精确命中信息量最高），但它与"归档 = 不再参与"的直觉矛盾。建议：归档层给"只列名字、不给原文"，并记 `recall:exact archived=1`，让行为可观测。

### P0-3 压缩来源只有"当前标签下的消息"，跨标签内容会丢

`CompressionSource.messagesOf(tagId)` 只取该标签的消息。若某段关键信息被打到别的标签（或因 P0-1 被挤走），压缩后它就永久消失。

建议：压缩时把 `tag_links` 的共现标签作为"参考上下文"（只读不写），或在 prompt 里附上共现标签的名字，至少让模型知道"还有别的相关话题"。

### P1-1 `ASSIGN_MIN` 的注释与常量不一致

`TagMemory.kt:175` 注释写 `ASSIGN_MIN（0.55）`，实际常量是 `0.65`（`:67` 是对的）。

这类漂移比代码 bug 更危险：调参时按注释算，结果差 0.1。建议注释改为引用常量名而非复制数值。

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

`Tagger.decide` 需要与现有标签比余弦。200 个标签 × 每次打标 = 200 次比较；若每次都重算向量，成本随标签数线性上升。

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

**必须修的**：P0-1（一标签对多消息）、P0-2（归档仍被精确召回）、P1-1（注释与常量不一致）、P2-1（`IN` 上限）。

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

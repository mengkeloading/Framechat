# 标签记忆系统施工单

状态：实施计划，未动代码。
依据：`docs/MEMORY.md`（现状与 13 项问题）、优先级由维护者定稿。

## 本文被谁引用

| 引用方 | 位置 | 用途 |
|---|---|---|
| `MEMORY.md` | 开头 | 审计对应施工单 |
| `B-PLAN.md` | B5 | 迁移编号 25→26 / 26→27 的对调约定 |
范围：`framework/.../memory/`、`android/.../memory/`、`db/`。

---

## 0. 优先级与验收口径

「优先级」与「落地顺序」是两件事，本单分开写，避免读成矛盾：

| 优先级 | 项 | 落地顺序 | 理由 | 代价 |
|---|---|---|---|---|
| P0 | P0-1 多对多标签 | **第 7（最后）** | 结构性缺陷，不修持续丢信息 | 中（迁移 + 打标 + 召回） |
| P0 | P2-1 `IN` 分批 | 第 2 | 静默失败，真机会炸 | 小 |
| P1 | P0-2 归档只给名字 | 第 3 | 行为与直觉一致，可观测 | 小 |
| P1 | P1-1 注释修 | 第 1 | 调参不踩坑 | 极小 |
| P2 | P1-2 两套命名 | 第 4 | 减少混淆 | 小 |
| P2 | P3-2 mentions 打标时写 | 第 5 | 提及层更早生效 | 小 |
| P3 | P2-2 标签向量缓存 | 第 6 | 200 标签时才有感 | 中 |
| 不做 | P0-3 压缩参考共现 | — | 依赖共现质量，样本不足时更差 | — |
| 不做 | 事实级粒度 / 实体图谱 / LLM 二次筛选 | — | 与"零额外调用 + 强度衰减"冲突 | — |

**P0 = 必须做；落地顺序另由风险决定**（结构性改动放最后，动完容易定位问题）。

**通用口径**（沿用 B 侧）：

1. 框架断言 1037 条**只增不减**；改断言必须在提交信息里写理由。
2. 每项一次提交，CI 绿再进下一项。
3. 行为变更必须在 `MEMORY.md` 对应条目回填"已修版本"。

---

## 1. 迁移编号冲突（先定，否则会撞车）

`docs/OUTPUT.md` 的 B5 要加 `messages.content_kind`，计划用 **25 → 26**。
本单的 P0-1 要加 `message_tags` 表，也需要一次迁移。

**已定死，不再"先到先得"**：

| 事项 | 版本号 | 依据 |
|---|---|---|
| B5 `messages.content_kind` | **25 → 26** | B 侧 B0–B5 已排在前面，B5 先落地 |
| 本单 P0-1 `message_tags` | **26 → 27** | 本单 P0-1 是最后一项，必然在后 |

若出现颠倒（本单 P0-1 先落地）：

1. 本单改用 **25 → 26**；
2. **同时**修改 `B-PLAN.md` B5 为 26 → 27，并在同一提交的提交信息里登记"迁移编号对调"；
3. 不允许两边都写 25 → 26，也不允许留空号。

加固（防止将来跳号）：

- **当前实测值**（用定义计数，不用关键字计数：`rg -c "object : Migration\("` = **23**；`MIGRATIONS` 列表项 `^\s+MIGRATION_[0-9]+_[0-9]+,` 也是 **23**；`version = 25`）。
  注：`rg -c "MIGRATION_"` 会把定义与列表项各算一次（23+23=46），且理论上会把注释算进去；**断言里不要用关键字计数**。
- **不变式**：`MIGRATIONS.size == AppDatabase.version - MIN_SUPPORTED_VERSION`，其中 `MIN_SUPPORTED_VERSION = 2`（迁移链从 `MIGRATION_2_3` 开始）。
  代入：`23 == 25 - 2` ✓；加一次迁移 `24 == 26 - 2` ✓；再加一次 `25 == 27 - 2` ✓。
- 每加一次迁移，必须同时加一条"从上一版升级"的 Robolectric 测试。

---

## 1.1 提交边界与文件冲突（FF1）

多项改动落在同一文件上，**回滚必须按提交号，不能按文件回退**。

| 文件 | 被哪几步改 | 冲突风险 |
|---|---|---|
| `framework/memory/TagMemory.kt` | §4（`formatBlock` 归档分支）、§5（`Recall` KDoc 里 `ASSIGN_MIN（0.55）` 注释，:175）、§7（`Tagger` 写 mentions）、§2（`TagDecision` 多标签） | **高**：四处改动，跨 5 个步骤 |
| `framework/memory/LayeredRecall.kt` | §4（归档分支 + 日志） | 低 |
| `android/.../memory/TagMemoryService.kt` | §2（多标签写入）、§3（分批惩罚） | 中 |
| `db/TagDao.kt` | §2（新表查询）、§3（分批） | 中 |

**规则**：

1. 每步一次提交，提交信息前缀写步骤号（如 `mem(P0-2): 归档命中只给名字`），便于按号 revert。
   §5 是纯注释改动，**必须单独提交**（`mem(P1-1): 修 ASSIGN_MIN 注释`），不要与函数改动混在同一 commit——否则 revert 会带走代码。
2. 回滚用 `git revert <sha>`，**禁止** `git checkout <file>`——同一文件里有后续步骤的改动。
3. 若必须回退早期步骤而保留后续：revert 后手工解决冲突，并以"后一步的逻辑"为准；解完必须**重跑该步断言**并在提交信息写明。
4. `formatBlock`（§4）与 `TagDecision`（§2）虽同文件，但函数不同、无调用关系——这是可以接受的共处；若将来 `formatBlock` 需要读多标签，则 §4 必须排在 §2 之后重做。

---

## 2. P0-1 消息 ↔ 标签改成多对多

### 表结构

```sql
CREATE TABLE message_tags (
  messageId TEXT NOT NULL,
  tagId     TEXT NOT NULL,
  isPrimary INTEGER NOT NULL DEFAULT 0,
  createdAt INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (messageId, tagId)
);
CREATE INDEX idx_message_tags_tag ON message_tags(tagId);
CREATE INDEX idx_message_tags_msg ON message_tags(messageId);
```

**读取权威写死（CC2）**：

| 操作 | 走哪 |
|---|---|
| 正常读取（召回、压缩、惩罚、目录） | **只用 `message_tags`** |
| 写入 | 新表写全量；`messages.tagId` 只写主标签（兼容） |
| 允许读旧列的三处例外 | ① 迁移回填 ② 导入导出（旧格式兼容） ③ 新表为空时的兜底（并记 `mem:legacy_fallback`） |

`messages.tagId` 从此是**只写列**。这样旧查询与导入导出不会立刻失效，回滚也简单（删新表、恢复旧查询即可）。

### 迁移

```sql
INSERT OR IGNORE INTO message_tags(messageId, tagId, isPrimary)
  SELECT id, tagId, 1 FROM messages WHERE tagId IS NOT NULL;
```

### 改动点

| 文件 | 动作 |
|---|---|
| `db/Entities.kt` | 新增 `MessageTagEntity` |
| `db/AppDatabase.kt` | version+1；新增 MIGRATION |
| `db/TagDao.kt` | 新增 `insertMessageTags`、`tagIdsOfMessage`、`messagesOfTag`（join） |
| `db/ChatDao.kt` | `byTagId` 改为 join `message_tags` |
| `memory/TagMemoryService.kt` | `tag()` 写多标签；`penalizeMessages` 按 `message_tags` 反查 |
| `framework/memory/TagMemory.kt` | `TagDecision.Assign/Create` 增加"附加标签"列表（可空，兼容旧路径） |

### 验收

- **M1** 迁移后：旧数据每条 `tagId` 非空的消息，在 `message_tags` 有且仅有一条 `isPrimary=1`。
- **M2** 同一消息可写两个标签；按任一标签 `messagesOfTag` 都能取到它。
- **M3** 旧路径（只写主标签）行为不变：`messages.tagId` 仍被写。

### 风险与回滚

- 风险：召回侧若漏改，会"新消息查不到"（读旧列）。缓解：读取统一走新表，旧列只在写。
- 回滚：删除新表 + 恢复 `ChatDao.byTagId` 旧实现；数据无损失（旧列仍在）。

---

## 3. P0-2 `IN (:ids)` 分批

### 现状

`TagDao` 两处：`messages WHERE id IN (:ids)`、`tags WHERE id IN (:ids)`。标签上限 200 安全，**消息 id 列表无上限**。

### 做法

不改 SQL，在调用方分批（每批 500）：

| 文件 | 动作 |
|---|---|
| `memory/RoomCompressionSource.kt` | `messagesOf(tagId)` 之后按 500 切分做后续批量查询 |
| `memory/TagMemoryService.kt` | `penalizeMessages(ids)` 分批调用 |
| `log/UsageLog` 或 `mem:*` 日志 | 批次 >1 时记 `tag:chunk n=<批数>` |

### 验收

- **M4** 构造 1200 个消息 id → 分 3 批、全部命中、无异常。
- **M5** 单批（≤500）不产生额外日志。

---

## 4. P0-2 归档标签只给名字

### 现状

`LayeredRecall.recall` 精确命中直接返回 `detailOf(...)`，注释写明"归档也认"。

### 做法

```kotlin
// 精确命中且 strength < ARCHIVE_BELOW(0.08)
→ 只返回名字（不带摘要、不带原文）
→ log("recall:exact tag=… archived=1")
```

**"仅名字"的形态写死**——**不改 `RecallHit` 的字段集、不改 `LayeredRecall.recall` 的参数列表**，复用 `RecallHit.depth`（已存在，取值含 `archived`）：

```
RecallHit.text         = 标签名（不含摘要、不含原文）
RecallHit.summary      = null
RecallHit.fallbackText = ""
RecallHit.depth        = "archived"      ← 渲染层据此加「（已归档）」
RecallResult.reason    = EXACT（不新增 kind，避免下游 when 分支漏改）
```

**改动点**（上一版的"改动点"表漏了这两处，DD2）：

| 文件 | 动作 |
|---|---|
| `framework/memory/LayeredRecall.kt` | `exactMatch` 命中后按 `TagStrength.current(tag, now) < ARCHIVE_BELOW` 走归档分支：只给名字、`depth="archived"`、`summary=null`、`fallbackText=""`；**函数签名不变** |
| `framework/memory/TagMemory.kt` 的 `formatBlock(hit, related)` | **真正生成注入文本的地方在这里**（`formatBlock` 拼 `【回忆】` 块）。`depth=="archived"` 时只输出名字 + 「（已归档）」，不输出 summary / fallbackText / “相关内容”列表 |
| `framework/memory/LayeredRecall.kt` | 日志改为 `recall:exact tag=… archived=1`（未归档时保留原格式） |

**完整路径（FF2）**：

```
RecallHit
  → TagMemory.formatBlock(hit, related)                 拼出【回忆】段（framework/memory/TagMemory.kt:271）
  → HookRunner.withBlocks(...)                          拼进 system 段（framework/hook/HookRunner.kt:102，含人格/画像/目录/类型/技能）
  → RequestBuilder.build(session, history, userInput,
                         hookAExtra, pendingToolMessages,
                         attachments)                   成为 messages[0] 的 content（framework/core/RequestBuilder.kt:36）
  → net 请求体                                          发给模型
```

三个文件与行号都经核对，不是猜的。

**关键事实：注入文本用户看不到。** 它只进请求，不进气泡；用户能看到的只有模型回答。所以「（已归档）」是**给模型的信号**（告诉它这条记忆只剩名字、要不要追问由它决定），不是 UI 上的角标。

原先写的"渲染层追加标记"是错的：没有渲染层，只有拼串。断言也因此改为**测注入文本**（`withBlocks` 的输出），而不是测 Compose。

**测法写死（CC4）**：下列调用用的是**现有签名**（`text / query / tags / summaryOf / recentOf / log`，其余有默认值），只是用命名参数传，没有新增参数。

```kotlin
val tag = tag(name = "Kotlin 协程", strength = 0.05f)
val r = LayeredRecall.recall(
    text = "Kotlin 协程 怎么用", query = vec, tags = listOf(tag),
    summaryOf = { "这是摘要文本" },
    recentOf = { listOf(MemoryItem("user", "这是原文")) },
    log = { logs += it },
)
// 1 只返回一条，且 text 严格等于标签名
eq(r.hits.size, 1)
eq(r.hits[0].text, "Kotlin 协程")
// 2 摘要与原文都没进来
check(!r.hits[0].text.contains("摘要文本") && !r.hits[0].text.contains("这是原文"))
check(r.hits[0].summary == null && r.hits[0].fallbackText.isEmpty())
// 3 depth 与日志
eq(r.hits[0].depth, "archived")
check(logs.any { it.startsWith("recall:exact") && it.contains("archived=1") })
```

再补一条**注入层**断言：用同一 `RecallResult` 走 `HookRunner.withBlocks`，断言输出含标签名、含「（已归档）」、不含 `摘要文本` / `这是原文`。

### 验收

- **M6** 见 §4 测法：`text == 标签名`、`summary == null`、`fallbackText` 为空、`depth == "archived"`；注入层再验含「（已归档）」且不含摘要/原文。
- **M7** 同样情况日志含 `archived=1`。
- **M8** 强度 0.09（未归档）→ 行为与现在一致。

---

## 5. P1-1 `ASSIGN_MIN` 注释

`TagMemory.kt:175` 现写 `ASSIGN_MIN（0.55）`，实际 0.65。改为引用常量名，不复制数值：

```
⚠️ 与 Tagger.ASSIGN_MIN 之间是刻意留的空档：0.55~0.68 的消息…
→
⚠️ 与 Tagger.ASSIGN_MIN 之间是刻意留的空档：ASSIGN_MIN~Recall.MIN 的消息…
```

验收：**M9** 全仓库 `rg "ASSIGN_MIN（0\."` 无命中。

---

## 6. P2 P1-2 两套层级命名

**不动存储、不留断点**：`TagStrength.depthOf` 仍被 `TagMemory:208` 写 `depth` 列，且 3 条断言在测它的返回值——删掉会破断言。

做法：

1. `depthOf` 标 `@Deprecated("仅用于 depth 列的写入；展示与压缩决策请用 LevelPolicy.displayLevel")`，**保留实现**。
2. 在 `MEMORY.md` 与本节写死换算表（两套阈值的对应关系）。
3. 新增断言把映射固定下来，防止将来改阈值时两处漂移。

区间一律**左闭右开**；边界值归属由代码里的比较符定死（`<` 归低档，`>=` 归高档）。

先给区间归属，避免只看边界值表时对 0.08–0.2 段猜测：

| 强度区间 | `depthOf` | `displayLevel` |
|---|---|---|
| `s < 0.08` | `archived` | L4 |
| **`0.08 ≤ s < 0.2`** | `name_only` | **L4**（0.2 才进 L3） |
| `0.2 ≤ s < 0.5` | `name_only` | L3 |
| `0.5 ≤ s < 1.5` | `summary` | L2 |
| `s ≥ 1.5` | `full` | L1 |

下面是逐值断言表（M10 用）：

| 强度值 | `depthOf` | `displayLevel` | 归属说明 |
|---|---|---|---|
| 0.079 | `archived` | L4 | < 0.08 |
| **0.08** | `name_only` | L4 | `ARCHIVE_BELOW` 用 `<`，所以 0.08 **不**归档 |
| 0.199 | `name_only` | L4 | < 0.2 |
| **0.2** | `name_only` | **L3** | `displayLevel` 用 `>=`，0.2 进 L3 |
| 0.499 | `name_only` | L3 | < 0.5 |
| **0.5** | `summary` | **L2** | 两边都在 0.5 换档 |
| 1.499 | `summary` | L2 | < 1.5 |
| **1.5** | `full` | **L1** | 两边都在 1.5 换档 |

验收：**M10** 对表中 **8 个值**各一条断言（不是 5 个区间）——边界值单独测，才能锁住 `<` 与 `>=` 的区别。

---

## 7. P2 P3-2 mentions 在打标时写

### 做法

`Tagger` 产出名字时，同时产出切词后的 `mentions`（与查询侧同一套切词函数，避免两套规则）。`TagMemoryService.tag()` 首次创建标签时写入；摘要生成时模型输出 JSON 的 `mentions` 字段覆盖。

### 验收

- **M11** 新建标签后 `mentions` 非空，且切词口径**只允许一套**（撞车点 #7：条件是"名字可切出 ≥1 个词时非空"；**标签名长度 1 时切词可能为空，此时 `mentions = []` 合法**，M11 不得因此挂——断言写成"若切词结果非空则 mentions 一致，若为空则 mentions 为空"，而不是无脑断言非空）：

```
复用 LayeredRecall 内部用于「名字精确匹配」的那个切词函数（提为 internal 供 Tagger 调用），
不得为 mentions 另写一套正则或分隔符。

断言：名字 "Kotlin 协程" → mentions 含 "Kotlin" 与 "协程"；
     不含空串；每项长度 2..`Tagger.NAME_LIMIT`(20)；总数 ≤ `Mentions.MAX`(5)。
```

也就是说 `mentions` 与"精确召回命中"必须由**同一个函数**决定，否则会出现"能召回到、但没进提及层"的错位。
- **M12** 摘要生成后 `mentions` 被覆盖为摘要版本（不是取并集）。

---

## 8. P3 P2-2 标签向量缓存

### 做法

`Tagger` 内部缓存 `id#name → FloatArray`，容量上限 256（LRU 或简单 map + 清空策略）。名字变更 → key 变化 → 自动重算（与 `SemanticButler.sampleVector` 同思路）。

**不引入新依赖**：framework 无 commons，手写 `LinkedHashMap` 访问序 LRU 即可。

### 验收

- **M13** 同一标签连续打标 10 次，embedder 调用次数 ≤ 1（用假 embedder 计数）。
- **M14** 标签名改变后，embedder 被重新调用一次。

---

## 9. 断言清单

| 断言 | 覆盖项 |
|---|---|
| M1–M3 | P0-1 |
| M4–M5 | P0-2 分批 |
| M6–M8 | P0-2 归档 |
| M9 | P1-1 |
| M10 | P1-2 |
| M11–M12 | P3-2 |
| M13–M14 | P2-2 |

框架侧能测的：M2/M3/M6–M10/M11–M14；Room 侧（Robolectric）：M1/M4/M5；注入文本：M6 需读 `HookRunner.withBlocks` 的输出（用户不可见，只进请求）。

---

## 10. 顺序

```
P1-1（改注释）
  → P0-2 分批（独立、风险低，先清静默失败）
    → P0-2 归档只给名字
      → P2 命名/mentions（小改动，凑一起）
        → P3 向量缓存
          → P0-1 多对多（结构性，放最后，单独一次提交 + 单独迁移）
```

**为什么 P0-1 放最后**：它要动迁移与读取权威，放在其他项都稳定之后，出问题时容易定位。优先级 P0 指的是"必须做"，不是"最先做"。

---

## 11. 不做

| 项 | 理由 |
|---|---|
| P0-3 压缩参考共现 | 共现只在打标时累加，样本不足时反而降低压缩质量 |
| 事实级粒度 / 实体图谱 / LLM 二次筛选 | 与"零额外调用 + 强度衰减"的核心取向冲突；会把记忆变成另一个知识库 |

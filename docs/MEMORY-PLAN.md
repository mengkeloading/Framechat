# 标签记忆系统施工单

状态：实施计划，未动代码。
依据：`docs/MEMORY.md`（现状与 13 项问题）、优先级由维护者定稿。
范围：`framework/.../memory/`、`android/.../memory/`、`db/`。

---

## 0. 优先级与验收口径

| 优先级 | 项 | 理由 | 代价 |
|---|---|---|---|
| P0 | P0-1 多对多标签 | 结构性缺陷，不修持续丢信息 | 中（迁移 + 打标 + 召回） |
| P0 | P2-1 `IN` 分批 | 静默失败，真机会炸 | 小 |
| P1 | P0-2 归档只给名字 | 行为与直觉一致，可观测 | 小 |
| P1 | P1-1 注释修 | 调参不踩坑 | 极小 |
| P2 | P1-2 两套命名 | 减少混淆 | 小 |
| P2 | P3-2 mentions 打标时写 | 提及层更早生效 | 小 |
| P3 | P2-2 标签向量缓存 | 200 标签时才有感 | 中 |
| 不做 | P0-3 压缩参考共现 | 依赖共现质量，样本不足时更差 | — |
| 不做 | 事实级粒度 / 实体图谱 / LLM 二次筛选 | 与"零额外调用 + 强度衰减"冲突 | — |

**通用口径**（沿用 B 侧）：

1. 框架断言 1037 条**只增不减**；改断言必须在提交信息里写理由。
2. 每项一次提交，CI 绿再进下一项。
3. 行为变更必须在 `MEMORY.md` 对应条目回填"已修版本"。

---

## 1. 迁移编号冲突（先定，否则会撞车）

`docs/OUTPUT.md` 的 B5 要加 `messages.content_kind`，计划用 **25 → 26**。
本单的 P0-1 要加 `message_tags` 表，也需要一次迁移。

**规则**：先落地者占 25→26，后者顺延为 26→27。

| 落地顺序 | 版本号 |
|---|---|
| B5 先 | `content_kind` = 25→26；`message_tags` = 26→27 |
| 本单先 | `message_tags` = 25→26；`content_kind` = 26→27 |

两单都改 `AppDatabase.version` 与 `MIGRATIONS` 列表，**不能并行提交**。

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

**保留 `messages.tagId` 作为兼容列**：迁移时回填进新表（`isPrimary=1`），之后只写主标签，不再作为读取权威。这样旧查询与导入导出不会立刻失效，回滚也简单。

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

`RecallResult` 已有 `EXACT` 类型；新增一个"仅名字"的 detail 形态（或复用"提及层"的渲染）。

### 验收

- **M6** 强度 0.05 的标签被精确命中 → 注入块里只有名字，无摘要/原文。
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

| 强度 | `depthOf` | `displayLevel` |
|---|---|---|
| <0.08 | `archived` | L4 |
| 0.08–0.2 | `name_only` | L4 |
| 0.2–0.5 | `name_only` | L3 |
| 0.5–1.5 | `summary` | L2 |
| ≥1.5 | `full` | L1 |

验收：**M10** 上表 5 个区间各一条断言（同一强度两种命名都有确定值）。

---

## 7. P2 P3-2 mentions 在打标时写

### 做法

`Tagger` 产出名字时，同时产出切词后的 `mentions`（与查询侧同一套切词函数，避免两套规则）。`TagMemoryService.tag()` 首次创建标签时写入；摘要生成时再用 `MENTIONS:` 覆盖（现有行为）。

### 验收

- **M11** 新建标签后 `mentions` 非空（至少含名字本身）。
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

框架侧能测的：M2/M3/M6–M10/M11–M14；Room 侧（Robolectric）：M1/M4/M5；注入渲染：M6 需读 `HookRunner.withBlocks` 的输出。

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

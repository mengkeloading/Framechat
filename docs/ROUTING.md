# 路由与技能索引（v2：索引式路由）

状态：设计稿，未实现。
适用范围：框架侧路由（`framework/butler`、`framework/embedding`）+ 模块元数据。
上位文档：`docs/ARCHITECTURE.md`（分层与依赖规则）、`docs/POSITIONING.md`（若存在）。

---

## 0. 一句话

**模型把技能文档解析成一张「判别式路由卡」，一次性；管家之后每轮只读这张卡做决定，不再请求模型。**

好处：稳态零额外模型调用，路由依据从「作者随手写的 description」升级为「模型写完并自检过的专业说明书」。

---

## 1. 放弃的方案（不要再提）

### 1.1 模型每轮自选（`skill_hub`）

模块 `skill_hub` 曾把全部技能正文（上限 6000 字）注入本轮，让模型自己挑。已停用，理由记录在该模块的 `MODULE.md`。

失败原因（三条，缺一不可记）：

1. **前缀漂移**：目录文本每轮变化 → prompt 缓存失效 → 成本与延迟双升。
2. **不确定性**：同一句话两次可能选不同技能，回归测试无法稳定。
3. **自述不可靠**：让模型声明「用了什么」（`[[!USED:…]]`）实测 0/6，已进负面清单。

### 1.2 全量兜底（`selected = 所有 hasSkill`）

替代 `skill_hub` 的兜底逻辑。**已删除**：0.404 分的输入也会被塞进「代码审查」规范（记作 0.404 事故）。

结论：**路由 miss 不兜底**。低置信的正确处理是「不注入」，不是「全注入」。

### 1.3 每轮让模型确认候选

曾设计为「中置信 → 给 3 行目录 → 模型确认 → 再加载」。**被 v2 取代**：确认轮的成本（一次往返 / 缓存失效）不值得，卡片体系解决的是同一个问题且只付一次。

---

## 2. 模块索引状态机

每个模块有且只有以下状态之一，状态属于「本机」而非「模块」。

```
UNINDEXED ──(用户启用)──▶ INDEXING ──(卡片通过校验)──▶ INDEXED(source_hash)
     ▲                       │                              │
     │                       └─(首次失败 + 3 次重试，共 4 次尝试)─▶ FAILED
     │                                                     │
     │   ┌──(重新索引成功)─────────────────────────────────┘
     │   ▼
     │  MISSING ◀──(卡片文件丢失 / 解析失败)── INDEXED
     │   │
     └───┴──(用户清空索引 / 模块文件变更)──▶ STALE ──(重建)──▶ INDEXING
```

三条容易看漏的边：

| 边 | 触发 | 备注 |
|---|---|---|
| `INDEXED → MISSING` | 读卡时文件不存在 / JSON 损坏 / 权限错 | 见 §2.1 A |
| `MISSING → INDEXED` | 自动重排后生成成功 | 24h 内最多自动重排 1 次 |
| `STALE → INDEXING` | 重建 | 不是 `STALE → INDEXED`：重建必须走完整流程 |

| 状态 | 路由行为 | 置信度上限 |
|---|---|---|
| `UNINDEXED` | 用 `description` + `## 何时使用`（现状） | MEDIUM |
| `INDEXING` | 同 UNINDEXED（卡片未就绪） | MEDIUM |
| `INDEXED` | 用卡片向量 + 卡片文本 | HIGH 允许（`collide=false`）；`collide=true` 时 MEDIUM |
| `STALE` | 同 UNINDEXED（hash 不符，禁止用旧卡） | MEDIUM |
| `FAILED` | 同 UNINDEXED，且不再自动重试（4 次尝试用尽，见 §4.2） | MEDIUM |
| `MISSING`（卡片文件丢失） | 同 UNINDEXED；24h 内最多自动重排 1 次 | MEDIUM |

**「置信度上限」是本设计的安全阀**：没有经过解析的技能永远走降级路径。否则一张烂 description 拿到 HIGH 后注入错误规范，就是 0.404 事故的同类。

**`COLLIDE` 不是状态，是 `INDEXED` 上的标志位**。卡片撞了邻居时它仍然是一张可用的卡（向量照样参与路由），只是不足以支撑 HIGH。这样避免把「状态」与「置信度上限的原因」混成一堆——状态管的是「卡能不能用」，`collide` 管的是「能不能信到 HIGH 档」。

### 2.1 三个状态空洞的显式规定

**A. 卡片文件缺失（`INDEXED` 但文件不可读）**

可能来源：用户清理存储、应用升级丢失内部文件、写入半途中止。

```
读卡时文件不存在 / JSON 解析失败 / 权限错误
  → 记 index:missing id=<id> reason=<absent|parse|io>
  → 状态置 MISSING，路由按 UNINDEXED 走
  → 自动重新排队：同一模块 24h 内最多 **1 次自动重排**（防循环）
```

**限流的额度划分（U3）**：

| 触发源 | 是否占「24h 内 1 次」额度 |
|---|---|
| 读卡失败后的自动重排 | **占** |
| 用户点「重建索引」 | 不占，且清零该模块的自动重排计数 |
| 用户重新启用模块 | 不占，且清零 |
| 模块文件变更（`source_hash` 变） | 不占 |

三者共用**同一个串行队列**，但排队原因不同（`index:skip reason=<already|disabled|rate_limited>`）；只有 `rate_limited` 是被限流拦下的。

**为什么不是 FAILED**：`FAILED` 是「模型四次都写不出合格卡片」，缺失是「文件没了」。前者不该自动重试（浪费调用），后者应该重试（大概率是瞬时）。

**写卡片失败（与缺失分开）**

```
写文件失败 / 写完回读校验失败（内容不符、JSON 解析不过、hash 不符）
  → 记 index:write_fail id=<id> reason=<io|verify>
  → 计入 §4.2 的 4 次尝试（这是真失败，不是文件丢失）
  → 用尽 → FAILED
```

写入后必须**回读并重新校验一次（含 `source_hash`）**，通过才算 `INDEXED`。不这么做的话，磁盘写一半会得到一个 JSON 损坏的卡片，下次读卡进 `MISSING`，形成「写失败 → 缺失 → 重排 → 写失败」的循环。

**B. `INDEXING` 期间模块文件变更（hash 漂移）**

```
生成开始时记录 gen_hash = 当前 source_hash
写入前校验：gen_hash == 当前 source_hash ?
  相等 → 正常写入，状态 INDEXED(gen_hash)
  不等 → 丢弃本次结果（不写入），记 index:superseded id=<id>
         → 状态保持 INDEXING（不回 UNINDEXED，也不置 FAILED）
         → 用新 hash 重新排队，gen_hash 更新为最新值
```

`superseded` **不计入 4 次失败尝试**（这不是失败，是内容变了），并且**把尝试计数重置为 0** —— 之前的失败是针对旧内容的，新内容应该重新拥有 4 次。防死循环靠下半那条：同一模块在 **1 小时滑动窗口内**连续 3 次 `superseded` → 该模块延后 1 小时再排队（撞车点 #1 澄清：上面重置的是"4 次失败尝试预算"；`superseded-streak` 是**独立**的另一套计数，不受这次重置影响，两者不共用计数器），避免用户正在编辑技能文件时形成活锁。窗口按任务状态里的时间戳算，不需要额外持久化计数器。

**C. 向量文件缺失但卡片存在**

本地的 `.vec` 是派生数据，丢了不调模型：直接用卡片文本重算，记 `index:vec_rebuild id=<id>`，状态保持 `INDEXED`。

### 2.2 唯一触发点

**用户启用模块**。不采用「首次被选中」「安装后首次对话」作为触发：

| 备选触发 | 为什么不用 |
|---|---|
| 安装后首次对话 | 一次装 5 个 → 5 次模型调用全落在无关话题上 |
| 首次被路由选中 | 鸡生蛋：没卡片 → 置信度低 → 选不中 → 永远没卡片 |
| 首次显式前缀调用 | 覆盖率太低，多数模块靠路由命中 |

启用是用户最强的语义信号，且只发生一次。

**反向：`INDEXING` 期间用户禁用**

```
任务处于 QUEUED / INDEXING 且模块被禁用
  → 取消任务，记 index:cancel id=<id> reason=disabled
  → 已写出的卡片保留但标 disabled（不参与路由向量，参与碰撞预检，见 §7.2）
  → 重新启用时重新排队（不复用被取消的任务）
```

若取消发生在「模型已返回、尚未写入」的窗口内，直接丢弃结果，不写文件。

### 2.3 启用 ≠ 适用

卡片存在只代表「这个技能有了解析过的说明书」，不代表「本轮该用它」。是否适用仍取决于分数、margin 与 `neighbors` 区分。

---

## 3. 路由卡 schema

### 3.1 必须是 JSON

不允许模型输出自由格式说明（Markdown、列表、段落）。理由：解析器会随版本漂移，而卡片是**模型与管家之间的契约**。

```json
{
  "schema": 1,
  "card_check": 1,
  "id": "skill_code",
  "source_hash": "sha256:…",
  "when": "写代码、审代码、查编译错误时用",
  "not_when": ["闲聊寒暄", "只要一段文字评价"],
  "examples": ["这段 Kotlin 为什么编译不过", "帮我审一下这个函数"],
  "evidence": {
    "when": "审代码时用",
    "examples": ["查编译错误"]
  },
  "neighbors": [
    { "id": "skill_novel", "diff": "写故事时用对方，讨论代码时用我" }
  ],
  "collide_cos": 0.91,
  "created_at": 1764300000000
}
```

### 3.2 字段约束

| 字段 | 规则 | 违规处理 |
|---|---|---|
| `schema` | 必须等于当前支持版本 | 不认识 → 视为无卡片 |
| `id` | 必须等于模块 id | 不符 → 丢弃 |
| `source_hash` | 必须等于当前模块文件 hash | 不符 → 转 STALE |
| `card_check` | 生成时生效的校验器版本；只用于诊断与批量重建筛选，**不参与通过与否的判定** | 缺省视为 1，不报错 |
| `collide_cos` | 可选；标记为何撞、撞多少（取最高余弦） | 缺省视为无碰撞 |
| `when` | 必填，≤40 字，不含换行 | 重试 1 次，再失败 → FAILED |
| `not_when` | 1–3 条，每条 ≤20 字 | 同上 |
| `examples` | 3–8 条，每条 ≤40 字 | 同上 |
| `neighbors` | 1–3 条；`id` 必须在已启用集合内 | 越界条目剔除，不算失败 |
| `evidence` | 必需；`when` 至少 1 条引用，`examples` 至少半数条目各有 1 条；每条 6–80 字 | 重试 1 次，再失败 → FAILED |
| 全文（**不含 `evidence`**） | ≤600 字；不含 `[[`；不含行首 `## ` | 丢弃并重试 |
| `evidence` 总量 | ≤400 字（单条 6–80 字）；**不计入全文 600 字，不计入向量文本 500 字** | 重试 1 次，再失败 → FAILED |

上表 `evidence` 行只管**条数**，其**有效性**（引用是否真的存在于原文）由 §7.1 判定；`evidence` 不进入注入块、也不进入向量（§5）。

**禁止行首 `## ` 这条是硬护栏。** `ModuleDocuments` 里留有实测：把 SKILL.md 全文塞进向量，8 条查询从 8/8 TOP1 掉到 6/8，原因是 `## 流程`／`## 硬约束`／`## 它不做什么` 是所有模块共有的模板结构，进向量后变成共同噪声。卡片一旦出现这些标题，说明模型在复述文档而不是在写判别信息。

---

## 4. 生成流程

### 4.1 模型的任务边界

```
输入：MODULE.md + SKILL.md + reference/*（只读模块文件）
      + 其他已启用模块的 name / description（只为写 neighbors）

不输入：当前对话、用户消息、任何历史 —— 一个字段都不带
```

三条随之成立：

1. **可重放**：同输入 → 同语义输出，CI 可用 fixture 校验（不必真调模型）。
2. **可批处理**：与对话无关，可排队串行生成，不阻塞任何一轮。
3. **不涉隐私**：上行只有技能文档，不含用户输入。

**兄弟模块描述的清洗**：拼进生成 prompt 前对每条 `description` 做两件事——截断到 200 字；把 `[[` 转义为 `[\[`（与硬约束 8 同一套处理）。否则某个模块的 description 里出现 `[[!…]]` 时，会被当成指令而不是被描述的文本。

### 4.2 执行

```
用户启用 → 写 pending 任务（持久化）
        → 后台串行执行（一次一个）
        → 通过校验（§7）→ 写卡片 + 本地建向量 → INDEXED
        → 失败 → 退避 1h 重试、再失败 6h 重试、再失败 24h 重试
                 → 第 3 次重试仍失败 → FAILED
```

**次数定义（避免实现者自己数）**：首次生成算第 1 次尝试，之后 3 次重试，**共 4 次尝试**。用尽即 `FAILED`，不再自动重试，只能由用户手动「重建索引」或模块文件变更触发。

- **串行**：一次启用 5 个就排 5 个，避免并发打满配额。
- **可恢复**：任务状态持久化，进程被杀后下次启动继续。
- **本轮照旧**：生成期间路由走 UNINDEXED 路径，回答不等卡片。
- **界面提示**：只给状态，不给内部术语。成功提示自动消失，失败不打断对话。

| 状态 | 面板显示 | 可操作 |
|---|---|---|
| INDEXING | 正在建立索引… | — |
| INDEXED | 已建立索引 | 重建 |
| INDEXED（collide） | 索引区分度不足（与 <名字> 相近） | 重建 |
| FAILED | 索引失败（原因：格式 / 依据 / 区分度） | 重建 |
| MISSING | 索引丢失 | 重建 |
| STALE | 技能已更新，索引待更新 | 重建 |

文案里不出现 `schema` / `source_hash` / `collision` 这类词，详细原因只进日志。

### 4.3 生效时机

卡片写入后的**下一轮**起生效。首用那一轮不等卡片，也不因此变慢。

---

## 5. 卡片怎么被消费

| 通道 | 用哪些字段 | 说明 |
|---|---|---|
| **向量路由** | `when` + 每条 `examples` 各自一条向量，取与查询的最高余弦 | 多向量取最高的**算法已存在**（`SemanticButler.candidateOf`），但数据源要改，见 §5.1 |
| **候选/确认文本** | `when` + 第一条 `not_when` | 给模型「什么时候不该用」的明确信号 |
| **不参与向量** | `not_when`、`neighbors` | 否定语义与对比语义无法用单一向量表达，进向量只会变噪声 |

替换关系：

```
有卡片：模块向量文本 = name + when + examples（逐条建向量）
无卡片：模块向量文本 = name + description + ## 何时使用（现状）
```

**向量文本另有独立上限**：单模块参与向量的文本总长 ≤500 字，且只用 `when` + **前 5 条** `examples`。

理由：`examples` 允许 3–8 条、每条 ≤40 字，最坏 8×40 + 40 = 360 字；若逐条全建向量，长尾示例会把语义稀释（与「全文进向量导致 8/8 → 6/8」同因）。超出 5 条的部分只保留在卡片里供人工查看，不参与向量。

### 5.1 这不是「无需新机制」（修正）

算法层已经有「多示例取最高」，**但数据源在装配层被写死了**，必须改两处：

```
ButlerManager.toMeta(pkg) =
    embeddingText = ModuleDocuments.textOf(pkg)     ← 现在只读 MODULE.md / SKILL.md
    sampleQueries = pkg.manifest.sampleQueries     ← 现在只读作者手写
```

要接卡片，这两行必须变成「有卡片读卡片，无卡片读原文」：

| 位置 | 现在 | 改成 |
|---|---|---|
| `embeddingText` | `ModuleDocuments.textOf(pkg)` | 卡片的 `when`（无卡片时不变） |
| `sampleQueries` | `manifest.sampleQueries` | 卡片前 5 条 `examples`（无卡片时不变） |

即：`ButlerManager` 需要一个卡片读口（`CardSource`），`toMeta` 的构造方式也要变。这是一处**真实的接口改动**，不是纯接线——工作量表里要计入（约：一个接口 + 一处装配 + 两条回归断言）。

好消息：`SemanticButler` 的向量缓存 key 是 `id + "#" + sample`，示例文本变了会自动重算，不需要额外的失效逻辑。

---

## 6. 四层版本

| 版本 | 变更原因 | 后果 | 要重调模型 |
|---|---|---|---|
| `schema` | 卡片结构改 | 旧卡不可用 | 是 |
| `source_hash` | `MODULE.md` / `SKILL.md` / `reference/*` 变更 | 旧卡转 STALE | 是 |
| `gen_prompt` | 生成提示词改进 | 卡片质量可提升 | 否（择机批量重建） |
| `embedder` | 向量模型或池化方式变更 | 向量失效 | **否** |
| `card_check` | 校验规则（`evidence` 算法、章节黑名单等）变更 | 只影响新建卡片 | **否** |

`card_check` 版本写进卡片本身（生成时生效的校验器版本）。规则升级**不回溯判定旧卡**——旧卡按它当时通过的标准继续用；要采用新标准只能「重建索引」。否则一次规则收紧就会把所有存量卡片打成 `FAILED`。

**卡片文本与向量必须分开存储**：

```
route-card/<id>.json    模型产出，贵，改一次要钱
route-card/<id>.vec     本地 bge 派生，便宜，毫秒级可重算
```

否则更换 embedding 模型会把免费操作做成付费操作。

### 6.1 `source_hash` 覆盖范围（契约）

**参与哈希的文件**（相对模块目录，按路径字典序）：

```
MODULE.md
SKILL.md（若存在）
reference/**/*（递归所有文件，含 SKILL.md 以外的一切参考文档）
```

**不参与**：

| 路径 | 理由 |
|---|---|
| `script/**` | 卡片描述的是「何时用」，不是实现。脚本变更不改变适用场景 |
| `modulekit.js` 等公共工具 | 非模块自身内容 |
| 卡片自身、向量文件 | 避免自引用 |

**规范化（必须写死，否则跨平台 hash 不同）**：

```
① 按 UTF-8 解码
② CRLF → LF
③ 每个文件去掉行尾空白
④ 以 "<相对路径>\u0000<内容>\u0000" 顺序拼接（路径在前，内容在后）
⑤ 对拼串取 sha256，结果写成 "sha256:<hex>"
```

规则：空文件也参与（保留路径）；文件缺失不报错，只影响该条不参与。**路径计入拼接，因此重命名 `reference/` 下的文件也算内容变更**（hash 会变，触发卡片重建）——这是有意的：引用路径会出现在卡片证据里，路径变了说明文档结构变了。

**已知风险（写入文档，不自欺）**：脚本变更不会触发卡片重建。若某次脚本改动实际扩大了技能能力范围（比如新增了对某种输入的支持），卡片会滞后。兜底靠 §9.3 的 `skill:intent` 观测、§11 的误选率与用户手动「重建索引」，不靠自动检测。

---

## 7. 生成后的两道自检

不花模型调用，生成后立刻跑。

### 7.1 可支撑性（判定算法）

不靠「看关键词对不对」，靠**引用必须能在原文中找到**。

**模型输出**：`evidence` 字段（见 §3.1），每条是一个原文引用片段。

**校验算法**：

```
输入：卡片 evidence、模块原文全文 source

1. 规范化两方：CRLF→LF，连续空白折叠为单空格，去首尾空白
2. 对每条 quote：
   a. 长度必须 6–80 字（太短无意义，太长是复制粘贴）
   b. normalized(quote) 必须是 normalized(source) 的子串
   c. 不命中 → 该条 evidence 无效
3. 通过条件（全部满足）：
   - evidence.when 至少 1 条有效
   - 有效 evidence.examples ≥ ceil(examples.size / 2)
   - 至少 1 条有效 quote 落在「非模板章节」里：
     取其所在章节的标题，不在黑名单 {流程, 硬约束, 输出格式, 它不做什么, 常见问题}；
     若模块存在「何时使用 / 适用场景 / 触发条件」章节，则该条 quote 必须来自其中之一
4. 不通过 → 重试 1 次（提示「只引用原文里真实存在的句子」）
   仍不通过 → FAILED（计入 §4.2 的尝试次数）
```

**判定单元是「章节归属」，不是「引用行首」**：早期写的是「quote 不以 `## ` 开头」，那会把正常段落里的引用误杀（原文段落首行本身就带 `## ` 的情况不罕见）。改成看章节标题属于哪一类。

**`source` 的范围**：与 §6.1 的 `source_hash` 完全一致（`MODULE.md` + `SKILL.md` + `reference/**/*`），不含 `script/**`。校验必须用索引任务传入的那一份快照，不要在写入时重新读盘——否则文件在校验与写入之间被改，会出现「卡片声称的引用在新版本里不存在」。

**多文件下的章节归属**：

`source` 是多个文件拼起来的，但章节归属不能跨文件算。规则：

```
1. quote 必须是「某一个文件」规范化文本的子串，而不是拼接结果的子串
2. 命中文件按路径字典序取第一个（实际很少重名重句），并上报 `ambiguous=1`（写入口：`index:done` 的 `ambiguous=` 字段，不在 §7.1 另开日志）
3. 章节 = 该文件内 quote 之前最近的 `## ` 标题（没有则视为「文件头」）
4. 文件头视为非模板章节，但要过黑名单（见上）才有效
```

如果只对拼串做子串匹配，一段跨两个文件边界的文字会被误认为合法引用。

**为什么用「引用子串」而不是「关键词命中」**：关键词可以做同义改写、可以拼接，校验器无法判断语义；子串匹配是唯一能机器判定、且不依赖额外模型的写法。

**为什么要求百分比而不是全部**：要求每条 example 都有引用会逼模型把示例写成原文摘抄，反而丢失「用户会怎么说」的语言（那些话本来就不在文档里）。半数是有依据的下限：`when` 必预有，示例允许一半是自然语言改写。

**不要求引用来自「兄弟模块描述」**：证据只认本模块文件。引用兄弟模块的描述说明模型在写对比而不是在写自己。

### 7.2 碰撞度

用本地 embedder 计算新卡片与所有已启用模块向量的最高余弦：

| 结果 | 处理 |
|---|---|
| ≤ 0.85 | 通过 |
| > 0.85 | 重试 1 次（提示「强调与 <id> 的区别」）；撞多个时取余弦最高的那个作为提示对象，同分时取 id 字典序首个 |
| 重试后仍 > 0.85 | 标 `collide`，置信度封顶 MEDIUM |

**被禁用模块的卡片也参与碰撞度计算**（不参与路由向量，但参与预检）。理由：「禁用 → 重新启用」是常见操作，如果碰撞检查时忽略禁用卡片，重新启用时才会发现两张卡撞在一起，而那时用户已经在用了。

与路由向量的区别要写清：

| 卡片情况 | 参与路由向量 | 参与碰撞预检（阻断） |
|---|---|---|
| `INDEXED`（`collide=false`） | 是 | 是 |
| `INDEXED`（`collide=true`） | 是 | 是 |
| 已禁用但卡片存在 | 否 | 是（理由见上） |
| `STALE` | 否 | **否** |
| `MISSING` / `FAILED` / `UNINDEXED` / `INDEXING` | 否 | 否 |

**`STALE` 不参与碰撞预检**：它的文本描述的是旧版本内容，拿它判断「新卡像不像旧描述」会把一个已经偏离现实的向量当成邻居，得到假碰撞。重建完成后它直接转 `INDEXED`，那时才参与。

**重试后的取舍（T3）**：

```
重试通过（新卡余弦 ≤ 0.85）
  → 采用新卡，原子覆盖旧卡（临时文件 + rename）
  → 卡片文本与向量同时替换，source_hash / card_check 用新值
  → 旧卡不保留副本

重试仍撞（> 0.85）
  → 新结果的最高余弦 cos_new 与旧卡记录的 collide_cos 比较
  → 若已有与当前 hash 相符、且 **未标 collide** 的旧卡：丢弃新结果，旧卡保
    留并标 collide=true，同时写入 collide_cos = cos_new
  → 若旧卡已标 collide：取两者中余弦更小的一张（新 cos_new < 旧 collide_cos → 用新卡）；
    相等 → 保留旧卡（避免抖动）
  → 若旧卡不存在，或旧卡已 STALE（hash 不符）：采纳新卡并标 collide=true
    （有卡但封顶 MEDIUM，总优于无卡退回 description）
```

任何情况下都不允许「新旧两卡并存」：存储路径是 `<id>.json`，写入必须原子替换。

### 7.3 邻居过时

每新增一个模块，其他卡片的 `neighbors` 集合就过时。

采用**惰性重建**：新卡生成后，把受影响模块标 `neighbors_stale`；仅当它下次被选中且 `margin` 低于阈值时才重建。否则每加一个技能就要重建全部卡片，成本不可控。

---

## 8. 置信度判定

分两步：先按分数算 `raw`，再用卡片状态封顶。**封顶永远是最后一步**，这样后来人调换顺序也不会让「无卡片的模块」拿到 HIGH。

```
第 1 步 算 raw：
  reason ≠ hit（详情见下表）          → raw = LOW（短路，不看分数）
  候选数 n < 2（单候选 / 次优缺失）  → gap 无定义，按 §8.1 处理
  top1 ≥ HIGH_MIN 且 gap ≥ HIGH_GAP  → raw = HIGH
  top1 ≥ MED_MIN                     → raw = MEDIUM
  其余                                → raw = LOW

第 2 步 封顶：
  状态 ∈ {UNINDEXED, MISSING, INDEXING, STALE, FAILED}
                                     → confidence = min(raw, MEDIUM)
  INDEXED 且 collide = true          → confidence = min(raw, MEDIUM)
  INDEXED 且 collide = false         → confidence = raw
```

封顶集合必须写成「非 INDEXED 的全部状态」加上标志位，而不是枚举状态——新增状态时忘加进来，就是 C4 那类漏洞；`collide` 也不能当成新状态塞进枚举（状态表里没有它）。

**`reason` 与 `raw` 的对应（只有 `hit` 才看分数）**：

| reason | 含义 | raw |
|---|---|---|
| `hit` | 已有候选过线 | 按分数算（下面三条） |
| `below_min` | top1 低于 `MIN_SCORE` | LOW |
| `margin` | 候选差距不足（历史值，当前产出少） | LOW |
| `empty` | 没有可路由模块 | LOW |
| `intent_filtered` | 候选被类型过滤光 | LOW |
| `no_butler` | 选了「无管家」 | LOW |
| `no_vector` | embedder 不可用或没向量 | LOW |
| `error` | 路由抛异常 | LOW |

`min` 的语义：MEDIUM 封顶只会把 HIGH 降为 MEDIUM，不会把 LOW 抬成 MEDIUM。

### 8.1 单候选：gap 虚高

`RouteLog` 里现在有一句：次优缺失时 `margin = 1f`。**这个值不能当 `gap` 用**。

只有一个候选时，「差距 1.0」没有任何信息量：top1 只有 0.46 也满足 0.46 ≥ 0.45 且 0.46 − 0 = 0.46 ≥ 0.10，直接判 HIGH。而「只有一个模块被启用」是常见情形（用户只装了一个技能）。

所以：

```
候选数 n < 2（或 second 缺失 / second ≤ 0）
  → gap = null（日志里打 gap=-）
  → 不参与「gap ≥ HIGH_GAP」判断
  → HIGH 需要额外条件：top1 ≥ HIGH_MIN_SOLO（待定，建议 0.60）且卡片状态 = INDEXED

**单候选 `HIGH_MIN_SOLO` 与双候选 `HIGH_MIN` 的关系（撞车点 #2）**：双候选有 gap 对照，可用较低的 `HIGH_MIN`（0.45）+ `HIGH_GAP`；单候选**没有对照**，只能单看 top1，因此门槛更严（`HIGH_MIN_SOLO` 0.60，不看 gap）。两者不是取 min/max 的组合，而是**按候选数走不同分支**：n<2 走 SOLO 分支，n≥2 走 MIN+GAP 分支。
  → 否则 top1 ≥ MED_MIN 就是 MEDIUM，不打成 HIGH
  → top1 < MED_MIN 则为 LOW
```

阈值待定同 §8：先打标不判定，拿分布再定 `HIGH_MIN_SOLO`。

待定数值（先只打标不判定，跑 3–5 天拿分布再定）：

| 常量 | 当前 | 说明 |
|---|---|---|
| `MIN_SCORE` | 0.45 | 已有，模块进入候选的下限 |
| `MIN_MARGIN` | 0.05 | 已有，语义是「次优进入候选的窗口」，**不得复用为 HIGH 判据** |
| `HIGH_GAP` | 待定（≥0.10） | 与 `MIN_MARGIN` 语义不同，必须独立常量 |
| `HIGH_MIN_SOLO` | 待定（约 0.60） | 单候选时的 HIGH 门槛，见 §8.1 |
| `MED_MIN` | 待定（约 0.30） | |

阈值与开关必须来自外部注入的 `RouteConfig`（框架无 DataStore），且日志记录 `cfg=` 指纹（`RouteConfig` 字段排序后哈希），否则改阈值后新旧数据不可比。

---

## 8.2 会话级熔断与降级位（A → B 接口，缝 1）

A 侧与 B 侧各有一堆「失败了怎么办」，但「现在是不是已经不可靠了」这个判断**只能有一处**。定在 A 侧；实现见 `SESSION.md` §4 的 `CircuitBreaker`（持久化在 DataStore）。

### 统计对象与阈值

| 项 | 值 |
|---|---|
| 计数维度 | 会话级（`HookSession`），新会话重置 |
| 统计的失败 | **只统计 A 侧可观测的两类**：`route_error`（路由抛异常）、`index_failed`（索引任务失败） |
| 阈值 | **连续 2 次**（单条消息本来只有 3 轮工具预算，等到第 3 次已经废了） |
| 熔断后半开 | **10 分钟**后放一个请求试探；成功清位，失败继续熔断 |

**为什么不计入 `remediate_failed`（BB1）**：A 侧看不到 B 侧的补救结果——**没有 B → A 通道**。硬要计入，就得让 B 回写会话状态，那会毁掉「B 无状态」这条约束。

另一个理由更实际：补救失败是**可降级**的（原文还在，用户看到的是原文），不影响后续轮能不能用；而路由/索引挂掉是**没有等价替代**的。熔断要挡的是后者。

若将来确实要计入，必须先单独提案一个 B → A 的失败信号（写入 `HookSession` 的一次性字段），不能靠现有接口偷偷加。

### A → B 的唯一位

```
HookSession.degraded: Boolean = false
  ├─ A 侧：熔断器在熔断期间置 true，半开成功后置 false
  ├─ B 侧：**只读**——true 则输出 OutputDegraded，false / 无此位则永不输出
  └─ 约束：B 侧不得自行计数、不得改该位、不得跳轮聚合（B-DESIGN §13）
```

### 半开的语义（BB3）

```
熔断中（degraded=true）
  └─ 距上次失败 >= 10 分钟
       → 本次请求 decision=half_open，degraded 临时按 false 处理（正常路径，不注入降级提示）
       → 成功：degrade:clear session=<id> after=<ms> via=half_open，degraded 保持 false
       → 失败：重新计时 10 分钟，degraded 回到 true
```

三点必须写死：

1. **`half_open` 期间不显示 `OutputDegraded`**——试探轮走的就是正常路径，显示"更稳妥的处理方式"会自相矛盾。
2. **`half_open` 只影响 decision 与降级位，不影响路由本身**：该选模块还选模块，该注入还注入。
3. **试探只有一次**：失败不会连续试探，重新进入 10 分钟冷却。

### 单轮降级 ≠ OutputDegraded（关键约定）

| 情形 | 表达 | 负责方 |
|---|---|---|
| 跨轮不可靠（已熔断） | `OutputDegraded` | A 侧置位，B 侧翻译成一句话 |
| 单轮格式不达标 | `FormatNotMet` | B 侧 |
| 单轮补救失败 | `RemediationFailed` | B 侧 |
| 单轮回落原文 | `OutputFallback` | B 侧 |

这一栏的目的是：**不让 B 侧自己发明「连续三次降级」这类判断**，否则 A/B 两处都会各自算一遍，结果对不上。

### 日志

```
degrade:set session=<id> reason=<route_error|index_failed> streak=2
degrade:clear session=<id> after=<ms> via=half_open
route:half_open session=<id> probe=1
route:skip reason=circuit_open
```

---

## 9. 日志

### 9.1 路由

保持现有给人读的一行不变：

```
route:score best=<id> score=… second=<id> score2=… margin=… reason=<hit|below_min|intent_filtered|…>
```

新增机器读的一行：

```
route:turn request_id=<turnId> top1=<id> top1_score=… top2_score=… gap=…
           confidence=<HIGH|MEDIUM|LOW> decision=<route|catalog|skip|fallback|error|circuit_open|half_open>
           card=<UNINDEXED|INDEXING|INDEXED|STALE|FAILED|MISSING> collide=<0|1> cfg=<hash>
```

- `turnId` 形如 `<sessionId>#<seq>`，**会话内单调**，会话切换时重置。
- `decision` 六值，`error` 用于路由本身抛异常（否则异常路径会落进 `skip`，污染统计口径）。

**与 `route:score` 的信号差异（故意保留）**：同一情形（单候选）下，`route:score` 打的是 `margin=1.000`，`route:turn` 打的是 `gap=-`。前者是历史格式，被 `SelfTest` 的 `contains` 断言依赖，不改；**统计一律以 `route:turn` 为准**，不要用 `margin` 列算 gap。

误选率用的跟随指标（下一轮开头发）：

```
route:followup prev=<上一轮选中模块 id> next=<本轮选中 id 或 -> changed=<0|1>
```

判定：上一轮选中的模块在本轮**未被选中** → `changed=1`；仍选中 → `changed=0`；本轮无选中时 `next=-`。无上一轮选中模块时不打此行。

**不要求「intent 不同」**：用 intent 作条件会漏掉「同一意图下换了模块」这类最典型的误选（两种代码技能之间来回切，intent 都是 code）。

### 9.2 索引

```
index:start id=<id> source_hash=…
index:done id=<id> len=… examples=… retry=0 ambiguous=<0|1>
index:fail id=<id> reason=<schema|grounding|collision|timeout> try=1
index:missing id=<id> reason=<absent|parse|io>
index:superseded id=<id> gen_hash=… cur_hash=…
index:vec_rebuild id=<id>
index:cancel id=<id> reason=disabled
index:write_fail id=<id> reason=<io|verify>
index:stale id=<id> reason=<hash_changed|schema_bumped|embedder_changed>
index:skip id=<id> reason=<already|disabled|rate_limited>
index:coverage indexed=<n> capped=<n> total=<n> collide=<n> disabled=<n>
card:collide id=<id> with=<id1,id2> cos=<最好那条> ambiguous=<0|1>
```

**`index:coverage` 字段口径（U1）**——必须写死，否则每人的算法都不一样：

| 字段 | 定义 |
|---|---|
| `total` | 当前**已启用**的模块数（禁用不计） |
| `indexed` | 状态 = `INDEXED` 的数量（**含** `collide=true`） |
| `collide` | 其中 `collide=true` 的数量 |
| `capped` | 因卡片原因被限在 ≤MEDIUM 的数量 = `(total − indexed) + collide` |
| `disabled` | 已禁用但卡片文件仍存在的数量（不参与路由，参与碰撞预检） |

不变式：`indexed + (total − indexed) = total`；`capped ≤ total`；覆盖率 = `indexed / total`（`total=0` 时打 `-`）。

### 9.3 技能选择观测（可选，卡片体系的对照实验）

```
skill:intent mentioned=<0|1> matched=<0|1> names=<...>
```

定计口径：只在模型输出里统计；名称出现且同一行有意图词（需要/调用/使用/按…规范/加载）才算；纯枚举式复述（「可用技能有 A、B」）不算。

---

## 10. CI 断言清单

均不需要网络与真实模型。

| # | 断言 | 位置 |
|---|---|---|
| 1 | 卡片通过 schema 校验；长度与条数在 §3.2 限制内 | 框架 |
| 2 | 卡片文本不含 `[[`、不含行首 `## ` | 框架 |
| 3 | `neighbors.id` 越界条目被剔除，不报错也不注入 | 框架 |
| 4 | `source_hash` 不符 → 转 STALE，路由退回 description | 框架 |
| 5 | `schema` 不认识 → 视为无卡片，封顶 MEDIUM | 框架 |
| 6 | UNINDEXED / STALE / FAILED 三种状态路由都能正常出结果 | 框架 |
| 7 | 同一批 fixture 卡片文本，向量化后 margin 明显大于 description 版 | Android（需 embedder） |
| 8 | 无卡片时 confidence 永不为 HIGH | 框架（可离线构造） |
| 9 | `RouteConfig` 哈希随阈值变化而变化 | 框架 |
| 10 | 卡片文本含 `[[` 时，进入注入块前被转义（或拒绝注入），且注入结果不含未转义 `[[!` | 框架 |
| 11 | `disabled` 卡片不参与路由打分，但参与碰撞度预检 | 框架（可离线构造） |
| 12 | 单候选（n<2）时 `gap` 打为 `-`，且不得因此判 HIGH；需 `top1 ≥ HIGH_MIN_SOLO` 且 `INDEXED` | 框架 |
| 13 | `INDEXING` 中 hash 变更：写入前校验失败 → 丢弃结果、**状态保持 `INDEXING`**、记 `superseded`、尝试计数重置为 0 | 框架 |
| 14 | 卡片文件缺失 → 状态 `MISSING`、路由退回 description、24h 内最多重排 1 次 | 框架 |
| 15 | `evidence` 校验：伪造引用（原文不存在）必预失败；空 examples、超长 quote 判无效 | 框架 |
| 16 | `evidence` 不计入全文 600 字，也不计入向量文本 500 字 | 框架 |
| 17 | `below_min` / `intent_filtered` / `no_butler` / `margin` 一律 `raw=LOW`，不得因分数高而判 HIGH | 框架 |
| 18 | 写卡失败（含回读校验不过）走 `FAILED` 路径并计尝试次数，不得退回 `MISSING`（防环） | 框架 |
| 19 | `QUEUED`/`INDEXING` 中禁用模块 → 任务取消，不写文件 | 框架 |
| 20 | 同一 intent 下模块切换（prev 未选中）记 `changed=1` | 框架 |
| 21 | `collide=true` 时状态仍为 `INDEXED`（卡可用），但 confidence 封顶 MEDIUM | 框架 |
| 22 | `card_check` 缺省为 1，且不参与卡片通过与否的判定 | 框架 |
| 23 | `STALE` 卡片不参与碰撞预检（构造一个与旧卡高相似的案例，不得阻断） | 框架 |
| 24 | 碰撞重试通过 → 用新卡；重试仍撞：未撞过的旧卡保留、已撞过的取余弦更小者（相等保留旧卡）；旧卡无效 → 用新卡 | 框架 |
| 25 | `index:coverage` 的 `indexed` 不含 `STALE` / `MISSING` / `FAILED`，且 `capped` 计数正确 | 框架 |
| 26 | 自动重排受限流拦下时记 `rate_limited`；手动重建与重新启用不占额度并清零计数 | 框架 |
| 27 | 半开：`decision=half_open` 期间 `degraded` 视为 false（不显示降级提示）；成功后清位 | 框架 |
| 28 | 半开失败 → 恢复 `degraded=true` 并重新计时，不连续试探 | 框架 |

**断言 7 是唯一能证明「准确率真的提升了」的断言**：固定 20 条查询，两套文本各跑一遍，存快照对比。

---

## 11. 基线与验收

卡片体系一旦启用就回不到「纯 description」（用户不愿重建）。所以**先测基线**：

| 指标 | 采集 | 用途 |
|---|---|---|
| HIGH / MEDIUM / LOW 占比 | `route:turn` | 证明卡片让 HIGH 变多 |
| `gap` 分布 | 同上 | 证明区分度提升 |
| 误选率（代理指标） | `route:followup prev=<id> next=<id|-> changed=1` 的占比（§9.1） | 证明准确率提升 |
| 卡片覆盖率 | `index:coverage indexed=<n> total=<n>`（§9.2），启用 / 禁用 / 生成完成时重算并打出 | 索引进度 |
| 索引失败率 | `index:fail` | 提示 prompt 或校验过严 |

没有这组基线，「提升准确率」只是一句话。

---

## 12. 待定

1. 卡片由哪个模型生成：主模型（质量优先）vs 专用小模型（成本优先）。当前倾向主模型——一次性成本且直接决定路由质量。
2. `HIGH_MIN` / `HIGH_GAP` / `MED_MIN` 具体数值：先只打标，3–5 天后定。
3. 卡片存储位置：内部文件 `route-card/<id>.json`（随模块卸载删除）vs Room 表。倾向文件，便于导出与排查。
4. 用户是否可编辑卡片：暂不可编辑，只提供「重建索引」。
5. 模块被禁用后卡片保留还是删除：倾向保留（重新启用时不必重新生成），但标记 `disabled` 不参与路由。

---

## 13. 实施顺序

| 步 | 内容 | 前置 | 验收 |
|---|---|---|---|
| P0 | `RouteConfig` + `Confidence` 枚举 + `route:turn` 日志 + `turnId` | 无 | 框架断言 1037 不变；日志含 `confidence` / `gap` / `decision`；**行为不变：所有请求仍走 `route`，不因 confidence 改变注入内容或模块选择**；阈值只打标不判定 |
| P1 | `routing_mode`（`route` / `catalog_all`，后者仅 DEBUG） | P0 | 默认 `route`，行为不变 |
| P2 | `SettingsProvider`（抽 13 处 `settingsStore` 直连） | 无 | `ui → data` 从 141 下降 |
| P3 | 卡片 schema + 校验器 + 状态机（纯逻辑，无模型） | P0 | 断言 1–6、8、9、11、13–20 通过（含 2：拒绝/转义 `[[`；不含 7、10，属 P5） |
| P4 | 生成任务（后台串行、持久化、退避）+ 界面提示 | P3 | `index:*` 日志可分 |
| P5 | 消费侧：向量改用卡片、文本用 `when` + `not_when` | P3、P4 | 断言 7、10 通过，基线对比成立 |
| P6 | 两道自检 + `neighbors_stale` 惰性重建 | P4 | `card:collide` 日志 |
| P7 | Local-Orchestrator 与脱敏管线（预留；`remote` 外部判断可选） | P0 | `Butler.sanitize` 预留接口 + `judge:src=` 日志，离线可退化 |

`remote` 管家降为可选：卡片体系建好后，模糊带应当显著变窄；若实测仍宽，再引入外部判断。

**P7 预留（详见 `FUTURE-UPGRADE.md` §1）**：在 `Butler` 接口上预留 `sanitize(text): SanitizeResult`（默认空实现、不脱敏），
为未来“端侧本地小模型脱敏 + 云端大模型生成”的双模型架构做准备：A 侧在 `HookRunner.withBlocks` 组上下文前对 raw text
脱敏（敏感词 → `[MASKED:TOKEN_i]` + 倒排映射），云端只见到脱敏后文本；回复里的 `[MASKED:TOKEN_i]` 在展示/落库前由本地回填。
本地不可用时回退 `SemanticButler` + 正则脱敏，L0 链路不断。

---

## 14. 与既有硬约束的关系

| 约束 | 本设计如何遵守 |
|---|---|
| 路由 miss 不兜底 | 低置信一律「不注入」，不恢复全量注入 |
| 前缀永远优先 | 前缀命中时不看置信度 |
| 框架零 Android 依赖 | 卡片解析与状态机放 `framework/`；文件读写、模型调用在外层 |
| 不允许静默失败 | 每个状态转换都有 `index:*` 日志；FAILED 在面板可见 |
| 用户输入 `[[` 转义 | 卡片文本若进入注入块，同样转义 |
| 一份快照一轮 | 卡片向量在轮次开始时取一次，轮内不变 |
| 降级位只由 A 侧写 | `HookSession.degraded` 由熔断器置位，B 侧只读（`OUTPUT.md` §4.2） |
| Notice 按归属分侧 | 输入侧（附件跳过）挂用户消息、输出侧（降级/格式/补救）挂助手消息，各最多一条，不跨侧合并（`OUTPUT.md` §4.2） |

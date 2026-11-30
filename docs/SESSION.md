# 会话状态（HookSession 扩展）设计 · 初版

状态：初版，待评审。上游是 `ROUTING.md`（A）与 `OUTPUT.md`（B），两者都引用了本文件未定义的字段。
范围：只定"跨 A/B 的会话级状态"，不动路由、卡片、记忆逻辑。

## 本文被谁引用

| 引用方 | 位置 | 用途 |
|---|---|---|
| `ROUTING.md` | §8.2 | 熔断器实现指到本文 §4 |
| `OUTPUT.md` | §4.2、§4.3 | `degraded` 位、`OutputReport.turnId` |
| `B-DESIGN.md` | §10、§13 | "B 无跨轮状态"的位由本文提供 |

---

## 0. 要解决什么

两侧文档已经引用了三个不存在的东西：

| 文档引用 | 现状 |
|---|---|
| `HookSession.turnId`（`ROUTING.md` §8、`OUTPUT.md` §4.3） | `HookSession` 没有这个字段 |
| `HookSession.degraded`（`ROUTING.md` §8.2、`OUTPUT.md` §4.2） | 没有 |
| `TurnResult.hadToolCalls`（`OUTPUT.md` B3） | `TurnResult` 没有 |

**不先定它们，A 与 B 的第一条日志就关联不起来**——两侧各自造一个 id，统计全部作废。

## 1. 现状（按代码）

- `HookSession` 是**不可变 data class，8 个字段**：`id / title / model / systemPrompt / contextBudget / activeHardModules / activeSoftModules / maxToolRounds`。
- 每轮由 `ChatViewModel` 新建一个；没有"会话"实体跨轮复用。
- 会话级持久化在 `DataStore`（`SettingsStore`），键如 `last_consolidate_at`。
- `TurnResult` 四态：`Reply / Local / Truncated / Failed`，没有"本轮是否发生工具调用"。

## 2. 原则（本文件最重要的一张表）

**不可变的 `HookSession` 与可变的会话状态，必须分开。**

| 角色 | 类型 | 生命周期 | 持有者 |
|---|---|---|---|
| `HookSession` | 不可变（本轮参数快照） | 一轮 | 框架 |
| `SessionState` | 可变 + 可持久化（turnId 序列、熔断计数） | 会话，跨轮 | **App 侧**（DataStore） |

理由：

1. `HookSession` 进入 `ChatEngine` / `HookRunner` 的签名与 1037 条断言，改它可变 = 全链路污染。
2. 熔断位需要"半开 10 分钟"这种**时间态**，放不可变对象里无意义。
3. B 侧无状态的原则（`B-DESIGN.md` §10）只允许它**读**位、不写。写的一方必须在 B 之外。

所以做法是：`App` 维护 `SessionState`，每轮读出来，**构造** `HookSession` 时把 `turnId` / `degraded` 填进去。字段本身只读。

## 3. 字段设计

### 3.1 `HookSession` 加两个字段（向后兼容）

```kotlin
data class HookSession(
    val id: String,
    …现有 8 个…
    val turnId: String? = null,      // 未接线的旧路径允许为 null
    val degraded: Boolean = false,   // 默认 false，现有断言不破
)
```

**断言规则**：两字段都有默认值 → 现有 1037 条不动；新增断言单独列（§5）。

### 3.2 `turnId`

```
格式      = "${conversationId}#${seq}"
定义      = conversationId 即 Room `conversations.id`（`ChatViewModel.conversationId`），是会话的唯一标识
            且 **`HookSession.id` 与它同值**（`ChatViewModel` 里 `HookSession(id = conversationId)`），
            所以 `turnId` 的前缀直接复用 `HookSession.id`，不另造 id
生成方    = App 侧 SessionState.turnSeq（每轮 +1；会话内单调，以 conversationId 为 key）
重启      = seq 归零，允许（撞车点 #4 说明见下）

**turnId 重启后重复怎么办（撞车点 #4）**：`turnId = conversationId#seq` **不含时间戳**，重启后 seq 归零，同一 `conversationId` 会再现 `seq=1`。对齐不靠 turnId 里的时间戳，而靠三元组 `(conversationId, 会话 created_at, seq)`——不同重启段 `created_at` 不同，所以段不重叠。若某处真需要全序唯一 id，前缀换成 `conversationId` 的创建时间戳；默认不做（无此需求）。
落库      = 与消息 id 并存，`messages.turnId`（可选列，供调试面板反查）
```

**为什么不持久化 seq**：跨重启保持序号收益极低（日志本来就是按会话读），成本是每条消息加一列 + 迁移。先用内存，真有需要再升。

**观测通道（真机测试别找错地方）**：每轮的 `turn=$turnId` 走 `Diagnostics.log("AGENT", …)`——**落 logcat，不落 `usage-*.log`**。所以拿 `usage-*.log` 做真机验证时看不到 `turn=`（会话 seq 递增/归零已由框架自测确定性覆盖）；要看它得 grep logcat 的 `AGENT` 行。usage log 里能直接看的是 `output:*` / `circuit:state` / `circuit:record` / `route:score` 这些 `UsageLog.record` 行。

**与 B6"未记录"的关系（CC1）**——两件事不同层，别混：

| 层 | 数据 | 是否落库 | 后果 |
|---|---|---|---|
| 会话标识 | `turnId` | **不落**（`messages.turnId` 列，§7 待定） | 重启后日志与消息按 `conversationId` + 时间戳对齐，不能精确到轮 |
| 可解释信息 | `OutputReport` | **不落**（`OUTPUT.md` §9） | B6 长按菜单跨会话显示"未记录" |

即：`turnId` 不落库影响的是"调试对齐"，`OutputReport` 不落库影响的是"用户可解释性"。B6 的"未记录"是后者，**不因 `turnId` 不落库而加剧**。若将来 §7-1 决定 `turnId` 落列，也只是把"对齐"变成"精确"，不改变 B6。

### 3.3 `degraded`

```
生成方    = App 侧 CircuitBreaker（DataStore 持久化，key = "circuit:${conversationId}"）
写入      = 熔断器在 连续失败 2 次时置 true；半开成功置 false
B 侧      = 只读：true 时输出 OutputDegraded（OUTPUT.md §4.2），不改位
```

## 4. 熔断器规格（A 侧唯一状态机）

| 项 | 定值 | 备注 |
|---|---|---|
| 统计对象 | `route_error` / `index_failed` | 为何是这两类，见下表后的判据 |
| 计数维度 | 会话级（`conversationId`），持久化 | 新会话从零计 |
| 阈值 | 连续 2 次 | `ROUTING.md` §8.2 |
| 半开 | 10 分钟放 1 个请求；成功清位、失败重新计时 | 半开期间 `decision=half_open`、`degraded` 视为 false |
| 存储 | `DataStore` 两项：`count` / `failAt` | 掉电不丢，避免"每次冷启动都重新熔断" |

**实现层（DD2，必须写死）**：

| 组件 | 所在层 | 触发方式 |
|---|---|---|
| `CircuitBreaker`（计数、`record`、`isDegraded`、半开计时） | **App 层**（`DataStore` 持久化） | 唯一可变状态机 |
| 卡片索引任务的失败回调 | App 层 | 直接调 `record("index_failed")` |
| 路由异常 | App 层**读返回值**，不是 try/catch | 见下 |
| 框架层（`ChatEngine` / `HookRunner`） | **只读 `HookSession.degraded`** | 不计数、不调 `record`、不持有熔断器 |

**`route_error` 怎么捕获（EE1，关键）**：路由异常**发生在框架内部**（`ButlerManager.route` 里），App 层用 try/catch 包不住它——框架早就把异常吞成返回值了：

```kotlin
// framework/butler/ButlerManager.kt:47
runCatching { current(butlerId).route(query, metas) }
    .getOrElse { RouteResult(emptyList(), "error") }   // 异常 → reason = "error"
```

所以 App 层的正确做法是：**拿到 `RouteResult` 后判断 `reason == "error"` 再 `record("route_error")`**，而不是在调用点套 try/catch。这样框架保持 fail-open 不变，统计信号由返回值带出。

**只看 `reason`，不看 `candidates`（FF1）**：`error` 与 `empty` 的 `candidates` **都为空**，无法用「候选列表是否为空」区分"路由炸了"和"没有可用候选"。判定唯一依据是字符串：

| `reason` | `candidates` | 含义 | 进熔断？ |
|---|---|---|---|
| `error` | 空 | 路由抛异常被框架吞掉 | ✅ `record("route_error")` |
| `empty` | 空 | 无可用模块（未启用/被过滤光） | ❌ 正常情况，不记 |
| `below_min` / `intent_filtered` / … | 可空可非空 | 有候选但没过线 | ❌ |

断言：**空候选且 `reason != "error"` 不算失败**。实现时若发现"用 `candidates.isEmpty()` 判失败"，那就是把 `empty` 误当 `error`，改回读 `reason`。

**两个名字是有意分开的（GG1），别当别名**：

| 名称 | 所在层 | 类型 | 取值 |
|---|---|---|---|
| `error` | 框架 | `RouteResult.reason` 的枚举值 | 与 `empty`/`below_min`/`intent_filtered` 并列 |
| `route_error` | App | 熔断器的事件名 | 传给 `CircuitBreaker.record(…)` |

映射就一条：**`RouteResult.reason == "error"` ⟺ `record("route_error")`**。`empty` / `below_min` 等其它 reason **不**映射到任何熔断事件。

**映射表放哪（HH2，别散落在多处）**：

```kotlin
// App 层，CircuitBreaker.kt 里只定义一处
val ROUTE_REASONS: Set<String> = setOf("error")

// 各调用点都引用这一张，不允许各自写字符串比较
if (route.reason in CircuitBreaker.ROUTE_REASONS) circuit.record("route_error")
```

即：熔断器整体活在 App 层，框架只读布尔 + 用 `reason` 字符串把失败带出来。

**为何统计 `route_error` / `index_failed`，而不统计补救失败（CC3 判据）**：

| 失败 | 发生层 | 能否直接触达 `CircuitBreaker` | 进统计？ |
|---|---|---|---|
| `route_error` | App（路由被包在 App 调用里） | 是 | ✅ |
| `index_failed` | App（卡片索引是 A 域后台作业） | 是，同层 | ✅ |
| `remediate_failed` | 框架 / B 域 | 否，需 B 回写 App 会话状态 | ❌（违反"B 无状态"） |

一句话判据：**失败方与熔断器同一层（App）才进统计**。

**"连续 2 次"的"连续"怎么算（撞车点 #3）**：

| 事件 | 对 streak 的作用 |
|---|---|
| `route_error` / `index_failed` | **+1** |
| 路由成功（`reason == "hit"`） | **清零** |
| `empty` / `below_min` / `intent_filtered` | **不动**（既不算失败也不算成功） |

即"连续" = 两次计数事件之间没有一次 `hit`；**中间插入 `empty` 不中断计数**。阈值 2 指 streak 达到 2 即熔断。

**与 B 侧的边界**（回扣 BB1）：B 侧的补救失败、格式失败**不进熔断**（它们可降级、不阻断后续轮）；B 侧只在 `degraded=true` 时多输出一条 Notice。

## 4.5 施工总表（四栏 · 样板）

每项改动按「改动层 / 框架可见性 / 失败判定依据 / 常量或落点」四栏列齐——这是给 B/记忆/NET 三份施工单用的统一格式样板。

| 改动 | 改动层 | 框架可见性 | 失败判定依据 | 常量 / 落点 |
|---|---|---|---|---|
| `HookSession` 加 `turnId` / `degraded` | 框架（默认值，向后兼容） | 框架只读 | — | `HookSession` 默认 `null` / `false` |
| 生成 `turnId`（`turnSeq`） | App `SessionState` | 框架拿到字符串即可 | 无（纯生成） | `SessionState.turnSeq[conversationId]` |
| `degraded` 位（`CircuitBreaker`） | App（DataStore） | 框架只读 `HookSession.degraded` | streak 达 2（§4 判据表） | `DataStore circuit:{conversationId}` |
| 记 `route_error` | App 读 `RouteResult` | 框架用 `reason` 带出 | `reason in ROUTE_REASONS` | `CircuitBreaker.ROUTE_REASONS` |
| 记 `index_failed` | App 后台索引任务 | App 直接 `record` | 任务抛异常 | `CircuitBreaker.record("index_failed")` |
| 半开 10 分钟 | App | — | `failAt + 10min` | `DataStore failAt` |
| `usage` 不入 `OutputReport` | 传输域（日志） | 不进 B 报告 | 无 | `usage:*` 日志 |

**读法**：一行 = 一个可独立提交的改动；"框架可见性"列回答"框架能不能看到 / 该看到什么"；"失败判定依据"列回答"什么信号算失败、信号长什么样"。三份施工单都该长这样。

## 5. 断言（框架侧，纯逻辑可测）

| # | 断言 | 位置 |
|---|---|---|
| S1 | 新字段缺省时，`HookSession` 构造与序列化结果不变（兼容旧调用） | 框架 |
| S2 | `turnId` 为空时，`route:turn` 的 `request_id=` 打 `-`，不崩 | 框架 |
| S3 | `degraded=true` → B 侧输出 `OutputDegraded`；`false` → 永不输出 | 框架 |
| S4 | 熔断器：第 2 次失败置位；半开成功后清位；半开失败恢复 | App（DataStore） |
| S5 | 新会话（新 `conversationId`）继承不了旧会话的 `degraded` | App |
| S6 | `turnId` 在同一 `conversationId` 内单调递增 | App |

## 6. 交叉引用要同步改的位置

| 文档 | 改动 |
|---|---|
| `ROUTING.md` §8.2 | "A 侧置位"补一句"经 `SESSION.md` §4 的熔断器" |
| `OUTPUT.md` §4.3 | `OutputReport.turnId` 改为直接取 `HookSession.turnId` |
| `OUTPUT.md` B3 | `TurnResult.hadToolCalls` 归入 B 侧（不属于本文件） |
| `B-DESIGN.md` §10 | "不维护跨轮计数" 补指针：位由 `SESSION.md` §4 提供 |

## 7. 待定

1. **`messages.turnId` 落列还是不落**：不落，调试面板用会话 + 时间对齐；落列便于反查但多一次迁移。倾向前者。
2. **`seq` 是否进 DataStore**：见 §3.2，先内存。
3. **`circuit:` 键按会话还是全局**：按会话（§4 已定）。全局熔断需要用户层提示，另议。

## 8. 实施顺序

本文件是 **B0 的前置**：

```
S1–S6 + HookSession 两字段
  → B0（OutputReport，直接读 HookSession.turnId）
  → B3（hadToolCalls，仍属 B 侧）
```

不依赖记忆单的任何一项；与 `content_kind` / `message_tags` 迁移无冲突（本文件不加 DB 迁移）。

# MyChat 技术指导书

## 总纲（Clean Architecture）

本项目依 Robert C. Martin《架构整洁之道》设计。先立原则，后给仓库映射。

**核心思路**

- 架构的目标：降低系统构建与维护的人力成本。
- 软件的两种价值：**行为**（跑起来对不对）与**架构**（好改、好读、依赖干净）。
- 依赖规则：源码依赖**由外向内**，指向业务核心（`mychat.framework`）。
- 四层架构：实体 / 用例 / 接口适配器 / 框架与驱动。
- 用接口隔离边界（如订单仓储接口 + MySQL 实现那样），把框架和数据库当作可替换的细节。

**记住三句话**：依赖指向业务核心；用接口隔离边界；把框架和数据库当作可替换的细节。

**四层 → 本仓库**

| 整洁之道 | 本仓库 | 备注 |
|---|---|---|
| 实体 | `framework/entity`（`TurnMessage`/`Notice`） | 业务核心，零 Android 依赖 |
| 用例 | `framework/chat`（`ChatTurn` 等） | 编排实体与端口 |
| 接口适配器 | app 侧 `mapper`/`ViewModel` | 只做映射，逻辑不许再长 |
| 框架与驱动 | `ui/` `data/` `db/` `net/` | 最外层，可替换 |

**"尖叫的架构"**：目录结构本身要能看出业务依赖方向——由 `scripts/arch-check.sh` 四条规则机器守护（见 §2），依赖违规进 CI 即失败。本项目的现状与目标差距已在各文档量化（`ui→data` ratchet 基线、`ChatTurn` 双组装、Facade 未做），解法是**渐进迁移 + 接缝**，不是重写。

**积木法则（乐高化）**：所有功能模块是独立可无损替换的积木，四条不可违反——

1. **接口即插槽**：任何能力（记忆存储、路由管家、文本嵌入、工具调用、技能加载）都必须有明确的 `interface`。升级或替换时**接口方法签名冻结**——想加功能只能新增接口（子接口），绝不改老接口。
2. **积木绝不交叉引用**：管家（Butler）代码不许 `import` Room；记忆（Memory）代码不许 `import` UI / Android。积木 A 需要积木 B 的数据，只能经接口参数传递，不许直接调用 B 的实现类。
3. **独立升级（零感替换）**：换实现（如 `LocalVectorRouter` → `OnnxRouter`）只需新建实现类 + 在 DI 工厂（`App.kt` 的工厂 Map）换一行；核心管线（`HookRunner`、`ChatViewModel`）一行不改。
4. **数据契约纯净**：积木间传递的 DTO / Entity 必须是纯数据类，不许携带 `Context` / `View` / `Cursor` 等与 Android 绑定的对象。

现状核验（`scripts/arch-check.sh` + 全量扫描）：framework 侧 20 个接口全部插槽化；framework 零 `android` / `androidx` / `com.simplechat` import；`ButlerRouterManager` 吃工厂 Map，装配点在 `App.kt`；`CompressionSource` / `ConsolidationSource` 返回纯数据类（`CompressionTag` / `CompressibleTag` 等）；`TagMemoryService`、`RoomMemoryDirectory`、`OnnxTextEmbedder` 等 App 侧类都只是接口的积木实例。

---

## 0. 定位

自己用 + 分享给别人用，无商业意图。
差异化不在功能多少，在模块体系 —— "这软件少了 skill"。

## 1. 产品四层与代码分层

| 产品层 | 含义 | 代码位置 | 允许依赖 Android |
|---|---|---|---|
| 人是终极干预 | 前缀、管家、设置 | ui/ directive/ | 是（最外） |
| 框架不出错 | 组包、钩子、校验、补救 | framework/ | 禁止 |
| 模块是能力 | SKILL.md / main.js | framework/sandbox + assets | 禁止 |
| 模型是大脑 | LLM 往返 | framework/core + net/ | 禁止 |

## 2. 唯一硬规则

源码依赖只能指向内层。
内层 = mychat.framework，零 Android 依赖，可纯 JVM 测试。

CI 三条断言，任一非空即失败：

    rg "import android\.|import androidx\." framework/src/main
    rg "import com\.simplechat" framework/src/main
    rg "Res\.get|R\.string" framework/src/main

反向也禁止：framework 不许依赖 app。

## 3. 内层类型：按用例生长，不建通用实体

### 3.1 为什么不照搬现有类

- UiMessage 40 个字段，ChatTurn 只读 4 个：
  id / role / content / attachments。
  其余 reasoningDone / timeline / ttftMs / tps / variantCount
  全是渲染态，timeline 还是 net.ReplyBlock。
- Attachment 12 个字段含 path（文件系统）、
  fileId/fileEndpoint/fileAccount（账号绑定）、toDataUrl()（线格式）。
- ConversationSettings 含 ModelInfo（net）、Preset（ui），
  并且调用 Res.get。

把这三个类搬进内层，等于把 Compose、文件系统、HTTP 一起搬进去。

### 3.2 三条规则

1. 一个用例一组输入。不建"通用 Message"。
2. 输出也不是 DTO。内层返回中性结构，DTO 由 net/ 映射。
3. 名字不许复用。内层用 TurnMessage；
   hook/ 里的 Message 是给 JS 模块看的线格式，两者不合并。

### 3.3 起点四个类型

| 类型 | 位置 | 内容 |
|---|---|---|
| TurnMessage | entity/ | role, text, images, attachmentTexts |
| TurnParams | entity/ | 模型 id, 思考档位, 温度, topP, maxTokens |
| ChatRequest | entity/ | system, messages, flags（中性，无 DTO） |
| Notice | entity/ | 枚举：输入侧（附件跳过原因 / 无可发送消息）、输出侧（格式未满足 / 补救失败 / 回落原文 / 降级） |

Notice 是内层唯一允许产出的"用户可见文字"，
字符串由外层用 Res.get 格式化。

**Notice 按归属分两侧，各最多一条**（`OUTPUT.md` §4.2）：

| 归属 | 成员 | 挂在哪 |
|---|---|---|
| 输入侧 | `AttachmentsSkipped`、`NoSendableMessages` | 用户消息旁 |
| 输出侧 | `FormatNotMet`、`RemediationFailed`、`OutputFallback`、`OutputDegraded` | 助手消息旁 |

不分侧就会丢信息：「附件有 2 个没发出去」与「格式未完全满足」同时成立时，合并成一条必然少说一句。

### 3.4 现存缺口

UiMessage / OutMessageDto / MessageEntity 三份表示之间零映射器，
全靠 message.copy 手搓。所以同一段组装逻辑被写了两遍
（buildRequestMessages 102 行、buildAnthropicRequestNow 100 行）。

第一个要补的映射器在 app 侧：UiMessage -> TurnMessage。
它依赖 UiMessage，属于适配器，不进 framework。

## 4. 六个端口（上限六个）

| 端口 | 职责 | 失败方式 |
|---|---|---|
| LlmPort | 一次流式往返 | 返回 Failed(retryable)，不抛 |
| HookPort | 钩子 A/B 两段 | 返回改写文本或 null |
| ModulePort | 模块调度 | 只返回意图，无权限 |
| MemoryPort | 召回 / 打标 / 奖惩 | 空召回，不抛 |
| ProfilePort | 画像与人格 | 返回默认画像 |
| NoticePort | 用户可见文字 | 返回 Notice，不返回 String |

要加第七个端口，必须先删掉一个。

## 5. 用例与渐进增强

| 层 | 用例 | 挂了会怎样 |
|---|---|---|
| L0 | ChatTurn 聊天 + 前缀 | 不该挂，挂了就是 bug |
| L1 | RouteModules 智能路由 | 降级为不注入模块 |
| L2 | InjectMemory 记忆 | 降级为无记忆 |
| L3 | ApplyProfile 画像 | 降级为默认人格 |

任一层异常 → 静默降级到下一层，绝不影响 L0。
前缀（[[!）是强制指令，命中即跳过管家。

**"静默降级"只针对单轮**，跨轮不可靠不静默：

| 范围 | 行为 | 依据 |
|---|---|---|
| 单轮（本轮某层挂了） | 静默降级，只记日志 | 本节 |
| 跨轮（连续失败已熔断） | A 侧置 `HookSession.degraded=true`，B 侧输出一条 `OutputDegraded`（"当前采用更稳妥的处理方式"） | `ROUTING.md` §8.2、`OUTPUT.md` §4.2 |

区别的理由：单轮降级用户感知不到、说了反成噪音；跨轮降级说明"这个 App 现在不太可靠"，用户有权知道。

## 6. 目录（尖叫的架构）

    framework/src/main/kotlin/mychat/framework/
      entity/      内层类型（TurnMessage 等）
      port/        六个端口
      chat/        ChatTurn 用例
      module/ hook/ memory/ profile/ butler/   已有能力
      core/ sandbox/ directive/ log/ debug/    已有基础

ui/ data/ db/ net/ 只做映射，逻辑不许再增长。

**目录里有两套"索引"，生命周期相反，不要合并**：

| | 标签记忆 | 技能路由卡 |
|---|---|---|
| 位置 | `framework/memory/` + Room 三张表 | `framework/embedding/` + `route-card/<id>.json` |
| 生长 | 每轮自动生长、会衰减归档 | 一次性生成、`source_hash` 变化才重建 |
| 文档 | `MEMORY.md` / `MEMORY-PLAN.md` | `ROUTING.md` |
| 共性 | 都产出"注入上下文"，都在框架层做，零 Android 依赖 | 同左 |

## 7. 验证分层

| 层 | 手段 | 何时 |
|---|---|---|
| 1 纯函数 | JUnit | 每次 CI |
| 2 假依赖组装 | 手写假端口 | 每次 CI |
| 3 Robolectric | Room / VM / Mapper | 每次 CI |
| 4 录制回放 | fixture | 每次 CI |
| 5 装包 | 真机 | 只验视觉 / 平台 / 模型能力 / 性能 |

装包前必须回答三问：能用 1-4 验吗？属于四类里哪类？有替代手段吗？

## 8. 负面清单（已放弃，别再提）

- 严格 Clean Architecture 全量接口（20-30 个）
- 状态切片成 StateFlow
- 让模型声明 [[!USED]]（0/6 成功）
- SKILL.md 全文进向量（8/8 -> 6/8）
- 端侧小 LLM（350MB-1GB）
- 模型按需下载（暂缓，内置 bge-small 24MB）
- 情绪权重 / 睡眠巩固（保留构思）

## 9. 迁移顺序（不改功能，只搬家）

| 步 | 内容 | 验收 |
|---|---|---|
| 1 | entity/ 四个类型 + UiMessage -> TurnMessage 映射器 | 断言不减、CI 绿 |
| 2 | port/ 六端口，现有实现反向适配 | 同上 |
| 3 | ChatTurn 合并两份请求组装 | 两份重复消失，一条断言覆盖两通道 |
| 4 | 附件整理改返回 Notice，不再写 VM 字段 | 内层不再出现 UI 状态 |
| 5 | InjectMemory / ApplyProfile 拆出 | 各层可独立降级验证 |

每步只搬一个用例。装包只在视觉 / 平台 / 模型能力变化时做。

## 10. 隐私与安全（预留）

> 详见 `FUTURE-UPGRADE.md` §1（双脑架构 / Local-Orchestrator）。当前 v1.x **不写码**，只在端口上预留。

- 小模型负责**本地隐私过滤与路由**，确保大模型（云端）只接收脱敏后的意图与上下文：
  预留 `Butler.sanitize(text): SanitizeResult`（默认空实现），A 侧在 `HookRunner.withBlocks` 组上下文前脱敏
  （敏感词 → `[MASKED:TOKEN_i]` + 倒排映射），云端回复里的 `[MASKED:TOKEN_i]` 展示/落库前本地回填。
- 与铁律一致：脱敏是新增一个**端口方法**，不打破“依赖由外向内”；本地不可用时回退 `SemanticButler` + 正则，
  L0 链路不断。

---

## 11. 底层框架封版（Core v1.0）

> 2026-12 封版。底层框架已达生产级，此后**核心逻辑冻结，进入 UI 阶段**。
> 核心逻辑 = framework/ 全部源码 + App 侧管线编排（ChatViewModel 的请求组装段）。
> UI、视觉、皮肤、音效不在冻结范围。

### 11.1 已包含的能力

| 能力 | 位置 | 说明 |
|---|---|---|
| 双通道 A/B 数据流 | `hook/` + `core/` | A 侧输入转义（脏指令标记 `[[!…]]` 转义后才进请求体）、B 侧输出剥离（assistant 回复过 `DirectiveEngine` 剥光指令，原文落库）；带 tool_calls 的轮次不跑钩子 B |
| 洋葱记忆模型 | `memory/` | 打标 → 滑动窗口去重召回 → 挤出窗口归档 → 按时间漂移逐层下压（L0-L4 洋葱）；摘要以 L4 极简短语封顶，压缩取数分页防 CursorWindow 溢出 |
| 四种管家路由 | `butler/` | LocalVector（端侧向量）/ Regex（规则）/ SingleModel / DualModel，经 `ButlerRouterManager` 工厂 Map 装配，接口签名冻结 |
| 多语言模块沙箱 | `hook/` + `sandbox/` | Rhino（JS）/ WebView（HTML）/ Python（预留）三引擎，同一 `GatedHostBridge` 能力闸门：权限预检 + 域名白名单 + 单次执行配额（callApi ≤ 30），越权写审计并阻断 |
| Agent 循环 | `core/` + App `net/WebToolLoop.kt` | 流式解析 tool_calls → 执行 → 结果回放 → 再请求；失败标记 INVALID_JSON 只进请求体不进打标；多轮历史下滑动窗口 + 预算裁剪稳定 |

### 11.2 已通过的全量边界排查（13 项 → 6 处修复，commit 90dd9c7）

| 隐患 | 修复 |
|---|---|
| 钩子 A/B 在主线程同步执行（WebView 5s latch / Rhino 3s 上限 → ANR） | `withContext(Dispatchers.IO)` 包裹 |
| AppToastPort 在 IO 线程弹 Toast 崩溃 | `Handler(mainLooper)` 派发主线程 |
| callApi 无上限（阻塞 HTTP 不产生 JS 指令，Rhino 墙钟拦不住死循环刷接口） | 单次执行 30 次配额，超限写审计 |
| API Key 过期轮的 ERROR 文案污染下一轮上下文 | 请求历史过滤 ERROR 消息 |
| 整标签全量拉取触发 CursorWindow 2MB 上限 | 分页取数（200/页）+ 降级 |
| force 整理 CPU 段在主线程 | `withContext(Dispatchers.Default)` |

### 11.3 封版验收（最终沙盘回放）

`TripleChainTest` 四重链路全绿：常规虚拟数据 / 极限虚拟数据（万字乱码、5 次失败工具调用、脏指令标记、30 天时间漂移压到 L4）/ 真实备份回放（simplechat-real-data.json 双通道组装一致、滑动窗口真实推进）/ **Agent 循环真实回放**（真实 SSE 流 10 个工具调用 + 残缺参数标错，多轮历史下滑动窗口与预算裁剪稳定、待回放结果一条不丢、思考过程不上请求）。

`SelfTest` 安全网关审计断言：callApi 成功 / 越权域名（domain_blocked + onSecurity 审计消息）/ 畸形 URL / 空白名单全拦 / 无 network 权限（permission_denied）/ 第 31 次配额拦截（api_quota_exceeded），全程写审计、未放行到网关。

### 11.4 冻结后的修改纪律

核心逻辑的修改必须走严格测试流程：

1. 先写/补测试（纯函数 JUnit → 假依赖组装 → Robolectric → 录制回放，四层齐备，`build.sh` 全绿才可提交）；
2. 架构四条硬规则（`arch-check.sh`）零违规；
3. 改动走 PR + CI（APK / 单测由 CI 出，本地 assembleDebug 受容器 aapt2 限制）；
4. 不得为「顺手优化」触碰冻结区；确需变更时先证明现有实现不可行，再按上述流程改。

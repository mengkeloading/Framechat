# 输入侧（A 侧）折叠与开关 · 施工单

状态：实施计划。
依据：`docs/INPUT.md`（设计稿）。
基线：框架断言 1173 条只增不减。

## 1. 不变量与前置对齐

1. 迁移编号必须 **27 → 28**（见 `B-PLAN.md` 或迁移登记表）。
2. `withBlocks` 签名不变（private），新增 `inputReport` 方法。
3. **双提示防重**：`Notice.AttachmentsSkipped` 接入时，必须收编 `imageSkipNotice`（VM:3974）。
4. **`InputReport` 不落库**：落库的只有文本对（original + processed）。

## 2. 阶段拆解

### I0：补全 B19 遗留（通用 `isError`）
- **落点**：`ToolRunner.execute`（ChatEngine.kt:134 fun interface）+ `Message` 构造（:138）。
- **判定**：`ToolRunner` 返回字符串若以 `{"INVALID_JSON":` 开头，ChatEngine 置 `Message.isError = true`。
- **序列化**：`Message.toJson()` **不输出** `is_error`（兼容 OpenAI）；由 App 侧在映射 `tool_result` 时，若 `isError` 为真则附加 `is_error: true`。
- **验收**：真实 `ToolRunner` 返回非法 JSON 时，断言 `Message.isError == true` 且请求体符合对应通道格式。

### I1：迁移 27→28
- `AppDatabase` 升级 `version = 28`，注册 `MIGRATION_27_28`。
- 建 `message_input_processing` 表（多版本、`isActive` 部分唯一索引）。
- **验收**：Robolectric 断言建表成功。

### I2：输入侧 Notice 收编
- `outgoingAttachments` 的 skip 计数构造 `Notice.AttachmentsSkipped`。
- 删除 `ChatViewModel.imageSkipNotice` 字符串状态，统一走 `MessageList.kt:648` 的渲染分支。
- **验收**：附件跳过时只出现一行 Notice。

### I3：`InputReport` 与落库逻辑
- `HookRunner` 新增 `fun inputReport(session): InputReport`（假实现）。
- **落点**：VM 在 `:1184`（hookA 执行后），若 `pendingHookAText != null`，取 `originalText = message.content`、`processedText = pendingHookAText`，写入 `message_input_processing`。
- **约束**：`pendingHookAText == null` 时不写表（无处理无折叠）。
- **验收**：数据库断言，无改写不插表，有改写插入 `isActive=1`。

### I4：UI 折叠与撤回
- `MessageList` 渲染用户消息：显示区原话，折叠区读 `message_input_processing` 的 `processedText`，二级展开读 `InputReport`。
- 撤回按钮：当前 `isActive` 置 0，用 `originalText` 重发。

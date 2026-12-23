# Learn Claude Code (Java)

s05

# TodoWrite

任务列表 · 给模型一个可更新的结构化状态

> The model tracks its progress through a TodoManager. After three rounds
> without an update, the harness adds a reminder alongside the tool results.

```
    +----------+      +-------+      +--------------+
    |   User   | ---> |  LLM  | ---> | Tools        |
    |  prompt  |      |       |      | + todo_write |
    +----------+      +---^---+      +------+-------+
                          |                 | update
                          |          +------v----------+
                          |          | TodoManager     |
                          |          | [ ] pending     |
                          |          | [>] in progress |
                          |          | [x] completed   |
                          |          +------+----------+
                          | tool_result     |
                          +-----------------+

              rounds_since_todo >= 3 -> add <reminder>
```

s01 → s02 → s03 → s04 → **s05** → s06 → ... → s20

---

## 问题

前面的循环是无状态的：每次请求只带 `messages`，模型自己不会"记着还有哪几步没做"。遇到多步任务，它容易漏步骤、重复action，或者忘了自己在干嘛。

这一章给模型加一个**可以主动更新的任务清单**：模型通过 `todo_write` 工具整表更新进度，harness 负责校验、渲染，并在它太久没更新时提醒一下。

---

## 解决方案

三块增量：

1. **SYSTEM 提示词加规划要求**：`Before starting any multi-step task, use todo_write to plan your steps. Update status as you go.`
2. **新工具 `todo_write` + `TodoManager`**：带校验的结构化状态，不是普通文本。
3. **提醒计数器 `roundsSinceTodo`**：连续 3 轮没更新 todo，就在 `tool_result` 后面塞一条 `<reminder>Update your todos.</reminder>`。

---

## 工作原理

### 第 1 步：TodoManager —— 整表更新 + 强校验

模型每次提交的是**完整列表**（不是增量 patch），`TodoManager.update()` 负责检查：

| 规则 | 报错 |
|---|---|
| `todos` 必须是列表 / JSON 数组字符串 | `todos must be a list` |
| 最多 20 条 | `Max 20 todos allowed` |
| 每项必须是对象、有非空 `content` | `todos[i] requires content` |
| `status` 只能是 `pending` / `in_progress` / `completed`（缺省 `pending`） | `todos[i] has invalid status '...'` |
| 同一时刻最多 1 个 `in_progress` | `Only one todo can be in_progress at a time` |

校验通过后整表替换 `items`，再 `render()` 成给人看的清单：

```java
String marker = switch (todo.get("status")) {
    case "in_progress" -> "[>]";
    case "completed"   -> "[x]";
    default            -> "[ ]";
};
...
"[ ] 列出所有 Java 文件"
"[>] 阅读 AgentLoop.java"
"[x] 确认模型名"
""
"(1/3 completed)"
```

Java 与 Python 的一处差别：Python 先试 `json.loads()`、再试 `ast.literal_eval()`；Java 用 Jackson `ObjectMapper` 解析 JSON 字符串（Jackson 是 Anthropic SDK 已有的传递依赖，版本由 `jackson-bom:2.21.10` 锁定，本项目不引入新依赖）。SDK 按 schema 传数组时本来就是 `List<?>`，字符串分支只是兜底，因此不需要 Python 的单引号字面量回退。

### 第 2 步：注册第 6 个工具

schema 里把约束直接告诉模型，和 `TodoManager` 的校验一一对应：

```java
tool("todo_write", "Create and manage a task list for your current coding session.",
        Map.of("todos", Map.of(
                "type", "array",
                "maxItems", 20,
                "items", Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "content", Map.of("type", "string", "minLength", 1),
                                "status", Map.of("type", "string",
                                        "enum", List.of("pending", "in_progress", "completed"))),
                        "required", List.of("content", "status")))),
        List.of("todos"))
```

`TOOL_HANDLERS` 里加一行 `"todo_write", in -> runTodoWrite(in.get("todos"))`。`runTodoWrite` 把校验异常转成 `Error: ...` 字符串回给模型，而不是让程序崩掉——**工具的错误也要作为 `tool_result` 交给模型**，它才能自我纠正。

### 第 3 步：提醒计数器

循环里多一个变量，规则只有四行：

```java
int roundsSinceTodo = 0;
...
roundsSinceTodo = usedTodo ? 0 : roundsSinceTodo + 1;
if (roundsSinceTodo >= 3) {
    results.add(ContentBlockParam.ofText(TextBlockParam.builder()
            .text("<reminder>Update your todos.</reminder>")
            .build()));
    roundsSinceTodo = 0;
}
messages.add(MessageParam.ofUserOfContentBlockParams(results));
```

三个细节：

- **`usedTodo` 的判定**：本轮任何 `tool_use` 块里出现了 `todo_write`，就归零。被权限钩子拦下的 `todo_write` 不算更新。
- **提醒是 `text` 块，不是 `tool_result`**：它和本轮的工具结果一起塞进同一条 `user` 消息（`results` 列表里先放 `tool_result`，最后追加 `text`）。
- **发完提醒也归零**：免得下一轮又立刻发一次。

### 第 4 步：钩子系统和上下文打印原样沿用

`UserPromptSubmit` / `PreToolUse` / `PostToolUse` / `Stop` 五个钩子、权限规则、逐轮请求打印都从 s04 搬过来。`todo_write` 不受路径权限规则限制，但会被 `logHook` 记录。

完整实现见 `src/main/java/com/imzdong/agent/S05TodoWrite.java`。每节课仍是独立文件，不抽公共代码。

---

## 观察上下文

结合前几节的上下文打印，这一节能看到三件新东西：

1. **SYSTEM 多了规划要求**，每轮都随请求发出。
2. **`[tool]` 从 5 个变成 6 个**，每轮都带；`tool_use` 里能看到模型提交的完整 `todos` 数组。
3. **`[todo] (当前状态)`**：每轮请求框里单独渲染 harness 侧 `TodoManager` 当前持有的任务表，逐轮对照就能看清状态什么时候变、变成什么样。注意 todo 状态本身**不发给了模型**——模型看到的是 `messages` 里的 `tool_result`；这一行只是给你观察用的。
4. **`<reminder>` 会进入 messages**：一旦触发，下一轮请求的 `[3] [user]` 里能看到 `[tool_result]` 后面跟着 `text: <reminder>Update your todos.</reminder>`。这就是 harness 往上下文里"加话"的方式——不是改模型，而是往对话里插一条消息。

---

## 试一下

```sh
./gradlew runS05
# s05 >> 输入问题，q 退出
```

试试这些 prompt：

1. `List all Java files, then read AgentLoop.java and summarize its structure`（多步任务，看它会不会先 `todo_write` 规划）
2. `Create 3 todos about cleaning up this project, then mark the first one completed`（直接观察 `## Current Tasks` 渲染）
3. `Do several small bash commands without using todo_write`（连续 3 轮后看 `<reminder>` 出现）

观察重点：模型有没有按 SYSTEM 要求先规划？状态更新时 `[>]` 是否始终只有一个？被提醒后它有没有补一次 `todo_write`？

---

## 接下来

s06 会讲上下文压缩（compact）与更完整的上下文管理策略——当 `messages` 越攒越长时，怎么在保留关键信息的前提下把它缩短。

---

## 对照 CC 源码

> 概念对照，不写具体行号。

- **结构化状态 vs 纯文本**：TodoWrite 不是让模型"在回答里列个清单"，而是给它一个带 schema 的工具 + 服务端校验的状态对象；状态可验证、可渲染、可参与后续决策。
- **软提醒而非硬拦截**：连续几轮不更新 todo 时，CC 不会报错或中断，而是把一条 `<reminder>` 插进上下文——用上下文引导模型，而不是用控制流打断它。
- **工具错误回传**：校验失败返回 `Error: ...` 作为 `tool_result`，模型据此重试，循环不崩。
- **整表更新**：每次提交完整列表，避免增量合并的歧义，也让状态容易校验（比如"只能有一个 in_progress"）。

**一句话**：s05 给无状态的循环加了一份"模型自己维护的待办清单"，并用一条插进上下文的提醒防止它忘记更新。

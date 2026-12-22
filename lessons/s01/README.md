# Learn Claude Code (Java)

s01

# Agent Loop

工具与执行 · One Loop Is All You Need

201 LOC · 1 个工具 · Minimal model/tool loop

> The smallest useful agent is a loop that calls the model, runs tools, and feeds results back.

`s01` → s02 → s03 → s04 → ... → s20

> *"One loop & Bash is all you need"* — 一个工具 + 一个循环 = 一个 Agent。
>
> **Harness 层**：循环 — 模型与真实世界的第一道连接。

---

## 问题

你提出了一个问题给大模型："帮我读取下我的目录下有哪些文件，并且执行 XXX.py"。

模型能输出一条 bash 命令，但输出完了就停了，它不会自己跑，也不会看到结果后继续推理。

你可以手动跑一遍，把输出粘贴回对话框，让它接着干。下一个命令出来，你再跑一遍、再贴回去。

每一个来回，你都在做中间层。而把它自动化，就是这一章要做的事。

---

## 解决方案

一个 `while (true)` 循环，模型调用工具就继续，不调用就停。整个过程只有两个信号：

| 信号 | 含义 | 循环动作 |
|---|---|---|
| `stop_reason == "tool_use"` | 模型举手说"我要用工具" | 执行 → 结果喂回去 → 继续 |
| `stop_reason != "tool_use"` | 模型说"我做完了" | 退出循环 |

---

## 工作原理

将这个过程翻译成 Java 代码。分步来看：

> SYSTEM 提示词和 Python 教材一致：`You are a coding agent at <工作目录>. Environment: <Unix/Windows 环境提示>. Use bash to solve tasks. Act, don't explain.`——带上了当前工作目录和环境说明，让模型知道 bash 在哪个 shell、哪个目录里跑。

> **观察上下文**：每一轮循环开头会打印「第 N 轮 · 发出的请求」，把这次真正发出去的 model / system / tools / messages 完整列出。system 提示词标 `[system]`、工具定义标 `[tool]`，messages 严格按加入顺序逐条打印并标 `[user]` / `[assistant]`，其中的工具块再细分为 `[tool_use]` / `[tool_result]`——注意顺序是消息被追加进列表的顺序，不是按角色归类。tools 每轮都随请求一起发出，所以逐轮都能看到同一份工具定义。输出后还会打印 `stop_reason` 和输入/输出 token 数。跑一次带工具调用的例子，你会看到 messages 从 1 条 → 3 条 → 5 条地增长，输入 token 也随之上涨——这就是「上下文」在逐轮累积。单块内容按 4000 字符截断（超出会标注总长度）。

**第 1 步**：把用户的问题作为第一条消息。

```java
List<MessageParam> messages = new ArrayList<>();
messages.add(MessageParam.ofUser(prompt));
```

**第 2 步**：将消息和工具定义一起发给 LLM。

```java
MessageCreateParams params = MessageCreateParams.builder()
        .model(MODEL)
        .system(SYSTEM)
        .messages(messages)
        .tools(TOOLS)
        .maxTokens(8000)
        .build();
Message response = client.messages().create(params);
```

**第 3 步**：追加模型回答（assistant turn），再从内容里挑出 `tool_use` 块。没调工具 → 结束。

```java
// Append assistant turn: messages.append({"role": "assistant", "content": response.content})
messages.add(response.toParam());

// tool_calls = [block for block in response.content if block.type == "tool_use"]
List<ContentBlock> toolCalls = response.content().stream()
        .filter(ContentBlock::isToolUse)
        .toList();
if (toolCalls.isEmpty()) {
    return;
}
```

**第 4 步**：执行每个 tool call，收集结果（黄色打印命令，输出只显示前 200 字符）。

```java
List<ContentBlockParam> results = new ArrayList<>();
for (ContentBlock block : toolCalls) {
    ToolUseBlock toolUse = block.asToolUse();
    Map<?, ?> input = toolUse._input().convert(Map.class);
    String command = String.valueOf(input.get("command"));
    System.out.println("\u001b[33m$ " + command + "\u001b[0m");
    String output = runBash(command);
    System.out.println(output.substring(0, Math.min(200, output.length())));
    results.add(ContentBlockParam.ofToolResult(
            ToolResultBlockParam.builder()
                    .toolUseId(toolUse.id())
                    .content(output)
                    .build()));
}
```

**第 5 步**：把工具结果作为新消息追加，回到第 2 步。

```java
messages.add(MessageParam.ofUserOfContentBlockParams(results));
```

组装为一个完整函数（即 `AgentLoop.java` 的 `agentLoop`）：

```java
public static void agentLoop(AnthropicClient client, List<MessageParam> messages) {
    while (true) {
        MessageCreateParams params = MessageCreateParams.builder()
                .model(MODEL)
                .system(SYSTEM)
                .messages(messages)
                .tools(TOOLS)
                .maxTokens(MAX_TOKENS)
                .build();
        Message response = client.messages().create(params);

        // Append assistant turn
        messages.add(response.toParam());

        // If the model didn't call a tool, we're done
        List<ContentBlock> toolCalls = response.content().stream()
                .filter(ContentBlock::isToolUse)
                .toList();
        if (toolCalls.isEmpty()) {
            return;
        }

        // Execute each tool call, collect results
        List<ContentBlockParam> results = new ArrayList<>();
        for (ContentBlock block : toolCalls) {
            ToolUseBlock toolUse = block.asToolUse();
            Map<?, ?> input = toolUse._input().convert(Map.class);
            String command = String.valueOf(input.get("command"));
            System.out.println("\u001b[33m$ " + command + "\u001b[0m");
            String output = runBash(command);
            System.out.println(output.substring(0, Math.min(200, output.length())));
            results.add(ContentBlockParam.ofToolResult(
                    ToolResultBlockParam.builder()
                            .toolUseId(toolUse.id())
                            .content(output)
                            .build()));
        }

        // Feed tool results back, loop continues
        messages.add(MessageParam.ofUserOfContentBlockParams(results));
    }
}
```

不到 40 行，这就是最小可运行的 agent harness 内核。它不是智能本身，而是让模型能持续行动的最小运行框架：模型负责决策（要不要调工具、调哪个），harness 负责执行（调了就跑、结果喂回去）。后面 19 个章节都在这个循环上叠加机制，循环本身始终不变。

---

## 试一下

> **教学 demo 提示**：代码会执行模型生成的 shell 命令。建议在一个临时测试目录中运行，避免影响你的项目文件。s03 会讲真正的权限系统。

**准备**（首次运行）：

```sh
cp .env.example .env
# 编辑 .env，填入 ANTHROPIC_AUTH_TOKEN（订阅 Key，推荐）或 ANTHROPIC_API_KEY
# 以及 MODEL_ID（默认 MiniMax-M3.1-Flash）
```

> **认证提示**：MiniMax / Anthropic 兼容端点要的是 `x-api-key` 头，而 Java SDK 3.26.0 的 `authToken()` / `apiKey()` 都发 `Authorization: Bearer`，会报 `401 invalid x-api-key`。代码因此显式设置 `x-api-key` 头——对应 Python 教材里「设了 base_url 就删掉 AUTH_TOKEN」的处理。

**运行**（交互式 REPL，对应 Python 教材的 `s01 >>`）：

```sh
./gradlew run
# s01 >> 输入问题，回车发送；输入 q 或 exit 退出
```

也可以一次性传入 prompt（跑完退出）：

```sh
./gradlew run --args="List all Java files in this directory"
```

试试这些 prompt：

1. `Create a file called hello.txt that prints "Hello, World!"`
2. `List all Java files in this directory`
3. `What is the current git branch?`

观察重点：模型什么时候调用工具（循环继续），什么时候不调用（循环结束）？

---

## 接下来

现在模型手里只有 bash 一个工具，读文件要 `cat`，写文件要 `echo ... >`，找个文件要 `find`，又丑又容易出错。

s02 Tool Use → 给它 5 个真正的工具（bash / read_file / write_file / edit_file / glob），会发生什么？模型会不会一次调用多个工具？几个工具同时跑会不会互相踩？

---

## 深入 CC 源码

> 以下内容基于 CC 源码 `src/query.ts`（1729 行）的核查。核心差异就两个：CC 不看 `stop_reason` 字段而是检查内容里有没有 tool_use 块（因为流式响应中 stop_reason 不可靠）；CC 有更多的退出路径和恢复策略做生产级保护。

**教学版的 30 行 `while True` 就是 CC 1729 行的核心。** 下面每一项都是在这个核心上叠加的保护机制。

**一、循环结构差异**

教学版检查 `response.stopReason()`。CC 不把它作为循环继续的唯一依据——流式响应中 `stop_reason` 可能还没更新但内容里已经有 `tool_use` 块了。CC 用 `needsFollowUp` 标志：接收到流式消息时（`query.ts:830-834`），只要检测到 `tool_use` 块就设为 `true`；`QueryEngine.ts` 会从 `message_delta` 捕获真实 `stop_reason` 用于其他逻辑，但 query loop 本身靠 `needsFollowUp` 决定是否继续。

```typescript
// query.ts:554-558
// stop_reason === 'tool_use' is unreliable.
// Set during streaming whenever a tool_use block arrives.
let needsFollowUp = false
```

**二、State 对象 10 字段（教学版只用 messages）**

| # | 字段 | 用途 | 对应章节 |
|---|---|---|---|
| 1 | `messages` | 当前迭代的消息数组 | s01 |
| 2 | `toolUseContext` | 工具、信号、权限上下文 | s02 |
| 3 | `autoCompactTracking` | 压缩状态追踪 | s08 |
| 4 | `maxOutputTokensRecoveryCount` | token 恢复尝试次数（上限 3） | s11 |
| 5 | `hasAttemptedReactiveCompact` | 本轮是否已尝试响应式压缩 | s08 |
| 6 | `maxOutputTokensOverride` | 8K→64K 的升级覆盖 | s11 |
| 7 | `pendingToolUseSummary` | 后台 Haiku 生成的 tool use 摘要 | s08 |
| 8 | `stopHookActive` | 停止钩子是否产生阻塞错误 | s04 |
| 9 | `turnCount` | 轮次计数（maxTurns 检查） | s01 |
| 10 | `transition` | 上一次继续原因 | s11 |

> 注：`taskBudgetRemaining`（`query.ts:291`）是 loop-local 局部变量，不在 State 上。源码注释明确写了 "Loop-local (not on State)"。

**三、多条退出和继续路径**

教学版只有 1 条退出路径（模型不调工具就结束）。生产版有多条退出和继续路径，覆盖 blocking limit、prompt too long、model error、abort、hook stop、max turns、token budget continuation、reactive compact retry 等场景。每种场景都有对应的恢复或退出策略。

**四、流式工具执行和 QueryEngine**

CC 的 `StreamingToolExecutor`（`query.ts:561`）让工具在模型还在生成时就开始并行执行（根据工具是否 concurrency-safe 决定并发或独占）。`QueryEngine.ts` 额外加了费用超限、结构化输出验证失败等保护。教学版不实现这些——目标是概念清晰，不是性能极致。

**一句话**：1729 行的 query.ts 核心就是 30 行 `while True`。所有复杂字段和退出路径都是保护机制。先理解核心循环，后面的一切自然展开。

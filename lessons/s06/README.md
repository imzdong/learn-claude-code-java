# Learn Claude Code (Java)

s06

# Subagents

子 agent · 全新上下文，只回传最终文本

> The task tool runs a second agent loop with a fresh message list. Both loops
> share the working directory, but only the final text returns to the parent
> conversation. The subagent has no task tool, so it cannot delegate again.

```
    Parent agent                    Subagent
    +------------------+            +------------------+
    | messages=[...]   |            | messages=[prompt]|
    |                  |   task     |                  |
    | tool: task       | ---------> | own agent loop   |
    |                  |            | base tools only  |
    | tool_result      | <--------- | final text       |
    +------------------+            +------------------+
```

s01 → s02 → s03 → s04 → s05 → **s06** → s07 → ... → s20

---

## 问题

父对话越聊越长，如果让它去"仔细翻一遍整个项目"，中间的工具输出和探索过程会把父上下文塞满，而且容易把主任务带偏。

能不能派一个"实习生"去干这件独立的小活儿，干完只交一份简短结论回来？

---

## 解决方案

加一个 `task` 工具，它启动**第二个 agent loop**：

| | 父 agent | 子 agent |
|---|---|---|
| `messages` | 累积的完整对话 | **只有 `[user: prompt]`**，从零开始 |
| `system` | `SYSTEM`：可以用 task 委派 | `SUB_SYSTEM`：完成任务、给出简洁结论 |
| 工具 | `BASE_TOOLS` + `task`（6 个） | 只有 `BASE_TOOLS`（5 个，**不能有 task**） |
| 返回给对方什么 | — | 只把最终文本作为 `tool_result` 返回 |

防止无限套娃的关键就一条：**子 agent 的工具清单里没有 `task`**，所以它不能再派下一层。

---

## 工作原理

### 第 1 步：抽出父子共用的工具执行函数

s04 里工具执行嵌在循环里；s06 把它抽成 `executeTool(block, handlers)`，父子循环都能调：

```java
private static String executeTool(ToolUseBlock block, Map<String, ToolHandler> handlers) {
    String blocked = triggerHooks("PreToolUse", block);
    if (blocked != null) return blocked;

    Map<?, ?> input = block._input().convert(Map.class);
    ToolHandler handler = handlers.get(block.name());
    String output;
    try {
        output = handler != null ? handler.run(input) : "Unknown: " + block.name();
    } catch (Exception e) {
        output = "Error: " + e.getMessage();
    }
    triggerHooks("PostToolUse", block, output);
    return output;
}
```

注意参数 `handlers`：父循环传 `TOOL_HANDLERS`（含 `task`），子循环传 `BASE_HANDLERS`（不含 `task`）。**同一套钩子、同一套工具实现，靠传入不同的分发表来划清权限边界。**

### 第 2 步：子循环 —— 全新 messages + 30 轮上限

```java
private static String runSubagent(String prompt) {
    System.out.println("\n\u001b[35m[Subagent started]\u001b[0m");
    List<MessageParam> messages = new ArrayList<>();
    messages.add(MessageParam.ofUser(prompt));   // 全新列表，不带父对话

    for (int turn = 1; turn <= SUB_MAX_TURNS; turn++) {
        MessageCreateParams params = MessageCreateParams.builder()
                .model(MODEL)
                .system(SUB_SYSTEM)
                .messages(messages)
                .tools(BASE_TOOLS)      // 没有 task，不能继续委派
                .maxTokens(MAX_TOKENS)
                .build();
        ...
        if (toolCalls.isEmpty()) {
            ...
            return extractText(response);   // 只回传文本
        }
        ...
    }
    return "Subagent stopped after 30 turns without a final answer.";
}
```

三个要点：

- **上下文隔离**：子 agent 完全看不到父对话，只收到 `prompt`。父对话里那些无关的历史不会污染它，它的探索过程也不会污染父对话。
- **工作目录共享**：`WORKDIR` 是同一个静态常量，所以子 agent 改的文件、跑的命令对父 agent 都可见。
- **`SUB_MAX_TURNS = 30`**：防止子 agent 卡死在循环里；超时就返回一行说明，父 agent 照样能继续。

`extractText()` 只挑 `text` 块拼成最终文本——工具调用细节不会回传：

```java
response.content().stream()
        .filter(ContentBlock::isText)
        .map(block -> block.asText().text())
        .collect(Collectors.joining("\n"));
```

### 第 3 步：父工具清单多一个 task

```java
private static final ToolUnion TASK_TOOL = tool(
        "task",
        "Run a subagent with fresh conversation context and return its final text.",
        Map.of("prompt", Map.of("type", "string", "minLength", 1)),
        List.of("prompt"));

private static final List<ToolUnion> TOOLS =
        Stream.concat(BASE_TOOLS.stream(), Stream.of(TASK_TOOL)).toList();

private static final Map<String, ToolHandler> TOOL_HANDLERS = createParentHandlers();
// BASE_HANDLERS + "task" -> runSubagent
```

父 agent 调用 `task` 时，执行的是 `runSubagent(prompt)`；它返回的最终文本被包成一条 `tool_result` 放进父 `messages`。**父对话里只多两条消息：assistant 的 `task` 调用 + user 的 `tool_result`。**

### 第 4 步：上下文打印区分两个循环

这一节的打印框加了 `[Parent]` / `[Subagent]` 前缀：

- `[Parent]` 的 `[tool]` 是 **6 个**（含 task），messages 是父对话累积的历史
- `[Subagent]` 的 `[tool]` 是 **5 个**（不含 task），messages 从 `[1] [user] <prompt>` 开始

跑一次就能亲眼看到"上下文被隔离"是什么意思。

完整实现见 `src/main/java/com/imzdong/agent/S06Subagent.java`。每节课仍是独立文件，不抽公共代码。

---

## 观察上下文

1. **`[Subagent]` 的请求框从 1 条消息起步**，无论父对话此时已经涨到多少条——这就是"fresh messages"。
2. **两边的 `[tool]` 数量不同**：父 6、子 5；子 agent 看不到 `task`，天然不能递归委派。
3. **回到父循环后**，只多了一条 `[tool_result]`，内容就是子 agent 的最终文本（紫色 `[Subagent done]` 之后那一句），中间几十轮探索全留在子循环自己的 `messages` 里，没有进父上下文。
4. `Stop` 钩子在父子循环各触发一次，分别统计各自 `messages` 里的 `tool_result` 数量。

---

## 试一下

```sh
./gradlew runS06
# s06 >> 输入问题，q 退出
```

试试这些 prompt：

1. `Use task to explore what Java files exist in this project and summarize their purpose`（看紫色 `[Subagent started]` / `[Subagent done]`，以及只回传的结论）
2. `Use the task tool to check the contents of README.md and report the model name`
3. 直接问 `List all Java files`（不用子 agent，对比上下文差异）

观察重点：子 agent 有没有去调 `task`？父对话的 messages 增长是不是只有 +2？

---

## 接下来

s07 会讲上下文压缩（compact）：当对话真的越来越长时，怎么把历史压短而不丢关键信息。子 agent 是"把探索留在别处"，压缩则是"把已经不需要的细节收起来"——两条不同的省上下文思路。

---

## 对照 CC 源码

> 概念对照，不写具体行号。

- **独立上下文**：生产级子 agent 也是自带一份全新消息列表、独立跑循环，只把结果回传给父对话；父上下文不被中间过程淹没。
- **工具子集**：通过给子 agent 更小的工具集（去掉委派类工具）防无限递归，与这里的 `BASE_TOOLS` vs `TOOLS` 是同一个机制。
- **共享工作区**：父子共享文件系统和当前目录，所以子 agent 能读代码、跑命令，产出对父 agent 可见。
- **有界执行**：轮数上限、超时、结果摘要，都是为了防止子任务失控拖住主流程。

**一句话**：s06 = 把"派个实习生去查，只交结论"做成一个 `task` 工具；靠独立 messages + 缩小工具集 + 只回传文本，实现上下文隔离。

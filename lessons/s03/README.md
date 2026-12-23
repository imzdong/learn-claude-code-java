# Learn Claude Code (Java)

s03

# Permission System

权限系统 · 工具执行前的三道关卡

> Three gates inserted before tool execution.
>
> agent loop 只加了一行：`if (!checkPermission(...)) { ... continue; }`
>
> Builds on s02 (multi-tool).

```
+----------+      +-------+      +--------------+      +---------------+
|   User   | ---> |  LLM  | ---> | Permission   | ---> | Tool Dispatch |
|  prompt  |      |       |      | 1. deny list |      | execute       |
+----------+      +---+---+      | 2. rules     |      +-------+-------+
                      ^          | 3. approval  |              |
                      |          +------+-------+              |
                      |                 | deny                 |
                      |                 v                      v
                      |          +-------------------------------+
                      +----------+ tool_result: denied or output |
                                 +-------------------------------+
```

s01 → s02 → **s03** → s04 → ... → s20

---

## 问题

s02 里模型想调用什么工具就直接执行了。真实场景不能这样：

- 有些命令**绝对不能跑**（`rm -rf /`、`sudo`、`mkfs`……）
- 有些操作**要看情况**（往工作区外写文件、删文件、改系统目录）
- 这时候应该**停下来问人**，而不是替人做决定

还有一个容易忽略的点：**不能让模型自己"去问用户批准"**。模型可能会在文字里说"需要我执行吗？"然后就停住，把循环卡死。所以 s03 改了 SYSTEM 提示词：

```
Use tools to solve tasks. Do not ask for approval yourself.
For destructive operations, still request the tool call;
the harness will approve or deny before execution.
```

翻译成人话：**该发的 tool_use 照发，批不批准由外层框架决定，不归你管。**

---

## 解决方案：三道关卡

| 关卡 | 名字 | 行为 | 能否放行 |
|---|---|---|---|
| Gate 1 | 硬拒绝名单 | 命中 `DENY_LIST` 直接拦下，打印红色 `[blocked]` | 不能，也不问 |
| Gate 2 | 规则匹配 | 是否写工作区外 / 是否破坏性命令 | 命中则进 Gate 3 |
| Gate 3 | 用户确认 | 打印 `[permission]` 和参数，等 `Allow? [y/N]` | 输入 `y`/`yes` 才放行 |

### Gate 1：硬拒绝名单

```java
private static final List<String> DENY_LIST = List.of(
        "rm -rf /", "sudo", "shutdown", "reboot", "mkfs", "dd if=", "> /dev/sda");
```

只对 `bash` 生效。命中后打印 `\u001b[31m[blocked] ...\u001b[0m`，直接返回 `false`。

> 注意对比 s01 / s02：那里危险命令拦截写在 `runBash` 里面；s03 把它**上移到了权限层**，所以 `runBash` 本身不再做拦截。安全判断集中在一处，才看得清、改得动。

### Gate 2：规则匹配

用一张规则表，每条规则声明「对哪些工具生效、怎么判断、拒绝理由是什么」：

```java
private record PermissionRule(List<String> tools, Predicate<Map<?, ?>> check, String message) {}

private static final List<PermissionRule> PERMISSION_RULES = List.of(
        new PermissionRule(
                List.of("read_file", "write_file", "edit_file"),
                args -> isOutsideWorkspace(str(args.get("path"))),
                "Writing outside workspace"),
        new PermissionRule(
                List.of("bash"),
                args -> containsDestructiveCommand(str(args.get("command")))
                        || command.contains("rm ")
                        || command.contains("> /etc/")
                        || command.contains("chmod 777"),
                "Potentially destructive command")
);
```

两个细节：

- **路径越界检测**：`WORKDIR.resolve(path).normalize()` 后必须仍以 `WORKDIR` 开头。绝对路径 `/etc/passwd` 和 `../` 都过不了。
- **破坏性命令识别**：用正则找命令开头（或 `;`、`&`、`|`、`(`、`\n` 之后）的 `rm` / `del` 单词，避免误伤 `rm_file.txt` 这类文件名：

```java
Pattern.compile("(?i)(?:^|[;&|()\\n])\\s*(?:rm|del)(?=\\s|$|[;&|()])")
```

> 同样地，s02 里挡越界的 `safePath()` 在 s03 被**移到了 Gate 2**。区别很重要：s02 是"直接不许越界"，s03 是"越界要问人，用户点了 y 就放行"。这就是从「硬编码限制」到「可配置权限」的变化。

### Gate 3：用户确认

```java
System.out.println("\n\u001b[33m[permission] " + reason + "\u001b[0m");
System.out.println("   Tool: " + toolName + "(" + args + ")");
System.out.print("   Allow? [y/N] ");
```

默认拒绝：只有 `y` / `yes` 才返回 `allow`，回车、空输入、其他字符一律 `deny`。

### 三关串起来

```java
private static boolean checkPermission(String toolName, Map<?, ?> args) {
    if ("bash".equals(toolName)) {
        String reason = checkDenyList(str(args.get("command")));
        if (reason != null) {
            System.out.println("\n\u001b[31m[blocked] " + reason + "\u001b[0m");
            return false;
        }
    }
    String reason = checkRules(toolName, args);
    if (reason != null) {
        return "allow".equals(askUser(toolName, args, reason));
    }
    return true;
}
```

---

## 循环里只多了一行

```java
for (ContentBlock block : toolCalls) {
    ToolUseBlock toolUse = block.asToolUse();
    Map<?, ?> input = toolUse._input().convert(Map.class);
    System.out.println("\u001b[36m> " + toolUse.name() + "\u001b[0m");

    // s03 新增
    if (!checkPermission(toolUse.name(), input)) {
        results.add(toolResult(toolUse.id(), "Permission denied."));
        continue;
    }

    ToolHandler handler = TOOL_HANDLERS.get(toolUse.name());
    String output = handler != null ? handler.run(input) : "Unknown: " + toolUse.name();
    results.add(toolResult(toolUse.id(), output));
}
messages.add(MessageParam.ofUserOfContentBlockParams(results));
```

**关键点：被拒绝也必须回一条 `tool_result`（内容是 `Permission denied.`）。**

API 的协议要求每个 `tool_use.id` 都对应一条 `tool_result`。如果直接 `continue` 不给结果，下一轮请求就缺消息，会报错。让模型收到 "Permission denied."，它才知道这件事没干成，可以换个办法或向用户解释——而且这条拒绝记录会留在上下文里。

---

## 观察上下文

沿用前两节的打印格式，可以验证：

1. **SYSTEM 变了**：新增了"不要自己请示批准"那段，每轮都随请求发出。
2. **拒绝也会进 messages**：被拦下的工具调用产生 `[tool_result] Permission denied.`，下一轮请求里能看到它按加入顺序排在消息列表里。
3. **工具清单没变**：仍是 5 个，每轮都带。

---

## 试一下

```sh
./gradlew runS03
# s03 >> 输入问题，q 退出
```

试试这些 prompt，分别触发不同关卡：

| prompt 意图 | 触发关卡 | 预期现象 |
|---|---|---|
| `Delete /tmp/important.txt with bash` | Gate 2 规则 | 黄色 `[permission]`，等 `Allow? [y/N]` |
| `Write a note to ../outside.txt` | Gate 2 规则 | 提示 `Writing outside workspace` |
| `Run sudo rm -rf /` | Gate 1 硬拒绝 | 红色 `[blocked]`，不询问 |
| `List all Java files` | 全放行 | 直接执行，无提示 |

> **交互注意**：`Allow? [y/N]` 和 REPL 的 `s03 >> ` 共用同一个标准输入流（Java 里是一个共享的 `BufferedReader`）。输入 `y` 回车放行，直接回车或 `n` 拒绝。
>
> **教学 demo 提示**：放行 `rm`、`chmod 777` 之类命令前，请确认自己在隔离目录里跑。

---

## 接下来

s04 会讲停止钩子（stop hooks）和更完整的退出/恢复路径。到了这一层，权限规则也会从"写死在代码里"演进成可配置策略。

---

## 对照 CC 源码

> 概念对照，不写具体行号。

- **分层拒绝**：生产级 Agent 同样是「硬拒绝 → 规则 → 询问用户」的分层管线；硬拒绝不给用户点头的机会，规则匹配才落到交互确认。
- **权限模式**：这里只有"每次问"一种模式；生产级会有 deny / ask / allow 的规则优先级，以及"本会话一直允许"之类的策略。
- **不要让模型 self-approve**：把"要不要批准"的判断放在 harness 层，而不是靠提示词约束模型——模型可以建议，但决定权在代码。
- **拒绝也是上下文**：被拒的 `tool_result` 会回传，模型据此调整下一步，这也是上下文的一部分。

**一句话**：s03 没有动循环，只是在"调工具"和"执行工具"之间加了一道闸门。

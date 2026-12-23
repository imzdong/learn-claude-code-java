# Learn Claude Code (Java)

s04

# Hooks

钩子系统 · 循环保持干净，扩展逻辑挂到固定点位

> Hooks run callbacks at fixed points in the agent loop.
>
> s03 的 `check_permission()` 不再写死在循环里，而是变成 `PreToolUse` 上的一个钩子。

```
    User prompt
         |
         v
    UserPromptSubmit
         |
         v
    +----------+      +-------+      +------------+      +-------+
    | messages | ---> |  LLM  | ---> | PreToolUse | ---> | Tool  |
    +----------+      +---+---+      | permission |      +---+---+
         ^                | stop     | log        |          |
         |                v          +------------+          v
         |            Stop hook                         PostToolUse
         |                                               |
         +---------------- tool_result ------------------+
```

s01 → s02 → s03 → **s04** → s05 → ... → s20

---

## 问题

s03 把权限判断硬塞进了 agent loop：

```java
if (!checkPermission(toolUse.name(), input)) { ... }
```

如果再想加「记录每次工具调用」「输出太大时告警」「结束时统计调用次数」「用户输入进来先 Log 一下」……循环就会越堆越胖，每加一个功能都要改核心代码。

这一章的目标是：**循环只负责跑，扩展点交给钩子。**

---

## 解决方案：四个点位 + 一张钩子表

| 事件 | 触发时机 | 参数 | 本节的钩子 |
|---|---|---|---|
| `UserPromptSubmit` | 用户输入进入模型之前 | `query` | `contextInjectHook`：打印工作目录 |
| `PreToolUse` | 工具执行之前 | `toolUse` | `permissionHook`（权限）+ `logHook`（日志） |
| `PostToolUse` | 工具执行之后 | `toolUse, output` | `largeOutputHook`：超 10 万字符告警 |
| `Stop` | 循环准备退出时 | `messages` | `summaryHook`：统计本会话工具调用次数 |

核心机制只有两个函数：

```java
@FunctionalInterface
private interface Hook {
    String run(Object... args);
}

private static final Map<String, List<Hook>> HOOKS = new HashMap<>();

private static void registerHook(String event, Hook callback) {
    HOOKS.computeIfAbsent(event, key -> new ArrayList<>()).add(callback);
}

private static String triggerHooks(String event, Object... args) {
    for (Hook callback : HOOKS.getOrDefault(event, List.of())) {
        String result = callback.run(args);
        if (result != null) {
            return result;   // 非 null 即短路
        }
    }
    return null;
}
```

**约定**：回调返回 `null` 表示"放行 / 没事"；返回非空字符串表示"拦下"或"强制继续"。

> Python 的 `*args` 在 Java 里用 `Object...` 承接，各回调自己按位置转型（如 `(ToolUseBlock) args[0]`）。这样一张表就能装下参数签名各不相同的钩子。

### 注册顺序很重要

```java
static {
    registerHook("UserPromptSubmit", S04Hooks::contextInjectHook);
    registerHook("PreToolUse", S04Hooks::permissionHook);   // 先跑权限
    registerHook("PreToolUse", S04Hooks::logHook);          // 再跑日志
    registerHook("PostToolUse", S04Hooks::largeOutputHook);
    registerHook("Stop", S04Hooks::summaryHook);
}
```

`triggerHooks` 是**短路**的：`permissionHook` 拦下后，`logHook` 根本不会执行。所以把"可能拦截"的钩子放在前面。

---

## 工作原理

### 第 1 步：权限逻辑搬成钩子

s03 的 `check_permission()` 几乎原样搬进 `permissionHook`，只是返回类型从 `boolean` 变成 `String`：

```java
private static String permissionHook(Object... args) {
    ToolUseBlock block = (ToolUseBlock) args[0];
    Map<?, ?> input = block._input().convert(Map.class);
    String name = block.name();

    if ("bash".equals(name)) {
        String command = str(input.get("command"));
        for (String pattern : DENY_LIST) {
            if (command.contains(pattern)) {
                System.out.println("\n\u001b[31m[blocked] '" + pattern + "'\u001b[0m");
                return "Permission denied by deny list";   // 拦截
            }
        }
        ...
    }
    ...
    return null;   // 放行
}
```

注意 s04 的 `DENY_LIST` 比 s03 少了一项 `"> /dev/sda"`——这是教材的改动，照搬即可。

### 第 2 步：几个"只观察不拦截"的钩子

```java
private static String logHook(Object... args) {
    ToolUseBlock block = (ToolUseBlock) args[0];
    ...
    System.out.println("\u001b[90m[HOOK] " + block.name() + "(" + preview + ")\u001b[0m");
    return null;   // 永远放行
}
```

`largeOutputHook`、`contextInjectHook`、`summaryHook` 也都是 `return null`。它们只是把「观察 / 统计 / 告警」挂进来，不需要碰循环。

### 第 3 步：循环里只留一行调用

s03 vs s04：

```java
// s03：写死权限判断
if (!checkPermission(toolUse.name(), input)) {
    results.add(toolResult(toolUse.id(), "Permission denied."));
    continue;
}

// s04：触发钩子，拿拦截理由
String blocked = triggerHooks("PreToolUse", toolUse);
if (blocked != null) {
    results.add(toolResult(toolUse.id(), blocked));
    continue;
}
```

执行完之后多一行 `PostToolUse`：

```java
triggerHooks("PostToolUse", toolUse, output);
```

没有工具调用、准备退出时触发 `Stop`：

```java
String force = triggerHooks("Stop", messages);
if (force != null) {          // Stop 钩子可以塞一条 user 消息逼循环继续
    messages.add(MessageParam.ofUser(force));
    continue;
}
printTurnEnd(turn, response);
return;
```

用户输入刚进来时触发 `UserPromptSubmit`（在 `history.add(...)` 之前）。

**整体效果**：循环本身不再含任何权限、日志、统计代码。要加新功能，只需要写一个回调 + 一行 `registerHook`。

完整实现见 `src/main/java/com/imzdong/agent/S04Hooks.java`。每节课仍是独立文件，不抽公共代码。

---

## 观察上下文

1. **被钩子拦下时，`tool_result` 的内容变了**：s03 固定是 `Permission denied.`，s04 是钩子返回的具体理由（`Permission denied by deny list` / `Permission denied by user`），会按加入顺序留在 messages 里。
2. **Stop 钩子的"强制继续"**：如果某个 `Stop` 钩子返回非空字符串，框架会把它作为一条 `user` 消息追加进 `messages`，再跑一轮——可以在日志里看到 messages 又多了一条。
3. **SYSTEM 恢复简洁版**：s04 改回 `Use tools to solve tasks. Act, don't explain.`（s03 那段"不要自己请示批准"移除了）。

---

## 试一下

```sh
./gradlew runS04
# s04 >> 输入问题，q 退出
```

观察控制台：

- 每次输入后先出现灰色 `[HOOK] UserPromptSubmit: working in ...`
- 每次工具调用前出现灰色 `[HOOK] bash([...])`（前提是权限钩子放行）
- 命中危险命令时出现红色 `[blocked]`，且**没有** `[HOOK] log` 输出——这就是短路
- 一轮问答结束时出现灰色 `[HOOK] Stop: session used N tool calls`

试试这些 prompt：

1. `List all Java files in this directory`
2. `Use bash to run: sudo rm -rf /`（Gate 1 红灯，验证短路）
3. `Delete /tmp/foo.txt`（权限询问；输入 `n` 拒绝）

---

## 接下来

s05 会进入更完整的上下文管理与恢复策略。钩子这个「固定点位 + 回调表」的模式会反复出现，是后面很多机制的骨架。

---

## 对照 CC 源码

> 概念对照，不写具体行号。

- **事件驱动**：生产级 Agent 把 hook 做成可配置事件（UserPromptSubmit / PreToolUse / PostToolUse / Stop / Notification 等），外部脚本或配置都能挂进来，不必改核心循环。
- **短路与阻塞**：`PreToolUse` 返回非空即阻止工具执行，和这里的约定一致；`Stop` 返回内容可以阻止会话结束、逼模型继续干活。
- **可观测性**：日志、统计、告警这类横切关注点最适合做钩子——它们不该污染主流程。
- **注册顺序**：多个钩子挂同一事件时，执行顺序即注册顺序，拦截型钩子应放前面。

**一句话**：s04 把 s03 的 if 判断抽成了「事件 + 回调表」，循环回到最干净的样子。

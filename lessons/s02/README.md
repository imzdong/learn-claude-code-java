# Learn Claude Code (Java)

s02

# Tool Use

工具与执行 · 五个工具 + 一张分发表

> The agent loop from s01 does not change. This lesson adds four tools and a dispatch map.
>
> **Key insight**：循环不变，变的只是「注册了哪些工具」和「怎么把 tool_use 分派给对应函数」。

```
+----------+      +-------+      +--------------------------+
|   User   | ---> |  LLM  | ---> | Tool Dispatch            |
|  prompt  |      |       |      | bash       -> runBash    |
+----------+      +---+---+      | read_file  -> runRead    |
                      ^          | write_file -> runWrite   |
                      |          | edit_file  -> runEdit    |
                      +----------+ glob       -> runGlob    |
                      tool_result+--------------------------+
```

s01 → **s02** → s03 → ... → s20

---

## 问题

s01 里模型只有一个工具 `bash`。读文件要 `cat`，写文件要 `echo ... >`，找个文件要 `find`，又丑又容易出错。更麻烦的是，模型生成的命令可能写到工作区外面去。

这一章解决两件事：

1. **给模型更趁手的工具**：读 / 写 / 改 / 找文件各一个专用工具。
2. **让工具调用可分派**：不再写死 `runBash(...)`，而是按工具名查表调用。

---

## 解决方案

| 工具 | 作用 | 关键点 |
|---|---|---|
| `bash` | 执行 shell 命令 | 沿用 s01：危险命令拦截 + 120s 超时 |
| `read_file` | 读文件 | 可选 `limit`，超出部分折叠成一行提示 |
| `write_file` | 写文件 | 自动创建父目录 |
| `edit_file` | 精确替换一次 | 只替换**第一处**，用下标拼接而非正则 |
| `glob` | 按模式找文件 | `**` 递归；结果最多 200 条；默认跳过隐藏文件 |

所有文件工具都必须过 `safePath()`：解析后的路径必须仍在 `WORKDIR` 内，挡住 `../` 越狱。

---

## 工作原理

### 第 1 步：循环还是那个循环

s01 的 `while(true)` 一个字没改。唯一变化在工具执行这一行：

```java
// s01：写死只调 bash
output = runBash(String.valueOf(input.get("command")));

// s02：按工具名查分发表
ToolHandler handler = TOOL_HANDLERS.get(toolUse.name());
String output = handler != null ? handler.run(input) : "Unknown: " + toolUse.name();
```

这就是整节课的核心：**循环结构不变，工具从"一个硬编码调用"变成"一张可增长的分发表"**。

### 第 2 步：五个工具定义（TOOLS）

s01 是 1 个工具，s02 是 5 个。Java SDK 里用 builder 拼 schema，抽了个小 helper 避免重复：

```java
private static ToolUnion tool(String name, String description,
                              Map<String, Object> properties, List<String> required) {
    Tool.InputSchema.Properties.Builder props = Tool.InputSchema.Properties.builder();
    properties.forEach((key, value) -> props.putAdditionalProperty(key, JsonValue.from(value)));
    return ToolUnion.ofTool(Tool.builder()
            .name(name)
            .description(description)
            .inputSchema(Tool.InputSchema.builder()
                    .properties(props.build())
                    .required(required)
                    .build())
            .build());
}
```

工具清单里 `bash` 还是老样子，新增四个：

```java
tool("read_file", "Read file contents.",
        Map.of("path", Map.of("type", "string"),
               "limit", Map.of("type", "integer")), List.of("path")),
tool("write_file", "Write content to a file.",
        Map.of("path", Map.of("type", "string"),
               "content", Map.of("type", "string")), List.of("path", "content")),
...
```

> `required` 只写必填字段：`read_file` 的 `limit` 就是可选的。模型看到 schema 才知道每个工具要传什么参数。

### 第 3 步：四个新函数 + safePath

`safePath()` 是所有文件工具的守门员：

```java
private static Path safePath(String p) {
    Path path = WORKDIR.resolve(p).normalize();
    if (!path.startsWith(WORKDIR)) {
        throw new IllegalArgumentException("Path escapes workspace: " + p);
    }
    return path;
}
```

`WORKDIR.resolve("/etc/passwd")` 会直接得到绝对路径，通不过 `startsWith(WORKDIR)`；`../` 也会被 `normalize()` 摊开后被挡住。

四个实现都很短，重点看 `edit_file` 的"只替换一次"：

```java
int at = text.indexOf(oldText);
if (at < 0) return "Error: text not found in " + path;
String edited = text.substring(0, at) + newText + text.substring(at + oldText.length());
```

> 用 `indexOf` + 拼接，而不是 `String.replaceFirst`——后者把第一个参数当**正则**，`oldText` 里有点号、括号就会出乱子。

`glob` 用 JDK 自带的 `PathMatcher`：

```java
PathMatcher matcher = FileSystems.getDefault().getPathMatcher("glob:" + pattern);
try (Stream<Path> paths = Files.walk(WORKDIR)) {
    matches = paths.filter(Files::isRegularFile)
            .map(p -> WORKDIR.relativize(p).toString())
            .filter(p -> !isHidden(p))
            .filter(matcher::matches)
            .sorted().toList();
}
```

`glob:**/*.java` 里的 `**` 跨目录匹配，等价于 Python `glob(..., recursive=True)`。

### 第 4 步：分发表 TOOL_HANDLERS

Python 教材写的是 `TOOL_HANDLERS[block.name](**block.input)`——靠 `**` 把字典展开成关键字参数。Java 没有这个语法，所以统一收成一个 `Map`，每个工具配一个小适配器：

```java
@FunctionalInterface
private interface ToolHandler {
    String run(Map<?, ?> input);
}

private static final Map<String, ToolHandler> TOOL_HANDLERS = Map.of(
        "bash",       in -> runBash(str(in.get("command"))),
        "read_file",  in -> runRead(str(in.get("path")), intOrNull(in.get("limit"))),
        "write_file", in -> runWrite(str(in.get("path")), str(in.get("content"))),
        "edit_file",  in -> runEdit(str(in.get("path")), str(in.get("old_text")), str(in.get("new_text"))),
        "glob",       in -> runGlob(str(in.get("pattern")))
);
```

参数名字在这里对齐：模型给的 `input` 是 `{"path": "...", "old_text": "..."}` 这样的字典，适配器负责按名字取值。

### 第 5 步：拼回完整循环

```java
for (ContentBlock block : toolCalls) {
    ToolUseBlock toolUse = block.asToolUse();
    Map<?, ?> input = toolUse._input().convert(Map.class);

    System.out.println("\u001b[33m> " + toolUse.name() + "\u001b[0m");
    ToolHandler handler = TOOL_HANDLERS.get(toolUse.name());
    String output = handler != null ? handler.run(input) : "Unknown: " + toolUse.name();
    System.out.println(output.substring(0, Math.min(MAX_PRINT_OUTPUT, output.length())));

    results.add(ContentBlockParam.ofToolResult(ToolResultBlockParam.builder()
            .toolUseId(toolUse.id())
            .content(output)
            .build()));
}
messages.add(MessageParam.ofUserOfContentBlockParams(results));
```

注意 `tool_result` 仍然以 **user** 身份追加回 `messages`——和 s01 完全一样。多个 `tool_use` 块会在同一轮里全部执行，结果一起回传。

完整实现见 `src/main/java/com/imzdong/agent/S02ToolUse.java`。课程之间**不抽公共代码**：这个文件自带环境读取、客户端创建、危险命令拦截等全部逻辑，方便单独拿去读。

---

## 观察上下文

结合 s01 的上下文笔记，这一节可以验证两件事：

1. **工具定义每轮都发**。`发出的请求` 框里 `[tool] (5 个 · 每次请求都携带)` 会一直出现——从 s01 的 1 个变成 s02 的 5 个，请求也变"重"了。
2. **messages 仍按加入顺序增长**。仍是 `user → assistant(tool_use) → user(tool_result)` 交替；这一轮如果模型一次调了 3 个工具，就会追加 3 条 `tool_use` + 1 条装着 3 个结果的 `tool_result`。

跑一次带工具调用的例子，对比 s01 和 s02 的 `输入 token`，能直观看到"工具变多 → 每次请求变大"。

---

## 试一下

```sh
./gradlew runS02
# s02 >> 输入问题，q 退出
```

一次性模式：

```sh
./gradlew runS02 --args="List all Java files in this directory"
```

试试这些 prompt：

1. `Read the first 20 lines of README.md`
2. `Create notes.txt with "Hello from s02" and then read it back`
3. `Replace "Hello" with "Hi" in notes.txt, then show the file`
4. `Find all .java files recursively`

观察重点：模型什么时候选 `bash`、什么时候选专用文件工具？一次回答里会不会同时调用多个工具？

> **教学 demo 提示**：`write_file` / `edit_file` 会真的改磁盘文件。建议在临时目录或 git 仓库里跑，方便 `git diff` 看变化。文件工具被 `safePath()` 限制在工作区内，但 `bash` 不受此限制。

---

## 接下来

s03 会加入权限系统：现在模型想干什么就干什么，生产级 Agent 需要"这个操作要不要问用户"的判断。

---

## 对照 CC 源码

> 以下是概念对照，不写具体行号——教学版的目标是概念清晰。

- **工具注册**：生产级实现把工具定义做成注册表（名称 → schema → 处理函数），和这里的 `TOOLS` + `TOOL_HANDLERS` 是同一个思路。s02 之后每章都会往这张表里加东西。
- **并发执行**：这里多个 `tool_use` 是**顺序**执行的。生产级实现会区分工具是否 concurrency-safe：只读工具可以并行，写工具要串行，避免互相踩。
- **路径安全**：`safePath()` 是最小版的沙箱。生产级还会做符号链接解析、权限检查、敏感路径黑名单等。
- **工具结果大小**：这里截断到 200 字符用于终端显示，但完整结果进上下文（s01 笔记里讲过）。生产级会做更细的压缩和摘要。

**一句话**：s02 把 s01 的"一把锤子"换成"一整套工具箱 + 一张分发表"，循环本身一行没动。

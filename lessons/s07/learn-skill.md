# 学习笔记：Skill 的完整运行周期（以 code-review 为例）

> 面向小白，按「程序从启动到回答完」的时间顺序，结合 `S07SkillLoading.java` 的代码和真实日志，把 Skill 机制讲清楚。
>
> 配套代码：`src/main/java/com/imzdong/agent/S07SkillLoading.java`
> 配套示例：`skills/code-review/SKILL.md`、`skills/pdf/SKILL.md`

---

## 先记一个比喻

**Skills 目录 = 书的目录，SKILL.md 正文 = 书的章节。**

启动时只把目录给模型，等它真的要读某一章了，才把那本书翻到那一页送进上下文。

这就是 Anthropic 官方说的 **progressive disclosure（渐进式披露）**。

---

## 阶段 0：还没启动，磁盘上长这样

`skills/code-review/SKILL.md`：

```markdown
---
name: code-review
description: Review Java source files for correctness, safety, and readability
---

# Code Review

When this skill is loaded, follow these steps:
1. Read each target Java file with `read_file`.
2. Check for: ...
3. Report findings as a short list ...
4. Do not edit files unless the user explicitly asks.
```

分两块：

- 开头 `---` 之间叫 **frontmatter（目录卡片）**：`name` 和 `description`
- 后面 `# Code Review` 起是 **正文（完整操作手册）**

---

## 阶段 1：启动扫描 —— 只记目录，不背全文

`S07SkillLoading.java:190` 在类加载时执行：

```java
private static final SkillLoader SKILL_LOADER = new SkillLoader(SKILLS_DIR);
```

`SKILLS_DIR = WORKDIR.resolve("skills")`（`:43`）。构造函数调 `scan()`（`:128`）：

1. 列出 `skills/` 下每个子目录里的 `SKILL.md`
2. 用 `parseFrontmatter()`（`:72`）切出 `---` 之间的 `name`、`description`
3. 存进 `Map<String, Skill>`，每项记 `name`、`description`、`content`（全文也存着，但**先不放进请求**）

字段回退规则：`name` 没写就用目录名；`description` 没写就用正文第一行（去掉 `# `、压缩空白）。

此时内存里：

| name | description | content |
|---|---|---|
| `code-review` | Review Java source files for correctness... | 完整文本（先留着） |
| `pdf` | Extract text and summarize PDF files | 完整文本（先留着） |

**为什么要拆两步？** 以后有 50 个技能、每个 5 千字，全塞进 system prompt 每轮都要烧掉几十万 token。只放目录，每个约 100 token。

> 注意：`scan()` 只在启动时跑一次。运行中改 `SKILL.md` 或新增技能目录，**必须重启程序**才生效。

---

## 阶段 2：拼 system prompt —— 把目录写进"说明书"

`S07SkillLoading.java:192-199`：

```java
private static String buildSystemPrompt() {
    return "You are a coding agent at " + WORKDIR + ". Environment: " + ENVIRONMENT_PROMPT
            + ". Use tools to solve tasks. Act, don't explain.\n\n"
            + "Skills available:\n" + SKILL_LOADER.catalog() + "\n\n"
            + "Use load_skill to read the full instructions when a skill applies.";
}
private static final String SYSTEM = buildSystemPrompt();
```

`catalog()`（`:169`）把每个技能压成一行 `- name: description`。于是模型拿到的"岗位说明书"里只有：

```
Skills available:
- code-review: Review Java source files for correctness, safety, and readability
- pdf: Extract text and summarize PDF files

Use load_skill to read the full instructions when a skill applies.
```

**这里没有 `# Code Review` 的步骤**。模型现在只知道「有个叫 code-review 的技能，用来审查 Java 代码，想看细节就调 `load_skill`」。

---

## 阶段 3：你提问，第 1 轮请求发出

运行：

```sh
./gradlew runS07 --console=plain --args="Load the code-review skill and tell me its steps"
```

`main()` 触发 `UserPromptSubmit` 钩子，把问题加进 `history`，调 `agentLoop(history)`（`:757`）。第 1 轮构建请求并打印（`:517-529`）：

```
[HOOK] UserPromptSubmit: working in /Users/dong/.../learn-claude-code-java

┌══════════ 第 1 轮 · 发出的请求 ══════════
│ model      : MiniMax-M3.1-Flash
│ max_tokens : 8000
│ [system]   : ... Skills available:\n- code-review: Review Java source files ...\n- pdf: ...\n\nUse load_skill ...
│ [skill] (2 个 · 目录仅摘要，完整内容按需加载) :
│   - code-review: Review Java source files for correctness, safety, and readability
│   - pdf: Extract text and summarize PDF files
│ [tool] (6 个 · 每次请求都携带) :
│   bash / read_file / write_file / edit_file / glob
│   load_skill : Load the full SKILL.md content by skill name.
│ messages (1 条 · 按加入顺序) :
│ [1] [user]
│     text: Load the code-review skill and tell me its steps
└════════════════════════════════════════════
```

模型看到的是：**目录 + 6 个工具 + 你的问题**。`load_skill` 在 `:345` 注册，schema 只有参数 `name`。

---

## 阶段 4：模型做决定 —— "我得先 load_skill"

模型读 `description`，判断「用户要 code-review 的步骤 → 描述匹配 → 调 `load_skill`」。

> **没有关键字匹配代码**，纯粹是模型读懂描述后的语言推理（官方 Anthropic 文档也明确说 skill 选择靠纯 LLM reasoning）。所以 `description` 要同时写清「做什么」和「什么时候用」，直接决定技能会不会被触发。

模型返回 `stop_reason=tool_use`：

```
│ ── 输出 response（stop_reason=tool_use, 输入 token=708, 输出 token=60）
│      tool_use: load_skill  input={name=code-review}
```

`agentLoop` 把 assistant 消息追加进 `messages`，遍历 `toolCalls`（`:548`）。

---

## 阶段 5：执行工具 —— 把全文取出来

`executeTool(toolUse)`（`:498`）三步：

1. **PreToolUse 钩子**：`logHook` 打印灰色日志
   ```
   [HOOK] load_skill([code-review])
   ```
   （`permissionHook` 只管 `bash` 和文件越界，对 `load_skill` 直接放行）
2. **查分发表**：`:360` 的 `"load_skill" -> in -> SKILL_LOADER.load(str(in.get("name")))`，调 `load("code-review")`（`:179`）：
   ```java
   Skill skill = skills.get(name);
   if (skill != null) return skill.content();   // 返回启动时存好的完整 SKILL.md
   ```
   名字不对则返回 `Error: Unknown skill 'xxx'. Available: code-review, pdf`，同样作为 `tool_result` 回给模型。
3. **PostToolUse 钩子**：内容没超 10 万字符，不告警。

然后 `agentLoop` 把输出包成 `tool_result`，作为一条 **user 消息**追加进 `messages`（`:553`）：

```java
messages.add(MessageParam.ofUserOfContentBlockParams(results));
```

---

## 阶段 6：第 2 轮请求 —— 全文这才进入上下文

循环回到顶部，`messages` 变成 3 条，关键在 `[3] [user]`：

```
┌══════════ 第 2 轮 · 发出的请求 ══════════
│ [system]   : ... Skills available: - code-review: ... - pdf: ...   ← 目录还在，没变
│ [skill] (2 个 · 目录仅摘要，完整内容按需加载) :
│ [tool] (6 个 · 每次请求都携带) :
│ messages (3 条 · 按加入顺序) :
│ [1] [user]
│     text: Load the code-review skill and tell me its steps
│ [2] [assistant]
│     [tool_use] load_skill  input={name=code-review}
│ [3] [user]
│     [tool_result] ---\nname: code-review\ndescription: Review Java source files ...
│       ---\n\n# Code Review\n\nWhen this skill is loaded, follow these steps:\n\n
│       1. Read each target Java file with `read_file`.\n
│       2. Check for:\n   - Null handling and exception swallowing\n   ...
│       4. Do not edit files unless the user explicitly asks.
└════════════════════════════════════════════
```

**这是整个 Skill 机制最核心的一瞬间**：

- 第 1 轮：system 里只有目录
- 模型主动调 `load_skill`
- 第 2 轮：`SKILL.md` 全文作为 `tool_result` 出现在 messages 里

> MiniMax 兼容端点对 prompt cache 的 token 上报口径不稳定，`输入 token` 不一定单调上涨；**看 `[tool_result]` 里有没有 `# Code Review` 正文最直观**。

---

## 阶段 7：模型按手册干活（可选后续轮次）

如果问的是 `Use the code-review skill to review S07SkillLoading.java`，加载完手册后会照着做：

```
[HOOK] load_skill([code-review])
[HOOK] glob([**/S07SkillLoading.java])
[HOOK] read_file([src/main/java/com/imzdong/agent/S07SkillLoading.java])
[HOOK] bash([...])
```

每一步仍是普通的 tool call，只是**为什么这么查、按什么清单检查**，来自刚加载进上下文的 SKILL.md。`load_skill` 本身只做一件事：**把文本送进上下文**，不会替你执行审查（官方称 Skill 是 "prompt-based context modifier"，不是可执行代码）。

---

## 阶段 8：结束

模型不再调工具，`stop_reason=end_turn`，触发 `Stop` 钩子：

```
[HOOK] Stop: session used 1 tool calls
```

`agentLoop` 返回，打印最终回答，程序退出。

---

## 时间线总览

```
磁盘 skills/code-review/SKILL.md
   │
   │ 阶段1 启动 scan()：只读 frontmatter → 存 {name, description, content}
   ▼
SYSTEM = 目录（name + description）    ← 每轮都在，约 100 token/技能
   │
   │ 阶段3 第 1 轮：SYSTEM 目录 + 6 个工具 + 你的问题
   ▼
模型读 description，决定 load_skill("code-review")      ← 阶段4
   │
   │ 阶段5 executeTool → logHook → SKILL_LOADER.load() → 返回 SKILL.md 全文
   ▼
tool_result 追加进 messages                            ← 阶段6
   │
   │ 第 2 轮：全文已在上下文里，模型照着 4 步做事
   ▼
end_turn → Stop 钩子 → 最终回答
```

---

## 三个容易混淆的点

1. **技能不是"插件代码"**：`load_skill` 只返回 markdown 文本，不改变程序行为；真正干活还是靠 `bash` / `read_file` 这些工具，只是行为受手册指导。
2. **目录常驻、正文按需**：`SYSTEM` 和 `[tool]` 每轮都带，`SKILL.md` 全文只在 `load_skill` 之后才出现在 `messages` 里。
3. **改 SKILL.md 要重启**：`scan()` 只在启动时跑一次（`:190`），运行中改文件不会自动重新扫描。

---

## 自己动手看

```sh
cd /Users/dong/WorkSpace/personal/learn-claude-code-java/learn-claude-code-java

# 标准加载流程
./gradlew runS07 --console=plain --args="Load the code-review skill and tell me its steps" | tee /tmp/s07.log

# 只看骨架
grep -E "Skills available|\[skill\] \(|\[HOOK\] load_skill|\[tool_use\] load_skill|\[tool_result\] ---|Stop:|BUILD" /tmp/s07.log
```

交互模式下还能试：

| 输入 | 看什么 |
|---|---|
| `Use the pdf skill to explain how to handle a PDF` | 换技能，看 `load_skill([pdf])` |
| `What skills are available?` | 只触发目录，不加载全文 |
| `Load a skill named nonexistent` | 错误提示 + 可用技能列表 |

新增一个技能目录 `skills/hello/SKILL.md` 后重启，`[skill]` 从 2 个变 3 个——验证扫描发生在启动时。

---

## 和前面课程的关系

| 课程 | 机制 | 归属 |
|---|---|---|
| s05 TodoWrite | `todo_write` tool | 模型主动更新的结构化状态 |
| s06 Subagent | `task` tool | 模型主动委派的子循环 |
| s07 Skill | `load_skill` tool | 模型主动拉取的操作手册 |

> **规律**：凡是「模型要主动发起的能力扩展」，几乎都做成 Tool（tool call 是模型唯一能影响外部世界的通道）；权限、日志、提醒这类「框架自己要管的事」，则交给 Hook 和 Context 操作。

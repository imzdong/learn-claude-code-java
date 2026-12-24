# Learn Claude Code (Java)

s07

# Skill Loading

技能加载 · 目录先入 system，完整内容按需加载

> The system prompt contains a catalog of skill names and descriptions.
> The model loads the full SKILL.md only when it calls load_skill.

```
    skills/                    Startup
    +------------------+       +------------------+
    | code-review/     | ----> | SkillLoader      |
    |   SKILL.md       |       | name + summary   |
    | pdf/             |       +--------+---------+
    +------------------+                |
                                 system prompt catalog

    LLM -- load_skill(name) --> full SKILL.md
     ^                              |
     +--------- tool_result --------+
```

s01 → s02 → s03 → s04 → s05 → s06 → **s07** → s08 → ... → s20

---

## 问题

想把「代码审查怎么做」「PDF 怎么提取」这类专门流程教给模型，如果全部塞进 system prompt，每轮请求都要带上所有说明，上下文很快就被占满；而且大多数任务根本用不上其中大部分。

能不能**先只告诉模型有哪些技能，等它真的要用时再给完整说明**？

---

## 解决方案：两级加载

| 阶段 | 放什么 | 放哪里 |
|---|---|---|
| 启动扫描 | 每个 `SKILL.md` 的 `name` + `description` | system prompt 的 `Skills available:` 目录 |
| 按需加载 | 对应技能完整的 `SKILL.md` 文本 | `load_skill(name)` 的 `tool_result` |

模型先看目录判断「这个任务要不要用某技能」，要的话调 `load_skill`，拿到完整步骤后再干活。

---

## 工作原理

### 第 1 步：SKILL.md 的格式

每个技能是 `skills/<名字>/SKILL.md`，开头是 YAML 风格的 frontmatter：

```markdown
---
name: code-review
description: Review Java source files for correctness, safety, and readability
---

# Code Review
When this skill is loaded, follow these steps: ...
```

本项目自带两个示例技能（`skills/code-review/SKILL.md`、`skills/pdf/SKILL.md`），可以直接跑起来观察。

### 第 2 步：SkillLoader 扫描与解析

```java
private record Skill(String name, String description, String content) {}

private static class SkillLoader {
    private final Map<String, Skill> skills = new LinkedHashMap<>();
    ...
}
```

`scan()` 用 `Files.list(root)` 找每个子目录下的 `SKILL.md`，并校验解析后的路径仍在 `skills/` 内（防 `../` 越狱）。

元数据解析（`parseFrontmatter`）：找开头 `---` 与下一个 `---` 之间的 `key: value` 行，去掉包裹引号；正文是结束标记之后的内容。

> **Java 与 Python 的差别**：Python 用 `yaml.safe_load()`；Java 版只实现了课程所需的简单 `key: value` 标量解析，**不引入新的 YAML 依赖**。这符合项目 `agent.md` 的依赖安全约定（少一个依赖就少一类 CVE 风险）。如果以后要支持嵌套 YAML，再单独评估安全版本。

字段回退规则与教材一致：

- `name` 缺省时用目录名
- `description` 缺省时用正文第一行，去掉开头的 `# ` 并压缩空白

`catalog()` 生成目录文本：

```
- code-review: Review Java source files for correctness, safety, and readability
- pdf: Extract text and summarize PDF files
```

没有技能时返回 `(no skills found)`。

### 第 3 步：目录进 system prompt

```java
private static String buildSystemPrompt() {
    return "You are a coding agent at " + WORKDIR + ". Environment: " + ENVIRONMENT_PROMPT
            + ". Use tools to solve tasks. Act, don't explain.\n\n"
            + "Skills available:\n" + SKILL_LOADER.catalog() + "\n\n"
            + "Use load_skill to read the full instructions when a skill applies.";
}
```

**重点**：system prompt 里只有目录，不含 `content`。因此第 1 轮请求的 `输入 token` 是"精简"的。

### 第 4 步：load_skill 工具

```java
tool("load_skill", "Load the full SKILL.md content by skill name.",
        Map.of("name", Map.of("type", "string")), List.of("name"))
...
"load_skill", in -> SKILL_LOADER.load(str(in.get("name")))
```

`load(name)` 命中就返回完整 `SKILL.md` 文本；不命中则返回带可用列表的错误提示：

```
Error: Unknown skill 'foo'. Available: code-review, pdf
```

这个错误同样作为 `tool_result` 回给模型，让它知道该用哪个名字。钩子和工具执行函数沿用 s06 的 `executeTool()`。

完整实现见 `src/main/java/com/imzdong/agent/S07SkillLoading.java`。每节课仍是独立文件，不抽公共代码。

---

## 观察上下文

每轮请求框里新增了 `[skill]` 区块，列出启动时扫到的技能目录（仅摘要）：

```
│ [system]   : ... Skills available:\n- code-review: ...\n- pdf: ...\n\nUse load_skill ...
│ [skill] (2 个 · 目录仅摘要，完整内容按需加载) :
│   - code-review: Review Java source files ...
│   - pdf: Extract text and summarize PDF files
│ [tool] (6 个 · 每次请求都携带) :
│   ... / load_skill : Load the full SKILL.md content by skill name.
```

跑一次带 `load_skill` 的例子，重点看：

1. **第 1 轮**：`[system]` 里只有目录，`messages` 里只有你的问题，输入 token 较小。
2. **模型调用 `load_skill`**：`[tool_use] load_skill input={name=code-review}`。
3. **下一轮**：`[tool_result]` 里出现了完整的 `SKILL.md` 正文，于是这一轮的输入 token 明显上涨——**是模型自己把所需知识"拉"进上下文的**，不是启动时全塞进去。

这就是「渐进式披露（progressive disclosure）」：先给索引，再按需取详情。

---

## 试一下

```sh
./gradlew runS07
# s07 >>
```

试试这些 prompt：

1. `Use the code-review skill to review S07SkillLoading.java`
2. `Load the pdf skill and tell me its steps`
3. `What skills are available?`（只触发目录，不加载全文）
4. `Load a skill named nonexistent`（观察错误提示和可用列表）

也可以直接改 `skills/` 下的 `SKILL.md` 或新增一个 `skills/<name>/SKILL.md`，**重启程序**即可生效——扫描发生在启动时。

---

## 接下来

s08 会讲上下文压缩（compact）：技能加载是「按需往上下文里加」，压缩则是「把已经用完的历史收起来」，两者一起构成上下文管理的两面。

---

## 对照 CC 源码

> 概念对照，不写具体行号。

- **渐进式披露**：生产级 Skill 同样只在启动时把名称和简短描述注入 system，正文（SKILL.md）由模型调用加载工具时按需读取，避免几十个技能撑爆上下文。
- **frontmatter 元数据**：`name` / `description` 放在 markdown 开头，正文是给模型的操作说明；扫描时校验路径与格式。
- **可组合的扩展**：Skill 和 Tool 是不同层次——Tool 是"能做什么"，Skill 是"某个任务该按什么流程做"，通过 `load_skill` 把流程文本带进上下文。
- **依赖最小化**：Java 版用手写标量解析代替 YAML 库，减少传递依赖与 CVE 面。

**一句话**：s07 = 启动时给目录，用到时再 `load_skill` 把完整 SKILL.md 拉进上下文，用极小的常驻成本支持任意多的技能。

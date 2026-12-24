# learn-claude-code-java

用 Java 复刻 Anthropic 官方教学项目 `learn-claude-code` 的 agent 实现。

**组织方式**：每个课程是一个**独立、可运行的单文件 Java 程序**，并作为一个独立的 git 提交。这样既能看清每节课的增量（渐进性），也能随时回到任意一节课的完整代码，最终保留最终的完成版。课程之间**不抽取公共代码**——每个文件自带所需的全部逻辑。

## 技术栈

- JDK 21 + Gradle 9.8（Kotlin DSL，`build.gradle.kts`）
- `com.anthropic:anthropic-java:3.26.0`（官方 Java SDK）
- 默认模型 `MiniMax-M3.1-Flash`：国内可直连、教学成本低；换 DeepSeek / 混元等 Anthropic 兼容端点只改环境变量
- JUnit 5（测试框架已配置，课程代码暂未使用）

## 目录

```
.
├── src/main/java/com/imzdong/agent/
│   ├── AgentLoop.java          # s01：agent loop + bash 工具
│   ├── S02ToolUse.java         # s02：五个工具 + 分发表
│   ├── S03Permission.java      # s03：三道权限关卡
│   ├── S04Hooks.java           # s04：四个点位的钩子系统
│   ├── S05TodoWrite.java       # s05：todo_write 与提醒计数
│   ├── S06Subagent.java        # s06：task 工具与独立子循环
│   ├── S07SkillLoading.java    # s07：技能目录与按需加载
│   └── S08ContextCompact.java  # s08：上下文归档/缩减/总结
├── lessons/
│   ├── s01/README.md           # 课程一说明
│   ├── s02/README.md           # 课程二说明
│   ├── s03/README.md           # 课程三说明
│   ├── s04/README.md           # 课程四说明
│   ├── s05/README.md           # 课程五说明
│   ├── s06/README.md           # 课程六说明
│   ├── s07/README.md           # 课程七说明
│   └── s08/README.md           # 课程八说明
├── skills/
│   ├── code-review/SKILL.md    # 示例技能：代码审查
│   └── pdf/SKILL.md            # 示例技能：PDF 处理
├── build.gradle.kts
├── settings.gradle.kts
├── agent.md                    # 项目强制规则（依赖安全、提交前敏感信息检查）
├── .env.example                # 环境变量模板（可提交）
├── .env                        # 本地真实配置（不提交，自己创建）
└── .githooks/pre-commit        # 提交前敏感信息扫描
```

## 快速开始

```bash
cp .env.example .env         # 然后编辑 .env，填入真实 key
./gradlew run                # s01 交互式：s01 >> 输入问题，q 退出
./gradlew runS02             # s02 交互式：s02 >> 输入问题，q 退出
./gradlew runS03             # s03 交互式：s03 >> 输入问题，q 退出（含权限确认）
./gradlew runS04             # s04 交互式：s04 >> 输入问题，q 退出（钩子系统）
./gradlew runS05             # s05 交互式：s05 >> 输入问题，q 退出（任务列表）
./gradlew runS06             # s06 交互式：s06 >> 输入问题，q 退出（子 agent）
./gradlew runS07             # s07 交互式：s07 >> 输入问题，q 退出（技能加载）
./gradlew runS08             # s08 交互式：s08 >> 输入问题，q 退出（上下文压缩）
# 一次性模式：./gradlew run --args="..." 或 ./gradlew runS02 --args="..."
```

`.env` 已被 `.gitignore` 忽略，不会进入仓库。

## 环境变量

读取顺序：**项目根目录 `.env` 优先，其次进程环境变量**。解析逻辑写在每节课自己的文件里，互不依赖。

| 变量 | 作用 |
|---|---|
| `MODEL_ID` | 模型名，优先使用（对应 Python 课程） |
| `ANTHROPIC_MODEL` | 模型名，兼容 s01 的旧写法 |
| `ANTHROPIC_AUTH_TOKEN` | 订阅 Key（MiniMax 订阅方案用这个） |
| `ANTHROPIC_API_KEY` | API Key（标准 Anthropic / MiniMax API Key 方案） |
| `ANTHROPIC_BASE_URL` | 兼容端点地址；不填时代码默认 `https://api.minimax.cn/anthropic` |

不设任何变量时默认模型为 `MiniMax-M3.1-Flash`、默认端点为 MiniMax 国内兼容地址。

> **认证注意**：MiniMax / Anthropic 兼容端点要的是 `x-api-key` 头。Java SDK 3.26.0 的 `authToken()` / `apiKey()` 都发 `Authorization: Bearer`，会报 `401 invalid x-api-key`。课程代码因此显式设置 `x-api-key` 头（对应 Python 教材里「设了 base_url 就删掉 AUTH_TOKEN」的处理）。`ANTHROPIC_AUTH_TOKEN` 和 `ANTHROPIC_API_KEY` 二选一填即可，优先前者。

## 课程列表

- [s01 — Agent Loop（单工具 bash）](lessons/s01/README.md)
- [s02 — Tool Use（五个工具 + 分发表）](lessons/s02/README.md)
- [s03 — Permission System（三道权限关卡）](lessons/s03/README.md)
- [s04 — Hooks（四个点位的钩子系统）](lessons/s04/README.md)
- [s05 — TodoWrite（任务列表与提醒计数）](lessons/s05/README.md)
- [s06 — Subagent（task 工具与独立子循环）](lessons/s06/README.md)
- [s07 — Skill Loading（技能目录与按需加载）](lessons/s07/README.md)
- [s08 — Context Compact（上下文归档、缩减与总结）](lessons/s08/README.md)

后续课程会按同样方式追加：每节课一个独立 Java 文件 + 一个独立 README + 一个独立提交。

## 项目约定

- **依赖安全**：加依赖前必须检查直接和传递依赖的 CVE，发现漏洞先升级或用 BOM 提升传递依赖。见 `agent.md`。
- **提交前检查**：`.githooks/pre-commit` 会扫描暂存区，拦截密钥、私钥、手机号、身份证号等敏感信息。克隆后执行 `git config core.hooksPath .githooks` 启用，不要用 `--no-verify` 绕过。
- **运行安全**：`bash` 工具会执行模型生成的命令，教学时建议在隔离目录运行；课程一已内置危险命令拦截。

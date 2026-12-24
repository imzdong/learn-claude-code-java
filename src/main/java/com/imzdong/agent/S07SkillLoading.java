package com.imzdong.agent;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.models.messages.ContentBlock;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageContentParam;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.Tool;
import com.anthropic.models.messages.ToolResultBlockParam;
import com.anthropic.models.messages.ToolUnion;
import com.anthropic.models.messages.ToolUseBlock;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * s07：Skill Loading —— 启动时只把技能目录（名字 + 摘要）放进 system，
 * 模型调用 load_skill 时才把完整 SKILL.md 作为 tool_result 加载进来。
 */
public class S07SkillLoading {

    private static final String DEFAULT_BASE_URL = "https://api.minimax.cn/anthropic";
    private static final Path WORKDIR = workdir();
    private static final Path SKILLS_DIR = WORKDIR.resolve("skills");
    private static final Map<String, String> DOT_ENV = loadDotEnv();
    private static final String MODEL = envOrDefault("MODEL_ID",
            envOrDefault("ANTHROPIC_MODEL", "MiniMax-M3.1-Flash"));
    private static final String ENVIRONMENT_PROMPT = isWindows()
            ? "Windows: the bash tool runs through cmd.exe; use cmd.exe syntax, not Unix Bash or PowerShell syntax, and prefer dedicated file tools for file operations"
            : "Unix-like: the bash tool runs the system shell";
    private static final long MAX_TOKENS = 8000L;
    private static final long BASH_TIMEOUT_SECONDS = 120L;
    private static final int MAX_BASH_OUTPUT = 50000;
    private static final int TRACE_PREVIEW = 4000;
    private static final BufferedReader INPUT = new BufferedReader(
            new InputStreamReader(System.in, StandardCharsets.UTF_8));
    private static AnthropicClient client;

    // -- Skill catalog --

    private record Skill(String name, String description, String content) {
    }

    /** 启动时扫描 skills/<name>/SKILL.md；按需返回完整内容。 */
    private static class SkillLoader {
        private final Path skillsDir;
        private final Map<String, Skill> skills = new LinkedHashMap<>();

        SkillLoader(Path skillsDir) {
            this.skillsDir = skillsDir;
            scan();
        }

        /** 解析开头 --- 与 --- 之间的 key: value 元数据，返回 (元数据, 正文)。 */
        private static Map<String, String> parseFrontmatter(String text) {
            String[] lines = text.split("\r?\n", -1);
            if (lines.length == 0 || !lines[0].trim().equals("---")) {
                return Map.of();
            }
            int closing = -1;
            for (int i = 1; i < lines.length; i++) {
                if (lines[i].trim().equals("---")) {
                    closing = i;
                    break;
                }
            }
            if (closing < 0) {
                return Map.of();
            }
            Map<String, String> metadata = new HashMap<>();
            for (int i = 1; i < closing; i++) {
                String line = lines[i].trim();
                int colon = line.indexOf(':');
                if (colon <= 0) {
                    continue;
                }
                String key = line.substring(0, colon).trim();
                String value = line.substring(colon + 1).trim();
                if (value.length() >= 2
                        && ((value.startsWith("\"") && value.endsWith("\""))
                        || (value.startsWith("'") && value.endsWith("'")))) {
                    value = value.substring(1, value.length() - 1);
                }
                if (!key.isEmpty()) {
                    metadata.put(key, value);
                }
            }
            return metadata;
        }

        private static String extractBody(String text) {
            String[] lines = text.split("\r?\n", -1);
            if (lines.length == 0 || !lines[0].trim().equals("---")) {
                return text.strip();
            }
            int closing = -1;
            for (int i = 1; i < lines.length; i++) {
                if (lines[i].trim().equals("---")) {
                    closing = i;
                    break;
                }
            }
            if (closing < 0) {
                return text.strip();
            }
            return String.join("\n", List.of(lines).subList(closing + 1, lines.length)).strip();
        }

        void scan() {
            skills.clear();
            Path root = skillsDir.toAbsolutePath().normalize();
            if (!Files.isDirectory(root)) {
                return;
            }
            List<Path> manifests;
            try (Stream<Path> dirs = Files.list(root)) {
                manifests = dirs.filter(Files::isDirectory)
                        .map(dir -> dir.resolve("SKILL.md"))
                        .filter(Files::isRegularFile)
                        .filter(p -> p.toAbsolutePath().normalize().startsWith(root))
                        .sorted()
                        .toList();
            } catch (IOException e) {
                System.err.println("WARN: could not scan skills: " + e.getMessage());
                return;
            }
            for (Path manifest : manifests) {
                try {
                    String content = Files.readString(manifest, StandardCharsets.UTF_8);
                    Map<String, String> metadata = parseFrontmatter(content);
                    String body = extractBody(content);

                    String name = metadata.getOrDefault("name", "").trim();
                    if (name.isEmpty()) {
                        name = manifest.getParent().getFileName().toString();
                    }
                    String description = metadata.getOrDefault("description", "").trim();
                    if (description.isEmpty()) {
                        String firstLine = body.split("\n", 2)[0];
                        description = firstLine.replaceFirst("^[# ]+", "").trim();
                    }
                    description = String.join(" ", description.split("\\s+"));
                    skills.put(name, new Skill(name, description, content));
                } catch (IOException e) {
                    System.err.println("WARN: could not read skill " + manifest + ": " + e.getMessage());
                }
            }
        }

        String catalog() {
            if (skills.isEmpty()) {
                return "(no skills found)";
            }
            return skills.values().stream()
                    .map(skill -> "- " + skill.name() + ": " + skill.description())
                    .reduce((a, b) -> a + "\n" + b)
                    .orElse("");
        }

        String load(String name) {
            Skill skill = skills.get(name);
            if (skill != null) {
                return skill.content();
            }
            String available = String.join(", ", skills.keySet());
            return "Error: Unknown skill '" + name + "'. Available: "
                    + (available.isEmpty() ? "none" : available);
        }
    }

    private static final SkillLoader SKILL_LOADER = new SkillLoader(SKILLS_DIR);

    private static String buildSystemPrompt() {
        return "You are a coding agent at " + WORKDIR + ". Environment: " + ENVIRONMENT_PROMPT
                + ". Use tools to solve tasks. Act, don't explain.\n\n"
                + "Skills available:\n" + SKILL_LOADER.catalog() + "\n\n"
                + "Use load_skill to read the full instructions when a skill applies.";
    }

    private static final String SYSTEM = buildSystemPrompt();

    // -- Tools --

    private static String runBash(String command) {
        Path outputFile = null;
        try {
            outputFile = Files.createTempFile("agent-bash-", ".log");
            Process process = new ProcessBuilder("sh", "-c", command)
                    .directory(WORKDIR.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(outputFile.toFile())
                    .start();
            if (!process.waitFor(BASH_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return "Error: Timeout (120s)";
            }
            String output = Files.readString(outputFile).strip();
            if (output.isEmpty()) {
                return "(no output)";
            }
            return output.substring(0, Math.min(MAX_BASH_OUTPUT, output.length()));
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return "Error: " + e.getMessage();
        } finally {
            if (outputFile != null) {
                try {
                    Files.deleteIfExists(outputFile);
                } catch (IOException ignored) {
                    // best-effort cleanup
                }
            }
        }
    }

    private static String runRead(String path, Integer limit) {
        try {
            List<String> lines = Files.readAllLines(WORKDIR.resolve(path).normalize(), StandardCharsets.UTF_8);
            int total = lines.size();
            if (limit != null && limit < total) {
                lines = new ArrayList<>(lines.subList(0, limit));
                lines.add("... (" + (total - limit) + " more lines)");
            }
            return String.join("\n", lines);
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    private static String runWrite(String path, String content) {
        try {
            Path file = WORKDIR.resolve(path).normalize();
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Files.writeString(file, content, StandardCharsets.UTF_8);
            return "Wrote " + content.length() + " bytes to " + path;
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    private static String runEdit(String path, String oldText, String newText) {
        try {
            Path file = WORKDIR.resolve(path).normalize();
            String text = Files.readString(file, StandardCharsets.UTF_8);
            int at = text.indexOf(oldText);
            if (at < 0) {
                return "Error: text not found in " + path;
            }
            String edited = text.substring(0, at) + newText + text.substring(at + oldText.length());
            Files.writeString(file, edited, StandardCharsets.UTF_8);
            return "Edited " + path;
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    private static String runGlob(String pattern) {
        try {
            PathMatcher matcher = FileSystems.getDefault().getPathMatcher("glob:" + pattern);
            List<String> matches;
            try (Stream<Path> paths = Files.walk(WORKDIR)) {
                matches = paths.filter(Files::isRegularFile)
                        .map(p -> WORKDIR.relativize(p).toString())
                        .filter(p -> !isHidden(p))
                        .filter(p -> matcher.matches(Path.of(p)))
                        .sorted()
                        .toList();
            }
            List<String> shown = new ArrayList<>(matches.subList(0, Math.min(200, matches.size())));
            if (matches.size() > 200) {
                shown.add("... (more matches omitted; narrow the pattern)");
            }
            return shown.isEmpty() ? "(no matches)" : String.join("\n", shown);
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    private static boolean isHidden(String relativePath) {
        for (String segment : relativePath.split("/")) {
            if (segment.startsWith(".")) {
                return true;
            }
        }
        return false;
    }

    private static ToolUnion tool(String name, String description,
                                  Map<String, ?> properties, List<String> required) {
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

    private static final List<ToolUnion> TOOLS = List.of(
            tool("bash", "Run a shell command.",
                    Map.of("command", Map.of("type", "string")), List.of("command")),

            tool("read_file", "Read file contents.",
                    Map.of("path", Map.of("type", "string"),
                            "limit", Map.of("type", "integer")), List.of("path")),

            tool("write_file", "Write content to a file.",
                    Map.of("path", Map.of("type", "string"),
                            "content", Map.of("type", "string")), List.of("path", "content")),

            tool("edit_file", "Replace exact text in a file once.",
                    Map.of("path", Map.of("type", "string"),
                            "old_text", Map.of("type", "string"),
                            "new_text", Map.of("type", "string")), List.of("path", "old_text", "new_text")),

            tool("glob", "Find files matching a glob pattern; ** matches recursively.",
                    Map.of("pattern", Map.of("type", "string")), List.of("pattern")),

            tool("load_skill", "Load the full SKILL.md content by skill name.",
                    Map.of("name", Map.of("type", "string")), List.of("name"))
    );

    @FunctionalInterface
    private interface ToolHandler {
        String run(Map<?, ?> input);
    }

    private static final Map<String, ToolHandler> TOOL_HANDLERS = Map.of(
            "bash", in -> runBash(str(in.get("command"))),
            "read_file", in -> runRead(str(in.get("path")), intOrNull(in.get("limit"))),
            "write_file", in -> runWrite(str(in.get("path")), str(in.get("content"))),
            "edit_file", in -> runEdit(str(in.get("path")), str(in.get("old_text")), str(in.get("new_text"))),
            "glob", in -> runGlob(str(in.get("pattern"))),
            "load_skill", in -> SKILL_LOADER.load(str(in.get("name")))
    );

    // -- Hooks --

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
                return result;
            }
        }
        return null;
    }

    private static final List<String> DENY_LIST = List.of(
            "rm -rf /", "sudo", "shutdown", "reboot", "mkfs", "dd if=");

    private static final Pattern DESTRUCTIVE_COMMAND_WORD =
            Pattern.compile("(?i)(?:^|[;&|()\\n])\\s*(?:rm|del)(?=\\s|$|[;&|()])");

    private static final List<String> DESTRUCTIVE = List.of("rm ", "> /etc/", "chmod 777");

    private static boolean containsDestructiveCommand(String command) {
        return DESTRUCTIVE_COMMAND_WORD.matcher(command).find();
    }

    private static boolean isOutsideWorkspace(String path) {
        return !WORKDIR.resolve(path).normalize().startsWith(WORKDIR);
    }

    private static String askUser(String toolName, Map<?, ?> args, String reason) {
        System.out.println("\n\u001b[33m[permission] " + reason + "\u001b[0m");
        System.out.println("   Tool: " + toolName + "(" + args + ")");
        System.out.print("   Allow? [y/N] ");
        try {
            String choice = INPUT.readLine();
            return choice != null && (choice.trim().equalsIgnoreCase("y")
                    || choice.trim().equalsIgnoreCase("yes")) ? "allow" : "deny";
        } catch (IOException e) {
            return "deny";
        }
    }

    private static String permissionHook(Object... args) {
        ToolUseBlock block = (ToolUseBlock) args[0];
        Map<?, ?> input = block._input().convert(Map.class);
        String name = block.name();

        if ("bash".equals(name)) {
            String command = str(input.get("command"));
            for (String pattern : DENY_LIST) {
                if (command.contains(pattern)) {
                    System.out.println("\n\u001b[31m[blocked] '" + pattern + "'\u001b[0m");
                    return "Permission denied by deny list";
                }
            }
            if (containsDestructiveCommand(command)
                    || DESTRUCTIVE.stream().anyMatch(command::contains)) {
                if (!"allow".equals(askUser(name, input, "Potentially destructive command"))) {
                    return "Permission denied by user";
                }
            }
        }
        if (List.of("read_file", "write_file", "edit_file").contains(name)) {
            if (isOutsideWorkspace(str(input.get("path")))) {
                if (!"allow".equals(askUser(name, input, "Access outside workspace"))) {
                    return "Permission denied by user";
                }
            }
        }
        return null;
    }

    private static String logHook(Object... args) {
        ToolUseBlock block = (ToolUseBlock) args[0];
        Map<?, ?> input = block._input().convert(Map.class);
        List<?> values = new ArrayList<>(input.values()).subList(0, Math.min(2, input.size()));
        String preview = str(values);
        if (preview.length() > 60) {
            preview = preview.substring(0, 60);
        }
        System.out.println("\u001b[90m[HOOK] " + block.name() + "(" + preview + ")\u001b[0m");
        return null;
    }

    private static String largeOutputHook(Object... args) {
        ToolUseBlock block = (ToolUseBlock) args[0];
        String output = str(args[1]);
        if (output.length() > 100000) {
            System.out.println("\u001b[33m[HOOK] Large output from " + block.name()
                    + ": " + output.length() + " chars\u001b[0m");
        }
        return null;
    }

    private static String contextInjectHook(Object... args) {
        System.out.println("\u001b[90m[HOOK] UserPromptSubmit: working in " + WORKDIR + "\u001b[0m");
        return null;
    }

    private static String summaryHook(Object... args) {
        @SuppressWarnings("unchecked")
        List<MessageParam> messages = (List<MessageParam>) args[0];
        int toolCount = 0;
        for (MessageParam message : messages) {
            MessageContentParam content = message.content();
            if (!content.isString()) {
                for (ContentBlockParam block : content.asContentBlockParams()) {
                    if (block.isToolResult()) {
                        toolCount++;
                    }
                }
            }
        }
        System.out.println("\u001b[90m[HOOK] Stop: session used " + toolCount + " tool calls\u001b[0m");
        return null;
    }

    static {
        registerHook("UserPromptSubmit", S07SkillLoading::contextInjectHook);
        registerHook("PreToolUse", S07SkillLoading::permissionHook);
        registerHook("PreToolUse", S07SkillLoading::logHook);
        registerHook("PostToolUse", S07SkillLoading::largeOutputHook);
        registerHook("Stop", S07SkillLoading::summaryHook);
    }

    private static String executeTool(ToolUseBlock block) {
        String blocked = triggerHooks("PreToolUse", block);
        if (blocked != null) {
            return blocked;
        }
        Map<?, ?> input = block._input().convert(Map.class);
        ToolHandler handler = TOOL_HANDLERS.get(block.name());
        String output;
        try {
            output = handler != null ? handler.run(input) : "Unknown: " + block.name();
        } catch (Exception e) {
            output = "Error: " + e.getMessage();
        }
        triggerHooks("PostToolUse", block, output);
        return output;
    }

    // -- Agent loop --

    private static void agentLoop(List<MessageParam> messages) {
        int turn = 0;
        while (true) {
            turn++;
            MessageCreateParams params = MessageCreateParams.builder()
                    .model(MODEL)
                    .system(SYSTEM)
                    .messages(messages)
                    .tools(TOOLS)
                    .maxTokens(MAX_TOKENS)
                    .build();

            printRequest(turn, messages);

            Message response = client.messages().create(params);
            messages.add(response.toParam());

            List<ContentBlock> toolCalls = response.content().stream()
                    .filter(ContentBlock::isToolUse)
                    .toList();
            if (toolCalls.isEmpty()) {
                String force = triggerHooks("Stop", messages);
                if (force != null) {
                    messages.add(MessageParam.ofUser(force));
                    continue;
                }
                printTurnEnd(turn, response);
                return;
            }

            List<ContentBlockParam> results = new ArrayList<>();
            for (ContentBlock block : toolCalls) {
                ToolUseBlock toolUse = block.asToolUse();
                String output = executeTool(toolUse);
                results.add(toolResult(toolUse.id(), output));
            }
            messages.add(MessageParam.ofUserOfContentBlockParams(results));
            printTurnEnd(turn, response);
        }
    }

    private static ContentBlockParam toolResult(String toolUseId, String content) {
        return ContentBlockParam.ofToolResult(ToolResultBlockParam.builder()
                .toolUseId(toolUseId)
                .content(content)
                .build());
    }

    /** 每轮请求：按上下文加入顺序完整打印，附带启动时的技能目录。 */
    private static void printRequest(int turn, List<MessageParam> messages) {
        System.out.println();
        System.out.println("┌══════════ 第 " + turn + " 轮 · 发出的请求 ══════════");
        System.out.println("│ model      : " + MODEL);
        System.out.println("│ max_tokens : " + MAX_TOKENS);
        System.out.println("│ [system]   : " + preview(SYSTEM));
        System.out.println("│ [skill] (" + SKILL_LOADER.skills.size() + " 个 · 目录仅摘要，完整内容按需加载) :");
        for (String line : SKILL_LOADER.catalog().split("\n", -1)) {
            System.out.println("│   " + line);
        }

        System.out.println("│ [tool] (" + TOOLS.size() + " 个 · 每次请求都携带) :");
        for (ToolUnion tool : TOOLS) {
            if (tool.isTool()) {
                Tool t = tool.asTool();
                System.out.println("│   " + t.name() + " : " + t.description().orElse(""));
            } else {
                System.out.println("│   " + tool);
            }
        }

        System.out.println("│ messages (" + messages.size() + " 条 · 按加入顺序) :");
        for (int i = 0; i < messages.size(); i++) {
            MessageParam message = messages.get(i);
            String label = message.isUser() ? "user" : message.isAssistant() ? "assistant" : "system";
            System.out.println("│ [" + (i + 1) + "] [" + label + "]");
            MessageContentParam content = message.content();
            if (content.isString()) {
                System.out.println("│     text: " + preview(content.asString()));
            } else {
                for (ContentBlockParam block : content.asContentBlockParams()) {
                    block.text().ifPresent(t -> System.out.println("│     text: " + preview(t.text())));
                    block.toolUse().ifPresent(tu -> System.out.println("│     [tool_use] " + tu.name()
                            + "  input=" + preview(String.valueOf(tu._input().asObject().orElse(Map.of())))));
                    block.toolResult().ifPresent(tr -> System.out.println("│     [tool_result] " + preview(toolResultText(tr))));
                }
            }
        }
        System.out.println("└════════════════════════════════════════════");
    }

    private static void printTurnEnd(int turn, Message response) {
        System.out.println("│");
        System.out.println("│ ── 输出 response（stop_reason=" + response.stopReason().orElse(null)
                + ", 输入 token=" + response.usage().inputTokens()
                + ", 输出 token=" + response.usage().outputTokens() + "）");
        for (ContentBlock block : response.content()) {
            block.text().ifPresent(t -> System.out.println("│      text: " + preview(t.text())));
            block.toolUse().ifPresent(tu -> {
                Map<?, ?> input = tu._input().convert(Map.class);
                System.out.println("│      tool_use: " + tu.name() + "  input=" + preview(String.valueOf(input)));
            });
        }
        System.out.println("└────────────────────────────────────────────");
    }

    private static String toolResultText(ToolResultBlockParam result) {
        return result.content()
                .map(c -> c.isString() ? c.asString() : String.valueOf(c.asBlocks()))
                .orElse("");
    }

    private static String preview(String text) {
        String oneLine = text.replace("\n", "\\n").replace("\r", "");
        return oneLine.length() <= TRACE_PREVIEW
                ? oneLine
                : oneLine.substring(0, TRACE_PREVIEW) + " … (共 " + text.length() + " 字符)";
    }

    private static String str(Object value) {
        return String.valueOf(value);
    }

    private static Integer intOrNull(Object value) {
        return value instanceof Number number ? number.intValue() : null;
    }

    private static AnthropicClient createClient() {
        AnthropicOkHttpClient.Builder builder = AnthropicOkHttpClient.builder().fromEnv();
        String baseUrl = env("ANTHROPIC_BASE_URL");
        builder.baseUrl(baseUrl == null || baseUrl.isBlank() ? DEFAULT_BASE_URL : baseUrl);
        String key = env("ANTHROPIC_AUTH_TOKEN");
        if (key == null || key.isBlank()) {
            key = env("ANTHROPIC_API_KEY");
        }
        if (key != null && !key.isBlank()) {
            builder.putHeader("x-api-key", key);
        }
        return builder.build();
    }

    private static void printFinalText(List<MessageParam> history) {
        MessageParam last = history.get(history.size() - 1);
        last.assistant().ifPresent(assistant -> {
            for (ContentBlockParam block : assistant.content().asContentBlockParams()) {
                block.text().ifPresent(text -> System.out.println(text.text()));
            }
        });
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static Path workdir() {
        Path raw = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        try {
            return raw.toRealPath();
        } catch (IOException e) {
            return raw.normalize();
        }
    }

    private static Map<String, String> loadDotEnv() {
        Map<String, String> values = new HashMap<>();
        Path path = Path.of(".env");
        if (!Files.isRegularFile(path)) {
            return values;
        }
        try {
            for (String line : Files.readAllLines(path)) {
                String entry = line.trim();
                if (entry.isEmpty() || entry.startsWith("#")) {
                    continue;
                }
                if (entry.startsWith("export ")) {
                    entry = entry.substring("export ".length()).trim();
                }
                int eq = entry.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String key = entry.substring(0, eq).trim();
                String value = entry.substring(eq + 1).trim();
                if (value.length() >= 2
                        && ((value.startsWith("\"") && value.endsWith("\""))
                        || (value.startsWith("'") && value.endsWith("'")))) {
                    value = value.substring(1, value.length() - 1);
                }
                values.put(key, value);
            }
        } catch (IOException e) {
            System.err.println("WARN: could not read .env: " + e.getMessage());
        }
        return values;
    }

    private static String env(String name) {
        String value = DOT_ENV.get(name);
        return value != null && !value.isBlank() ? value : System.getenv(name);
    }

    private static String envOrDefault(String name, String defaultValue) {
        String value = env(name);
        return value == null || value.isBlank() ? defaultValue : value;
    }

    public static void main(String[] args) {
        System.out.println("s07: Skill Loading - catalog first, full content on demand");
        System.out.println("Enter a question, press Enter to send. Type q to quit.\n");

        client = createClient();

        if (args.length > 0) {
            String query = String.join(" ", args);
            triggerHooks("UserPromptSubmit", query);
            List<MessageParam> history = new ArrayList<>();
            history.add(MessageParam.ofUser(query));
            agentLoop(history);
            printFinalText(history);
            System.out.println();
            return;
        }

        try {
            List<MessageParam> history = new ArrayList<>();
            while (true) {
                System.out.print("\u001b[36ms07 >> \u001b[0m");
                String query = INPUT.readLine();
                if (query == null) {
                    break;
                }
                if (query.isBlank()) {
                    continue;
                }
                String trimmed = query.trim();
                if (trimmed.equalsIgnoreCase("q") || trimmed.equalsIgnoreCase("exit")) {
                    break;
                }
                triggerHooks("UserPromptSubmit", query);
                history.add(MessageParam.ofUser(query));
                agentLoop(history);
                printFinalText(history);
                System.out.println();
            }
        } catch (IOException e) {
            System.err.println("Error reading input: " + e.getMessage());
        }
    }
}

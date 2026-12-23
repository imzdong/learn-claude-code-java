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
import com.anthropic.models.messages.TextBlockParam;
import com.anthropic.models.messages.Tool;
import com.anthropic.models.messages.ToolResultBlockParam;
import com.anthropic.models.messages.ToolUnion;
import com.anthropic.models.messages.ToolUseBlock;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * s05：TodoWrite —— 模型用 TodoManager 维护结构化任务列表。
 *
 * 连续 3 轮没有更新 todo，harness 就在 tool_result 旁边塞一条 <reminder>。
 * 工具实现、权限钩子、回调机制都沿用 s02-s04。
 */
public class S05TodoWrite {

    private static final String DEFAULT_BASE_URL = "https://api.minimax.cn/anthropic";
    private static final Path WORKDIR = workdir();
    private static final Map<String, String> DOT_ENV = loadDotEnv();
    private static final String MODEL = envOrDefault("MODEL_ID",
            envOrDefault("ANTHROPIC_MODEL", "MiniMax-M3.1-Flash"));
    private static final String ENVIRONMENT_PROMPT = isWindows()
            ? "Windows: the bash tool runs through cmd.exe; use cmd.exe syntax, not Unix Bash or PowerShell syntax, and prefer dedicated file tools for file operations"
            : "Unix-like: the bash tool runs the system shell";
    // s05 change: SYSTEM prompt adds planning guidance
    private static final String SYSTEM = "You are a coding agent at " + WORKDIR
            + ". Environment: " + ENVIRONMENT_PROMPT
            + ". Before starting any multi-step task, use todo_write to plan your steps. "
            + "Update status as you go.";
    private static final long MAX_TOKENS = 8000L;
    private static final long BASH_TIMEOUT_SECONDS = 120L;
    private static final int MAX_BASH_OUTPUT = 50000;
    private static final int MAX_PRINT_OUTPUT = 200;
    private static final int TRACE_PREVIEW = 4000;
    private static final BufferedReader INPUT = new BufferedReader(
            new InputStreamReader(System.in, StandardCharsets.UTF_8));

    // -- Tool implementations from s02-s04 --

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

    // -- New in s05: structured state the model updates --

    /** 任务列表状态：每次整表更新，并校验条目数量和状态合法性。 */
    private static class TodoManager {
        private static final Set<String> STATUSES = Set.of("pending", "in_progress", "completed");
        private static final ObjectMapper MAPPER = new ObjectMapper();

        private List<Map<String, String>> items = List.of();

        String update(Object raw) {
            List<?> todos;
            if (raw instanceof String text) {
                try {
                    todos = MAPPER.readValue(text, List.class);
                } catch (JsonProcessingException e) {
                    throw new IllegalArgumentException("todos must be a list or JSON array string", e);
                }
            } else if (raw instanceof List<?> list) {
                todos = list;
            } else {
                throw new IllegalArgumentException("todos must be a list");
            }
            if (todos.size() > 20) {
                throw new IllegalArgumentException("Max 20 todos allowed");
            }

            List<Map<String, String>> validated = new ArrayList<>();
            int inProgressCount = 0;
            for (int i = 0; i < todos.size(); i++) {
                Object entry = todos.get(i);
                if (!(entry instanceof Map<?, ?> todo)) {
                    throw new IllegalArgumentException("todos[" + i + "] must be an object");
                }
                Object contentValue = todo.get("content");
                String content = contentValue == null ? "" : str(contentValue).trim();
                Object statusValue = todo.get("status");
                String status = (statusValue == null ? "pending" : str(statusValue)).toLowerCase(Locale.ROOT);
                if (content.isEmpty()) {
                    throw new IllegalArgumentException("todos[" + i + "] requires content");
                }
                if (!STATUSES.contains(status)) {
                    throw new IllegalArgumentException("todos[" + i + "] has invalid status '" + status + "'");
                }
                if (status.equals("in_progress")) {
                    inProgressCount++;
                }
                validated.add(Map.of("content", content, "status", status));
            }
            if (inProgressCount > 1) {
                throw new IllegalArgumentException("Only one todo can be in_progress at a time");
            }
            items = validated;
            return render();
        }

        String render() {
            if (items.isEmpty()) {
                return "No todos.";
            }
            List<String> lines = new ArrayList<>();
            for (Map<String, String> todo : items) {
                String marker = switch (todo.get("status")) {
                    case "in_progress" -> "[>]";
                    case "completed" -> "[x]";
                    default -> "[ ]";
                };
                lines.add(marker + " " + todo.get("content"));
            }
            long done = items.stream().filter(t -> t.get("status").equals("completed")).count();
            lines.add("");
            lines.add("(" + done + "/" + items.size() + " completed)");
            return String.join("\n", lines);
        }
    }

    private static final TodoManager TODO = new TodoManager();

    private static String runTodoWrite(Object todos) {
        try {
            String output = TODO.update(todos);
            System.out.println("\n\u001b[33m## Current Tasks\u001b[0m\n" + output);
            return output;
        } catch (IllegalArgumentException e) {
            return "Error: " + e.getMessage();
        }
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

            // s05: new tool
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
            "todo_write", in -> runTodoWrite(in.get("todos"))
    );

    // -- Hook system from s04 --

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
        registerHook("UserPromptSubmit", S05TodoWrite::contextInjectHook);
        registerHook("PreToolUse", S05TodoWrite::permissionHook);
        registerHook("PreToolUse", S05TodoWrite::logHook);
        registerHook("PostToolUse", S05TodoWrite::largeOutputHook);
        registerHook("Stop", S05TodoWrite::summaryHook);
    }

    // -- Agent loop with the reminder counter --

    public static void agentLoop(AnthropicClient client, List<MessageParam> messages) {
        int roundsSinceTodo = 0;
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
            boolean usedTodo = false;
            for (ContentBlock block : toolCalls) {
                ToolUseBlock toolUse = block.asToolUse();
                Map<?, ?> input = toolUse._input().convert(Map.class);

                String blocked = triggerHooks("PreToolUse", toolUse);
                if (blocked != null) {
                    results.add(toolResult(toolUse.id(), blocked));
                    continue;
                }

                ToolHandler handler = TOOL_HANDLERS.get(toolUse.name());
                String output;
                try {
                    output = handler != null ? handler.run(input) : "Unknown: " + toolUse.name();
                } catch (Exception e) {
                    output = "Error: " + e.getMessage();
                }

                triggerHooks("PostToolUse", toolUse, output);

                if ("todo_write".equals(toolUse.name())) {
                    usedTodo = true;
                }
                System.out.println(output.substring(0, Math.min(MAX_PRINT_OUTPUT, output.length())));
                results.add(toolResult(toolUse.id(), output));
            }

            roundsSinceTodo = usedTodo ? 0 : roundsSinceTodo + 1;
            if (roundsSinceTodo >= 3) {
                results.add(ContentBlockParam.ofText(TextBlockParam.builder()
                        .text("<reminder>Update your todos.</reminder>")
                        .build()));
                roundsSinceTodo = 0;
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

    /** 每轮请求：按上下文加入顺序完整打印，每条消息/块都带 user/assistant/system/tool 标签。 */
    private static void printRequest(int turn, List<MessageParam> messages) {
        System.out.println();
        System.out.println("┌══════════ 第 " + turn + " 轮 · 发出的请求 ══════════");
        System.out.println("│ model      : " + MODEL);
        System.out.println("│ max_tokens : " + MAX_TOKENS);
        System.out.println("│ [system]   : " + preview(SYSTEM));

        System.out.println("│ [tool] (" + TOOLS.size() + " 个 · 每次请求都携带) :");
        for (ToolUnion tool : TOOLS) {
            if (tool.isTool()) {
                Tool t = tool.asTool();
                System.out.println("│   " + t.name() + " : " + t.description().orElse(""));
            } else {
                System.out.println("│   " + tool);
            }
        }

        // 当前 TodoManager 持有的任务表（harness 侧状态，便于逐轮对照变化）
        System.out.println("│ [todo] (当前状态) :");
        for (String line : TODO.render().split("\n", -1)) {
            System.out.println("│   " + line);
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
        System.out.println("s05: TodoWrite - plan before execution");
        System.out.println("Enter a question, press Enter to send. Type q to quit.\n");

        AnthropicClient client = createClient();

        if (args.length > 0) {
            String query = String.join(" ", args);
            triggerHooks("UserPromptSubmit", query);
            List<MessageParam> history = new ArrayList<>();
            history.add(MessageParam.ofUser(query));
            agentLoop(client, history);
            printFinalText(history);
            System.out.println();
            return;
        }

        try {
            List<MessageParam> history = new ArrayList<>();
            while (true) {
                System.out.print("\u001b[36ms05 >> \u001b[0m");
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
                agentLoop(client, history);
                printFinalText(history);
                System.out.println();
            }
        } catch (IOException e) {
            System.err.println("Error reading input: " + e.getMessage());
        }
    }
}

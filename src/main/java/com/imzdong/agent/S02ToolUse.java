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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * s02：Tool Use —— 在 s01 的循环上增加四个工具，并把硬编码的 runBash 换成分发表。
 *
 * 循环的形状完全不变，变的只是「注册了哪些工具」和「怎么把 tool_use 分派给对应函数」。
 */
public class S02ToolUse {

    private static final String DEFAULT_BASE_URL = "https://api.minimax.cn/anthropic";
    private static final Path WORKDIR = workdir();
    private static final Map<String, String> DOT_ENV = loadDotEnv();
    private static final String MODEL = envOrDefault("MODEL_ID",
            envOrDefault("ANTHROPIC_MODEL", "MiniMax-M3.1-Flash"));
    private static final String ENVIRONMENT_PROMPT = isWindows()
            ? "Windows: the bash tool runs through cmd.exe; use cmd.exe syntax, not Unix Bash or PowerShell syntax, and prefer dedicated file tools for file operations"
            : "Unix-like: the bash tool runs the system shell";
    private static final String SYSTEM = "You are a coding agent at " + WORKDIR
            + ". Environment: " + ENVIRONMENT_PROMPT
            + ". Use tools to solve tasks. Act, don't explain.";
    private static final long MAX_TOKENS = 8000L;
    private static final long BASH_TIMEOUT_SECONDS = 120L;
    private static final int MAX_BASH_OUTPUT = 50000;
    private static final int MAX_PRINT_OUTPUT = 200;
    private static final int TRACE_PREVIEW = 4000;
    private static final List<String> DANGEROUS = List.of("rm -rf /", "sudo", "shutdown", "reboot", "> /dev/");

    // -- From s01 (unchanged) -- 危险命令拦截 + 超时控制

    private static String runBash(String command) {
        if (DANGEROUS.stream().anyMatch(command::contains)) {
            return "Error: Dangerous command blocked";
        }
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

    // -- New in s02: four tools --

    /** 所有文件工具都必须经过这里：路径必须落在 WORKDIR 内，挡住 ../ 越狱。 */
    private static Path safePath(String p) {
        Path path = WORKDIR.resolve(p).normalize();
        if (!path.startsWith(WORKDIR)) {
            throw new IllegalArgumentException("Path escapes workspace: " + p);
        }
        return path;
    }

    private static String runRead(String path, Integer limit) {
        try {
            List<String> lines = Files.readAllLines(safePath(path), StandardCharsets.UTF_8);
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
            Path file = safePath(path);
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
            Path file = safePath(path);
            String text = Files.readString(file, StandardCharsets.UTF_8);
            int at = text.indexOf(oldText);
            if (at < 0) {
                return "Error: text not found in " + path;
            }
            // 只替换第一处：用下标拼接，避免 String.replaceFirst 把内容当正则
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
                        .filter(p -> !isHidden(p))          // 和 Python glob 一致：默认不匹配隐藏文件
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

    // -- New in s02: tool definitions (1 in s01, 5 in s02) --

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
                    Map.of("pattern", Map.of("type", "string")), List.of("pattern"))
    );

    // -- New in s02: dispatch map (replaces s01's hard-coded run_bash call) --

    /** 各工具参数不一样，统一收成一个 Map，分发表就能像 Python 的 handler(**input) 那样调用。 */
    @FunctionalInterface
    private interface ToolHandler {
        String run(Map<?, ?> input);
    }

    private static final Map<String, ToolHandler> TOOL_HANDLERS = Map.of(
            "bash", in -> runBash(str(in.get("command"))),
            "read_file", in -> runRead(str(in.get("path")), intOrNull(in.get("limit"))),
            "write_file", in -> runWrite(str(in.get("path")), str(in.get("content"))),
            "edit_file", in -> runEdit(str(in.get("path")), str(in.get("old_text")), str(in.get("new_text"))),
            "glob", in -> runGlob(str(in.get("pattern")))
    );

    private static String str(Object value) {
        return String.valueOf(value);
    }

    private static Integer intOrNull(Object value) {
        return value instanceof Number number ? number.intValue() : null;
    }

    // -- The agent loop keeps the same shape as s01; only dispatch changes --
    // s01: output = runBash(block.input["command"])
    // s02: output = TOOL_HANDLERS.get(block.name()).run(block.input)

    public static void agentLoop(AnthropicClient client, List<MessageParam> messages) {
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
                printTurnEnd(turn, response);
                return;
            }

            List<ContentBlockParam> results = new ArrayList<>();
            for (ContentBlock block : toolCalls) {
                ToolUseBlock toolUse = block.asToolUse();
                Map<?, ?> input = toolUse._input().convert(Map.class);

                System.out.println("\u001b[33m> " + toolUse.name() + "\u001b[0m");
                ToolHandler handler = TOOL_HANDLERS.get(toolUse.name());
                String output = handler != null
                        ? handler.run(input)
                        : "Unknown: " + toolUse.name();
                System.out.println(output.substring(0, Math.min(MAX_PRINT_OUTPUT, output.length())));

                results.add(ContentBlockParam.ofToolResult(ToolResultBlockParam.builder()
                        .toolUseId(toolUse.id())
                        .content(output)
                        .build()));
            }

            messages.add(MessageParam.ofUserOfContentBlockParams(results));
            printTurnEnd(turn, response);
        }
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
        System.out.println("s02: Tool Use - four tools added to s01");
        System.out.println("Enter a question, press Enter to send. Type q to quit.\n");

        AnthropicClient client = createClient();

        if (args.length > 0) {
            List<MessageParam> history = new ArrayList<>();
            history.add(MessageParam.ofUser(String.join(" ", args)));
            agentLoop(client, history);
            printFinalText(history);
            System.out.println();
            return;
        }

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            List<MessageParam> history = new ArrayList<>();
            while (true) {
                System.out.print("\u001b[36ms02 >> \u001b[0m");
                String query = reader.readLine();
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

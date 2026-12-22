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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

public class AgentLoop {

    private static final String DEFAULT_BASE_URL = "https://api.minimax.cn/anthropic";
    private static final Path WORKDIR = workdir();
    private static final Map<String, String> DOT_ENV = loadDotEnv();
    private static final String MODEL = envOrDefault("MODEL_ID",
            envOrDefault("ANTHROPIC_MODEL", "MiniMax-M3.1-Flash"));
    private static final String ENVIRONMENT_PROMPT = isWindows()
            ? "Windows: the bash tool runs through cmd.exe; use cmd.exe syntax, not Unix Bash or PowerShell syntax"
            : "Unix-like: the bash tool runs the system shell";
    private static final String SYSTEM = "You are a coding agent at " + WORKDIR
            + ". Environment: " + ENVIRONMENT_PROMPT
            + ". Use bash to solve tasks. Act, don't explain.";
    private static final long MAX_TOKENS = 8000L;
    private static final long BASH_TIMEOUT_SECONDS = 120L;
    private static final int MAX_BASH_OUTPUT = 50000;
    private static final int MAX_PRINT_OUTPUT = 200;
    private static final int TRACE_PREVIEW = 4000;
    private static final List<String> DANGEROUS = List.of("rm -rf /", "sudo", "shutdown", "reboot", "> /dev/");

    private static final List<ToolUnion> TOOLS = List.of(
            ToolUnion.ofTool(Tool.builder()
                    .name("bash")
                    .description("Run a shell command.")
                    .inputSchema(Tool.InputSchema.builder()
                            .properties(Tool.InputSchema.Properties.builder()
                                    .putAdditionalProperty("command", JsonValue.from(Map.of("type", "string")))
                                    .build())
                            .required(List.of("command"))
                            .build())
                    .build())
    );

    public static void main(String[] args) {
        System.out.println("s01: Agent Loop");
        System.out.println("Enter a question, press Enter to send. Type q to quit.\n");

        AnthropicClient client = createClient();

        // --args 模式：传入一行 prompt，跑完退出（等价 Python 教材的非交互用法）
        if (args.length > 0) {
            List<MessageParam> history = new ArrayList<>();
            history.add(MessageParam.ofUser(String.join(" ", args)));
            agentLoop(client, history);
            printFinalText(history);
            System.out.println();
            return;
        }

        // 交互 REPL：对应 Python 教材的 while input("s01 >> ")
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            List<MessageParam> history = new ArrayList<>();
            while (true) {
                System.out.print("\u001b[36ms01 >> \u001b[0m");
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

            // 每轮开始前打印这次请求真正发出去的完整上下文
            printRequest(turn, messages);

            Message response = client.messages().create(params);


            // Append assistant turn
            // Python: messages.append({"role": "assistant", "content": response.content})
            // Java SDK 的 response.toParam() 就是 {"role": "assistant", "content": response.content()}
            messages.add(response.toParam());

            // If the model didn't call a tool, we're done
            // Python: tool_calls = [block for block in response.content if block.type == "tool_use"]
            List<ContentBlock> toolCalls = response.content().stream()
                    .filter(ContentBlock::isToolUse)
                    .toList();
            if (toolCalls.isEmpty()) {
                printTurnEnd(turn, response);
                return;
            }
            // Execute each tool call, collect results
            List<ContentBlockParam> results = new ArrayList<>();
            for (ContentBlock block : toolCalls) {
                System.out.println("--------cccccc----------------");
                ToolUseBlock toolUse = block.asToolUse();
                Map<?, ?> input = toolUse._input().convert(Map.class);
                String command = String.valueOf(input.get("command"));
                System.out.println("\u001b[33mTool call: " + toolUse.name() + "  input=" + preview(String.valueOf(input)) + "\u001b[0m");
                System.out.println("\u001b[33m$ " + command + "\u001b[0m");
                String output = runBash(command);
                System.out.println(output.substring(0, Math.min(MAX_PRINT_OUTPUT, output.length())));
                results.add(ContentBlockParam.ofToolResult(ToolResultBlockParam.builder()
                        .toolUseId(toolUse.id())
                        .content(output)
                        .build()));
            }

            // Feed tool results back, loop continues
            // Python: messages.append({"role": "user", "content": results})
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

        // tools 每轮都随请求一起发出，逐轮打印便于核对
        System.out.println("│ [tool] (" + TOOLS.size() + " 个 · 每次请求都携带) :");
        for (ToolUnion tool : TOOLS) {
            if (tool.isTool()) {
                Tool t = tool.asTool();
                System.out.println("│   " + t.name() + " : " + t.description().orElse(""));
                System.out.println("│       input_schema: " + t.inputSchema());
            } else {
                System.out.println("│   " + tool);
            }
        }

        // messages 严格按加入顺序打印，并标注角色与工具块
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

    /** 每轮结束：打印模型的回答与 token 用量。 */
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

        // MiniMax 等 Anthropic 兼容端点要的是 x-api-key 头，但 SDK 3.26.0 的
        // authToken()/apiKey() 都发 Authorization: Bearer，会导致 401 invalid x-api-key。
        // 显式设置 x-api-key 后，SDK 检测到已有该头就不会再叠加 Bearer。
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
}

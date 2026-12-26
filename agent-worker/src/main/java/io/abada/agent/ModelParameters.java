package io.abada.agent;

import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Which optional chat-completion parameters a model takes. Providers share the OpenAI request shape but not its
 * parameters: recent models refuse some of them with HTTP 400 instead of ignoring them. The engine's own model
 * calls follow the same temperature and thinking rules ({@code com.abada.engine.llm.ModelParameters}); keep
 * the two in step.
 */
final class ModelParameters {
    private static final Pattern CLAUDE_VERSION = Pattern.compile("claude-(?:[a-z]+-)?(\\d{1,2})(?:[-.](\\d{1,2}))?(?!\\d)");
    private static final Pattern OPENAI_REASONING = Pattern.compile("(?:o\\d|gpt-(?:[5-9]|1\\d))(?:[-.].*)?");
    /** OpenAI models that call functions on {@code /chat/completions} only with reasoning turned off. */
    private static final Pattern TOOLS_WITHOUT_REASONING =
            Pattern.compile("gpt-(?:5\\.6|6-sol|6-luna|6\\.1-terra)(?:-.*)?");

    private ModelParameters() {}

    /**
     * Claude 4.7 and later and OpenAI's reasoning models answer HTTP 400 to a {@code temperature}. A Claude id that
     * names no version ({@code claude-opus-latest}) is a recent model, so it gets none either.
     */
    static boolean acceptsTemperature(String model) {
        String name = bareName(model);
        if (name.startsWith("claude")) {
            Matcher version = CLAUDE_VERSION.matcher(name);
            if (!version.lookingAt()) return false;
            int major = Integer.parseInt(version.group(1));
            int minor = version.group(2) == null ? 0 : Integer.parseInt(version.group(2));
            return major < 4 || (major == 4 && minor < 7);
        }
        return !OPENAI_REASONING.matcher(name).matches();
    }

    /**
     * Anthropic's compatible endpoint refuses {@code json_object}, and takes a schema only in a strict subset an
     * {@code output_schema} need not follow. The prompt carries the schema and the engine validates the answer.
     */
    static boolean acceptsResponseFormat(String provider) {
        return !"anthropic".equals(provider);
    }

    /** OpenAI replaced {@code max_tokens} by {@code max_completion_tokens}, which its reasoning models require. */
    static String tokenLimitField(String provider, String model) {
        boolean openAiModel = OPENAI_REASONING.matcher(bareName(model)).matches() && !"openrouter".equals(provider);
        return "openai".equals(provider) || openAiModel ? "max_completion_tokens" : "max_tokens";
    }

    /**
     * Whether a call with tools must send {@code reasoning_effort: none}: these models reason by default, and then
     * refuse functions. OpenRouter calls them another way and takes both.
     */
    static boolean toolsNeedNoReasoning(String provider, String model) {
        return !"openrouter".equals(provider) && TOOLS_WITHOUT_REASONING.matcher(bareName(model)).matches();
    }

    /**
     * Whether a call must turn DeepSeek's thinking mode off. {@code deepseek-flash} replaces {@code deepseek-chat},
     * which answered without thinking; its own default is to think. With tools, every DeepSeek model that thinks
     * answers HTTP 400 unless each earlier turn's {@code reasoning_content} comes back, which Abada does not keep.
     */
    static boolean thinkingOff(String provider, String model, boolean tools) {
        return "deepseek".equals(provider) && (tools || "deepseek-flash".equals(bareName(model)));
    }

    /** Changes in {@code body} the parameter a provider's 400 refuses; false when it names none. */
    static boolean dropRefused(Map<String, Object> body, String detail) {
        if (detail == null) return false;
        String normalized = detail.toLowerCase(Locale.ROOT);
        if (normalized.contains("max_completion_tokens") && body.containsKey("max_tokens")) {
            body.put("max_completion_tokens", body.remove("max_tokens"));
            return true;
        }
        if (normalized.contains("reasoning_effort") && normalized.contains("tools") && body.containsKey("tools")
                && !body.containsKey("reasoning_effort")) {
            body.put("reasoning_effort", "none");
            return true;
        }
        if (normalized.contains("response_format") && body.remove("response_format") != null) return true;
        return normalized.contains("temperature") && unsupported(normalized) && body.remove("temperature") != null;
    }

    /** Whether the error says the parameter itself is not taken, not that its value is out of range. */
    private static boolean unsupported(String normalized) {
        return normalized.contains("support") || normalized.contains("deprecated") || normalized.contains("omit")
                || normalized.contains("not allowed") || normalized.contains("not permitted")
                || normalized.contains("cannot be set") || normalized.contains("may not be set");
    }

    /** The model id without a namespace: {@code anthropic/claude-opus-4.7} is {@code claude-opus-4.7}. */
    private static String bareName(String model) {
        String name = model == null ? "" : model.strip().toLowerCase(Locale.ROOT);
        return name.substring(name.lastIndexOf('/') + 1);
    }
}

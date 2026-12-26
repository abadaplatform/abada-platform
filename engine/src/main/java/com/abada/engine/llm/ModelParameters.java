package com.abada.engine.llm;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Which optional parameters a model's call carries: recent models refuse a {@code temperature} with HTTP 400
 * instead of ignoring it, and {@code deepseek-flash} thinks unless told not to. The agent worker follows
 * the same rules ({@code io.abada.agent.ModelParameters}); keep the two in step.
 */
final class ModelParameters {
    private static final Pattern CLAUDE_VERSION = Pattern.compile("claude-(?:[a-z]+-)?(\\d{1,2})(?:[-.](\\d{1,2}))?(?!\\d)");
    private static final Pattern OPENAI_REASONING = Pattern.compile("(?:o\\d|gpt-(?:[5-9]|1\\d))(?:[-.].*)?");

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
     * Whether a call must turn DeepSeek's thinking mode off. {@code deepseek-flash} replaces {@code deepseek-chat},
     * which answered without thinking; its own default is to think.
     */
    static boolean thinkingOff(AiProviderType provider, String model) {
        return provider == AiProviderType.DEEPSEEK && "deepseek-flash".equals(bareName(model));
    }

    /** Whether a provider's 400 says the model takes no {@code temperature}. */
    static boolean refusesTemperature(String detail) {
        if (detail == null) return false;
        String normalized = detail.toLowerCase(Locale.ROOT);
        return normalized.contains("temperature") && unsupported(normalized);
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

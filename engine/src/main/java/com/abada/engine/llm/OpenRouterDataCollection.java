package com.abada.engine.llm;

import java.net.URI;
import java.util.Locale;
import java.util.Map;

/**
 * Which OpenRouter hosts may serve a call ({@code ABADA_LLM_OPENROUTER_DATA_COLLECTION}).
 * OpenRouter passes each call to one of several hosts, and by default accepts
 * hosts that store prompts or train on them. The agent worker applies the same rule
 * to agent calls: keep the two classes in step.
 */
public enum OpenRouterDataCollection {
    /** Only hosts that do not collect user data (default). */
    DENY,
    /** Nothing is sent: OpenRouter's own default and the account's privacy settings decide. */
    ALLOW;

    static final String VARIABLE = "ABADA_LLM_OPENROUTER_DATA_COLLECTION";

    public static OpenRouterDataCollection parse(String value) {
        if (value == null || value.isBlank()) return DENY;
        return switch (value.strip().toLowerCase(Locale.ROOT)) {
            case "deny" -> DENY;
            case "allow" -> ALLOW;
            default -> throw new IllegalArgumentException(VARIABLE + " must be deny or allow");
        };
    }

    /** True for the {@code openrouter} type, and for OpenRouter's address behind any other type. */
    static boolean isOpenRouter(AiProviderType type, URI url) {
        if (type == AiProviderType.OPENROUTER) return true;
        String host = url == null || url.getHost() == null ? "" : url.getHost().toLowerCase(Locale.ROOT);
        return host.equals("openrouter.ai") || host.endsWith(".openrouter.ai");
    }

    /** Adds OpenRouter's routing preference to a request body. */
    void apply(Map<String, Object> body) {
        if (this == DENY) body.put("provider", Map.of("data_collection", "deny"));
    }

    /** What to add to a 404: with {@link #DENY}, it can mean that no host of the model qualifies. */
    String notFoundHint() {
        return this == DENY ? ". Abada only accepts OpenRouter hosts that do not collect data, and this model may have"
                + " none: choose another model, or set " + VARIABLE + "=allow" : "";
    }
}

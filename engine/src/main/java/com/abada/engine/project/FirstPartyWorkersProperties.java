package com.abada.engine.project;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Service principals that are engine-wide workers: they are registered with
 * global capabilities automatically, so the agentic runtime needs no manual
 * per-project setup.
 *
 * <p>This is also the allow-list for the reserved {@code abada:} topics: only a
 * principal declared here may register for one or use it engine-wide.
 */
@Component
@ConfigurationProperties("abada.workers")
public class FirstPartyWorkersProperties {

    /** Topics with this prefix belong to the platform, e.g. {@code abada:agent}. */
    private static final String RESERVED_PREFIX = "abada:";

    /**
     * First-party worker identity, e.g. the standard agent-worker service
     * account. {@code username} accepts several comma-separated accounts.
     * {@code models} lists the supported model identifiers; an empty
     * list means all models in the engine allow-list.
     */
    public record FirstPartyWorker(String username, List<String> topics, List<String> models) {

        List<String> usernames() {
            return username == null ? List.of() : Arrays.stream(username.split(",")).map(String::strip)
                    .filter(value -> !value.isBlank()).toList();
        }
    }

    private List<FirstPartyWorker> firstParty = List.of();

    public List<FirstPartyWorker> getFirstParty() {
        return firstParty;
    }

    public void setFirstParty(List<FirstPartyWorker> value) {
        firstParty = value == null ? List.of() : value;
    }

    /**
     * Whether this account may serve the topic engine-wide: any topic outside the
     * reserved prefix, or a reserved one the operator declared for it.
     */
    boolean allowsGlobally(String username, String topic) {
        if (!topic.toLowerCase(Locale.ROOT).startsWith(RESERVED_PREFIX)) return true;
        return username != null && firstParty.stream().anyMatch(worker -> worker.topics() != null
                && worker.topics().contains(topic)
                && worker.usernames().stream().anyMatch(username::equalsIgnoreCase));
    }

    public boolean isEmpty() {
        return firstParty.isEmpty();
    }
}
package com.abada.engine.git;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** What an installation allows Git-managed projects to reach, and how much it reads from them (G3). */
@Component
public class GitProperties {
    private final List<String> allowedSchemes;
    private final List<String> allowedHosts;
    private final Duration fetchTimeout;
    private final long maxDownloadBytes;
    private final long maxBytes;
    private final int maxEntries;

    public GitProperties(@Value("${abada.git.allowed-schemes:https,ssh}") List<String> allowedSchemes,
            @Value("${abada.git.allowed-hosts:}") List<String> allowedHosts,
            @Value("${abada.git.fetch-timeout:2m}") Duration fetchTimeout,
            @Value("${abada.git.max-download-bytes:268435456}") long maxDownloadBytes,
            @Value("${abada.project-import.max-bytes:67108864}") long maxBytes,
            @Value("${abada.project-import.max-entries:10000}") int maxEntries) {
        this.allowedSchemes = normalized(allowedSchemes);
        this.allowedHosts = normalized(allowedHosts);
        this.fetchTimeout = fetchTimeout;
        this.maxDownloadBytes = maxDownloadBytes;
        this.maxBytes = maxBytes;
        this.maxEntries = maxEntries;
    }

    private static List<String> normalized(List<String> values) {
        return values.stream().map(value -> value.strip().toLowerCase(Locale.ROOT))
                .filter(value -> !value.isEmpty()).toList();
    }

    /** {@code https} and {@code ssh}; an administrator may add {@code http} for a server without TLS. */
    public boolean allowsScheme(String scheme) { return allowedSchemes.contains(scheme); }

    public List<String> allowedSchemes() { return allowedSchemes; }

    /** Every host when the list is empty. */
    public boolean allowsHost(String host) {
        return allowedHosts.isEmpty() || host != null && allowedHosts.contains(host.toLowerCase(Locale.ROOT));
    }

    public Duration fetchTimeout() { return fetchTimeout; }
    public long maxDownloadBytes() { return maxDownloadBytes; }
    public long maxBytes() { return maxBytes; }
    public int maxEntries() { return maxEntries; }
}

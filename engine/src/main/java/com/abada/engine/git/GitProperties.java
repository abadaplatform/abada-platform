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
    private final Duration commitQuiet;
    private final Duration commitMaxWait;

    public GitProperties(@Value("${abada.git.allowed-schemes:https,ssh}") List<String> allowedSchemes,
            @Value("${abada.git.allowed-hosts:}") List<String> allowedHosts,
            @Value("${abada.git.fetch-timeout:2m}") Duration fetchTimeout,
            @Value("${abada.git.max-download-bytes:268435456}") long maxDownloadBytes,
            @Value("${abada.project-import.max-bytes:67108864}") long maxBytes,
            @Value("${abada.project-import.max-entries:10000}") int maxEntries,
            @Value("${abada.git.commit-quiet:30s}") Duration commitQuiet,
            @Value("${abada.git.commit-max-wait:5m}") Duration commitMaxWait) {
        this.allowedSchemes = normalized(allowedSchemes);
        this.allowedHosts = normalized(allowedHosts);
        this.fetchTimeout = fetchTimeout;
        this.maxDownloadBytes = maxDownloadBytes;
        this.maxBytes = maxBytes;
        this.maxEntries = maxEntries;
        this.commitQuiet = commitQuiet;
        this.commitMaxWait = commitMaxWait;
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

    /**
     * When the changes made in Studio become a commit: once nobody has edited for a while, and no later than the
     * longest wait after the first of them. Null without a change.
     */
    public java.time.Instant commitDue(com.abada.engine.persistence.entity.ProjectGitLinkEntity link) {
        if (link.getEditedAt() == null) return null;
        java.time.Instant quiet = link.getEditedAt().plus(commitQuiet);
        java.time.Instant latest = link.getFirstEditedAt().plus(commitMaxWait);
        return quiet.isBefore(latest) ? quiet : latest;
    }
}

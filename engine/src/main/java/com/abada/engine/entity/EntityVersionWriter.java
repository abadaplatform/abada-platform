package com.abada.engine.entity;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Appends one signed version to an entity: canonical content (RFC 8785), its
 * hash, the link to the previous version and the signature. The seal writes
 * version 1 and an approved change writes the next one, the same way, in the
 * caller's transaction.
 */
@Component
class EntityVersionWriter {
    private final EntitySigningKeys keys;
    private final JdbcTemplate jdbc;

    EntityVersionWriter(EntitySigningKeys keys, JdbcTemplate jdbc) {
        this.keys = keys;
        this.jdbc = jdbc;
    }

    /** {@code previousChain} is null for version 1; the change fields are null unless a change wrote it. */
    record Version(String entityId, String projectId, String typeKey, int typeVersion, int version, JsonNode content,
            String previousChain, String instanceId, String changeRequestId, String reason, String actor, Instant at) {}

    record Written(String chainSha256, String keyId) {}

    Written write(Version version) {
        String canonical = CanonicalJson.write(version.content());
        String contentSha = CanonicalJson.sha256(canonical.getBytes(StandardCharsets.UTF_8));
        String chainSha = EntityChain.chainSha256(version.entityId(), version.version(), contentSha,
                version.previousChain());
        EntitySigningKeys.Signed signature = keys.sign(EntityChain.signedBytes(chainSha));
        Timestamp at = Timestamp.from(version.at());
        jdbc.update("INSERT INTO entity_versions (entity_id, version, project_id, type_key, type_version,"
                + " content_json, content_format, content_sha256, prev_chain_sha256, chain_sha256, signature, key_id,"
                + " source_instance_id, change_request_id, reason, committed_by, committed_at, valid_from)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", version.entityId(),
                version.version(), version.projectId(), version.typeKey(), version.typeVersion(), canonical,
                EntityChain.CONTENT_FORMAT, contentSha, version.previousChain(), chainSha, signature.signature(),
                signature.keyId(), version.instanceId(), version.changeRequestId(), version.reason(), version.actor(),
                at, at);
        return new Written(chainSha, signature.keyId());
    }
}

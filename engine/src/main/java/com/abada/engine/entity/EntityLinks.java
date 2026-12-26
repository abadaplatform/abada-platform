package com.abada.engine.entity;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Links from one entity to another (field type {@code entity}). A link names
 * one signed version: {@code {id, type, key, version, chain_sha256}}. It is
 * hashed and signed with the entity that holds it, so it keeps meaning that
 * exact content when the linked entity moves on. The linked version may hold
 * links of its own, to any depth; it was signed first, so versions never form
 * a cycle even when their types do.
 *
 * <p>A process hands over the value an {@code entity-attach} or
 * {@code entity-create} step gave it. Variables can be written by forms,
 * workers and scripts, so only the id and version are taken from it and the
 * rest is read from what is stored; a value that disagrees is refused.
 */
@Component
class EntityLinks {
    static final String CHAIN = "chain_sha256";

    /** The value links nothing; the message never quotes field values. */
    static final class NotLinkedException extends RuntimeException {
        NotLinkedException(String message) {
            super(message);
        }
    }

    @FunctionalInterface
    interface Resolver {
        ObjectNode resolve(String typeKey, Object value);
    }

    private record Version(String typeKey, String businessKey, String chainSha256) {}

    private final JdbcTemplate jdbc;

    EntityLinks(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Links to entities of this project only. */
    Resolver in(String projectId) {
        return (typeKey, value) -> resolve(projectId, typeKey, value);
    }

    private ObjectNode resolve(String projectId, String typeKey, Object value) {
        if (!(value instanceof Map<?, ?> link) || !(link.get("id") instanceof CharSequence id)
                || !(link.get("version") instanceof Number version)) {
            throw new NotLinkedException("is not an entity; use the variable of an entity-attach or entity-create"
                    + " step, or a link another entity holds");
        }
        List<Version> found = jdbc.query("SELECT e.type_key, e.business_key, v.chain_sha256 FROM entities e"
                + " JOIN entity_versions v ON v.entity_id = e.id WHERE e.project_id = ? AND e.id = ? AND v.version = ?",
                (row, index) -> new Version(row.getString(1), row.getString(2), row.getString(3)), projectId,
                id.toString(), version.intValue());
        if (found.isEmpty()) throw new NotLinkedException("names an entity version this project does not have");
        Version stored = found.getFirst();
        if (!stored.typeKey().equals(typeKey)) {
            throw new NotLinkedException("must link an entity of type '" + typeKey + "', not '" + stored.typeKey()
                    + "'");
        }
        if (differs(link.get("type"), stored.typeKey()) || differs(link.get("key"), stored.businessKey())
                || differs(link.get(CHAIN), stored.chainSha256())) {
            throw new NotLinkedException("does not match the entity version it names");
        }
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("id", id.toString());
        node.put("type", stored.typeKey());
        node.put("key", stored.businessKey());
        node.put("version", version.intValue());
        node.put(CHAIN, stored.chainSha256());
        return node;
    }

    private static boolean differs(Object given, String stored) {
        return given != null && !stored.equals(given.toString());
    }
}

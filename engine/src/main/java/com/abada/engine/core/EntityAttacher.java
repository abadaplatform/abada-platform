package com.abada.engine.core;

import com.abada.engine.core.model.EntityCreateMeta;
import java.util.Map;

/**
 * How an instance reaches Business Entities (ADR-004): the ones it reads and
 * the ones it creates on its way. At runtime it resolves the entity's current
 * version, or the one a link names, and seals new entities; in a replay it
 * hands back the versions the original instance read and created, and writes
 * nothing.
 */
public interface EntityAttacher {
    /**
     * One pinned version.
     *
     * @param value what the process sees: {@code id}, {@code type},
     *     {@code key}, {@code version} and {@code data} without {@code pii} fields
     */
    record Attached(String entityId, String typeKey, String businessKey, int version, Map<String, Object> value) {}

    /** The entity cannot be attached or created; the message says why and never quotes personal data. */
    final class RefusedException extends RuntimeException {
        public RefusedException(String message) {
            super(message);
        }
    }

    /** @param version the version to read, or null for the current one */
    Attached attach(String typeKey, String businessKey, Integer version);

    /** Seals the entity of an {@code entity-create} node. Refuses before it writes anything. */
    default Attached create(ProcessInstance instance, EntityCreateMeta node) {
        throw new RefusedException("no Business Entity can be created here");
    }

    /** For an instance that may not reach entities. */
    EntityAttacher NONE = (typeKey, businessKey, version) -> {
        throw new RefusedException("no Business Entity can be attached here");
    };
}

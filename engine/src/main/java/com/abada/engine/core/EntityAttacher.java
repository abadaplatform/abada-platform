package com.abada.engine.core;

import java.util.Map;

/**
 * How an instance reaches the Business Entities it reads (ADR-004, task B3).
 * At runtime it resolves the entity's current version; in a replay it hands
 * back the version the original instance read.
 */
public interface EntityAttacher {
    /**
     * One pinned version.
     *
     * @param value what the process sees: {@code id}, {@code type},
     *     {@code key}, {@code version} and {@code data} without {@code pii} fields
     */
    record Attached(String entityId, String typeKey, String businessKey, int version, Map<String, Object> value) {}

    /** The entity cannot be attached; the message says why and never quotes field values. */
    final class RefusedException extends RuntimeException {
        public RefusedException(String message) {
            super(message);
        }
    }

    Attached attach(String typeKey, String businessKey);

    /** For an instance that may not reach entities. */
    EntityAttacher NONE = (typeKey, businessKey) -> {
        throw new RefusedException("no Business Entity can be attached here");
    };
}

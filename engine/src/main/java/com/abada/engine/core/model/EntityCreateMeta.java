package com.abada.engine.core.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * An {@code entity-create} node (ADR-004): seals version 1 of a new Business
 * Entity of type {@code typeKey} when a token reaches it, and puts the entity
 * in {@code resultVariable}. {@code mapping} is what the process wrote; the
 * deployment pins it with the fields linked task forms fill. {@code appendTo},
 * when set, is the list variable the entity is added to as well.
 */
public record EntityCreateMeta(String id, String name, String typeKey, Map<String, String> mapping,
        String resultVariable, String appendTo) {
    public EntityCreateMeta {
        mapping = Collections.unmodifiableMap(new LinkedHashMap<>(mapping));
    }
}

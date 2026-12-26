package com.abada.engine.core.model;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A process's {@code metadata.entity} block (ADR-004): the Business Entity
 * type it works on and how.
 *
 * <p>{@code create} (task B2) seals a new entity at {@code sealOn} from the
 * mapping of entity fields to expressions over the instance variables. The
 * mapping is an allow-list: only mapped fields enter the entity, never a copy
 * of the instance variables.
 *
 * <p>{@code read} (task B3) starts on an existing entity, named by the start
 * request and put in {@code resultVariable}; it has no mapping and seals
 * nothing. {@code change} arrives with B4.
 */
public record EntityBindingMeta(String typeKey, Mode mode, SealOn sealOn, Map<String, String> mapping,
        String resultVariable) {
    public enum Mode {
        CREATE, CHANGE, READ;

        public String wireName() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    public enum SealOn {
        END;

        public String wireName() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    public EntityBindingMeta {
        mapping = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(mapping));
    }
}

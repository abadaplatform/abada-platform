package com.abada.engine.core.model;

import java.util.LinkedHashMap;
import java.util.List;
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
 * nothing.
 *
 * <p>{@code change} (task B4) starts on an existing entity too, and proposes a
 * new version of it: {@code mapping} gives the proposed values, {@code reason}
 * why, and {@code approvedBy} the human steps whose outcome approves them.
 */
public record EntityBindingMeta(String typeKey, Mode mode, SealOn sealOn, Map<String, String> mapping,
        String resultVariable, String reason, List<ApprovalStep> approvedBy) {
    /** A human step that approves the change when it ends with the outcome {@code accept}. */
    public record ApprovalStep(String node, String accept) {}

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
        approvedBy = approvedBy == null ? List.of() : List.copyOf(approvedBy);
    }

    /** A {@code create} or {@code read} binding. */
    public EntityBindingMeta(String typeKey, Mode mode, SealOn sealOn, Map<String, String> mapping,
            String resultVariable) {
        this(typeKey, mode, sealOn, mapping, resultVariable, null, List.of());
    }

    /** True when the start request names the entity: {@code read} and {@code change}. */
    public boolean startsOnAnEntity() {
        return mode == Mode.READ || mode == Mode.CHANGE;
    }

    /** The outcome of this step that approves the change, or null when the step approves nothing. */
    public String approvingOutcome(String node) {
        return approvedBy.stream().filter(step -> step.node().equals(node)).map(ApprovalStep::accept).findFirst()
                .orElse(null);
    }
}

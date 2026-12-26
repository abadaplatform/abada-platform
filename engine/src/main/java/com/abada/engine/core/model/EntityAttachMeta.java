package com.abada.engine.core.model;

/**
 * An {@code entity-attach} node (ADR-004, task B3): reads the sealed Business
 * Entity of type {@code typeKey} whose business key is what
 * {@code keyExpression} gives, pins the version it read and puts it in
 * {@code resultVariable}. Read-only. {@code appendTo}, when set, is the list
 * variable the entity is added to as well.
 */
public record EntityAttachMeta(String id, String name, String typeKey, String keyExpression, String resultVariable,
        String appendTo) {}

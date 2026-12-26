package com.abada.engine.entity;

import com.abada.engine.api.ApiErrorCode;
import com.abada.engine.api.ApiException;
import com.abada.engine.core.ActivityHistoryService;
import com.abada.engine.core.EntityAttacher;
import com.abada.engine.core.OutboxService;
import com.abada.engine.core.ProcessInstance;
import com.abada.engine.core.exception.ProcessEngineException;
import com.abada.engine.core.model.EntityBindingMeta;
import com.abada.engine.core.model.ProcessStatus;
import com.abada.engine.expression.ExpressionEvaluationException;
import com.abada.engine.expression.WorkflowExpressions;
import com.abada.engine.persistence.PersistenceService;
import com.abada.engine.persistence.entity.ProcessDefinitionEntity;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Changes a sealed Business Entity (ADR-004 decision 7, task B4). An instance
 * of a process in {@code change} mode holds one change request, from its start
 * to its end, and the entity is locked for other change processes meanwhile.
 *
 * <p>The proposed values are the process mapping evaluated over the instance
 * variables, kept as a JSON Patch against the version the instance started
 * from. Every approval names the hash of the exact values and reason it
 * covers, so an edit after an approval leaves that approval behind. When the
 * instance completes with enough approvals of the current values, the next
 * version is signed and chained in the same transaction; otherwise the request
 * closes, says why, and the entity stays as it was.
 *
 * <p>{@code pii} values are encrypted in the patch, as in the entity itself,
 * and enter its hash through a MAC with the entity's data key: neither can be
 * read or guessed once that key is destroyed.
 */
@Service
public class EntityChangeService {
    public static final String COMMITTED_EVENT = "entity.version.committed";
    static final int MAX_REASON_LENGTH = 2000;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String EMPTY_SHA = "0".repeat(64);
    private static final String REQUEST_COLUMNS = "id, project_id, entity_id, change_process_key, type_version,"
            + " base_version, instance_id, patch_json, patch_sha256, reason, status, status_detail, requested_by,"
            + " opened_at, closed_at, committed_version";

    /** One row of the list of an entity's change requests, newest first. */
    public record ChangeSummary(String id, String status, String detail, String processKey, String instanceId,
            int baseVersion, Integer committedVersion, String requestedBy, Instant openedAt, Instant closedAt,
            String reason) {}

    public record Approval(String user, String activityId, Instant at) {}

    /**
     * A field the process may change. {@code before} and {@code after} are null
     * when the entity has no value, and {@code {"$pii": null}} when the reader
     * may not see it.
     */
    public record ChangeField(String name, String label, String type, boolean required, String classification,
            boolean changed, JsonNode before, JsonNode after, String problem) {}

    /**
     * A change request as people review it.
     *
     * @param digest identifies the proposed values and reason; a reviewer sends it back with the decision, so
     *     nobody approves values they did not see
     * @param approvals the approvals that still count: of these exact values, since the last rejection
     * @param proposedBy who set the values; with {@code fourEyes} they cannot approve them
     */
    public record ChangeView(String id, String status, String detail, String entityId, String typeKey,
            String businessKey, int baseVersion, Integer committedVersion, String processKey, String instanceId,
            String requestedBy, Instant openedAt, Instant closedAt, String reason, int approvalsNeeded,
            boolean fourEyes, List<Approval> approvals, List<String> proposedBy, List<ChangeField> fields,
            String digest) {}

    /** Why a person cannot approve the change at a task now. */
    public enum Refusal {
        /** They started the change process. */
        REQUESTER,
        /** They set at least one of the proposed values. */
        AUTHOR,
        /** They approved these values already and another person must. */
        ALREADY_APPROVED,
        /** The reason is missing or the values break the Entity Type. */
        NOT_READY
    }

    /** @param approveOutcome the outcome that approves the change at this task, null when the task approves nothing */
    public record TaskChange(ChangeView change, String approveOutcome, Refusal refusal, String message) {}

    public record ChangeProcessOption(String key, String name, List<String> fields) {}

    /** A field that differs between two versions; {@code before} or {@code after} is null when it was absent. */
    public record FieldDiff(String name, String label, String classification, JsonNode before, JsonNode after) {}

    public record VersionDiff(int from, int to, List<FieldDiff> changes) {}

    private record Request(String id, String projectId, String entityId, String processKey, int typeVersion,
            int baseVersion, String instanceId, String patchJson, String patchSha, String reason, String status,
            String detail, String requestedBy, Instant openedAt, Instant closedAt, Integer committedVersion) {
        boolean open() {
            return "OPEN".equals(status);
        }
    }

    private record Decision(String action, String actor, String activityId, String patchSha, Instant at) {}

    /** The type version a request follows. */
    private record Policy(EntityTypeDocument type, String typeSha, JsonNode fields,
            EntityTypeDocument.ChangeProcess process, EntityLinks.Resolver links) {
        int needed(Collection<String> changed) {
            return type.approvalsNeeded(process, changed);
        }

        boolean pii(String field) {
            EntityTypeDocument.Field declared = type.field(field);
            return declared == null || EntitySealService.containsPii(declared);
        }
    }

    /**
     * @param before the base version in clear
     * @param changes changed field to new value, null when the field is removed
     * @param problems field name to message, without the value of a pii field
     */
    private record Proposal(Map<String, JsonNode> before, Map<String, JsonNode> changes,
            Map<String, String> problems, String reason) {}

    private record Refused(Refusal refusal, String message) {}

    private final EntityBindingService bindings;
    private final EntitySealService seals;
    private final EntityReader entities;
    private final EntityVersionWriter versions;
    private final PiiCipher pii;
    private final EntityLinks links;
    private final PersistenceService persistence;
    private final OutboxService outbox;
    private final ActivityHistoryService history;
    private final JdbcTemplate jdbc;

    public EntityChangeService(EntityBindingService bindings, EntitySealService seals, EntityReader entities,
            EntityVersionWriter versions, PiiCipher pii, PersistenceService persistence, OutboxService outbox,
            ActivityHistoryService history, JdbcTemplate jdbc, EntityLinks links) {
        this.links = links;
        this.bindings = bindings;
        this.seals = seals;
        this.entities = entities;
        this.versions = versions;
        this.pii = pii;
        this.persistence = persistence;
        this.outbox = outbox;
        this.history = history;
        this.jdbc = jdbc;
    }

    public static boolean changes(ProcessInstance instance) {
        EntityBindingMeta meta = instance.getDefinition().getEntityBinding();
        return meta != null && meta.mode() == EntityBindingMeta.Mode.CHANGE;
    }

    /**
     * Opens the request of an instance that has just attached its entity, and
     * locks the entity. Throws a conflict that names the holder when another
     * change is in progress, and {@link EntityAttacher.RefusedException} when
     * this process version cannot change this entity.
     */
    public void open(ProcessInstance instance, EntityAttacher.Attached attached) {
        EntityBindingService.Binding binding = binding(instance);
        String projectId = instance.getProjectId();
        EntityReader.EntityVersion head = entities.version(projectId, attached.entityId(), attached.version(), false)
                .orElseThrow();
        if (head.typeVersion() > binding.typeVersion()) {
            throw new EntityAttacher.RefusedException("entity '" + attached.businessKey() + "' follows version "
                    + head.typeVersion() + " of Entity Type '" + attached.typeKey() + "' and this process was deployed"
                    + " with version " + binding.typeVersion() + "; redeploy the process");
        }
        String requestId = UUID.randomUUID().toString();
        Timestamp now = Timestamp.from(Instant.now());
        int locked = jdbc.update("UPDATE entities SET open_change_request_id = ?, row_version = row_version + 1"
                + " WHERE id = ? AND open_change_request_id IS NULL AND status = 'ACTIVE' AND head_version = ?",
                requestId, attached.entityId(), attached.version());
        if (locked == 0) throw conflict(attached);
        Policy policy = policy(projectId, binding.typeKey(), binding.typeVersion(), instance.getDefinition().getId());
        if (EntitySealService.hasPii(policy.type()) && dataKey(attached.entityId()) == null) {
            // The type gained its first pii field after this entity was sealed.
            jdbc.update("INSERT INTO entity_data_keys (entity_id, project_id, dek_enc, created_at) VALUES (?, ?, ?, ?)",
                    attached.entityId(), projectId, pii.newDataKey().wrapped(), now);
        }
        jdbc.update("INSERT INTO entity_change_requests (" + REQUEST_COLUMNS + ") VALUES (?, ?, ?, ?, ?, ?, ?, '[]',"
                + " ?, NULL, 'OPEN', NULL, ?, ?, NULL, NULL)", requestId, projectId, attached.entityId(),
                instance.getDefinition().getId(), binding.typeVersion(), attached.version(), instance.getId(),
                EMPTY_SHA, requester(instance), now);
        history.record("ENTITY_CHANGE_REQUESTED", instance, null, Map.of("changeRequestId", requestId, "entityId",
                attached.entityId(), "typeKey", attached.typeKey(), "businessKey", attached.businessKey(),
                "baseVersion", attached.version()));
    }

    /**
     * Brings the request in line with the instance as it is now: the proposed
     * values, and the end of the request when the instance ended. Called each
     * time the instance is stored, in its transaction.
     *
     * @param author who runs this command, null for the engine itself
     */
    public void sync(ProcessInstance instance, String author) {
        Request request = byInstance(instance.getProjectId(), instance.getId()).orElse(null);
        if (request == null || !request.open()) return;
        EntityBindingService.Binding binding = binding(instance);
        Policy policy = policy(request, binding.typeKey());
        Proposal proposal = propose(request, policy, binding, instance.getVariables());
        request = store(request, policy, proposal, author);
        if (instance.getStatus() == ProcessStatus.FAILED || instance.getStatus() == ProcessStatus.CANCELLED) {
            close(instance, request, "ABANDONED", "the process instance was "
                    + instance.getStatus().name().toLowerCase(java.util.Locale.ROOT));
        } else if (instance.isCompleted()) {
            end(instance, request, binding, policy, proposal);
        }
    }

    /** Refuses a decision on values that changed after the reviewer read them. */
    public void requireSeen(ProcessInstance instance, String digest) {
        String current = byInstance(instance.getProjectId(), instance.getId()).map(Request::patchSha).orElse(null);
        if (!digest.equals(current)) {
            throw new ProcessEngineException("The proposed values changed since you opened this task; read them again"
                    + " before you decide");
        }
    }

    /**
     * Records the decision taken at an approving step, after the submitted
     * values were written. Refuses an approval the policy does not accept, which
     * rolls the whole task completion back.
     */
    public void decide(ProcessInstance instance, String activityId, String taskId, String user, String outcome) {
        String accept = instance.getDefinition().getEntityBinding().approvingOutcome(activityId);
        if (accept == null) return;
        sync(instance, user);
        Request request = byInstance(instance.getProjectId(), instance.getId()).orElse(null);
        if (request == null || !request.open()) {
            throw new ProcessEngineException("The change request of this process instance is no longer open");
        }
        boolean approved = accept.equals(outcome);
        if (approved) {
            Refused refused = refusal(instance, request, user);
            if (refused != null) throw new ProcessEngineException(refused.message());
        }
        record(request, approved ? "APPROVED" : "REJECTED", user, activityId, taskId);
    }

    /**
     * Refuses an approving task to someone who could never approve it: holding
     * it would only keep it from the people who can. A change that is not
     * ready yet is no reason to refuse, a reviewer may send it back.
     */
    public void requireMayTake(ProcessInstance instance, String activityId, String user) {
        if (instance.getDefinition().getEntityBinding().approvingOutcome(activityId) == null) return;
        Request request = byInstance(instance.getProjectId(), instance.getId()).orElse(null);
        if (request == null || !request.open()) return;
        Refused refused = refusal(instance, request, user);
        if (refused != null && refused.refusal() != Refusal.NOT_READY) {
            throw new ProcessEngineException(refused.message());
        }
    }

    /** The change an instance proposes, or proposed; empty for an instance that changes no entity. */
    public Optional<ChangeView> ofInstance(ProcessInstance instance, boolean revealPii) {
        return byInstance(instance.getProjectId(), instance.getId())
                .map(request -> view(request, revealPii, revealPii, Map.of()));
    }

    /**
     * What the person at a task sees. The proposed values are variables of the
     * instance, which a task already shows, so only the entity's own
     * {@code pii} values are masked.
     */
    public Optional<TaskChange> ofTask(ProcessInstance instance, String activityId, String user, boolean revealPii) {
        if (!changes(instance)) return Optional.empty();
        Request request = byInstance(instance.getProjectId(), instance.getId()).orElse(null);
        if (request == null) return Optional.empty();
        String accept = instance.getDefinition().getEntityBinding().approvingOutcome(activityId);
        EntityBindingService.Binding binding = binding(instance);
        Policy policy = policy(request, binding.typeKey());
        Proposal proposal = propose(request, policy, binding, instance.getVariables());
        Refused refused = accept == null || !request.open() ? null
                : refusal(request, policy, proposal, decisions(request.id()), user);
        return Optional.of(new TaskChange(view(request, revealPii, true, proposal.problems()), accept,
                refused == null ? null : refused.refusal(), refused == null ? null : refused.message()));
    }

    /**
     * The entity's current values by field name, in clear, for a form that is
     * prefilled with them: a field the person left alone keeps its value.
     */
    public Map<String, Object> currentValues(ProcessInstance instance) {
        Request request = byInstance(instance.getProjectId(), instance.getId()).orElse(null);
        if (request == null) return Map.of();
        Map<String, Object> values = new LinkedHashMap<>();
        base(request).forEach((name, value) -> values.put(name, plain(value)));
        return values;
    }

    public boolean isPii(ProcessInstance instance, String field) {
        EntityBindingService.Binding binding = binding(instance);
        return policy(instance.getProjectId(), binding.typeKey(), binding.typeVersion(),
                instance.getDefinition().getId()).pii(field);
    }

    public List<ChangeSummary> list(String projectId, String entityId) {
        return jdbc.query("SELECT " + REQUEST_COLUMNS + " FROM entity_change_requests WHERE project_id = ?"
                + " AND entity_id = ? ORDER BY opened_at DESC, id", (row, index) -> request(row), projectId, entityId)
                .stream().map(request -> new ChangeSummary(request.id(), request.status(), request.detail(),
                        request.processKey(), request.instanceId(), request.baseVersion(), request.committedVersion(),
                        request.requestedBy(), request.openedAt(), request.closedAt(), request.reason())).toList();
    }

    public Optional<ChangeView> find(String projectId, String entityId, String requestId, boolean revealPii) {
        return jdbc.query("SELECT " + REQUEST_COLUMNS + " FROM entity_change_requests WHERE project_id = ?"
                + " AND entity_id = ? AND id = ?", (row, index) -> request(row), projectId, entityId, requestId)
                .stream().findFirst().map(request -> view(request, revealPii, revealPii, Map.of()));
    }

    /** The id of the request an instance opened. */
    public Optional<String> requestOf(String projectId, String instanceId) {
        return byInstance(projectId, instanceId).map(Request::id);
    }

    /** The deployed processes that can change entities of this type, with the fields each one can change. */
    public List<ChangeProcessOption> processes(String projectId, String typeKey) {
        Integer latest = jdbc.queryForObject("SELECT MAX(version) FROM entity_types WHERE project_id = ?"
                + " AND type_key = ?", Integer.class, projectId, typeKey);
        if (latest == null) return List.of();
        List<ChangeProcessOption> options = new ArrayList<>();
        for (EntityTypeDocument.ChangeProcess listed
                : bindings.pinned(projectId, typeKey, latest).document().change().processes()) {
            ProcessDefinitionEntity deployed =
                    persistence.findProcessDefinitionByProjectAndId(projectId, listed.key());
            EntityBindingService.Binding binding = deployed == null ? null
                    : bindings.fromJson(deployed.getEntityBinding());
            if (binding == null || !binding.changes() || !binding.typeKey().equals(typeKey)) continue;
            options.add(new ChangeProcessOption(listed.key(), deployed.getName(),
                    List.copyOf(binding.mapping().keySet())));
        }
        return options;
    }

    /** What changed between two versions of an entity; empty when one of them does not exist. */
    public Optional<VersionDiff> diff(String projectId, String entityId, int from, int to, boolean revealPii) {
        var before = entities.version(projectId, entityId, from, true);
        var after = entities.version(projectId, entityId, to, true);
        if (before.isEmpty() || after.isEmpty()) return Optional.empty();
        // A field is masked when either version stored it encrypted, whatever the type says today.
        Set<String> encrypted = new LinkedHashSet<>(encrypted(projectId, entityId, from));
        encrypted.addAll(encrypted(projectId, entityId, to));
        EntityTypeDocument oldType = type(projectId, before.get());
        EntityTypeDocument newType = type(projectId, after.get());
        Map<String, JsonNode> old = values(before.get().content().path("data"));
        Map<String, JsonNode> now = values(after.get().content().path("data"));
        Set<String> names = new LinkedHashSet<>();
        newType.fields().forEach(field -> names.add(field.name()));
        names.addAll(old.keySet());
        names.addAll(now.keySet());
        List<FieldDiff> changes = new ArrayList<>();
        for (String name : names) {
            if (same(old.get(name), now.get(name))) continue;
            EntityTypeDocument.Field declared = newType.field(name) == null ? oldType.field(name)
                    : newType.field(name);
            boolean hide = !revealPii && encrypted.contains(name);
            changes.add(new FieldDiff(name, declared == null ? null : declared.label(), classification(declared),
                    shown(old.get(name), hide), shown(now.get(name), hide)));
        }
        return Optional.of(new VersionDiff(from, to, changes));
    }

    // ---- proposing -------------------------------------------------------------------------------------------

    /**
     * The mapping evaluated over the variables. A variable that does not exist
     * leaves its field alone; {@code null} and empty text clear it.
     */
    private Proposal propose(Request request, Policy policy, EntityBindingService.Binding binding,
            Map<String, Object> variables) {
        Map<String, JsonNode> before = base(request);
        Map<String, JsonNode> changes = new LinkedHashMap<>();
        Map<String, String> problems = new LinkedHashMap<>();
        for (Map.Entry<String, String> mapped : binding.mapping().entrySet()) {
            String name = mapped.getKey();
            Object value;
            try {
                value = WorkflowExpressions.compile(mapped.getValue()).evaluate(variables);
            } catch (ExpressionEvaluationException exception) {
                if (!exception.isMissingValue()) {
                    problems.put(name, policy.pii(name) ? "could not be evaluated"
                            : "could not be evaluated: " + exception.getReason());
                }
                continue;
            }
            JsonNode proposed = value == null || "".equals(value) ? null : normalised(policy, name, value);
            if (!same(before.get(name), proposed)) changes.put(name, proposed);
        }
        return new Proposal(before, changes, validated(policy, before, changes, problems),
                reason(binding.reason(), variables));
    }

    /** The value as the entity would hold it, or as given when the type refuses it. */
    private static JsonNode normalised(Policy policy, String name, Object value) {
        try {
            return EntityDataValidator.data(JSON.createArrayNode().add(declared(policy, name)), Map.of(name, value),
                    policy.links()).path(name);
        } catch (EntityDataValidator.Invalid invalid) {
            return JSON.valueToTree(value);
        }
    }

    /** Checks the whole next version: a change may also be refused for a field it leaves alone. */
    private static Map<String, String> validated(Policy policy, Map<String, JsonNode> before,
            Map<String, JsonNode> changes, Map<String, String> found) {
        Map<String, String> problems = new LinkedHashMap<>(found);
        Map<String, JsonNode> next = next(policy, before, changes);
        for (JsonNode field : policy.fields()) {
            String name = field.path("name").asText();
            JsonNode value = next.get(name);
            Map<String, Object> single = value == null ? Map.of() : Map.of(name, plain(value));
            try {
                EntityDataValidator.data(JSON.createArrayNode().add(field), single, policy.links());
            } catch (EntityDataValidator.Invalid invalid) {
                String message = value == null ? "is required" : policy.pii(name) ? "does not match the Entity Type"
                        : String.join("; ", invalid.problems()).replace(name + ": ", "");
                problems.putIfAbsent(name, message);
            }
        }
        return problems;
    }

    /** The values of the next version, in the order and with the fields of the pinned type. */
    private static Map<String, JsonNode> next(Policy policy, Map<String, JsonNode> before,
            Map<String, JsonNode> changes) {
        Map<String, JsonNode> next = new LinkedHashMap<>();
        for (EntityTypeDocument.Field field : policy.type().fields()) {
            JsonNode value = changes.containsKey(field.name()) ? changes.get(field.name()) : before.get(field.name());
            if (value != null) next.put(field.name(), value);
        }
        return next;
    }

    private static String reason(String expression, Map<String, Object> variables) {
        try {
            Object value = WorkflowExpressions.compile(expression).evaluate(variables);
            return value == null || value.toString().isBlank() ? null : value.toString().strip();
        } catch (ExpressionEvaluationException notYet) {
            return null;
        }
    }

    /** Keeps the proposal when it is not the one already stored, and who made it. */
    private Request store(Request request, Policy policy, Proposal proposal, String author) {
        byte[] key = dataKey(request.entityId());
        String sha = hash(request, policy, proposal, key);
        if (sha.equals(request.patchSha())) return request;
        boolean first = EMPTY_SHA.equals(request.patchSha());
        ArrayNode patch = JSON.createArrayNode();
        proposal.changes().forEach((name, value) -> {
            ObjectNode operation = operation(patch, proposal.before(), name, value);
            if (value == null) return;
            if (policy.pii(name)) {
                operation.putObject("value").put(EntityReader.PII_MARKER,
                        pii.encrypt(key, request.entityId(), name, CanonicalJson.write(value)));
            } else {
                operation.set("value", value);
            }
        });
        String reason = proposal.reason();
        String kept = reason != null && reason.length() > MAX_REASON_LENGTH
                ? reason.substring(0, MAX_REASON_LENGTH) : reason;
        jdbc.update("UPDATE entity_change_requests SET patch_json = ?, patch_sha256 = ?, reason = ? WHERE id = ?",
                CanonicalJson.write(patch), sha, kept, request.id());
        Request stored = byInstance(request.projectId(), request.instanceId()).orElseThrow();
        // The empty proposal of a new instance is nobody's work.
        if (author != null && !(first && proposal.changes().isEmpty() && reason == null)) {
            record(stored, "PROPOSED", author, null, null);
        }
        return stored;
    }

    private static String hash(Request request, Policy policy, Proposal proposal, byte[] key) {
        ObjectNode hashed = JSON.createObjectNode();
        hashed.put("base_version", request.baseVersion());
        hashed.put("reason", proposal.reason());
        ArrayNode operations = hashed.putArray("operations");
        proposal.changes().forEach((name, value) -> {
            ObjectNode operation = operation(operations, proposal.before(), name, value);
            if (value == null) return;
            if (policy.pii(name)) {
                operation.putObject("value").put(EntityReader.PII_MARKER, mac(key, name, CanonicalJson.write(value)));
            } else {
                operation.set("value", value);
            }
        });
        return CanonicalJson.sha256(hashed);
    }

    private static ObjectNode operation(ArrayNode patch, Map<String, JsonNode> before, String name, JsonNode value) {
        return patch.addObject().put("op", value == null ? "remove" : before.containsKey(name) ? "replace" : "add")
                .put("path", "/" + name);
    }

    private static String mac(byte[] key, String field, String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(("abada.entity.patch:" + field + ":" + value)
                    .getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Cannot hash a pii field", exception);
        }
    }

    // ---- approving -------------------------------------------------------------------------------------------

    private Refused refusal(ProcessInstance instance, Request request, String user) {
        EntityBindingService.Binding binding = binding(instance);
        Policy policy = policy(request, binding.typeKey());
        return refusal(request, policy, propose(request, policy, binding, instance.getVariables()),
                decisions(request.id()), user);
    }

    private Refused refusal(Request request, Policy policy, Proposal proposal, List<Decision> decisions,
            String user) {
        if (policy.process().approvals().fourEyes()) {
            if (request.requestedBy().equals(user)) {
                return new Refused(Refusal.REQUESTER, "'" + user + "' asked for this change, so someone else must"
                        + " approve it");
            }
            if (decisions.stream().anyMatch(decision -> decision.action().equals("PROPOSED")
                    && decision.actor().equals(user))) {
                return new Refused(Refusal.AUTHOR, "'" + user + "' proposed values of this change, so someone else"
                        + " must approve it");
            }
        }
        Map<String, Decision> approvals = approvals(decisions, request.patchSha());
        int needed = policy.needed(proposal.changes().keySet());
        if (approvals.containsKey(user) && approvals.size() < needed) {
            return new Refused(Refusal.ALREADY_APPROVED, "'" + user + "' already approved this change; it needs "
                    + needed + " different people");
        }
        List<String> missing = missing(proposal);
        return missing.isEmpty() ? null : new Refused(Refusal.NOT_READY,
                "This change cannot be approved yet: " + String.join("; ", missing));
    }

    private static List<String> missing(Proposal proposal) {
        List<String> missing = new ArrayList<>();
        if (proposal.reason() == null) {
            missing.add("the reason is missing");
        } else if (proposal.reason().length() > MAX_REASON_LENGTH) {
            missing.add("the reason is longer than " + MAX_REASON_LENGTH + " characters");
        }
        proposal.problems().forEach((name, problem) -> missing.add(name + ": " + problem));
        return missing;
    }

    /** Who approved these exact values since the last rejection, oldest first. */
    private static Map<String, Decision> approvals(List<Decision> decisions, String patchSha) {
        Map<String, Decision> approvals = new LinkedHashMap<>();
        for (Decision decision : decisions) {
            if (decision.action().equals("REJECTED")) approvals.clear();
            if (decision.action().equals("APPROVED") && decision.patchSha().equals(patchSha)) {
                approvals.putIfAbsent(decision.actor(), decision);
            }
        }
        return approvals;
    }

    private void record(Request request, String action, String actor, String activityId, String taskId) {
        jdbc.update("INSERT INTO entity_change_decisions (project_id, change_request_id, action, actor, activity_id,"
                + " task_id, patch_sha256, decided_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)", request.projectId(),
                request.id(), action, actor, activityId, taskId, request.patchSha(), Timestamp.from(Instant.now()));
    }

    private List<Decision> decisions(String requestId) {
        return jdbc.query("SELECT action, actor, activity_id, patch_sha256, decided_at FROM entity_change_decisions"
                + " WHERE change_request_id = ? ORDER BY id", (row, index) -> new Decision(row.getString(1),
                        row.getString(2), row.getString(3), row.getString(4), row.getTimestamp(5).toInstant()),
                requestId);
    }

    // ---- ending ----------------------------------------------------------------------------------------------

    private void end(ProcessInstance instance, Request request, EntityBindingService.Binding binding, Policy policy,
            Proposal proposal) {
        List<Decision> decisions = decisions(request.id());
        String last = decisions.stream().map(Decision::action).filter(action -> !action.equals("PROPOSED"))
                .reduce((first, second) -> second).orElse(null);
        Map<String, Decision> approvals = approvals(decisions, request.patchSha());
        int needed = policy.needed(proposal.changes().keySet());
        if ("REJECTED".equals(last)) {
            close(instance, request, "REJECTED", null);
        } else if (proposal.changes().isEmpty()) {
            close(instance, request, "ABANDONED", "no field changed");
        } else if (approvals.size() < needed) {
            close(instance, request, "ABANDONED", "the process ended with " + approvals.size() + " of " + needed
                    + " approvals of the final values");
        } else {
            commit(instance, request, binding, policy, proposal, approvals.values());
        }
    }

    private void close(ProcessInstance instance, Request request, String status, String detail) {
        jdbc.update("UPDATE entity_change_requests SET status = ?, status_detail = ?, closed_at = ? WHERE id = ?",
                status, detail, Timestamp.from(Instant.now()), request.id());
        jdbc.update("UPDATE entities SET open_change_request_id = NULL, row_version = row_version + 1 WHERE id = ?"
                + " AND open_change_request_id = ?", request.entityId(), request.id());
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("changeRequestId", request.id());
        details.put("entityId", request.entityId());
        if (detail != null) details.put("detail", detail);
        history.record("ENTITY_CHANGE_" + status, instance, null, details);
    }

    private void commit(ProcessInstance instance, Request request, EntityBindingService.Binding binding,
            Policy policy, Proposal proposal, Collection<Decision> approvals) {
        String projectId = request.projectId();
        String entityId = request.entityId();
        List<String> missing = missing(proposal);
        if (!missing.isEmpty()) {
            throw new ProcessEngineException("The approved change cannot be written: " + String.join("; ", missing));
        }
        if (!entities.verify(projectId, entityId).map(EntityReader.Verification::valid).orElse(false)) {
            throw new ProcessEngineException("The entity failed its integrity check, so it cannot be changed; verify"
                    + " it first");
        }
        EntityReader.EntitySummary entity = entities.find(projectId, entityId).orElseThrow();
        EntityReader.EntityVersion head = entities.version(projectId, entityId, request.baseVersion(), false)
                .orElseThrow();
        ProcessDefinitionEntity deployment =
                persistence.findProcessDefinitionByDeploymentId(instance.getProcessDefinitionDeploymentId());
        int version = request.baseVersion() + 1;
        Instant now = Instant.now();
        byte[] key = dataKey(entityId);

        ObjectNode content = JSON.createObjectNode();
        content.put("format", EntityChain.CONTENT_FORMAT);
        ObjectNode header = content.putObject("entity");
        header.put("id", entityId);
        header.put("type", binding.typeKey());
        header.put("type_version", binding.typeVersion());
        header.put("type_sha256", policy.typeSha());
        header.put("business_key", entity.businessKey());
        header.put("version", version);
        ObjectNode data = content.putObject("data");
        ObjectNode provenance = JSON.createObjectNode();
        next(policy, proposal.before(), proposal.changes()).forEach((name, value) -> {
            JsonNode stored = head.content().path("data").path(name);
            boolean changed = proposal.changes().containsKey(name);
            if (!changed && (stored.has(EntityReader.PII_MARKER) || !policy.pii(name))) {
                data.set(name, stored);
            } else if (policy.pii(name)) {
                data.putObject(name).put(EntityReader.PII_MARKER,
                        pii.encrypt(key, entityId, name, CanonicalJson.write(value)));
            } else {
                data.set(name, value);
            }
            if (changed) {
                provenance.putObject(name).put("source", "mapping").put("expression", binding.mapping().get(name))
                        .put("instance_id", instance.getId()).put("version", version);
            } else if (head.content().path("provenance").has(name)) {
                provenance.set(name, head.content().path("provenance").path(name));
            }
        });
        content.set("system", EntitySealService.system(instance, deployment, now));
        ObjectNode change = content.putObject("change");
        change.put("request_id", request.id());
        change.put("base_version", request.baseVersion());
        change.put("process", request.processKey());
        change.put("reason", request.reason());
        change.put("requested_by", request.requestedBy());
        ArrayNode approvedBy = change.putArray("approved_by");
        approvals.forEach(approval -> approvedBy.addObject().put("user", approval.actor())
                .put("activity", approval.activityId()).put("at", approval.at().toString()));
        ArrayNode fields = change.putArray("fields");
        proposal.changes().keySet().forEach(fields::add);
        content.set("provenance", provenance);

        Timestamp at = Timestamp.from(now);
        int moved = jdbc.update("UPDATE entities SET head_version = ?, open_change_request_id = NULL, updated_at = ?,"
                + " row_version = row_version + 1 WHERE id = ? AND head_version = ? AND open_change_request_id = ?",
                version, at, entityId, request.baseVersion(), request.id());
        if (moved == 0) {
            throw new ProcessEngineException("Entity '" + entity.businessKey() + "' is no longer at version "
                    + request.baseVersion() + ", which this change was approved on");
        }
        EntityVersionWriter.Written written = versions.write(new EntityVersionWriter.Version(entityId, projectId,
                binding.typeKey(), binding.typeVersion(), version, content, head.chainSha256(), instance.getId(),
                request.id(), request.reason(), request.requestedBy(), now));
        jdbc.update("INSERT INTO entity_links (project_id, entity_id, version, instance_id, activity_id, role,"
                + " attached_at) VALUES (?, ?, ?, ?, NULL, 'CHANGED_BY', ?)", projectId, entityId, version,
                instance.getId(), at);
        jdbc.update("UPDATE entity_change_requests SET status = 'COMMITTED', closed_at = ?, committed_version = ?"
                + " WHERE id = ?", at, version, request.id());

        // Names of the changed fields only: values and the reason stay in the entity.
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("entityId", entityId);
        event.put("typeKey", binding.typeKey());
        event.put("typeVersion", binding.typeVersion());
        event.put("businessKey", entity.businessKey());
        event.put("version", version);
        event.put("changeRequestId", request.id());
        event.put("fields", List.copyOf(proposal.changes().keySet()));
        event.put("chainSha256", written.chainSha256());
        event.put("keyId", written.keyId());
        event.put("processInstanceId", instance.getId());
        event.put("processKey", instance.getDefinition().getId());
        outbox.enqueue(COMMITTED_EVENT, "entity", entityId, projectId, event);
        history.record("ENTITY_CHANGE_COMMITTED", instance, null, Map.of("changeRequestId", request.id(), "entityId",
                entityId, "typeKey", binding.typeKey(), "businessKey", entity.businessKey(), "version", version,
                "chainSha256", written.chainSha256()));
    }

    // ---- reading ---------------------------------------------------------------------------------------------

    /** @param evaluation problems only the running instance knows, such as an expression that fails */
    private ChangeView view(Request request, boolean revealBefore, boolean revealAfter,
            Map<String, String> evaluation) {
        EntityReader.EntitySummary entity = entities.find(request.projectId(), request.entityId()).orElseThrow();
        Policy policy = policy(request, entity.typeKey());
        Map<String, JsonNode> before = base(request);
        Map<String, JsonNode> changes = patch(request);
        Map<String, String> problems = request.open() ? validated(policy, before, changes, evaluation) : Map.of();
        List<ChangeField> fields = new ArrayList<>();
        for (String name : policy.process().fields()) {
            EntityTypeDocument.Field field = policy.type().field(name);
            boolean changed = changes.containsKey(name);
            JsonNode now = before.get(name);
            // An unchanged value is the entity's own, so it follows the rule of the current value.
            JsonNode after = changed ? shown(changes.get(name), policy.pii(name) && !revealAfter)
                    : shown(now, policy.pii(name) && !revealBefore);
            fields.add(new ChangeField(name, field.label(), field.type().wireName(), field.required(),
                    classification(field), changed, shown(now, policy.pii(name) && !revealBefore), after,
                    problems.get(name)));
        }
        List<Decision> decisions = decisions(request.id());
        List<Approval> approvals = approvals(decisions, request.patchSha()).values().stream()
                .map(decision -> new Approval(decision.actor(), decision.activityId(), decision.at())).toList();
        List<String> authors = decisions.stream().filter(decision -> decision.action().equals("PROPOSED"))
                .map(Decision::actor).distinct().toList();
        return new ChangeView(request.id(), request.status(), request.detail(), request.entityId(), entity.typeKey(),
                entity.businessKey(), request.baseVersion(), request.committedVersion(), request.processKey(),
                request.instanceId(), request.requestedBy(), request.openedAt(), request.closedAt(), request.reason(),
                policy.needed(changes.keySet()), policy.process().approvals().fourEyes(), approvals, authors, fields,
                request.patchSha());
    }

    /** The stored patch as changed field to new value, in clear. */
    private Map<String, JsonNode> patch(Request request) {
        Map<String, JsonNode> changes = new LinkedHashMap<>();
        byte[] key = null;
        for (JsonNode operation : tree(request.patchJson())) {
            String name = operation.path("path").asText().substring(1);
            JsonNode value = operation.get("value");
            if (value != null && value.has(EntityReader.PII_MARKER)) {
                if (key == null) key = dataKey(request.entityId());
                // Without the key the ciphertext stands for the value, as in EntityReader.
                if (key != null) {
                    value = tree(pii.decrypt(key, request.entityId(), name,
                            value.path(EntityReader.PII_MARKER).asText()));
                }
            }
            changes.put(name, value);
        }
        return changes;
    }

    private Map<String, JsonNode> base(Request request) {
        return values(entities.version(request.projectId(), request.entityId(), request.baseVersion(), true)
                .orElseThrow().content().path("data"));
    }

    private Set<String> encrypted(String projectId, String entityId, int version) {
        Set<String> names = new LinkedHashSet<>();
        values(entities.version(projectId, entityId, version, false).orElseThrow().content().path("data"))
                .forEach((name, value) -> {
                    if (value.has(EntityReader.PII_MARKER)) names.add(name);
                });
        return names;
    }

    private EntityTypeDocument type(String projectId, EntityReader.EntityVersion version) {
        return bindings.pinned(projectId, version.typeKey(), version.typeVersion()).document();
    }

    private Policy policy(Request request, String typeKey) {
        return policy(request.projectId(), typeKey, request.typeVersion(), request.processKey());
    }

    private Policy policy(String projectId, String typeKey, int typeVersion, String processKey) {
        EntityBindingService.PinnedType pinned = bindings.pinned(projectId, typeKey, typeVersion);
        if (pinned == null) {
            throw new IllegalStateException("Entity Type '" + typeKey + "' version " + typeVersion
                    + " pinned by process '" + processKey + "' no longer exists");
        }
        return new Policy(pinned.document(), pinned.schemaSha256(),
                seals.typeTree(projectId, typeKey, typeVersion).path("fields"),
                Objects.requireNonNull(pinned.document().changeProcess(processKey)), links.in(projectId));
    }

    private EntityBindingService.Binding binding(ProcessInstance instance) {
        ProcessDefinitionEntity deployment =
                persistence.findProcessDefinitionByDeploymentId(instance.getProcessDefinitionDeploymentId());
        EntityBindingService.Binding binding = deployment == null ? null
                : bindings.fromJson(deployment.getEntityBinding());
        if (binding == null) {
            throw new ProcessEngineException("Process '" + instance.getDefinition().getId()
                    + "' declares metadata.entity but this version pinned no Entity Type; redeploy it");
        }
        return binding;
    }

    private ApiException conflict(EntityAttacher.Attached attached) {
        String holder = jdbc.query("SELECT r.change_process_key, r.instance_id FROM entities e"
                + " JOIN entity_change_requests r ON r.id = e.open_change_request_id WHERE e.id = ?",
                (row, index) -> "process '" + row.getString(1) + "' (instance " + row.getString(2) + ")",
                attached.entityId()).stream().findFirst().orElse(null);
        return new ApiException(HttpStatus.CONFLICT, ApiErrorCode.ENGINE_COMMAND_REJECTED, "Entity '"
                + attached.businessKey() + "' " + (holder == null ? "has just been changed; start again"
                        : "is already being changed by " + holder + "; wait until it ends"));
    }

    private Optional<Request> byInstance(String projectId, String instanceId) {
        return jdbc.query("SELECT " + REQUEST_COLUMNS + " FROM entity_change_requests WHERE project_id = ?"
                + " AND instance_id = ?", (row, index) -> request(row), projectId, instanceId).stream().findFirst();
    }

    private static Request request(ResultSet row) throws SQLException {
        Timestamp closed = row.getTimestamp(15);
        int committed = row.getInt(16);
        Integer committedVersion = row.wasNull() ? null : committed;
        return new Request(row.getString(1), row.getString(2), row.getString(3), row.getString(4), row.getInt(5),
                row.getInt(6), row.getString(7), row.getString(8), row.getString(9), row.getString(10),
                row.getString(11), row.getString(12), row.getString(13), row.getTimestamp(14).toInstant(),
                closed == null ? null : closed.toInstant(), committedVersion);
    }

    /** The entity's data key in clear, or null when it has none or it was destroyed. */
    private byte[] dataKey(String entityId) {
        List<String> wrapped = jdbc.queryForList("SELECT dek_enc FROM entity_data_keys WHERE entity_id = ?"
                + " AND destroyed_at IS NULL", String.class, entityId);
        return wrapped.isEmpty() || wrapped.getFirst() == null ? null : pii.unwrap(wrapped.getFirst());
    }

    private static String requester(ProcessInstance instance) {
        return instance.getStartedBy() == null ? "system" : instance.getStartedBy();
    }

    private static JsonNode declared(Policy policy, String name) {
        for (JsonNode field : policy.fields()) {
            if (field.path("name").asText().equals(name)) return field;
        }
        throw new IllegalStateException("'" + name + "' is not a field of the pinned Entity Type");
    }

    private static Map<String, JsonNode> values(JsonNode data) {
        Map<String, JsonNode> values = new LinkedHashMap<>();
        for (Iterator<Map.Entry<String, JsonNode>> fields = data.fields(); fields.hasNext();) {
            Map.Entry<String, JsonNode> field = fields.next();
            values.put(field.getKey(), field.getValue());
        }
        return values;
    }

    private static boolean same(JsonNode first, JsonNode second) {
        if (first == null || second == null) return first == second;
        return CanonicalJson.write(first).equals(CanonicalJson.write(second));
    }

    private static JsonNode shown(JsonNode value, boolean hide) {
        return value == null || !hide ? value : JSON.createObjectNode().putNull(EntityReader.PII_MARKER);
    }

    private static String classification(EntityTypeDocument.Field field) {
        return field == null || field.classification() == null ? null : field.classification().wireName();
    }

    private static Object plain(JsonNode value) {
        return JSON.convertValue(value, new TypeReference<Object>() {});
    }

    private static JsonNode tree(String json) {
        try {
            return JSON.readTree(json);
        } catch (IOException exception) {
            throw new IllegalStateException("Stored change request is not JSON", exception);
        }
    }
}

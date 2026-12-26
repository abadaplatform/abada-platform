package com.abada.engine.forms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * A form's optional link to an Entity Type: {@code entityType} names the type,
 * and a field's {@code entityField} the entity field it fills. A linked field
 * takes the rules of the entity field; the form may be stricter, never looser,
 * so a value a linked form accepts is one the entity accepts too.
 *
 * <p>Resolved when a definition is deployed. The pinned form carries the
 * combined rules, so completing a task needs no entity lookup. Two of them are
 * written by the engine only: {@code entityPattern} (the entity's pattern, next
 * to the form's own) and {@code integer}. Whether an entity field is required
 * is not copied: a file may be filled over several tasks, so that is checked
 * over the whole process ({@code EntityBindingService}).
 *
 * <p>The Studio's {@code lib/forms/entityLink.ts} is the same contract; both run
 * {@code forms/entity-link-conformance.json}.
 */
public final class FormEntityLink {
    private static final Set<String> TEXT = Set.of("string", "textarea", "email", "url");

    /** One finding on a field ({@code ""} for the form); the message names rules, never submitted values. */
    public record Problem(String field, String code, String message) {}

    /** A form field that fills an entity field. {@code canBeBlank}: a completed task may leave it without a value. */
    public record Link(String entityType, String entityField, String variable, boolean canBeBlank) {}

    /** The form with the combined rules (the same node when it is not linked). */
    public record Result(JsonNode schema, List<Link> links, List<Problem> problems, List<Problem> warnings) {}

    private FormEntityLink() {}

    /** @param types an Entity Type document by key, or null when the project has none */
    public static Result resolve(JsonNode form, Function<String, JsonNode> types) {
        JsonNode formFields = form == null ? null : form.path("fields");
        boolean linked = form != null && form.isObject() && form.hasNonNull("entityType");
        List<Problem> problems = new ArrayList<>();
        if (!linked) {
            if (formFields != null && formFields.isArray()) {
                for (JsonNode field : formFields) {
                    if (field.hasNonNull("entityField")) {
                        problems.add(new Problem(field.path("id").asText(), "no_type", "field '"
                                + field.path("id").asText() + "' names an entity field but the form names no entityType"));
                    }
                }
            }
            return new Result(form, List.of(), problems, List.of());
        }
        String typeKey = form.path("entityType").asText();
        JsonNode type = types.apply(typeKey);
        if (type == null) {
            problems.add(new Problem("", "unknown_type", "Entity Type '" + typeKey
                    + "' does not exist in this project; add it under resources/ or unlink the form"));
            return new Result(form, List.of(), problems, List.of());
        }
        Map<String, JsonNode> entityFields = new LinkedHashMap<>();
        type.path("fields").forEach(field -> entityFields.put(field.path("name").asText(), field));

        ObjectNode effective = form.deepCopy();
        List<Link> links = new ArrayList<>();
        List<Problem> warnings = new ArrayList<>();
        Set<String> used = new HashSet<>();
        for (JsonNode node : effective.path("fields")) {
            if (!node.hasNonNull("entityField")) continue;
            ObjectNode field = (ObjectNode) node;
            String id = field.path("id").asText();
            String name = field.path("entityField").asText();
            JsonNode entity = entityFields.get(name);
            if (entity == null) {
                problems.add(new Problem(id, "unknown_field", "field '" + id + "' is linked to '" + name
                        + "', which Entity Type '" + typeKey + "' does not declare"));
                continue;
            }
            if (!used.add(name)) {
                problems.add(new Problem(id, "duplicate", "field '" + id + "' is linked to '" + name
                        + "', which another field of the form already fills"));
                continue;
            }
            field.remove("entityPattern");
            field.remove("integer");
            int before = problems.size();
            combine(field, id, entity, name, problems, warnings);
            if (problems.size() == before) links.add(new Link(typeKey, name, id, canBeBlank(field)));
        }
        return new Result(effective, links, problems, warnings);
    }

    /**
     * The form without its fields linked to an entity field outside {@code allowed}, in {@code fields} and
     * in {@code layout}: what a change process shows of a form made for the whole entity.
     */
    public static Result restrict(Result linked, Set<String> allowed) {
        Set<String> dropped = new java.util.LinkedHashSet<>();
        for (Link link : linked.links()) {
            if (!allowed.contains(link.entityField())) dropped.add(link.variable());
        }
        if (dropped.isEmpty()) return linked;
        ObjectNode form = linked.schema().deepCopy();
        removeIf((ArrayNode) form.path("fields"), field -> dropped.contains(field.path("id").asText()));
        for (JsonNode section : form.path("layout").path("sections")) {
            if (!(section.path("rows") instanceof ArrayNode rows)) continue;
            for (JsonNode row : rows) {
                if (row instanceof ArrayNode cells) {
                    removeIf(cells, cell -> dropped.contains(cell.isTextual() ? cell.asText()
                            : cell.path("field").asText()));
                }
            }
            removeIf(rows, row -> row.isArray() && row.isEmpty());
        }
        List<Problem> warnings = new ArrayList<>(linked.warnings());
        for (String id : dropped) {
            warnings.add(new Problem(id, "not_allowed", "field '" + id
                    + "' is left out: this process may not change the entity field it is linked to"));
        }
        return new Result(form, linked.links().stream().filter(link -> !dropped.contains(link.variable())).toList(),
                linked.problems(), warnings);
    }

    private static void removeIf(ArrayNode array, java.util.function.Predicate<JsonNode> test) {
        for (int index = array.size() - 1; index >= 0; index--) {
            if (test.test(array.get(index))) array.remove(index);
        }
    }

    private static void combine(ObjectNode field, String id, JsonNode entity, String name, List<Problem> problems,
            List<Problem> warnings) {
        String formType = field.path("type").asText();
        String entityType = entity.path("type").asText();
        JsonNode itemType = entity.path("items");
        boolean several = field.path("multiple").asBoolean(false);
        boolean fits = switch (entityType) {
            // A closed list of values is a choice: free text would accept others.
            case "string" -> formType.equals("select") || formType.equals("radio")
                    || TEXT.contains(formType) && !entity.has("enum");
            case "enum" -> formType.equals("select") || formType.equals("radio");
            case "number" -> formType.equals("number") || formType.equals("currency");
            case "integer" -> formType.equals("number");
            case "boolean", "date", "datetime" -> formType.equals(entityType);
            case "file" -> formType.equals("file") && !several;
            case "list" -> switch (itemType.path("type").asText()) {
                case "string", "enum" -> formType.equals("multiselect") || formType.equals("checkbox-group");
                case "file" -> formType.equals("file") && several;
                default -> false;
            };
            default -> false;
        };
        if (!fits) {
            problems.add(new Problem(id, "type", "field '" + id + "' is a " + formType + " and cannot fill '" + name
                    + "', " + describe(entity)));
            return;
        }
        switch (formType) {
            case "select", "radio" -> options(field, id, entity, name, problems);
            case "multiselect", "checkbox-group" -> options(field, id, itemType, name, problems);
            case "string", "textarea", "email", "url" -> {
                bound(field, "minLength", entity.path("min_length"), 1, id, name, problems);
                // A form text is capped anyway; a larger limit adds nothing.
                if (entity.path("max_length").asInt(Integer.MAX_VALUE) < FormSchema.MAX_TEXT_LENGTH) {
                    bound(field, "maxLength", entity.path("max_length"), -1, id, name, problems);
                }
                if (entity.hasNonNull("pattern")) {
                    String pattern = entity.path("pattern").asText();
                    if (FormSchema.portablePattern(pattern)) {
                        field.put("entityPattern", pattern);
                    } else {
                        warnings.add(new Problem(id, "pattern", "field '" + id + "': the pattern of '" + name
                                + "' uses syntax a form cannot check; it is checked when the entity is sealed"));
                    }
                }
            }
            case "number", "currency" -> {
                bound(field, "min", entity.path("minimum"), 1, id, name, problems);
                bound(field, "max", entity.path("maximum"), -1, id, name, problems);
                if (entityType.equals("integer")) field.put("integer", true);
            }
            default -> {
                // The type says it all.
            }
        }
    }

    /** Takes the entity's bound when the form has none; {@code direction} is 1 for a lower bound, -1 for an upper one. */
    private static void bound(ObjectNode field, String rule, JsonNode limit, int direction, String id, String name,
            List<Problem> problems) {
        if (!limit.isNumber()) return;
        JsonNode own = field.path(rule);
        if (own.isNull() || own.isMissingNode()) {
            field.set(rule, limit);
        } else if (own.isNumber() && own.decimalValue().compareTo(limit.decimalValue()) * direction < 0) {
            problems.add(new Problem(id, "looser", "field '" + id + "': " + rule + " " + own.asText()
                    + " accepts values '" + name + "' refuses (" + rule + " " + limit.asText() + ")"));
        }
    }

    private static void options(ObjectNode field, String id, JsonNode entity, String name, List<Problem> problems) {
        JsonNode options = field.path("options");
        if (!options.isArray() || options.isEmpty()) {
            if (entity.path("enum").isArray()) {
                ArrayNode inherited = field.putArray("options");
                entity.path("enum").forEach(value -> inherited.add(value.asText()));
            }
            return;
        }
        List<String> refused = new ArrayList<>();
        for (JsonNode option : options) {
            String value = option.isTextual() ? option.asText() : option.path("value").asText("");
            if (!accepts(entity, value)) refused.add(value);
        }
        if (!refused.isEmpty()) {
            problems.add(new Problem(id, "option", "field '" + id + "' offers " + refused + ", which '" + name
                    + "' refuses: it is " + describe(entity)));
        }
    }

    private static boolean accepts(JsonNode entity, String value) {
        if (entity.has("enum")) {
            boolean listed = false;
            for (JsonNode allowed : entity.path("enum")) listed |= allowed.asText().equals(value);
            if (!listed) return false;
        }
        int length = value.codePointCount(0, value.length());
        return length >= entity.path("min_length").asInt(0)
                && length <= entity.path("max_length").asInt(Integer.MAX_VALUE)
                && (!entity.has("pattern") || Pattern.compile(entity.path("pattern").asText()).matcher(value).find());
    }

    private static String describe(JsonNode entity) {
        String type = entity.path("type").asText();
        if (type.equals("list")) return "a list of " + entity.path("items").path("type").asText();
        List<String> parts = new ArrayList<>();
        if (entity.has("enum")) {
            List<String> values = new ArrayList<>();
            entity.path("enum").forEach(value -> values.add(value.asText()));
            parts.add("one of " + values);
        }
        if (entity.has("pattern")) parts.add("matching " + entity.path("pattern").asText());
        return type + (parts.isEmpty() ? "" : " " + String.join(", ", parts));
    }

    /** A yes/no field cannot be "required" without meaning "must be yes", so a default is what fills it. */
    private static boolean canBeBlank(JsonNode field) {
        if (field.hasNonNull("visible_when")) return true;
        return !field.path("required").asBoolean(false)
                && !(field.path("type").asText().equals("boolean") && field.path("defaultValue").isBoolean());
    }
}

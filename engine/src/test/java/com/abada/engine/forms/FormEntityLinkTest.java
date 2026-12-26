package com.abada.engine.forms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.abada.engine.entity.EntityTypeDocument;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * Forms linked to an Entity Type: the engine side of
 * {@code entity-link-conformance.json}, which the Studio runs too
 * ({@code entityLink.test.ts}).
 */
class FormEntityLinkTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TestFactory
    Stream<DynamicTest> linkedFormsResolveAsListed() throws IOException {
        JsonNode fixture = FormConformanceTest.read("forms/entity-link-conformance.json");
        JsonNode type = fixture.path("type");
        EntityTypeDocument.parse(type);
        List<DynamicTest> tests = new ArrayList<>();
        for (JsonNode test : fixture.path("cases")) {
            tests.add(DynamicTest.dynamicTest(test.path("name").asText(), () -> {
                FormEntityLink.Result result = link(test.path("form"), type);
                List<List<String>> expected = JSON.convertValue(test.path("problems"), new TypeReference<>() {});
                assertThat(result.problems().stream().map(problem -> List.of(problem.field(), problem.code())))
                        .containsExactlyElementsOf(expected);
                test.path("effective").properties().forEach(field -> {
                    JsonNode effective = field(result.schema(), field.getKey());
                    field.getValue().properties().forEach(rule -> assertThat(effective.get(rule.getKey()))
                            .as(field.getKey() + "." + rule.getKey())
                            .isEqualTo(rule.getValue().isNull() ? null : rule.getValue()));
                });
                if (expected.isEmpty()) FormSchema.parse(result.schema());
            }));
        }
        return tests.stream();
    }

    @TestFactory
    Stream<DynamicTest> submissionsAreCheckedAgainstTheEntityRules() throws IOException {
        JsonNode fixture = FormConformanceTest.read("forms/entity-link-conformance.json");
        FormSchema form = FormSchema.parse(link(fixture.path("submissions").path("form"), fixture.path("type")).schema());
        List<DynamicTest> tests = new ArrayList<>();
        for (JsonNode test : fixture.path("submissions").path("cases")) {
            tests.add(DynamicTest.dynamicTest(test.path("name").asText(), () -> {
                Map<String, Object> submitted = JSON.convertValue(test.path("set"), new TypeReference<>() {});
                List<List<String>> expected = JSON.convertValue(test.path("violations"), new TypeReference<>() {});
                if (expected.isEmpty()) {
                    assertThat(FormSubmission.check("f", form, Map.of(), submitted).accepted()).isEqualTo(submitted);
                } else {
                    assertThatThrownBy(() -> FormSubmission.check("f", form, Map.of(), submitted))
                            .isInstanceOfSatisfying(FormSubmission.RejectedException.class, rejected ->
                                    assertThat(rejected.violations().stream().map(v -> List.of(v.field(), v.rule())))
                                            .containsExactlyElementsOf(expected));
                }
            }));
        }
        return tests.stream();
    }

    @Test
    void aFormWithoutALinkIsPinnedExactlyAsItWas() throws IOException {
        JsonNode form = FormConformanceTest.read("apl/forms/supplier-onboarding.json");
        FormEntityLink.Result result = FormEntityLink.resolve(form, key -> null);
        assertThat(result.schema()).isSameAs(form);
        assertThat(result.links()).isEmpty();
    }

    @Test
    void aClearedTextIsNothingToRecordForALinkedField() throws IOException {
        JsonNode fixture = FormConformanceTest.read("forms/entity-link-conformance.json");
        FormSchema form = FormSchema.parse(link(JSON.readTree("""
                { "entityType": "customer_file", "fields": [
                  { "id": "country", "type": "string", "label": "Country", "entityField": "country" },
                  { "id": "comment", "type": "string", "label": "Comment" }] }"""), fixture.path("type")).schema());
        Map<String, Object> expected = new HashMap<>();
        expected.put("country", null);
        expected.put("comment", "");
        assertThat(FormSubmission.check("f", form, Map.of(), Map.of("country", "", "comment", "")).accepted())
                .isEqualTo(expected);
    }

    @Test
    void aPatternABrowserCannotRunIsAWarningAndIsLeftToTheSeal() throws IOException {
        JsonNode fixture = FormConformanceTest.read("forms/entity-link-conformance.json");
        FormEntityLink.Result result = link(JSON.readTree("""
                { "entityType": "customer_file", "fields": [
                  { "id": "handle", "type": "string", "label": "Handle", "entityField": "handle" }] }"""),
                fixture.path("type"));
        assertThat(result.problems()).isEmpty();
        assertThat(result.warnings()).singleElement().satisfies(warning ->
                assertThat(warning.message()).contains("handle").contains("pattern"));
        assertThat(field(result.schema(), "handle").has("entityPattern")).isFalse();
    }

    @Test
    void anInheritedRuleWrittenByHandInTheFormIsReplaced() throws IOException {
        JsonNode fixture = FormConformanceTest.read("forms/entity-link-conformance.json");
        FormEntityLink.Result result = link(JSON.readTree("""
                { "entityType": "customer_file", "fields": [
                  { "id": "country", "type": "string", "label": "C", "entityField": "country", "entityPattern": ".*" }] }"""),
                fixture.path("type"));
        assertThat(field(result.schema(), "country").path("entityPattern").asText()).isEqualTo("^[A-Z]{2}$");
    }

    @Test
    void linksSayWhichFieldsCanBeLeftBlank() throws IOException {
        JsonNode fixture = FormConformanceTest.read("forms/entity-link-conformance.json");
        FormEntityLink.Result result = link(JSON.readTree("""
                { "entityType": "customer_file", "fields": [
                  { "id": "name", "type": "string", "label": "N", "entityField": "full_name", "required": true },
                  { "id": "risk", "type": "select", "label": "R", "entityField": "risk", "required": true,
                    "visible_when": "resident == true" },
                  { "id": "resident", "type": "boolean", "label": "B", "entityField": "resident", "defaultValue": false },
                  { "id": "born", "type": "date", "label": "D", "entityField": "birth_date" }] }"""), fixture.path("type"));
        assertThat(result.links()).extracting(FormEntityLink.Link::entityField, FormEntityLink.Link::variable,
                FormEntityLink.Link::canBeBlank).containsExactly(
                org.assertj.core.groups.Tuple.tuple("full_name", "name", false),
                org.assertj.core.groups.Tuple.tuple("risk", "risk", true),
                org.assertj.core.groups.Tuple.tuple("resident", "resident", false),
                org.assertj.core.groups.Tuple.tuple("birth_date", "born", true));
    }

    private static FormEntityLink.Result link(JsonNode form, JsonNode type) {
        return FormEntityLink.resolve(form, key ->
                key.equals(type.path("metadata").path("key").asText()) ? type : null);
    }

    private static JsonNode field(JsonNode schema, String id) {
        for (JsonNode field : schema.path("fields")) {
            if (id.equals(field.path("id").asText())) return field;
        }
        throw new AssertionError("no field " + id);
    }
}

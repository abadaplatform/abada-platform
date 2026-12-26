package com.abada.engine.parser;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.abada.engine.bpmn.compatibility.BpmnValidationException;
import com.abada.engine.core.model.EntityBindingMeta;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** B2: {@code metadata.entity} in APL. Checks against the Entity Type itself happen at deployment. */
class AplEntityBindingParserTest {
    private final AplParser parser = new AplParser();

    @Test
    void compilesACreateBindingWithItsMapping() {
        var result = parser.parseDetailed(document("""
                  entity:
                    type: customer_kyc
                    mapping:
                      full_name: ${applicant.name}
                      country: ${applicant.country}
                """));
        EntityBindingMeta binding = result.definition().getEntityBinding();
        assertThat(binding.typeKey()).isEqualTo("customer_kyc");
        assertThat(binding.mode()).isEqualTo(EntityBindingMeta.Mode.CREATE);
        assertThat(binding.sealOn()).isEqualTo(EntityBindingMeta.SealOn.END);
        assertThat(binding.mapping()).containsExactly(Map.entry("full_name", "${applicant.name}"),
                Map.entry("country", "${applicant.country}"));
        assertThat(result.report().issues()).isEmpty();
    }

    @Test
    void aProcessWithoutEntityHasNoBinding() {
        assertThat(parser.parse(document("")).getEntityBinding()).isNull();
    }

    @Test
    void refusesUnknownModesAndBadMappings() {
        assertThatThrownBy(() -> parser.parse(document("""
                  entity:
                    type: customer_kyc
                    mode: replace
                    seal_on: start
                    mapping:
                      Full-Name: ${a}
                      country: ${a +}
                """))).isInstanceOf(BpmnValidationException.class)
                .satisfies(error -> assertThat(((BpmnValidationException) error).getIssues())
                        .extracting(issue -> issue.path())
                        .contains("/metadata/entity/mode", "/metadata/entity/seal_on",
                                "/metadata/entity/mapping/Full-Name", "/metadata/entity/mapping/country"));
        assertThatThrownBy(() -> parser.parse(document("""
                  entity:
                    type: customer_kyc
                    mapping: {}
                """))).isInstanceOf(BpmnValidationException.class)
                .hasMessageContaining("at least one entity field");
    }

    @Test
    void compilesAReadBindingWhichSealsNothing() {
        EntityBindingMeta binding = parser.parse(document("""
                  entity:
                    type: customer_kyc
                    mode: read
                    result_variable: customer
                """)).getEntityBinding();
        assertThat(binding.mode()).isEqualTo(EntityBindingMeta.Mode.READ);
        assertThat(binding.resultVariable()).isEqualTo("customer");
        assertThat(binding.mapping()).isEmpty();

        assertThatThrownBy(() -> parser.parse(document("""
                  entity:
                    type: customer_kyc
                    mode: read
                    mapping: { country: "${country}" }
                """))).isInstanceOf(BpmnValidationException.class)
                .satisfies(error -> assertThat(((BpmnValidationException) error).getIssues())
                        .extracting(issue -> issue.path())
                        .containsExactly("/metadata/entity/mapping", "/metadata/entity/result_variable"));
    }

    @Test
    void compilesAChangeBindingWithItsApprovingSteps() {
        EntityBindingMeta binding = parser.parse(change("reason: '${reason}'",
                "approved_by: [{ node: review, accept: approve }]")).getEntityBinding();
        assertThat(binding.mode()).isEqualTo(EntityBindingMeta.Mode.CHANGE);
        assertThat(binding.resultVariable()).isEqualTo("customer");
        assertThat(binding.reason()).isEqualTo("${reason}");
        assertThat(binding.startsOnAnEntity()).isTrue();
        assertThat(binding.approvingOutcome("review")).isEqualTo("approve");
        assertThat(binding.approvingOutcome("done")).isNull();
    }

    @Test
    void aChangeNeedsAReasonAndRealApprovingSteps() {
        refusedAt("/metadata/entity/reason", "", "approved_by: [{ node: review, accept: approve }]");
        refusedAt("/metadata/entity/reason", "reason: '${reason +}'",
                "approved_by: [{ node: review, accept: approve }]");
        refusedAt("/metadata/entity/approved_by", "reason: '${reason}'", "");
        refusedAt("/metadata/entity/approved_by/0", "reason: '${reason}'",
                "approved_by: [{ node: nowhere, accept: approve }]");
        refusedAt("/metadata/entity/approved_by/0", "reason: '${reason}'",
                "approved_by: [{ node: review, accept: maybe }]");
    }

    private void refusedAt(String path, String reason, String approvedBy) {
        assertThatThrownBy(() -> parser.parse(change(reason, approvedBy))).as(path + " " + reason + approvedBy)
                .isInstanceOfSatisfying(BpmnValidationException.class, error -> assertThat(error.getIssues())
                        .extracting(issue -> issue.path()).anySatisfy(found -> assertThat(found).startsWith(path)));
    }

    private static byte[] change(String reason, String approvedBy) {
        return """
                version: abada.io/v1
                metadata:
                  key: kyc_change
                  name: KYC change
                  entity:
                    type: customer_kyc
                    mode: change
                    result_variable: customer
                    mapping: { country: "${new_country}" }
                    %s
                    %s
                flow:
                  entry: start
                  nodes:
                    - { id: start, type: webhook, next: review }
                    - id: review
                      type: human-input
                      description: Review
                      assignees: [kyc]
                      outcomes:
                        approve: { next: done }
                        reject: { next: done }
                    - { id: done, type: end }
                """.formatted(reason, approvedBy).getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void anAttachNodeNeedsATypeAKeyAndAVariable() {
        for (String broken : new String[] {"key: '${ref}', result_variable: c", "entity_type: t, result_variable: c",
                "entity_type: t, key: '${ref}'", "entity_type: t, key: '${ref +}', result_variable: c",
                "entity_type: t, key: '${ref}', result_variable: c, mode: change"}) {
            assertThatThrownBy(() -> parser.parse(attach(broken))).as(broken)
                    .isInstanceOf(BpmnValidationException.class).hasMessageContaining("entity-attach node 'load'");
        }
        var node = parser.parse(attach("entity_type: t, key: '${ref}', result_variable: c")).getEntityAttach("load");
        assertThat(node.typeKey()).isEqualTo("t");
        assertThat(node.keyExpression()).isEqualTo("${ref}");
        assertThat(node.resultVariable()).isEqualTo("c");
    }

    @Test
    void aCreateNodeNeedsATypeAndAVariable() {
        for (String broken : new String[] {"result_variable: o", "entity_type: t", "entity_type: t, mapping: {},"
                + " result_variable: o", "entity_type: t, mapping: { a: '${b +}' }, result_variable: o",
                "entity_type: t, mapping: { Name: '${b}' }, result_variable: o",
                "entity_type: t, result_variable: o, append_to: o"}) {
            assertThatThrownBy(() -> parser.parse(step("entity-create", broken))).as(broken)
                    .isInstanceOf(BpmnValidationException.class).hasMessageContaining("entity-create node 'load'");
        }
        var node = parser.parse(step("entity-create",
                "entity_type: t, mapping: { a: '${b}' }, result_variable: o, append_to: all")).getEntityCreate("load");
        assertThat(node.typeKey()).isEqualTo("t");
        assertThat(node.mapping()).containsExactly(Map.entry("a", "${b}"));
        assertThat(node.resultVariable()).isEqualTo("o");
        assertThat(node.appendTo()).isEqualTo("all");
        // Linked forms may fill every field.
        assertThat(parser.parse(step("entity-create", "entity_type: t, result_variable: o")).getEntityCreate("load")
                .mapping()).isEmpty();
    }

    private static byte[] attach(String fields) {
        return step("entity-attach", fields);
    }

    private static byte[] step(String type, String fields) {
        return ("""
                version: abada.io/v1
                metadata: { key: reader, name: Reader }
                flow:
                  entry: start
                  nodes:
                    - { id: start, type: webhook, next: load }
                    - { id: load, type: %s, next: done, %s }
                    - { id: done, type: end }
                """.formatted(type, fields)).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] document(String entity) {
        return ("""
                version: abada.io/v1
                metadata:
                  key: kyc_onboarding
                  name: KYC onboarding
                """ + entity + """
                flow:
                  entry: start
                  nodes:
                    - id: start
                      type: webhook
                      next: done
                    - id: done
                      type: end
                """).getBytes(StandardCharsets.UTF_8);
    }
}

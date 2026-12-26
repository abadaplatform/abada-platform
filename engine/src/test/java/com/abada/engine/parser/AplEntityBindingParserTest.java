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
    void refusesModesNotAvailableYetAndBadMappings() {
        assertThatThrownBy(() -> parser.parse(document("""
                  entity:
                    type: customer_kyc
                    mode: change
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

    private static byte[] attach(String fields) {
        return ("""
                version: abada.io/v1
                metadata: { key: reader, name: Reader }
                flow:
                  entry: start
                  nodes:
                    - { id: start, type: webhook, next: load }
                    - { id: load, type: entity-attach, next: done, %s }
                    - { id: done, type: end }
                """.formatted(fields)).getBytes(StandardCharsets.UTF_8);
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

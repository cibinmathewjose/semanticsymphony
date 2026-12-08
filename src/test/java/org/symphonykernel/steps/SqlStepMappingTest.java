package org.symphonykernel.steps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.symphonykernel.ChatResponse;
import org.symphonykernel.ExecutionContext;
import org.symphonykernel.Knowledge;
import org.symphonykernel.core.IknowledgeBase;
import org.symphonykernel.transformer.PlatformHelper;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;

class SqlStepMappingTest {
    private final SqlStep step = spy(new SqlStep());
    private final IknowledgeBase catalog = mock(IknowledgeBase.class);
    private final PlatformHelper helper = mock(PlatformHelper.class);

    SqlStepMappingTest() {
        step.knowledgeBase = catalog;
        step.platformHelper = helper;
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void runsActiveOrStepOnlyMappings(boolean active) {
        var mapping = new Knowledge();
        mapping.setParams("{\"source\":{}}");
        String name = "target_from_source";
        mapping.setStatus(active ? "A" : "S");
        when(catalog.GetByName(name)).thenReturn(mapping);
        var json = JsonNodeFactory.instance;
        var variables = json.objectNode().put("source", "input");
        var results = json.arrayNode().add(json.objectNode().put("target", "output"));
        when(helper.replaceJsonValue(mapping.getParams(), "input")).thenReturn(variables);
        doAnswer(call -> {
            ExecutionContext ctx = call.getArgument(0);
            assertThat(ctx.getKnowledge()).isSameAs(mapping);
            assertThat(ctx.getVariables()).isSameAs(variables);
            var response = new ChatResponse();
            response.setData(results);
            return response;
        }).when(step).getResponse(any(ExecutionContext.class));

        assertThat(step.executeQueryByNameWithDynamicMapping(" " + name + " ", "input")).isSameAs(results);
        verify(catalog).GetByName(name);
    }

    @Test
    void skipsMappingsNotAvailableForInternalExecution() {
        assertThat(step.executeQueryByNameWithDynamicMapping("missing", "input")).isNull();
        verifyNoInteractions(helper);
        verify(step, never()).getResponse(any(ExecutionContext.class));
    }
}
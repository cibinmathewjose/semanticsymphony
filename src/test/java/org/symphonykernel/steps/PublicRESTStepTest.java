package org.symphonykernel.steps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.symphonykernel.ExecutionContext;
import org.symphonykernel.Knowledge;
import org.symphonykernel.QueryType;
import org.symphonykernel.core.IHttpHeaderProvider;
import org.symphonykernel.core.IUserSessionBase;

import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Mono;

class PublicRESTStepTest {
    private static final String DEFINITION = """
            {"PublicReadOnly":true,"Method":"GET","IncludeRequestBody":false,
             "UrlParams":"?q={{$query}}&limit=5","HeaderTemplate":{"User-Agent":"test-agent"},
             "ResultSelectors":"pages","ResultFields":["id","title"]}
            """;
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<ClientRequest> requests = new ArrayList<>();

    @Test
    void buildsEncodedGetFromToolArgumentsWithoutForwardingCallerHeaders() {
        var step = step(HttpStatus.OK, """
                {"pages":[{"id":42,"title":"Example","excerpt":"ignored"}]}
                """);
        var ctx = context(DEFINITION, "https://example.com/search");
        ctx.setVariables(mapper.createObjectNode().put("query", "A&B + C#D"));
        var caller = mock(IHttpHeaderProvider.class);
        var headers = new HttpHeaders();
        headers.setBearerAuth("caller-token");
        when(caller.getHeader()).thenReturn(headers);
        ctx.setHttpHeaderProvider(caller);

        var data = step.getResponse(ctx).getData();
        assertThat(data.toString()).isEqualTo("[[{\"id\":42,\"title\":\"Example\"}]]");
        assertThat(requests).singleElement().satisfies(request -> {
            assertThat(request.method()).isEqualTo(HttpMethod.GET);
            assertThat(request.url().toString()).isEqualTo("https://example.com/search?q=A%26B%20%2B%20C%23D&limit=5");
            assertThat(request.headers().getFirst(HttpHeaders.USER_AGENT)).isEqualTo("test-agent");
            assertThat(request.headers().containsKey(HttpHeaders.AUTHORIZATION)).isFalse();
        });
    }

    @Test
    void rejectsMissingArgumentsAndDoesNotInterpretRedirectsAsEvidence() {
        var step = step(HttpStatus.FOUND, "{}");
        var ctx = context(DEFINITION, "https://example.com/search");
        assertThat(step.getResponse(ctx).getData().findValue("errors")).isNotNull();
        assertThat(requests).isEmpty();
        ctx.setVariables(mapper.createObjectNode().put("query", "example"));
        assertThat(step.getResponse(ctx).getData().findValue("errors")).isNotNull();
        assertThat(requests).hasSize(1);
    }

    @Test
    void onlyFixedHttpsGetDefinitionsCanOptIn() {
        assertThat(RESTStep.isPublicReadOnly(context(DEFINITION, "https://example.com/search").getKnowledge(), mapper)).isTrue();
        assertThat(RESTStep.isPublicReadOnly(context(DEFINITION, "http://example.com/search").getKnowledge(), mapper)).isFalse();
        assertThat(RESTStep.isPublicReadOnly(context(DEFINITION.replace("GET", "POST"),
                "https://example.com/search").getKnowledge(), mapper)).isFalse();
        assertThat(RESTStep.isPublicReadOnly(context("{\"Method\":\"GET\"}",
                "https://example.com/search").getKnowledge(), mapper)).isFalse();
    }

    private RESTStep step(HttpStatus status, String body) {
        var client = WebClient.builder().exchangeFunction(request -> {
            requests.add(request);
            return Mono.just(ClientResponse.create(status).header(HttpHeaders.CONTENT_TYPE, "application/json")
                    .body(body).build());
        }).build();
        var step = new RESTStep(client);
        step.objectMapper = mapper;
        step.sessionBase = mock(IUserSessionBase.class);
        return step;
    }

    private static ExecutionContext context(String definition, String url) {
        var knowledge = new Knowledge();
        knowledge.setName("test-search");
        knowledge.setType(QueryType.REST);
        knowledge.setUrl(url);
        knowledge.setData(definition);
        return new ExecutionContext().setKnowledge(knowledge);
    }
}
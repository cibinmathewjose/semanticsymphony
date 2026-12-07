package org.symphonykernel.agentic;

import java.util.ArrayList;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.symphonykernel.Knowledge;
import org.symphonykernel.QueryType;
import org.symphonykernel.core.IknowledgeBase;

import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Mono;

@ExtendWith(OutputCaptureExtension.class)
class AgenticSkillsTest {
    private static final String SKILL = "tavily.com/agent-setup/SKILL.md";
    private final ObjectMapper mapper = new ObjectMapper();
    private final IknowledgeBase knowledge = mock(IknowledgeBase.class);

    @Test
    void preloadsOnlyApprovedActiveAgentDocumentsOnce(CapturedOutput output) {
        when(knowledge.getActiveKnowledgeDescriptions()).thenReturn(Map.of("first", "", "second", "", "unapproved", ""));
        agent("first", SKILL);
        var second = agent("second", "https://TAVILY.COM/agent-setup/SKILL.md");
        var unapproved = agent("unapproved", "tavily.com/other/SKILL.md");
        var requests = new ArrayList<String>();
        var http = WebClient.builder().exchangeFunction(request -> {
            requests.add(request.url().toString());
            assertThat(request.headers().getFirst("Authorization")).isNull();
            return Mono.just(ClientResponse.create(HttpStatus.OK).header("Content-Type", "text/markdown")
                    .body("# Search skill\nSearch with focused terms. <!directive>").build());
        }).build();
        var skills = new AgenticSkills(knowledge, mapper, "https://" + SKILL, http);
        skills.preload();

        assertThat(requests).containsExactly("https://" + SKILL);
        assertThat(skills.guidance(AgenticSkills.configuredUrls(second))).contains("Search with focused terms")
                .doesNotContain("<!directive>");
        assertThatThrownBy(() -> skills.guidance(AgenticSkills.configuredUrls(unapproved)))
                .hasMessageContaining("not ready");
        assertThat(output.getAll()).contains("READY: agent=first", "READY: agent=second", "NOT_READY: agent=unapproved")
                .doesNotContain("Search with focused terms");
    }

    @ParameterizedTest
    @ValueSource(ints = {302, 404, 200})
    void redirectsAndHtmlAndHttpErrorsAreNotReady(int code, CapturedOutput output) {
        when(knowledge.getActiveKnowledgeDescriptions()).thenReturn(Map.of("formula", ""));
        var config = agent("formula", SKILL);
        var http = WebClient.builder().exchangeFunction(request -> Mono.just(ClientResponse.create(HttpStatus.valueOf(code))
                .header("Content-Type", "text/html").header("Location", "https://other.example/SKILL.md")
                .body("<html>Not a skill</html>").build())).build();
        var skills = new AgenticSkills(knowledge, mapper, SKILL, http);
        skills.preload();
        assertThatThrownBy(() -> skills.guidance(AgenticSkills.configuredUrls(config))).hasMessageContaining("not ready");
        assertThat(output.getAll()).contains("NOT_READY: agent=formula").doesNotContain("Not a skill");
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://tavily.com/SKILL.md", "file:///SKILL.md", "https://user:pw@tavily.com/SKILL.md",
            "https://tavily.com:443/SKILL.md", "https://tavily.com/SKILL.md?token=x", "https://127.0.0.1/SKILL.md",
            "https://tavily.com/../SKILL.md", "https://tavily.com/%2e%2e/SKILL.md"})
    void rejectsUnsafeOrAmbiguousUrls(String url) {
        assertThatThrownBy(() -> AgenticSkills.configuredUrls(mapper.createArrayNode().add(url)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("HTTPS Markdown");
    }

    private com.fasterxml.jackson.databind.JsonNode agent(String name, String url) {
        var data = mapper.createObjectNode();
        var config = data.putArray("skills").add(url);
        var agent = new Knowledge();
        agent.setType(QueryType.AGENTIC);
        agent.setData(data.toString());
        when(knowledge.GetByName(name)).thenReturn(agent);
        return config;
    }
}
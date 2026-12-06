package org.symphonykernel.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.symphonykernel.ChatResponse;
import org.symphonykernel.ExecutionContext;
import org.symphonykernel.Knowledge;
import org.symphonykernel.QueryType;
import org.symphonykernel.UserSession;
import org.symphonykernel.core.IStep;
import org.symphonykernel.providers.SessionProvider;

import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Flux;

class KnowledgeGraphTurnOutcomeTest {
    private final KnowledgeGraphBuilder graph = java.util.Objects.requireNonNull(new KnowledgeGraphBuilder());
    private final SessionProvider sessions = mock(SessionProvider.class);
    private final IStep step = mock(IStep.class);
    private final ExecutionContext context = new ExecutionContext();
    private final UserSession session = new UserSession();

    KnowledgeGraphTurnOutcomeTest() {
        var factory = mock(KnowledgeExecuterFactory.class);
        var knowledge = new Knowledge();
        knowledge.setType(QueryType.DATABASE);
        session.setRequestId("turn");
        context.setUserSession(session);
        context.setKnowledge(knowledge);
        when(factory.getExecuter(knowledge)).thenReturn(step);
        ReflectionTestUtils.setField(graph, "knowledgeExecuterFactory", factory);
        ReflectionTestUtils.setField(graph, "sessionManager", sessions);
        ReflectionTestUtils.setField(graph, "objectMapper", new ObjectMapper());
    }

    @Test
    void persistsDatabaseErrorAsFailed() {
        var response = new ChatResponse("Database unavailable.");
        response.setStatusCode("ERROR");
        when(step.getResponse(context)).thenReturn(response);

        assertThat(graph.getResponse(context).getStatusCode()).isEqualTo("FAILED");
        verify(sessions).updateUserSession(session, response);
    }

    @Test
    void doesNotPersistPartialOutputAsSuccessOnStreamError() {
        when(step.getResponseStream(context)).thenReturn(Flux.concat(Flux.just("partial"),
                Flux.error(new IllegalStateException("stream failed"))));

        assertThatThrownBy(() -> graph.streamResponse(context).blockLast(Duration.ofSeconds(2)))
            .isInstanceOf(IllegalStateException.class).hasMessage("stream failed");
        verify(sessions).updateUserSession(session, "partial", "FAILED");
    }

    @Test
    void recordsCancellationSeparately() {
        when(step.getResponseStream(context)).thenReturn(Flux.concat(Flux.just("partial"), Flux.never()));

        assertThat(graph.streamResponse(context).take(1).blockLast(Duration.ofSeconds(2))).contains("partial");
        verify(sessions).updateUserSession(session, "partial", "CANCELLED");
    }
}
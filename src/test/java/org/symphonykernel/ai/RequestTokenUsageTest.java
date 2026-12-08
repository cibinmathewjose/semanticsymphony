package org.symphonykernel.ai;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ForkJoinPool;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.test.util.ReflectionTestUtils;
import org.symphonykernel.ChatRequest;
import org.symphonykernel.LLMRequest;
import org.symphonykernel.UserSession;
import org.symphonykernel.config.AzureOpenAIConnectionProperties;
import org.symphonykernel.core.IUserSessionBase;
import org.symphonykernel.providers.SessionProvider;

import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class RequestTokenUsageTest {
    private final SessionProvider sessions = mock(SessionProvider.class);

    @Test
    void buffersUsageUntilTheNewTurnIsSaved() {
        var scope = new RequestTokenUsage(sessions, null);
        RequestTokenUsage.with(scope, () -> {
            scope.chat(new DefaultUsage(12, 3, 15), false);
            scope.chat(new DefaultUsage(7, 1, 8), false);
            RequestTokenUsage.recordEmbedding(5);
            RequestTokenUsage.markMissing();
            verifyNoInteractions(sessions);
            scope.bindNewTurn("new-turn");
            scope.bindNewTurn("wrong-id");
            return null;
        });
        var calls = inOrder(sessions);
        calls.verify(sessions).startTokenUsage("new-turn");
        calls.verify(sessions).appendTokenUsage("new-turn", 19L, 4L, 23L, 5L, true);
        verifyNoMoreInteractions(sessions);
        assertThat(RequestTokenUsage.current()).isNull();
    }

    @Test
    void appendsToOriginalTurnFromExecutorAndReactorWithoutReinitializingIt() {
        var scope = new RequestTokenUsage(sessions, "original");
        RequestTokenUsage.with(scope, () -> CompletableFuture.runAsync(RequestTokenUsage::markMissing,
                MdcTask.propagating(ForkJoinPool.commonPool()))).join();
        scope.propagate(Flux.just(3).publishOn(Schedulers.boundedElastic())
                .doOnNext(RequestTokenUsage::recordEmbedding)).blockLast(Duration.ofSeconds(3));
        verify(sessions).appendTokenUsage("original", null, null, null, null, true);
        verify(sessions).appendTokenUsage("original", null, null, null, 3L, false);
        verifyNoMoreInteractions(sessions);
    }

    @Test
    void recordsLatestCumulativeStreamUsageOnceIncludingMetadataOnlyChunks() {
        var model = mock(ChatModel.class);
        var helper = new SpringAIHelper(new AzureOpenAIConnectionProperties());
        ReflectionTestUtils.setField(helper, "azureOpenAiChatModel", model);
        var first = new ChatResponse(List.of(new Generation(new AssistantMessage("answer"))),
                ChatResponseMetadata.builder().usage(new DefaultUsage(18, 1, 19)).build());
        var last = new ChatResponse(List.of(),
                ChatResponseMetadata.builder().usage(new DefaultUsage(18, 4, 22)).build());
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(first, last, last));
        var scope = new RequestTokenUsage(sessions, "stream-turn");
        var stream = RequestTokenUsage.with(scope,
                () -> helper.streamExecute(new LLMRequest("system", "question", null, null)));
        assertThat(stream.collectList().block(Duration.ofSeconds(3))).containsExactly("answer");
        verify(sessions).appendTokenUsage("stream-turn", 18L, 4L, 22L, null, false);
        verifyNoMoreInteractions(sessions);
    }

    @Test
    void canceledStreamRetainsObservedUsageAndFlagsTheGap() {
        var model = mock(ChatModel.class);
        var helper = new SpringAIHelper(new AzureOpenAIConnectionProperties());
        ReflectionTestUtils.setField(helper, "azureOpenAiChatModel", model);
        var first = new ChatResponse(List.of(new Generation(new AssistantMessage("partial"))),
                ChatResponseMetadata.builder().usage(new DefaultUsage(18, 1, 19)).build());
        when(model.stream(any(Prompt.class))).thenReturn(Flux.concat(Flux.just(first), Flux.never()));
        var scope = new RequestTokenUsage(sessions, "canceled-turn");
        var stream = RequestTokenUsage.with(scope,
                () -> helper.streamExecute(new LLMRequest("system", "question", null, null)));

        assertThat(stream.blockFirst(Duration.ofSeconds(3))).isEqualTo("partial");
        verify(sessions, timeout(3000)).appendTokenUsage("canceled-turn", 18L, 1L, 19L, null, true);
        verifyNoMoreInteractions(sessions);
    }

    @Test
    void allocatesANewIdOnConcurrentTurnCollision() {
        var storage = mock(IUserSessionBase.class);
        var ids = new ArrayList<String>();
        when(storage.createTurn(any())).thenAnswer(call -> {
            UserSession row = call.getArgument(0);
            ids.add(row.getRequestId());
            return ids.size() == 1 ? null : row;
        });
        var provider = new SessionProvider(storage);
        var request = new ChatRequest();
        request.setConversationId("first-id");

        UserSession row = provider.createUserSession(request);

        assertThat(row.getRequestId()).isNotBlank().isNotEqualTo("first-id");
        assertThat(ids).containsExactly("first-id", row.getRequestId());
        assertThat(request.getConversationId()).isEqualTo("first-id");
    }
}
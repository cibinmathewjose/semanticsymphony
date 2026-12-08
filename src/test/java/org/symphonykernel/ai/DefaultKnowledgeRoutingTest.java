package org.symphonykernel.ai;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.symphonykernel.ChatRequest;
import org.symphonykernel.ChatResponse;
import org.symphonykernel.ExecutionContext;
import org.symphonykernel.Knowledge;
import org.symphonykernel.LLMRequest;
import org.symphonykernel.UserSession;
import org.symphonykernel.config.SymphonyConfig;
import org.symphonykernel.core.IAIClient;
import org.symphonykernel.core.IStep;
import org.symphonykernel.core.IknowledgeBase;
import org.symphonykernel.providers.FileContentProvider;
import org.symphonykernel.providers.SessionProvider;
import org.symphonykernel.steps.HumanInLoopStateStore;
import org.symphonykernel.steps.WorkflowCheckpointStore;

import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Flux;

@ExtendWith(OutputCaptureExtension.class)
class DefaultKnowledgeRoutingTest {
    private static final String INITIAL_QUESTION = "List active chemicals with peptide in the name and count active formulas for each.";
    private static final String FOLLOWUP_QUESTION = "There are more, display all of them.";
    private static final String STANDALONE_QUESTION = "List all active chemicals with peptide in the name and count active formulas for each.";
    private final KnowledgeGraphBuilder graph = spy(new KnowledgeGraphBuilder());
    private final IknowledgeBase repository = mock(IknowledgeBase.class);
    private final IAIClient ai = mock(IAIClient.class);
    private final SessionProvider sessions = mock(SessionProvider.class);
    private final FileContentProvider prompts = mock(FileContentProvider.class);
    private final HumanInLoopStateStore pending = mock(HumanInLoopStateStore.class);
    private SymphonyConfig config;

    @BeforeEach
    void prepare() {
        config = new Binder(new MapConfigurationPropertySource(Map.of(
                "symphony.ai.autonomous", "true", "symphony.ai.default-knowledge", " db, web, docs, db ")))
                .bind("symphony.ai", Bindable.of(SymphonyConfig.class)).get();
        when(repository.getActiveKnowledgeDescriptions()).thenReturn(Map.of("known", "description"));
        when(prompts.prepareMatchKnowledgePrompt("{\"known\":\"description\"}", "question", "{}"))
                .thenReturn("intent prompt");
        ReflectionTestUtils.setField(graph, "symphonyConfig", config);
        ReflectionTestUtils.setField(graph, "fileContentProvider", prompts);
        ReflectionTestUtils.setField(graph, "objectMapper", new ObjectMapper());
        ReflectionTestUtils.setField(graph, "knowledgeBaserepo", repository);
        ReflectionTestUtils.setField(graph, "openAI", ai);
        ReflectionTestUtils.setField(graph, "sessionManager", sessions);
        ReflectionTestUtils.setField(graph, "humanInLoopStateStore", pending);
        ReflectionTestUtils.setField(graph, "workflowCheckpointStore", mock(WorkflowCheckpointStore.class));
    }

    @Test
    void registeredMatchesWinAndAutonomyDeterminesTheFallback(CapturedOutput logs) {
        var known = new Knowledge();
        known.setName("known");
        when(repository.GetByName("known")).thenReturn(known);
        when(ai.evaluatePrompt("intent prompt")).thenReturn("known", "missing", "known", "missing");
        for (boolean autonomous : List.of(true, false)) {
            config.setAutonomous(autonomous);
            assertThat(route()).isSameAs(known);
            assertThat(route().getName()).isEqualTo(autonomous ? "dynamic-agentic" : "default-agentic");
        }
        assertThat(config.getDefaultKnowledge()).containsExactly("db", "web", "docs");
        assertThat(logs.getAll()).contains(
            "chat.route route=predefined_knowledge conversationId=none workflowRequestId=none knowledge=known",
            "chat.route route=configured_default conversationId=none workflowRequestId=none knowledge=default-agentic",
            "chat.route route=autonomous_agentic conversationId=none workflowRequestId=none knowledge=dynamic-agentic");
    }

    @Test
    void liveCatalogDropsDisabledNamesBeforeTheRoutingCacheExpires() {
        var known = new Knowledge();
        known.setName("known");
        when(repository.GetByName("known")).thenReturn(known);
        when(ai.evaluatePrompt("intent prompt")).thenReturn("known");
        assertThat(route()).isSameAs(known);

        when(repository.getActiveKnowledgeDescriptions()).thenReturn(Map.of("other", "active"));
        when(prompts.prepareMatchKnowledgePrompt("{\"other\":\"active\"}", "question", "{}"))
                .thenReturn("updated intent prompt");
        when(ai.evaluatePrompt("updated intent prompt")).thenReturn("known");
        assertThat(route().getName()).isEqualTo("dynamic-agentic");
        verify(repository, times(1)).GetByName("known");

        known.setStatus("S");
        var explicit = new ExecutionContext();
        explicit.setUsersQuery("Key: known");
        assertThatThrownBy(() -> graph.identifyIntent(explicit)).hasMessage("No matching knowledge found");
        verify(ai, times(1)).evaluatePrompt("updated intent prompt");
    }

    @Test
    void rejectsStepOnlyModelMatchEvenWhenActiveCatalogStillListsIt() {
        var stepOnly = new Knowledge();
        stepOnly.setStatus("S");
        when(repository.GetByName("known")).thenReturn(stepOnly);
        when(ai.evaluatePrompt("intent prompt")).thenReturn("known");

        assertThat(route().getName()).isEqualTo("dynamic-agentic");
    }

    @Test
    void rejectsStepOnlyVectorMatchEvenWhenActiveCatalogStillListsIt() {
        var stepOnly = new Knowledge();
        stepOnly.setStatus("S");
        var vectorMatcher = mock(VectorIntentMatcher.class);
        ReflectionTestUtils.setField(graph, "vectorMatcher", vectorMatcher);
        when(vectorMatcher.findMatches("question")).thenReturn(
                List.of(new VectorIntentMatcher.MatchResult("known", 1.0)));
        when(repository.GetByName("known")).thenReturn(stepOnly);
        when(ai.evaluatePrompt("intent prompt")).thenReturn("NONE");

        assertThat(route().getName()).isEqualTo("dynamic-agentic");
        verify(ai).evaluatePrompt("intent prompt");
    }

    @Test
    void dynamicAgentIsLastFallbackAndRequiresAutonomy() {
        config.setDefaultKnowledge(List.of());
        when(ai.evaluatePrompt("intent prompt")).thenReturn("NONE");

        config.setAutonomous(true);
        assertThat(route().getName()).isEqualTo("dynamic-agentic");
        config.setAutonomous(false);
        assertThatThrownBy(this::route).hasMessage("No matching knowledge found");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void onlyOneActiveMatchSkipsParameterValidation(boolean vector) {
        var known = new Knowledge();
        known.setName("known");
        known.setParams("{\"formulaId\":{\"type\":\"number\"}}");
        when(repository.GetByName("known")).thenReturn(known);
        rankCandidates(vector, "missing", "known", "known");

        assertThat(route()).isSameAs(known);
        verify(prompts, never()).prepareMatchParamsPrompt(any(), any(), any());
        if (vector) {
            verifyNoInteractions(ai);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void multipleMatchesPreferACompatibleDefinitionEvenWithoutContextVariables(boolean vector) {
        String formulaDefinition = "{\"formulaId\":{\"type\":\"number\"}}";
        String materialDefinition = "{\"materialId\":{\"type\":\"number\"}}";
        var generic = new Knowledge();
        generic.setName("known");
        var formula = new Knowledge();
        formula.setName("formula");
        formula.setParams(formulaDefinition);
        var material = new Knowledge();
        material.setName("material");
        material.setParams(materialDefinition);
        when(repository.GetByName("known")).thenReturn(generic);
        when(repository.GetByName("formula")).thenReturn(formula);
        when(repository.GetByName("material")).thenReturn(material);
        when(repository.getActiveKnowledgeDescriptions()).thenReturn(
                Map.of("known", "general", "formula", "formula details", "material", "material details"));
        rankCandidates(vector, "known", "formula", "material");
        when(prompts.prepareMatchParamsPrompt(formulaDefinition, "{}", "question")).thenReturn("validate formula");
        when(prompts.prepareMatchParamsPrompt(materialDefinition, "{}", "question")).thenReturn("validate material");
        when(ai.evaluatePrompt("validate formula")).thenReturn("NO");
        when(ai.evaluatePrompt("validate material")).thenReturn(" YES ", "NO");

        assertThat(route()).isSameAs(material);
        assertThat(route()).isSameAs(generic);
        if (vector) {
            verify(prompts, never()).prepareMatchKnowledgePrompt(any(), any(), any());
        }
    }

    @Test
    void incompatibleVectorCandidatesFallBackToModelMatching() {
        var known = new Knowledge();
        known.setName("known");
        known.setParams("{\"formulaId\":{\"type\":\"number\"}}");
        var other = new Knowledge();
        other.setName("other");
        other.setParams("{\"materialId\":{\"type\":\"number\"}}");
        when(repository.GetByName("known")).thenReturn(known);
        when(repository.GetByName("other")).thenReturn(other);
        when(repository.getActiveKnowledgeDescriptions()).thenReturn(Map.of("known", "formula", "other", "material"));
        rankCandidates(true, "known", "other");
        when(prompts.prepareMatchParamsPrompt(any(), eq("{}"), eq("question"))).thenReturn("validate params");
        when(ai.evaluatePrompt("validate params")).thenReturn("NO");
        when(prompts.prepareMatchKnowledgePrompt(any(), eq("question"), eq("{}"))).thenReturn("intent prompt");
        when(ai.evaluatePrompt("intent prompt")).thenReturn("NONE");

        assertThat(route().getName()).isEqualTo("dynamic-agentic");
        verify(ai, times(2)).evaluatePrompt("validate params");
        verify(ai).evaluatePrompt("intent prompt");
    }

    private void rankCandidates(boolean vector, String... names) {
        if (vector) {
            var matcher = mock(VectorIntentMatcher.class);
            ReflectionTestUtils.setField(java.util.Objects.requireNonNull(graph), "vectorMatcher", matcher);
            when(matcher.findMatches("question")).thenReturn(java.util.Arrays.stream(names)
                    .map(name -> new VectorIntentMatcher.MatchResult(name, 0.9)).toList());
        } else {
            when(prompts.prepareMatchKnowledgePrompt(any(), eq("question"), eq("{}"))).thenReturn("intent prompt");
            when(ai.evaluatePrompt("intent prompt")).thenReturn(String.join(", ", names));
        }
    }

    @Test
    void explicitKnowledgeWinsOverDefaultsWhenAutonomyIsDisabled() {
        config.setAutonomous(false);
        var known = new Knowledge();
        known.setName("known");
        when(repository.GetByName("known")).thenReturn(known);
        var ctx = new ExecutionContext();
        ctx.setUsersQuery("Key: known");
        assertThat(graph.identifyIntent(ctx).getKnowledge()).isSameAs(known);
        verifyNoInteractions(ai);
    }

    @Test
    void explicitKeySkipsHistoryClassificationInBothModes(CapturedOutput logs) {
        var request = secondTurn();
        request.setQuery("Key: known");
        var known = new Knowledge();
        known.setName("known");
        when(repository.GetByName("known")).thenReturn(known);
        var current = new UserSession();
        current.setRequestId("current-turn");
        when(sessions.createUserSession(eq(request), any(String.class))).thenReturn(current);
        doAnswer(call -> new ChatResponse("key answer")).when(graph).getResponse(any(ExecutionContext.class));
        doAnswer(call -> Flux.just("key stream")).when(graph).streamResponse(any(ExecutionContext.class));

        assertThat(graph.process(request).getMessage()).isEqualTo("key answer");
        assertThat(graph.streamProcess(request).blockFirst(Duration.ofSeconds(1))).isEqualTo("key stream");
        verifyNoInteractions(ai, prompts);
        assertThat(logs.getAll()).contains("chat.start mode=response conversationId=previous",
            "chat.start mode=stream conversationId=previous",
            "chat.route route=predefined_knowledge conversationId=previous workflowRequestId=current-turn knowledge=known")
            .doesNotContain("Key: known");
    }

    @Test
    void pendingWorkflowTakesPriorityEvenWhenResumeIsUnavailable(CapturedOutput logs) {
        var request = secondTurn();
        when(pending.getPendingRequestIdBySession("session", "user")).thenReturn("previous");

        assertThat(graph.process(request).getMessage()).contains("pending request could not be resumed");
        assertThat(graph.streamProcess(request).blockFirst(Duration.ofSeconds(1))).contains("\"stage\":\"resume\"");
        verify(sessions, never()).getPriorChatHistory(any());
        verifyNoInteractions(ai, repository, prompts);
        assertThat(logs.getAll()).contains(
            "chat.route route=human_input_unavailable conversationId=previous workflowRequestId=previous knowledge=none");
    }

    @Test
    void unrelatedSecondTurnUsesDefaultsAfterAnIntentMissInBothModes() {
        config.setAutonomous(false);
        var request = secondTurn();
        when(ai.execute(classifier())).thenReturn("NEW", "uncertain: FOLLOWUP");
        when(prompts.prepareMatchKnowledgePrompt("{\"known\":\"description\"}", "question", request.getVariables().toString()))
                .thenReturn("intent prompt");
        when(ai.evaluatePrompt("intent prompt")).thenReturn("NONE");
        when(sessions.createUserSession(eq(request), any(String.class))).thenReturn(new UserSession());
        doAnswer(call -> {
            ExecutionContext ctx = call.getArgument(0);
            assertThat(ctx.getKnowledge().getName()).isEqualTo("default-agentic");
            return new ChatResponse("default answer");
        }).when(graph).getResponse(any(ExecutionContext.class));
        doAnswer(call -> {
            ExecutionContext ctx = call.getArgument(0);
            assertThat(ctx.getKnowledge().getName()).isEqualTo("default-agentic");
            return Flux.just("default stream");
        }).when(graph).streamResponse(any(ExecutionContext.class));

        assertThat(graph.process(request).getMessage()).isEqualTo("default answer");
        assertThat(graph.streamProcess(request).blockFirst(Duration.ofSeconds(1))).isEqualTo("default stream");
        verify(ai, times(2)).evaluatePrompt("intent prompt");
        verify(ai, times(2)).execute(classifier());
    }

    private Knowledge route() {
        var ctx = new ExecutionContext();
        ctx.setUsersQuery("question");
        return graph.identifyIntent(ctx).getKnowledge();
    }

    @Test
    void secondTurnUsesRegisteredKnowledgeInBothResponseModes() {
        config.setAutonomous(false);
        var request = secondTurn();
        when(ai.execute(classifier())).thenReturn("NEW").thenThrow(new IllegalStateException("Classifier unavailable"));
        request.setPayload("model=selected-model");
        request.addContextInfo("material", "123");
        when(prompts.prepareMatchKnowledgePrompt("{\"known\":\"description\"}", "question", request.getVariables().toString()))
                .thenReturn("intent prompt");
        var configured = new Knowledge();
        configured.setName("known");
        when(repository.GetByName("known")).thenReturn(configured);
        when(ai.evaluatePrompt("intent prompt")).thenReturn("known");
        var current = new UserSession();
        when(sessions.createUserSession(eq(request), any(String.class))).thenReturn(current);
        doAnswer(call -> {
            ExecutionContext ctx = call.getArgument(0);
            assertThat(ctx.getKnowledge()).isSameAs(configured);
            assertThat(ctx.getModelName()).isEqualTo("selected-model");
            assertThat(ctx.getVariables().path("material").asText()).isEqualTo("123");
            return new ChatResponse("configured answer");
        }).when(graph).getResponse(any(ExecutionContext.class));
        doAnswer(call -> {
            ExecutionContext ctx = call.getArgument(0);
            assertThat(ctx.getKnowledge()).isSameAs(configured);
            assertThat(ctx.getModelName()).isEqualTo("selected-model");
            return Flux.just("configured stream");
        }).when(graph).streamResponse(any(ExecutionContext.class));

        assertThat(graph.process(request).getMessage()).isEqualTo("configured answer");
        request.setPayload("model=selected-model");
        assertThat(graph.streamProcess(request).blockFirst(Duration.ofSeconds(1))).isEqualTo("configured stream");
        assertThat(current.getKnowldgeName()).isEqualTo("known");
        verify(ai, times(2)).execute(classifier());
    }

    @Test
    void answeredFollowupBypassesAllKnowledgeAndTools(CapturedOutput logs) throws Exception {
        var request = secondTurn();
        var factory = mock(KnowledgeExecuterFactory.class);
        ReflectionTestUtils.setField(graph, "knowledgeExecuterFactory", factory);
        String answer = "**Previous question:** Which material?";
        when(ai.execute(classifier())).thenReturn("FOLLOWUP");
        when(ai.execute(historyAnswer())).thenAnswer(call -> {
            LLMRequest prompt = call.getArgument(0);
            assertThat(prompt.getTools()).isNull();
            assertThat(prompt.getSystemMessage()).contains("Markdown string", "answer field", "Keep the outer JSON unchanged");
            assertThat(prompt.getUserPrompt()).contains("Which material?", "\"question\":\"question\"");
            return new ObjectMapper().createObjectNode().put("answer", answer).toString();
        });
        var current = new UserSession();
        when(sessions.createUserSession(eq(request), any(String.class))).thenAnswer(call -> {
            String id = call.getArgument(1);
            assertThat(id).isNotEqualTo("previous");
            current.setRequestId(id);
            return current;
        });

        var sync = graph.process(request);
        assertThat(sync.getMessage()).isEqualTo(answer);
        assertThat(sync.getStatusCode()).isEqualTo("SUCCESS");
        var events = graph.streamProcess(request).collectList().block(Duration.ofSeconds(1));
        assertThat(events).hasSize(1);
        var event = new ObjectMapper().readTree(events.get(0));
        assertThat(event.path("stage").asText()).isEqualTo("followup");
        assertThat(event.path("content").asText()).isEqualTo(answer);
        assertThat(event.path("requestId").asText()).isNotEqualTo(sync.getRequestId());
        verify(sessions).updateUserSession(current, sync);
        verify(sessions).updateUserSession(current, answer, "SUCCESS");
        verify(sessions, never()).createUserSession(any(ChatRequest.class));
        verify(sessions, never()).getChatHistory(any());
        verifyNoInteractions(repository, prompts, factory);
        assertThat(logs.getAll()).contains("chat.route route=followup conversationId=previous")
            .doesNotContain("chat.route route=predefined_knowledge", "chat.route route=configured_default",
                "chat.route route=autonomous_agentic");
    }

    @ParameterizedTest
    @ValueSource(strings = {"known", "default-agentic", "dynamic-agentic"})
    void followupMissUsesNormalRoutingInBothModes(String expectedRoute) {
        config.setAutonomous("dynamic-agentic".equals(expectedRoute));
        var request = secondTurn();
        request.setQuery(FOLLOWUP_QUESTION);
        request.setPayload("model=selected-model");
        request.addContextInfo("material", "123");
        request.addContextInfo("frm_id", "2559364");
        when(sessions.getPriorChatHistory(request)).thenReturn(List.of(new UserMessage(INITIAL_QUESTION),
            new AssistantMessage("The RDS_DB result is truncated.")));
        var current = new UserSession();
        var known = new Knowledge();
        known.setName("known");
        known.setParams("{}");
        when(repository.GetByName("known")).thenReturn(known);
        String context = request.getVariables().toString();
        when(prompts.prepareMatchKnowledgePrompt("{\"known\":\"description\"}", STANDALONE_QUESTION, context))
                .thenReturn("intent prompt");
        when(prompts.prepareParamParserPrompt("{}", STANDALONE_QUESTION)).thenReturn("extract params");
        when(ai.evaluatePrompt("extract params")).thenReturn("{}");
        when(ai.evaluatePrompt("intent prompt")).thenReturn("known".equals(expectedRoute) ? "known" : "NONE");
        when(sessions.createUserSession(eq(request), any(String.class))).thenReturn(current);
        when(ai.execute(classifier())).thenReturn("FOLLOWUP");
        when(ai.execute(historyAnswer())).thenReturn("{\"answer\":null}", "", "{\"answer\":\"partial\"} extra")
                .thenThrow(new IllegalStateException("Model unavailable"));
        when(ai.execute(rewrite())).thenAnswer(call -> {
            LLMRequest prompt = call.getArgument(0);
            assertThat(prompt.getTools()).isNull();
            assertThat(prompt.getUserPrompt()).contains(INITIAL_QUESTION, FOLLOWUP_QUESTION, "The RDS_DB result is truncated.");
            return new ObjectMapper().createObjectNode().put("question", STANDALONE_QUESTION).toString();
        });
        doAnswer(call -> new ChatResponse("routed answer")).when(graph).getResponse(any(ExecutionContext.class));
        doAnswer(call -> Flux.just("routed content")).when(graph).streamResponse(any(ExecutionContext.class));

        assertThat(graph.process(request).getMessage()).isEqualTo("routed answer");
        for (int i = 0; i < 3; i++) {
            request.setPayload("model=selected-model");
            assertThat(graph.streamProcess(request).collectList().block(Duration.ofSeconds(2))).containsExactly("routed content");
        }
        verify(graph).getResponse(argThat(ctx -> isFallbackContext(ctx, expectedRoute)));
        verify(graph, times(3)).streamResponse(argThat(ctx -> isFallbackContext(ctx, expectedRoute)));
        verify(prompts, never()).prepareMatchKnowledgePrompt(any(), eq(FOLLOWUP_QUESTION), any());
        verify(prompts, never()).prepareMatchParamsPrompt(any(), any(), any());
        if ("known".equals(expectedRoute)) {
            verify(prompts, times(4)).prepareParamParserPrompt("{}", STANDALONE_QUESTION);
        }
        verify(sessions, times(4)).createUserSession(eq(request), any(String.class));
        verify(sessions, never()).updateUserSession(eq(current), any(ChatResponse.class));
        verify(sessions, never()).updateUserSession(eq(current), any(String.class), any(String.class));
    }

    private boolean isFallbackContext(ExecutionContext ctx, String expectedRoute) {
        return ctx != null && expectedRoute.equals(ctx.getKnowledge().getName())
            && "selected-model".equals(ctx.getModelName()) && STANDALONE_QUESTION.equals(ctx.getUsersQuery())
            && FOLLOWUP_QUESTION.equals(ctx.getRequest().getQuery())
            && "123".equals(ctx.getVariables().path("material").asText())
            && "2559364".equals(ctx.getVariables().path("frm_id").asText());
    }

    @Test
    void asyncFollowupFallbackCompletesTheSameRequest() {
        var request = secondTurn();
        request.setKey("ASYNC_CHAT");
        var current = new UserSession();
        current.setRequestId("async-turn");
        when(sessions.createUserSession(eq(request), any(String.class))).thenReturn(current);
        when(ai.execute(classifier())).thenReturn("FOLLOWUP");
        when(ai.execute(historyAnswer())).thenReturn("{\"answer\":null}");
        when(ai.execute(rewrite())).thenReturn("{\"question\":\"List active materials\"}");
        when(prompts.prepareMatchKnowledgePrompt("{\"known\":\"description\"}", "List active materials", request.getVariables().toString()))
                .thenReturn("intent prompt");
        when(ai.evaluatePrompt("intent prompt")).thenReturn("NONE");
        var factory = mock(KnowledgeExecuterFactory.class);
        var step = mock(IStep.class);
        when(factory.getExecuter(any(Knowledge.class))).thenReturn(step);
        when(step.getResponse(any(ExecutionContext.class))).thenReturn(new ChatResponse("fallback answer"));
        ReflectionTestUtils.setField(graph, "knowledgeExecuterFactory", factory);
        graph.init();
        try {
            var pendingResponse = graph.process(request);
            assertThat(pendingResponse.getStatusCode()).isEqualTo("PROCESSING");
            assertThat(pendingResponse.getRequestId()).isEqualTo("async-turn");
            verify(step, timeout(2000)).getResponse(argThat(ctx -> ctx != null
                    && "async-turn".equals(ctx.getRequestId()) && "dynamic-agentic".equals(ctx.getKnowledge().getName())
                    && "List active materials".equals(ctx.getUsersQuery()) && "question".equals(ctx.getRequest().getQuery())));
            verify(sessions).createUserSession(eq(request), any(String.class));
        } finally {
            graph.cleanup();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"question\":null}", "{\"question\":\"Key: known\"}", "{\"question\":\" \"}", "not JSON"})
    void unresolvedFollowupAsksForClarificationWithoutRouting(String result) {
        var request = secondTurn();
        when(sessions.createUserSession(eq(request), any(String.class))).thenReturn(new UserSession());
        when(ai.execute(classifier())).thenReturn("FOLLOWUP");
        when(ai.execute(historyAnswer())).thenReturn("{\"answer\":null}");
        when(ai.execute(rewrite())).thenReturn(result);

        assertThat(graph.process(request).getMessage()).contains("Please restate the request");
        assertThat(graph.streamProcess(request).blockFirst(Duration.ofSeconds(2))).contains("Please restate the request");
        verifyNoInteractions(repository, prompts);
    }

    private LLMRequest rewrite() {
        return argThat(req -> req != null && req.getSystemMessage().startsWith("Rewrite the JSON question"));
    }

    private LLMRequest classifier() {
        return argThat(req -> req != null && req.getSystemMessage().startsWith("Classify the JSON question"));
    }

    private LLMRequest historyAnswer() {
        return argThat(req -> req != null && req.getSystemMessage().startsWith("Answer the JSON question"));
    }

    private ChatRequest secondTurn() {
        var request = new ChatRequest();
        request.setQuery("question");
        request.setSession("session");
        request.setUser("user");
        request.setConversationId("previous");
        var previous = new UserSession();
        previous.setUserId("user");
        previous.setSessionID("session");
        previous.setStatus("SUCCESS");
        previous.setBotResponse("Which material?");
        when(sessions.getRequest("previous")).thenReturn(previous);
        when(sessions.getPriorChatHistory(request)).thenReturn(List.of(new AssistantMessage("Which material?")));
        return request;
    }
}
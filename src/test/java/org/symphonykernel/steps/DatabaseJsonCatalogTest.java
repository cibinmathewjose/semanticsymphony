package org.symphonykernel.steps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.symphonykernel.ExecutionContext;
import org.symphonykernel.Knowledge;
import org.symphonykernel.LLMRequest;
import org.symphonykernel.core.IAIClient;
import org.symphonykernel.core.ISqlFailureLearningProvider;
import org.symphonykernel.core.ISqlFailureLearningProvider.FriendlyName;
import org.symphonykernel.providers.FileContentProvider;
import org.symphonykernel.steps.db.JsonSqlCatalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

class DatabaseJsonCatalogTest {
    private static final String CATALOG = """
            {"schemas":{"SALES":{"tables":{"ORDERS":{"columns":{"number":["ID"],"varchar":["STATUS"]},
            "description":"Customer purchases","rows":[{"STATUS":"SAMPLE_ONLY"}],
            "relationships":["ID=SALES.SECRET_LIST.ID"]},"SECRET_LIST":{"columns":{"number":["ID"]}}},
            "views":{"ORDER_TOTALS":{"columns":{"number":["TOTAL"]}}}}}}
            """;
    private static final String SELECT = "SELECT id FROM SALES.ORDERS";
    private final ObjectMapper mapper = new ObjectMapper();
    private final FileContentProvider prompts = new FileContentProvider();
    private final IAIClient ai = mock(IAIClient.class);
    private final DataSource dataSource = mock(DataSource.class);
    private final Connection connection = mock(Connection.class);
    private final DatabaseStep step = new DatabaseStep() {
        @Override
        public void saveStepData(ExecutionContext context, JsonNode data) { }
    };

    @BeforeEach
    void setUp() throws SQLException {
        ReflectionTestUtils.setField(step, "objectMapper", mapper);
        ReflectionTestUtils.setField(step, "promptProvider", prompts);
        ReflectionTestUtils.setField(step, "aiClient", ai);
        ReflectionTestUtils.setField(step, "dataSource", dataSource);
        when(dataSource.getConnection()).thenReturn(connection);
        prompts.getPromptsContentMap().put("CATALOG", CATALOG);
    }

    @Test
    void executesWithOnlyCatalogAndNeverChecksDatabaseMetadata() throws SQLException {
        when(connection.getMetaData()).thenThrow(new AssertionError("Unexpected database introspection"));
        stubResult(SELECT);
        when(ai.execute(any(LLMRequest.class))).thenAnswer(call -> {
            verify(dataSource, never()).getConnection();
            return SELECT;
        });

        var response = step.getResponse(request("""
                {"dbMetadataKey":"CATALOG","tables":["ORDERS"],"maxRows":15}
                """));

        assertThat(response.getData().get(0).path("ID").asText()).isEqualTo("42");
        verify(connection).setReadOnly(true);
        verify(connection).prepareStatement(SELECT);
        verify(connection, never()).getMetaData();
        ArgumentCaptor<LLMRequest> prompt = ArgumentCaptor.forClass(LLMRequest.class);
        verify(ai).execute(prompt.capture());
        assertThat(prompt.getValue().getSystemMessage()).contains("SALES.ORDERS", "Customer purchases")
                .doesNotContain("SECRET_LIST", "SAMPLE_ONLY");
    }

    @Test
    void retriesUsingJsonOnlyAndDoesNotPrepareRejectedSql() throws SQLException {
        prompts.getPromptsContentMap().put("INVALID", "not JSON");
        String outOfScope = "SELECT name FROM SYS.ALL_TABLES";
        String corrected = SELECT + " ORDER BY id";
        when(connection.getMetaData()).thenThrow(new AssertionError("Unexpected database introspection"));
        when(connection.prepareStatement(SELECT)).thenThrow(new SQLException("Test query failure"));
        stubResult(corrected);
        when(ai.execute(any(LLMRequest.class))).thenReturn(SELECT, outOfScope, corrected);

        var response = step.getResponse(request("""
                {"dbMetadataKey":"CATALOG","schemas":["SALES"],
                 "cannedQueriesKey":"ABSENT","nlsMappingsKey":"INVALID"}
                """));

        assertThat(response.getData().get(0).path("ID").asText()).isEqualTo("42");
        verify(connection, never()).prepareStatement(outOfScope);
        verify(connection).prepareStatement(corrected);
        verify(connection, never()).getMetaData();
    }

    @Test
    void usesTheJustRecordedFailureOnRetryAndOnTheNextQuestion() throws SQLException {
        var learning = mock(ISqlFailureLearningProvider.class);
        ReflectionTestUtils.setField(step, "failureLearningProvider", learning);
        doThrow(new IllegalStateException("slow learning offline")).when(learning)
            .recordSlowQuery(isNull(), isNull(), anyLong());
        String hint = "Check each column against the catalog.";
        when(learning.findFriendlyNames(null)).thenReturn(Optional.of(List.of(
            new FriendlyName("orders", "SALES.ORDERS", "ID"))));
        when(learning.findHints(null, 5)).thenReturn(List.of());
        doAnswer(call -> {
            when(learning.findHints(null, 5)).thenReturn(List.of(hint));
            return null;
        }).when(learning).recordFailure(null, 904, "42000");
        String corrected = SELECT + " ORDER BY id";
        when(connection.prepareStatement(SELECT)).thenThrow(new SQLException("request-only diagnostic", "42000", 904));
        stubResult(corrected);
        when(ai.execute(any(LLMRequest.class))).thenReturn(SELECT, corrected, corrected);
        String config = "{\"dbMetadataKey\":\"CATALOG\"}";

        assertThat(step.getResponse(request(config)).getStatusCode()).isNull();
        var next = request(config);
        next.setUsersQuery("List purchases for another request");
        assertThat(step.getResponse(next).getStatusCode()).isNull();
        verify(learning, times(2)).recordSlowQuery(isNull(), isNull(), anyLong());

        ArgumentCaptor<LLMRequest> prompt = ArgumentCaptor.forClass(LLMRequest.class);
        verify(ai, times(3)).execute(prompt.capture());
        assertThat(prompt.getAllValues().get(0).getSystemMessage()).doesNotContain(hint)
            .contains("Relevant business column mapping");
        assertThat(prompt.getAllValues().get(1).getSystemMessage()).contains(hint, "Relevant business column mapping");
        assertThat(prompt.getAllValues().get(2).getSystemMessage()).contains(hint)
            .doesNotContain("request-only diagnostic", "Relevant business column mapping");
    }

    @Test
    void attemptsToRecordTerminalFailuresEvenWhenLearningStoreIsDown() throws SQLException {
        var learning = mock(ISqlFailureLearningProvider.class);
        ReflectionTestUtils.setField(step, "failureLearningProvider", learning);
        when(learning.findHints(null, 5)).thenThrow(new IllegalStateException("offline"));
        doThrow(new IllegalStateException("offline")).when(learning).recordFailure(null, 904, "42000");
        when(connection.prepareStatement(SELECT)).thenThrow(new SQLException("query failure", "42000", 904));
        when(ai.execute(any(LLMRequest.class))).thenReturn(SELECT);

        var response = step.getResponse(request("{\"dbMetadataKey\":\"CATALOG\"}"));

        assertThat(response.getStatusCode()).isEqualTo("ERROR");
        verify(learning, times(3)).recordFailure(null, 904, "42000");
        verify(ai, times(3)).execute(any(LLMRequest.class));
    }

    @Test
    void recordsFinalSessionWithOriginalQuestionAndToleratesStoreOutage() throws SQLException {
        var provider = mock(ISqlFailureLearningProvider.class);
        ReflectionTestUtils.setField(step, "failureLearningProvider", provider);
        doThrow(new IllegalStateException("offline")).when(provider).recordSession(isNull(), any());
        var ctx = request("{\"dbMetadataKey\":\"CATALOG\"}");
        var session = new org.symphonykernel.UserSession();
        session.setRequestId("req-1");
        session.setUserId("test-user");
        ctx.setUserSession(session);
        stubResult(SELECT);
        when(ai.execute(any(LLMRequest.class))).thenReturn(SELECT);

        assertThat(step.getResponse(ctx).getStatusCode()).isNull();
        var detail = ArgumentCaptor.forClass(ISqlFailureLearningProvider.SessionDetail.class);
        verify(provider).recordSession(isNull(), detail.capture());
        assertThat(detail.getValue().requestId()).isEqualTo("req-1");
        assertThat(detail.getValue().userId()).isEqualTo("test-user");
        assertThat(detail.getValue().userInput()).isEqualTo("Show orders");
        assertThat(detail.getValue().sqlGenerated()).isEqualTo(SELECT);
        assertThat(detail.getValue().resultRawCount()).isEqualTo(1);
        assertThat(detail.getValue().inputTokens()).isNull();
    }

    @Test
    void appliesOwnerDirectionsToGenerationAndRetryWithoutSharingThem() throws SQLException {
        var provider = mock(ISqlFailureLearningProvider.class);
        ReflectionTestUtils.setField(step, "failureLearningProvider", provider);
        String directions = "Prefer the order date.";
        when(provider.findUserDirections(null, "owner")).thenReturn(java.util.Optional.of(directions));
        when(provider.findUserDirections(null, "other")).thenThrow(new IllegalStateException("offline"));
        String corrected = SELECT + " ORDER BY id";
        when(connection.prepareStatement(SELECT)).thenThrow(new SQLException("query failure", "42000", 904));
        stubResult(corrected);
        when(ai.execute(any(LLMRequest.class))).thenReturn(SELECT, corrected, corrected);
        for (String userId : List.of("owner", "other")) {
            var ctx = request("{\"dbMetadataKey\":\"CATALOG\"}");
            var session = new org.symphonykernel.UserSession();
            session.setUserId(userId);
            ctx.setUserSession(session);
            assertThat(step.getResponse(ctx).getStatusCode()).isNull();
        }

        var prompts = ArgumentCaptor.forClass(LLMRequest.class);
        verify(ai, times(3)).execute(prompts.capture());
        assertThat(prompts.getAllValues().get(0).getUserPrompt()).contains(directions);
        assertThat(prompts.getAllValues().get(1).getUserPrompt()).contains(directions);
        assertThat(prompts.getAllValues().get(2).getUserPrompt()).doesNotContain(directions);
        assertThat(prompts.getAllValues()).allSatisfy(p -> assertThat(p.getSystemMessage()).doesNotContain(directions));
        verify(provider).findUserDirections(null, "owner");
        verify(provider).findUserDirections(null, "other");
    }

    @Test
    void rejectsInvalidRequiredCatalogBeforeOpeningAnyConnection() {
        var response = step.getResponse(request("""
                {"dbMetadataKey":"UNKNOWN","schemas":["SALES"]}
                """));

        assertThat(response.getStatusCode()).isEqualTo("ERROR");
        assertThat(response.getData().get(0).path("error").asText()).contains("dbMetadataKey");
        verifyNoInteractions(dataSource, ai);
    }

    @Test
    void retiredCatalogKeyFailsBeforeJdbcDiscovery() {
        var response = step.getResponse(request("""
                {"dbMetadataPromptKey":"CATALOG","schemas":["SALES"]}
                """));

        assertThat(response.getStatusCode()).isEqualTo("ERROR");
        assertThat(response.getData().get(0).path("error").asText()).contains("with dbMetadataKey");
        verifyNoInteractions(dataSource, ai);
    }

        @Test
        void explicitSemanticRequestWithoutReadyIndexNeverQueriesOrEmbedsRows() throws Exception {
        prompts.getPromptsContentMap().put("VECTOR", """
            {"schemas":{"SALES":{"views":{"PRODUCTS":{"columns":{"varchar":["ID","DESCRIPTION","CATEGORY"]},
              "columnOptions":{"DESCRIPTION":{"vectorize":true,"snapshotKey":"description-v1","rowKey":"ID",
                "scopeRevision":"public-v1","sharedReadOnlyAudience":true,"filterColumns":["CATEGORY"]}}}}}}}
            """);
        ReflectionTestUtils.setField(step, "environment", new org.springframework.mock.env.MockEnvironment());
        var ctx = request("""
            {"dbMetadataKey":"VECTOR","dbname":"approved","views":["PRODUCTS"]}
            """);
        ctx.setVariables(mapper.readTree("""
            {"semanticSearch":{"snapshotKey":"description-v1","query":"soft floral"}}
            """));

        assertThat(step.getResponse(ctx).getStatusCode()).isEqualTo("SEMANTIC_UNAVAILABLE");
        assertThat(step.getResponseStream(ctx).collectList().block(java.time.Duration.ofSeconds(2)))
            .anyMatch(event -> event.contains("Semantic search is unavailable"));
        verifyNoInteractions(dataSource, ai);
        }

    @Test
    void oldConfigurationsStillResolveTheJdbcIntrospector() throws SQLException {
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("H2");
        when(metadata.getTables(null, "SALES", "%", new String[]{"TABLE"})).thenReturn(mock(ResultSet.class));
        when(metadata.getTables(null, "SALES", "%", new String[]{"VIEW"})).thenReturn(mock(ResultSet.class));

        assertThat(step.getResponse(request("{\"schemas\":[\"SALES\"]}")).getData()).isEmpty();
        verify(metadata).getDatabaseProductName();
        verify(metadata).getTables(null, "SALES", "%", new String[]{"TABLE"});
        verify(metadata).getTables(null, "SALES", "%", new String[]{"VIEW"});
    }

    @Test
    void filtersExamplesAndMappingsAndValidatesPhysicalSources() throws Exception {
        var documents = Map.of("CATALOG", CATALOG, "MAP", """
                {"domainSynonyms":{"purchase":["orders"]},"defaultColumnMappings":[
                {"friendly":"purchase status","table":"SALES.ORDERS","column":"STATUS"}],
                "domainDependencyQueries":{"domain":{"sql":"DO_NOT_LOAD"}}}
                """, "EXAMPLES", """
                [{"intent":"purchase status example","sql_query":"SELECT status FROM SALES.ORDERS"},
                 {"intent":"purchase status example","sql_query":"SELECT * FROM SALES.SECRET_LIST"}]
                """);
        var catalog = JsonSqlCatalog.load(mapper, mapper.readTree("""
                {"dbMetadataKey":"CATALOG","cannedQueriesKey":"EXAMPLES","nlsMappingsKey":"MAP"}
                """), List.of("SALES"), List.of("ORDERS"), List.of("ORDER_TOTALS"), documents::get);

        assertThat(catalog.promptContext("purchase status", false)).contains("Relevant business synonyms",
                "Relevant business column mapping", "SELECT status FROM SALES.ORDERS", "SALES.ORDER_TOTALS")
                .doesNotContain("SECRET_LIST", "SAMPLE_ONLY", "DO_NOT_LOAD");
        var shared = Optional.of(List.of(new FriendlyName("purchase status", "SALES.ORDERS", "ID"),
            new FriendlyName("purchase status", "OTHER.SECRET", "ID"),
            new FriendlyName("purchase status", "SALES.ORDERS", "NOT_A_COLUMN")));
        for (boolean retry : List.of(false, true)) {
            assertThat(catalog.promptContext("purchase status", retry, shared))
                .contains("\"column\":\"ID\"", "Relevant business synonyms")
                .doesNotContain("\"column\":\"STATUS\"", "OTHER.SECRET", "NOT_A_COLUMN");
        }
        assertThat(catalog.promptContext("purchase status", false, Optional.of(List.of())))
            .doesNotContain("Relevant business column mapping");
        catalog.validateSql("WITH q AS (SELECT id FROM SALES.ORDERS) SELECT * FROM q");
        catalog.validateSql("SELECT * FROM \"SALES\".\"ORDER_TOTALS\"");
        for (String rejected : List.of("SELECT * FROM ORDERS", "SELECT * FROM SALES.ORDERS FOR UPDATE",
                "SELECT * FROM SALES.ORDERS; SELECT * FROM SALES.ORDERS", "SELECT * FROM SALES.ORDERS@REMOTE",
                "SELECT * FROM SALES.ORDERS WHERE ID IN (SELECT ID FROM SALES.SECRET_LIST)")) {
            assertThatThrownBy(() -> catalog.validateSql(rejected)).as(rejected).isInstanceOf(SecurityException.class);
        }
    }

    private void stubResult(String sql) throws SQLException {
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet rows = mock(ResultSet.class);
        ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(connection.prepareStatement(sql)).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rows);
        when(rows.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("ID");
        when(rows.next()).thenReturn(true, false);
        when(rows.getObject(1)).thenReturn(42);
    }

    private ExecutionContext request(String config) {
        Knowledge knowledge = new Knowledge();
        knowledge.setData(config);
        ExecutionContext ctx = new ExecutionContext();
        ctx.setKnowledge(knowledge);
        ctx.setUsersQuery("Show orders");
        return ctx;
    }
}
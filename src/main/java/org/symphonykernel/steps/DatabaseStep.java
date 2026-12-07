package org.symphonykernel.steps;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.Trigger;
import org.springframework.scheduling.concurrent.ConcurrentTaskScheduler;
import org.springframework.scheduling.support.CronTrigger;
import org.springframework.stereotype.Service;
import org.symphonykernel.ChatResponse;
import org.symphonykernel.ExecutionContext;
import org.symphonykernel.Knowledge;
import org.symphonykernel.LLMRequest;
import org.symphonykernel.QueryType;
import org.symphonykernel.QueryCorrectionLearning;
import org.symphonykernel.core.IAIClient;
import org.symphonykernel.core.IknowledgeBase;
import org.symphonykernel.core.IQueryCorrectionRepository;
import org.symphonykernel.core.ISqlFailureLearningProvider;
import org.symphonykernel.core.ISqlFailureLearningProvider.FriendlyName;
import org.symphonykernel.core.ISqlFailureLearningProvider.SessionDetail;
import org.symphonykernel.steps.db.DbIntrospector;
import org.symphonykernel.steps.db.JdbcDbIntrospector;
import org.symphonykernel.steps.db.JsonSqlCatalog;
import org.symphonykernel.steps.db.OracleDbIntrospector;
import org.symphonykernel.steps.db.VectorSnapshots;
import org.symphonykernel.transformer.TemplateResolver;

import jakarta.annotation.PreDestroy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

/**
 * DatabaseStep connects to a named database, loads its schema from JDBC or a JSON catalog,
 * uses an LLM to generate a read-only SQL query from the user's question,
 * and executes it.
 *
 * <p>The Knowledge {@code data} field should contain a JSON config:
 * <pre>{@code
 * {
 *   "dbname": "mydb",
 *   "schemas": ["dbo", "sales"],
 *   "tables": ["customers", "orders"],
 *   "views": ["v_order_summary"],
 *   "maxRows": 100
 * }
 * }</pre>
 *
 * <p>Set {@code dbMetadata} to a catalog object to disable schema introspection.
 * The optional {@code cannedQueries} and {@code nlsMappings} add generation hints.
 *
 * <p>If {@code dbname} is omitted or null, the default JPA {@link javax.sql.DataSource}
 * bean is used. Otherwise, connection properties are resolved from Spring Environment
 * using the prefix {@code symphony.db.<dbname>.*}:
 * <ul>
 *   <li>{@code symphony.db.mydb.url}</li>
 *   <li>{@code symphony.db.mydb.username}</li>
 *   <li>{@code symphony.db.mydb.password}</li>
 *   <li>{@code symphony.db.mydb.driver-class-name}</li>
 * </ul>
 */
@Service
public class DatabaseStep extends BaseStep {
    private static final String SQL_LITERAL_RULE = "- Return SQL ready to execute as-is. Use the actual supplied values "
        + "as correctly typed SQL literals when relevant (e.g., 42 for a numeric ID, 'O''Brien' for text). "
        + "Never output bind markers (such as :frm_id or ?) or template placeholders. "
        + "Do not invent missing values or remove a required filter to make the query executable. "
        + "If a required value is unavailable, do not generate a query.\n";
    // Match quoted data/comments before looking for executable parameter markers.
    private static final Pattern SQL_PARAMETER_TOKEN = Pattern.compile(
        "(?is)\\bq'(?:\\[.*?\\]|\\{.*?\\}|\\(.*?\\)|<.*?>|([^\\s']).*?\\1)'"
        + "|'(?:''|[^'])*+'|\"(?:\"\"|[^\"])*+\"|--[^\\r\\n]*|/\\*.*?\\*/|::"
        + "|(\\?|:[A-Za-z0-9_$#]+|\\$[0-9]+|\\{\\{|\\$\\{)");

    private static final Logger logger = LoggerFactory.getLogger(DatabaseStep.class);

    private static final int DEFAULT_MAX_ROWS = 100;
    private static final int MAX_PLAN_STEPS = 5;
    private static final int MAX_RETRIES_PER_STEP = 2;
    private static final int MAX_LEARNINGS_PER_QUERY = 5;

    private static final Pattern FORBIDDEN_SQL_PATTERN = Pattern.compile(
            "\\b(INSERT|UPDATE|DELETE|DROP|ALTER|CREATE|TRUNCATE|MERGE|EXEC|EXECUTE|CALL|GRANT|REVOKE|INTO)\\b",
            Pattern.CASE_INSENSITIVE
    );

    private final ConcurrentHashMap<String, String> schemaCache = new ConcurrentHashMap<>();

    @Value("${symphony.database.stream-query:false}")
    private boolean streamQuery;

    @Value("${symphony.database.log-result-preview:false}")
    private boolean logResultPreview;

    @Value("${symphony.agentic.chat-history-count:2}")
    private int chatHistoryCount;

    @Autowired
    private Environment environment;

    @Autowired
    private IAIClient aiClient;

    @Autowired
    private TemplateResolver templateResolver;

    @Autowired(required = false)
    private DataSource dataSource;

    @Autowired(required = false)
    private IQueryCorrectionRepository correctionRepository;

    @Autowired(required = false)
    private ISqlFailureLearningProvider failureLearningProvider;

    @Autowired
    private ObjectProvider<EmbeddingModel> embeddings;

    @Autowired
    private ObjectProvider<IknowledgeBase> vectorKnowledgeBase;

    private volatile VectorSnapshots vectorSnapshots;
    private ScheduledExecutorService vectorWorker;
    private volatile Map<String, VectorDefinition> vectorDefinitions = Map.of();
    private final Map<JsonNode, JsonSqlCatalog> catalogCache = new LinkedHashMap<>(16, 0.75f, true);
    private record VectorDefinition(String knowledgeName, String database, JsonSqlCatalog.VectorColumn column,
                                    String sourceRevision) { }

    @EventListener(ApplicationReadyEvent.class)
    public synchronized void startVectorWorker() {
        String names = environment.getProperty("symphony.database.vector.knowledge", "");
        if (names.isBlank() || vectorWorker != null) return;
        boolean writer = environment.getProperty("symphony.database.vector.writer", Boolean.class, false);
        Trigger writerSchedule = writer ? vectorWriterSchedule(environment) : null;
        vectorWorker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "database-vector-snapshots");
            thread.setDaemon(true);
            return thread;
        });
        if (writerSchedule != null) {
            var scheduler = new ConcurrentTaskScheduler(vectorWorker);
            scheduler.setClock(Objects.requireNonNull(Clock.systemDefaultZone()));
            scheduler.schedule(() -> refreshVectors(names, true), writerSchedule);
        } else {
            vectorWorker.scheduleWithFixedDelay(() -> refreshVectors(names, false), 0, 30, TimeUnit.SECONDS);
        }
    }

    static Trigger vectorWriterSchedule(Environment environment) {
        return new CronTrigger(environment.getProperty("symphony.database.vector.writer-cron", "0 0 0 * * *"));
    }

    @PreDestroy
    synchronized void stopVectorWorker() {
        if (vectorWorker != null) vectorWorker.shutdownNow();
    }

    private void refreshVectors(String names, boolean writer) {
        try {
            if (vectorSnapshots == null) {
                EmbeddingModel model = embeddings.getIfUnique();
                if (dataSource == null || model == null) throw new IllegalStateException("Missing snapshot datasource or embedding model");
                vectorSnapshots = new VectorSnapshots(dataSource,
                        environment.getProperty("symphony.database.vector.table", "CS_COPILOT.SYMPHONY_VECTOR_SNAPSHOT"),
                        objectMapper, model, environment.getRequiredProperty("symphony.database.vector.model-revision"),
                    Duration.ofMinutes(environment.getProperty("symphony.database.vector.max-age-minutes", Long.class, 2_880L)));
            }
            Map<String, VectorDefinition> definitions = new LinkedHashMap<>();
            IknowledgeBase repository = vectorKnowledgeBase.getObject();
            var active = repository.getActiveKnowledgeDescriptions().keySet();
            for (String token : names.split(",")) {
                String name = token.strip();
                if (!active.contains(name)) continue;
                Knowledge kb = repository.GetByName(name);
                if (kb == null || kb.getType() != QueryType.DATABASE) continue;
                JsonNode config = readConfig(kb);
                JsonSqlCatalog catalog = loadCatalog(config);
                if (catalog == null) continue;
                for (var column : catalog.vectorColumns()) {
                    var definition = vectorDefinition(kb, config, column);
                    if (definitions.size() >= 4 || definitions.putIfAbsent(column.snapshotKey(), definition) != null) {
                        throw new IllegalStateException("Too many vector indexes or duplicate snapshot keys");
                    }
                }
            }
            vectorDefinitions = Map.copyOf(definitions);
            vectorSnapshots.retain(definitions.keySet());
            for (var definition : definitions.values()) {
                long start = System.nanoTime();
                var column = definition.column();
                String fingerprint = vectorSnapshots.fingerprint(column, definition.sourceRevision());
                try {
                    if (writer) vectorSnapshots.reconcile(column, fingerprint, () -> createConnection(definition.database()));
                    else vectorSnapshots.restore(column, fingerprint);
                    logger.debug("vector_index check_complete index={} elapsedMs={}", column.snapshotKey(),
                            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
                } catch (Exception ex) {
                    vectorSnapshots.failure(column.snapshotKey(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), ex);
                }
            }
        } catch (Exception ex) {
            vectorDefinitions = Map.of();
            if (vectorSnapshots != null) vectorSnapshots.retain(java.util.Set.of());
            logger.warn("vector_index state=FAILED stage=configuration reason={}", ex.getClass().getSimpleName());
        }
    }

    private VectorDefinition vectorDefinition(Knowledge kb, JsonNode config, JsonSqlCatalog.VectorColumn column) {
        String db = config.path("dbname").asText(null);
        if (db == null || db.isBlank()) {
            throw new JsonSqlCatalog.ConfigurationException("Semantic search requires a named source database.");
        }
        String identity = environment.getProperty("symphony.db." + db + ".url", "") + "\n"
                + environment.getProperty("symphony.db." + db + ".username", "");
        return new VectorDefinition(kb.getName(), db, column,
                kb.getName() + "\n" + db + "\n" + identity);
    }

    private JsonNode readConfig(Knowledge kb) throws com.fasterxml.jackson.core.JsonProcessingException {
        JsonNode config = objectMapper.reader().with(
                com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(kb.getData());
        if (config == null || !config.isObject()) {
            throw new JsonSqlCatalog.ConfigurationException("Database Knowledge data must be an object.");
        }
        return config;
    }

    private JsonSqlCatalog loadCatalog(JsonNode config) {
        if (!config.has(JsonSqlCatalog.DB_METADATA) || config.toString().length() > 1_000_000) {
            return compileCatalog(config);
        }
        // The resolved values are part of the key, so prompt refresh cannot reuse stale catalogs.
        synchronized (catalogCache) {
            JsonSqlCatalog cached = catalogCache.get(config);
            if (cached != null) {
                return cached;
            }
        }
        JsonSqlCatalog compiled = compileCatalog(config);
        synchronized (catalogCache) {
            catalogCache.put(config, compiled);
            if (catalogCache.size() > 8) {
                catalogCache.remove(catalogCache.keySet().iterator().next());
            }
        }
        return compiled;
    }

    private JsonSqlCatalog compileCatalog(JsonNode config) {
        return JsonSqlCatalog.load(objectMapper, config, parseStringArray(config.get("schemas")),
                parseStringArray(config.get("tables")), parseStringArray(config.get("views")));
    }

    private ArrayNode semanticSearch(Knowledge kb, JsonNode config, JsonSqlCatalog catalog, JsonNode request,
                                     int maxRows) throws Exception {
        String key = request.path("snapshotKey").asText("");
        String phrase = request.path("query").asText("").strip();
        if (catalog == null || !request.isObject() || !request.path("query").isTextual()
                || phrase.isBlank() || phrase.length() > 2_000) {
            throw new JsonSqlCatalog.ConfigurationException("semanticSearch requires a JSON catalog, snapshotKey and a nonempty query of at most 2,000 characters.");
        }
        var column = catalog.vectorColumns().stream().filter(c -> c.snapshotKey().equals(key)).findFirst()
                .orElseThrow(() -> new JsonSqlCatalog.ConfigurationException("Unknown semantic search snapshot key."));
        VectorDefinition definition = vectorDefinition(kb, config, column);
        VectorSnapshots snapshots = vectorSnapshots;
        if (snapshots == null || !Objects.equals(vectorDefinitions.get(key), definition)) {
            throw new SemanticUnavailableException();
        }
        String fingerprint = snapshots.fingerprint(column, definition.sourceRevision());
        if (!snapshots.ready(column, fingerprint)) throw new SemanticUnavailableException();

        JsonNode filters = request.path("filters");
        if (!filters.isMissingNode() && !filters.isObject()) {
            throw new JsonSqlCatalog.ConfigurationException("semanticSearch.filters must be an object.");
        }
        var filterSql = new StringBuilder();
        List<String> values = new ArrayList<>();
        filters.fields().forEachRemaining(field -> {
            String name = field.getKey().toUpperCase(Locale.ROOT);
            if (!column.filterColumns().contains(name) || !field.getValue().isTextual()
                    || field.getValue().asText().length() > 200) {
                throw new JsonSqlCatalog.ConfigurationException("Semantic filters require declared filter columns and short text values.");
            }
            filterSql.append(" AND ").append(name).append("=?");
            values.add(field.getValue().asText());
        });
        String where = " FROM " + column.view() + " WHERE " + column.column() + " IS NOT NULL" + filterSql;
        var eligible = new LinkedHashSet<String>();
        try (var connection = createConnection(definition.database());
                var stmt = connection.prepareStatement("SELECT " + column.rowKey() + where)) {
            stmt.setQueryTimeout(15);
            stmt.setMaxRows(5_001);
            bindStrings(stmt, values, 1);
            try (var rs = stmt.executeQuery()) {
                int count = 0;
                while (rs.next()) {
                    if (++count > 5_000) throw new SemanticUnavailableException();
                    eligible.add(rs.getString(1));
                }
            }
        }
        List<String> ranked;
        try {
            ranked = snapshots.rank(column, fingerprint, phrase, eligible, Math.min(maxRows, 100));
        } catch (RuntimeException | java.io.IOException ex) {
            logger.warn("vector_index state=SEARCH_FAILED reason={}", ex.getClass().getSimpleName());
            throw new SemanticUnavailableException();
        }
        ArrayNode result = objectMapper.createArrayNode();
        if (ranked.isEmpty()) return result;
        String placeholders = String.join(",", java.util.Collections.nCopies(ranked.size(), "?"));
        var rowsByKey = new LinkedHashMap<String, JsonNode>();
        try (var connection = createConnection(definition.database());
                var stmt = connection.prepareStatement("SELECT " + column.rowKey() + "," + column.column() + where
                        + " AND " + column.rowKey() + " IN (" + placeholders + ")")) {
            stmt.setQueryTimeout(15);
            stmt.setMaxRows(ranked.size());
            bindStrings(stmt, ranked, bindStrings(stmt, values, 1));
            try (var rs = stmt.executeQuery()) {
                while (rs.next()) {
                    ObjectNode row = objectMapper.createObjectNode();
                    String id = rs.getString(1);
                    row.put(column.rowKey(), id);
                    try (var reader = rs.getCharacterStream(2)) {
                        if (reader == null) continue;
                        char[] text = new char[2_001];
                        int size = 0;
                        for (int n; size < text.length && (n = reader.read(text, size, text.length - size)) > 0; size += n) { }
                        if (size > 2_000) throw new SemanticUnavailableException();
                        row.put(column.column(), new String(text, 0, size));
                    }
                    rowsByKey.put(id, row);
                }
            }
        }
        if (!snapshots.ready(column, fingerprint) || !definition.equals(vectorDefinitions.get(key))) {
            throw new SemanticUnavailableException();
        }
        ranked.forEach(id -> { if (rowsByKey.containsKey(id)) result.add(rowsByKey.get(id)); });
        return result;
    }

    private static int bindStrings(PreparedStatement stmt, List<String> values, int index) throws SQLException {
        for (String value : values) stmt.setString(index++, value);
        return index;
    }

    private static final class SemanticUnavailableException extends Exception { }

    private static final List<DbIntrospector> INTROSPECTORS = List.of(
            new OracleDbIntrospector(),
            new JdbcDbIntrospector()   // universal fallback — must be last
    );

    /**
     * Picks the first {@link DbIntrospector} that supports the connected database.
     */
    private DbIntrospector resolveIntrospector(Connection connection) throws SQLException {
        String productName = connection.getMetaData().getDatabaseProductName();
        logger.info("Database product: {}", productName);
        for (DbIntrospector introspector : INTROSPECTORS) {
            if (introspector.supports(productName)) {
                logger.info("Using introspector: {}", introspector.getClass().getSimpleName());
                return introspector;
            }
        }
        // Should never happen because JdbcDbIntrospector always returns true
        throw new IllegalStateException("No DbIntrospector found for " + productName);
    }

    @Override
    public ChatResponse getResponse(ExecutionContext ctx) {
        return getResponse(ctx, ignored -> { });
    }

    /** Executes once and reports progress, with SQL omitted unless explicitly enabled. */
    public ChatResponse getResponse(ExecutionContext ctx, Consumer<String> progress) {
        return getResponse(ctx, progress, false);
    }

    /** Executes a standalone agent lookup without rewriting it against the parent conversation. */
    public ChatResponse getResponseForLookup(ExecutionContext ctx, Consumer<String> progress) {
        return getResponse(ctx, progress, true);
    }

    private ChatResponse getResponse(ExecutionContext ctx, Consumer<String> progress, boolean standaloneLookup) {
        Knowledge kb = ctx.getKnowledge();
        ArrayNode jsonArray = objectMapper.createArrayNode();
        ChatResponse response = new ChatResponse();
        long sessionStart = System.nanoTime();
        String database = null;
        String originalQuestion = null;
        String[] lastSql = new String[1];
        boolean catalogQuerySkipped = false;

        try {
            JsonNode config = readConfig(kb);
            String dbName = config.has("dbname") ? config.get("dbname").asText(null) : null;
            database = dbName;
            int maxRows = config.has("maxRows") ? config.get("maxRows").asInt() : DEFAULT_MAX_ROWS;

            List<String> schemas = parseStringArray(config.get("schemas"));
            List<String> tables = parseStringArray(config.get("tables"));
            List<String> views = parseStringArray(config.get("views"));

                long catalogStart = System.nanoTime();
                JsonSqlCatalog catalog = loadCatalog(config);
                logger.debug("database catalog preparation elapsedMs={}", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - catalogStart));
            JsonNode rowLimit = config.path("maxRows");
            if (catalog != null && (maxRows <= 0 || (!rowLimit.isMissingNode()
                    && (!rowLimit.isIntegralNumber() || !rowLimit.canConvertToInt())))) {
                throw new JsonSqlCatalog.ConfigurationException("maxRows must be a positive integer in JSON catalog mode.");
            }

            JsonNode variables = ctx.getVariables();
            if (variables != null && variables.has("semanticSearch")) {
                jsonArray = semanticSearch(kb, config, catalog, variables.get("semanticSearch"), maxRows);
                response.setData(jsonArray);
                response.setMessage(jsonArrayToMarkdownTable(jsonArray));
                saveStepData(ctx, jsonArray);
                return response;
            }

            String userQuery = extractUserQuery(ctx);
            if (userQuery == null || userQuery.isBlank()) {
                logger.warn("No user query provided for DatabaseStep");
                ChatResponse resp = new ChatResponse();
                resp.setData(jsonArray);
                resp.setMessage(jsonArrayToMarkdownTable(jsonArray));
                return resp;
            }

            originalQuestion = userQuery;
            progress.accept("Preparing database request...");
            String chatHistoryText = standaloneLookup ? "" : buildChatHistoryText(ctx.getChatHistory());
            String rewrittenQuery = standaloneLookup ? userQuery
                    : rewriteQuestion(userQuery, chatHistoryText, ctx.getModelName());
            if (!standaloneLookup) {
                logger.info("Original query: {} | Rewritten query: {}", userQuery, rewrittenQuery);
            }
            String userDirections = loadUserDirections(dbName, ctx);
            String knowledgePrompt = kb.getSystemPrompt();
            if (knowledgePrompt != null && TemplateResolver.hasPlaceholders(knowledgePrompt)) {
                knowledgePrompt = templateResolver.resolvePlaceholders(knowledgePrompt);
            }

            if (catalog != null) {
                JsonNode continuation = config.path("continueOnCatalogValidationFailure");
                var result = executeCatalogQuery(dbName, catalog, rewrittenQuery, maxRows,
                        knowledgePrompt, chatHistoryText, userDirections, ctx, progress, sql -> lastSql[0] = sql,
                        continuation.isBoolean() && continuation.booleanValue());
                catalogQuerySkipped = result.isEmpty();
                result.ifPresent(jsonArray::addAll);
            } else {
                try (Connection connection = createConnection(dbName)) {
                    connection.setReadOnly(true);
                    executeIntrospectedQuery(connection, schemas, tables, views, dbName, maxRows, rewrittenQuery,
                            knowledgePrompt, chatHistoryText, userDirections, ctx, progress, jsonArray, sql -> lastSql[0] = sql);
                }
            }
        } catch (SemanticUnavailableException e) {
            response.setMessage(VectorSnapshots.UNAVAILABLE);
            response.setStatusCode("SEMANTIC_UNAVAILABLE");
            jsonArray.addObject().put("error", VectorSnapshots.UNAVAILABLE);
        } catch (Exception e) {
            logger.error("Error in DatabaseStep", e);
            String message = "Unable to complete the database query. Please try again or rephrase your question.";
            ObjectNode err = objectMapper.createObjectNode().put("error", message);
            jsonArray.add(err);
            response.setMessage(message);
            response.setStatusCode("ERROR");
        }

        response.setData(jsonArray);
        if (originalQuestion != null && failureLearningProvider != null) {
            try {
                var userSession = ctx.getUserSession();
                boolean success = response.getStatusCode() == null && !catalogQuerySkipped;
                failureLearningProvider.recordSession(database, new SessionDetail(ctx.getRequestId(),
                        userSession == null ? null : userSession.getUserId(), originalQuestion,
                        success ? lastSql[0] : null, success ? jsonArray.size() : 0,
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sessionStart), null, null));
            } catch (RuntimeException ex) {
                logger.warn("NL-to-SQL session history could not be recorded");
            }
        }
        if (catalogQuerySkipped) {
            response.setMessage("The generated query did not pass catalog validation and was not executed.");
        } else if (response.getStatusCode() == null) {
            response.setMessage(jsonArrayToMarkdownTable(jsonArray));
        }
        saveStepData(ctx, jsonArray);
        return response;
    }

    private String loadUserDirections(String dbName, ExecutionContext ctx) {
        var session = ctx.getUserSession();
        if (failureLearningProvider == null || session == null || session.getUserId() == null
                || session.getUserId().isBlank() || "anonymous".equalsIgnoreCase(session.getUserId())) {
            return "";
        }
        try {
            return failureLearningProvider.findUserDirections(dbName, session.getUserId())
                    .filter(text -> !text.isBlank())
                    .map(text -> "\n\nSaved query preferences (use only if relevant and consistent with the question and SQL rules):\n" + text)
                    .orElse("");
        } catch (RuntimeException ex) {
            logger.warn("NL-to-SQL user directions could not be loaded");
            return "";
        }
    }

    private Optional<ArrayNode> executeCatalogQuery(String dbName, JsonSqlCatalog catalog, String question, int maxRows,
                                                    String instructions, String history, String userDirections, ExecutionContext ctx,
                                                    Consumer<String> progress, Consumer<String> successfulSql,
                                                    boolean continueOnCatalogValidationFailure) throws Exception {
        long generationStart = System.nanoTime();
        var friendlyNames = loadSharedFriendlyNames(dbName).map(catalog::filterFriendlyNames);
        String context = catalog.promptContext(question, false, friendlyNames);
        String contextVariables = buildContextVariables(ctx);
        progress.accept("Generating database query...");
        String sql = generateQuery(question, context, contextVariables, instructions, history,
            loadSharedFailureHints(dbName), userDirections, ctx.getModelName());
        logger.debug("database catalog generation elapsedMs={}", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - generationStart));
        String retryContext = null;
        for (int attempt = 0; ; attempt++) {
            String failureReason;
            try {
                validateReadOnly(sql);
                catalog.validateSql(sql);
                reportExecutingQuery(sql, progress);
                long jdbcStart = System.nanoTime();
                try (Connection connection = createConnection(dbName)) {
                    connection.setReadOnly(true);
                    try {
                        var result = executeGeneratedQuery(connection, sql, maxRows, dbName, ctx.getRequestId());
                        successfulSql.accept(sql);
                        return Optional.of(result);
                    } catch (SQLException sqlError) {
                        recordSharedFailure(dbName, sqlError);
                        throw sqlError;
                    }
                } finally {
                    logger.debug("database catalog JDBC elapsedMs={}", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - jdbcStart));
                }
            } catch (JsonSqlCatalog.SqlValidationException e) {
                if (attempt >= MAX_RETRIES_PER_STEP) {
                    if (continueOnCatalogValidationFailure) {
                        if (logger.isWarnEnabled()) {
                            logger.warn("Skipping database query after catalog validation retries; requestId={}", ctx.getRequestId());
                        }
                        return Optional.empty();
                    }
                    throw e;
                }
                failureReason = e.getMessage();
            } catch (SQLException | SecurityException e) {
                if (attempt >= MAX_RETRIES_PER_STEP) {
                    throw e;
                }
                failureReason = e.getMessage();
            }
            progress.accept("Revising database query...");
            if (retryContext == null) {
                retryContext = catalog.promptContext(question, true, friendlyNames);
            }
            sql = correctFailedQuery(question, sql, failureReason, retryContext, instructions,
                loadSharedFailureHints(dbName), contextVariables, userDirections, ctx.getModelName());
        }
    }

    private void executeIntrospectedQuery(Connection connection, List<String> schemas, List<String> tables,
                                          List<String> views, String dbName, int maxRows, String rewrittenQuery,
                                          String knowledgePrompt, String chatHistoryText, String userDirections, ExecutionContext ctx,
                                          Consumer<String> progress, ArrayNode jsonArray, Consumer<String> successfulSql) throws SQLException {
                DbIntrospector introspector = resolveIntrospector(connection);

                if (!tables.isEmpty() || !views.isEmpty()) {
                    // Tables/views explicitly specified — single-shot query (no planning needed)
                    String cacheKey = buildSchemaCacheKey(dbName, schemas, tables, views);
                    String schemaDescription = schemaCache.computeIfAbsent(cacheKey, k -> {
                        try {
                            return introspector.introspectSchema(connection, schemas, tables, views);
                        } catch (SQLException e) {
                            throw new RuntimeException("Schema introspection failed", e);
                        }
                    });
                    if (!schemaDescription.isBlank()) {
                        String contextVariables = buildContextVariables(ctx);
                        List<String> objects = new ArrayList<>(tables);
                        objects.addAll(views);
                        String learnings = loadRelevantLearnings(dbName, objects);
                        progress.accept("Generating database query...");
                        String generatedSql = generateQuery(rewrittenQuery, schemaDescription,
                                contextVariables, knowledgePrompt, chatHistoryText, learnings, userDirections, ctx.getModelName());
                        try {
                            reportExecutingQuery(generatedSql, progress);
                            jsonArray.addAll(executeGeneratedQuery(connection, generatedSql, maxRows, dbName, ctx.getRequestId()));
                            successfulSql.accept(generatedSql);
                        } catch (SQLException | SecurityException e) {
                            if (e instanceof SQLException sqlError) {
                                recordSharedFailure(dbName, sqlError);
                            }
                            // Single-shot also gets error correction now
                            logger.warn("Single-shot query failed: {}. Attempting LLM correction...", e.getMessage());
                            progress.accept("Revising database query...");
                            String correctedSql = correctFailedQuery(rewrittenQuery, generatedSql,
                                    e.getMessage(), schemaDescription, knowledgePrompt,
                                    loadRelevantLearnings(dbName, objects), contextVariables, userDirections, ctx.getModelName());
                            reportExecutingQuery(correctedSql, progress);
                            try {
                                jsonArray.addAll(executeGeneratedQuery(connection, correctedSql, maxRows, dbName, ctx.getRequestId()));
                                successfulSql.accept(correctedSql);
                            } catch (SQLException retryError) {
                                recordSharedFailure(dbName, retryError);
                                throw retryError;
                            }
                            // Save the correction learning for future use
                            saveCorrectionLearning(dbName, rewrittenQuery, generatedSql,
                                    e.getMessage(), correctedSql, objects);
                        }
                    }
                } else {
                    // No tables/views specified — agentic multi-step planning
                    List<String> allTableNames = introspector.listTableNames(connection, schemas, "TABLE");
                    List<String> allViewNames = introspector.listTableNames(connection, schemas, "VIEW");
                    logger.info("DatabaseStep discovered {} tables and {} views", allTableNames.size(), allViewNames.size());

                    ArrayNode results = executeAgenticPlan(connection, introspector, rewrittenQuery, allTableNames,
                            allViewNames, schemas, dbName, maxRows, knowledgePrompt, chatHistoryText, userDirections,
                            ctx, progress, successfulSql);
                    jsonArray.addAll(results);
                }
    }

    // ==================== AGENTIC ITERATIVE QUERY LOOP ====================

    /**
     * Iterative agentic loop that answers the user's question by repeatedly:
     * <ol>
     *   <li>Asking the LLM to identify relevant tables from available table names</li>
     *   <li>Loading the full schema (columns, PKs, FKs, indexes) for those tables</li>
     *   <li>Asking the LLM to generate a SQL query using the loaded schema and relationships</li>
     *   <li>Executing the query and storing results</li>
     *   <li>Asking the LLM whether the question is fully answered or more queries are needed</li>
     * </ol>
     * If more queries are needed, previous results are fed as context into the next iteration.
     */
    private ArrayNode executeAgenticPlan(Connection connection, DbIntrospector introspector, String userQuery,
                                         List<String> allTableNames, List<String> allViewNames,
                                         List<String> schemas, String dbName, int maxRows,
                                         String knowledgePrompt, String chatHistoryText, String userDirections,
                                         ExecutionContext ctx, Consumer<String> progress, Consumer<String> successfulSql) throws SQLException {
        ArrayNode finalResults = objectMapper.createArrayNode();
        List<StepResult> stepResults = new ArrayList<>();
        String modelName = ctx.getModelName();

        for (int iteration = 0; iteration < MAX_PLAN_STEPS; iteration++) {
            logger.info("Agentic iteration {}/{}", iteration + 1, MAX_PLAN_STEPS);

            // Step 1: Ask LLM to identify relevant tables for the current (sub-)question
            progress.accept("Identifying relevant database tables...");
            String previousContext = buildStepContext(stepResults, ctx);
            String learnings = failureLearningProvider == null ? loadRelevantLearnings(dbName, allTableNames) : "";
            List<String> relevantTables = identifyRelevantTables(
                    userQuery, allTableNames, allViewNames, previousContext,
                    knowledgePrompt, learnings, userDirections, modelName);
            logger.info("Iteration {} - AI selected {} relevant tables: {}",
                    iteration + 1, relevantTables.size(), relevantTables);

            if (relevantTables.isEmpty()) {
                logger.warn("No relevant tables identified in iteration {}", iteration + 1);
                break;
            }

            // Step 2: Load full schema with columns, PKs, FKs, and indexes for selected tables
            String schemaDescription = loadSchemaForTables(connection, introspector, schemas, dbName, relevantTables);
            if (schemaDescription.isBlank()) {
                logger.warn("No schema metadata found for tables: {}", relevantTables);
                break;
            }

            // Step 3: Load past correction learnings for the selected tables
            String tableLearnings = loadRelevantLearnings(dbName, relevantTables);

            // Step 4: Generate SQL query using loaded schema, chat history, and learnings
            ArrayNode stepData = null;
            String lastFailedSql = null;
            String lastErrorMessage = null;
            for (int retry = 0; retry <= MAX_RETRIES_PER_STEP; retry++) {
                String sql = null;
                try {
                    if (lastErrorMessage != null && lastFailedSql != null) {
                        // Use dedicated correction prompt for retries
                        progress.accept("Revising database query...");
                        sql = correctFailedQuery(userQuery, lastFailedSql, lastErrorMessage,
                            schemaDescription, knowledgePrompt, tableLearnings, previousContext, userDirections, modelName);
                    } else {
                        progress.accept("Generating database query...");
                        sql = generateIterativeQuery(
                                userQuery, schemaDescription, previousContext, knowledgePrompt,
                                chatHistoryText, tableLearnings, userDirections, modelName);
                    }
                    reportExecutingQuery(sql, progress);

                    // Step 5: Execute the query
                    stepData = executeGeneratedQuery(connection, sql, maxRows, dbName, ctx.getRequestId());
                    successfulSql.accept(sql);

                    // If this was a retry that succeeded, save the correction learning
                    if (lastFailedSql != null && lastErrorMessage != null) {
                        saveCorrectionLearning(dbName, userQuery, lastFailedSql,
                                lastErrorMessage, sql, relevantTables);
                    }
                    break; // Success
                } catch (SecurityException e) {
                    if (retry < MAX_RETRIES_PER_STEP) {
                        lastFailedSql = sql;
                        lastErrorMessage = "Validation failed: " + e.getMessage();
                        logger.warn("Iteration {} query rejected (attempt {}): {}",
                                iteration + 1, retry + 1, e.getMessage());
                    } else {
                        throw new SQLException("Generated SQL failed validation: " + e.getMessage());
                    }
                } catch (SQLException e) {
                    recordSharedFailure(dbName, e);
                    if (retry < MAX_RETRIES_PER_STEP) {
                        lastFailedSql = sql;
                        lastErrorMessage = e.getMessage();
                        logger.warn("Iteration {} query failed (attempt {}): {}. Discovering additional tables...",
                                iteration + 1, retry + 1, e.getMessage());
                        List<String> additionalTables = discoverAdditionalTables(
                                userQuery, e.getMessage(), relevantTables,
                                allTableNames, allViewNames, modelName);
                        if (!additionalTables.isEmpty()) {
                            relevantTables.addAll(additionalTables);
                            schemaDescription = loadSchemaForTables(connection, introspector, schemas, dbName, relevantTables);
                            logger.info("Expanded to {} tables for retry: {}", relevantTables.size(), relevantTables);
                        }
                        tableLearnings = loadRelevantLearnings(dbName, relevantTables);
                    } else {
                        throw e;
                    }
                }
            }

            if (stepData != null && stepData.size() > 0) {
                String stepKey = "step_" + (iteration + 1);
                stepResults.add(new StepResult("Iteration " + (iteration + 1), stepKey, stepData));
                finalResults.addAll(stepData);
            }

            // Step 6: Ask LLM if the question is fully answered or more queries are needed
            progress.accept("Reviewing database results...");
            if (!needsMoreQueries(userQuery, stepResults, modelName)) {
                logger.info("AI determined question is fully answered after {} iteration(s)", iteration + 1);
                break;
            }
            logger.info("AI determined more queries are needed, continuing to iteration {}", iteration + 2);
        }

        if (finalResults.isEmpty() && !stepResults.isEmpty()) {
            finalResults.addAll(stepResults.get(stepResults.size() - 1).data);
        }

        return finalResults;
    }

    /**
     * Asks the LLM to identify which tables and views are relevant for answering
     * the user's question, given the available table names and any previous results.
     */
    private List<String> identifyRelevantTables(String userQuery, List<String> allTableNames,
                                                 List<String> allViewNames, String previousContext,
                                                 String knowledgePrompt, String learnings,
                                                 String userDirections, String modelName) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("You are a database analyst. Given the user's question and the list of available tables/views, ");
        prompt.append("identify ONLY the tables and views needed to write a SQL query that answers the question.\n\n");
        prompt.append("Available tables:\n");
        for (String t : allTableNames) {
            prompt.append("  - ").append(t).append("\n");
        }
        if (!allViewNames.isEmpty()) {
            prompt.append("Available views:\n");
            for (String v : allViewNames) {
                prompt.append("  - ").append(v).append("\n");
            }
        }
        prompt.append("\nUser question: ").append(userQuery);
        prompt.append("\n\nAdditional Instructions:\n").append(knowledgePrompt).append("\n\n");
        if (learnings != null && !learnings.isBlank()) {
            prompt.append("\n\nPast Query Learnings (tables previously needed for similar queries):\n");
            prompt.append(learnings);
        }
        if (previousContext != null && !previousContext.isBlank()) {
            prompt.append("\n\nPrevious query results already obtained:\n").append(previousContext);
            prompt.append("\nIdentify tables needed for the NEXT query to further answer the question. ");
            prompt.append("Do NOT re-select tables that were already queried if not needed again.");
        }
        prompt.append("\n\nReturn ONLY a comma-separated list of the relevant table/view names. ");
        prompt.append("Include tables needed for JOINs even if the user didn't mention them directly. ");
        prompt.append("No explanation, just the names.");

        String response = aiClient.execute(new LLMRequest(prompt.toString(), userQuery + userDirections, null, modelName));
        List<String> selected = new ArrayList<>();
        if (response != null && !response.isBlank()) {
            for (String name : response.split(",")) {
                String trimmed = name.trim();
                if (!trimmed.isEmpty()) {
                    selected.add(trimmed);
                }
            }
        }
        if (selected.isEmpty()) {
            logger.warn("AI returned no relevant tables, falling back to all tables/views");
            selected.addAll(allTableNames);
            selected.addAll(allViewNames);
        }
        return selected;
    }

    /**
     * Generates a SQL query for the current iteration using the loaded schema
     * (which includes full column details, primary keys, foreign keys, and indexes),
     * results from any previous iterations, chat history context, and past learnings.
     */
    private String generateIterativeQuery(String userQuery, String schemaDescription,
                                           String previousContext, String knowledgePrompt,
                                           String chatHistoryText, String learnings,
                                           String userDirections, String modelName) {
        String systemPrompt = "You are an expert SQL query generator. Generate a single read-only SQL SELECT statement.\n\n"
                + "Rules:\n"
                + "- Output ONLY the SELECT statement, nothing else\n"
                + "- Do not include ```sql markers or code fences\n"
                + "- Do not add a semicolon at the end\n"
                + SQL_LITERAL_RULE
                + "- Use friendly column aliases with underscores (e.g., Order_Count instead of COUNT(*))\n"
                + "- For string comparisons, use UPPER() on both sides\n"
                + "- Always include the schema name prefix for tables and views\n"
                + "- Only include columns relevant to the question\n"
                + "- NEVER generate INSERT, UPDATE, DELETE, DROP, ALTER, CREATE, TRUNCATE, or EXEC statements\n"
                + "- Make sure column and table names exactly match the schema provided\n"
                + "- Use the foreign key relationships in the schema to construct correct JOINs\n\n"
                + (knowledgePrompt != null && !knowledgePrompt.isBlank()
                        ? "Additional Instructions:\n" + knowledgePrompt + "\n\n" : "")
                + "Database Schema (with relationships):\n" + schemaDescription;

        if (learnings != null && !learnings.isBlank()) {
            systemPrompt += "\n\nPast Correction Learnings (avoid these mistakes):\n" + learnings;
        }

        StringBuilder userPrompt = new StringBuilder();
        if (chatHistoryText != null && !chatHistoryText.isBlank()) {
            userPrompt.append("Chat History Context:\n").append(chatHistoryText).append("\n\n");
        }
        userPrompt.append("Question: ").append(userQuery);
        if (previousContext != null && !previousContext.isBlank()) {
            userPrompt.append("\n\nResults from previous queries (use these values in WHERE/IN clauses if needed):\n");
            userPrompt.append(previousContext);
            userPrompt.append("\nGenerate the NEXT query to further answer the question using the above results as context.");
        }

        String result = aiClient.execute(new LLMRequest(systemPrompt, userPrompt.append(userDirections).toString(), null, modelName));
        return cleanSqlResponse(result);
    }

    /**
     * Asks the LLM whether the user's question has been fully answered by the
     * queries executed so far, or whether additional queries are needed.
     */
    private boolean needsMoreQueries(String userQuery, List<StepResult> stepResults, String modelName) {
        if (stepResults.isEmpty()) {
            return false;
        }
        StringBuilder prompt = new StringBuilder();
        prompt.append("The user asked: ").append(userQuery);
        prompt.append("\n\nThe following query results have been obtained so far:\n");
        for (StepResult sr : stepResults) {
            prompt.append("\n").append(sr.description).append(":\n");
            String data = sr.data.toString();
            if (data.length() > 2000) {
                data = data.substring(0, 2000) + "... (truncated)";
            }
            prompt.append(data).append("\n");
        }
        prompt.append("\nIs the user's question fully answered by these results, ");
        prompt.append("or are additional SQL queries needed to complete the answer?\n");
        prompt.append("Reply with ONLY one word: DONE if fully answered, or MORE if additional queries are needed.");

        String response = aiClient.execute(new LLMRequest(prompt.toString(), userQuery, null, modelName));
        if (response != null) {
            String trimmed = response.trim().toUpperCase(Locale.ROOT);
            return trimmed.contains("MORE");
        }
        return false;
    }

    /**
     * When a query fails, asks the AI which additional tables might be needed
     * based on the error message.
     */
    private List<String> discoverAdditionalTables(String userQuery, String errorMessage,
                                                    List<String> currentTables,
                                                    List<String> allTables, List<String> allViews,
                                                    String modelName) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("A SQL query failed with this error:\n").append(errorMessage);
        prompt.append("\nUser question: ").append(userQuery);
        prompt.append("\n\nCurrently loaded tables: ").append(String.join(", ", currentTables));
        prompt.append("\n\nAll available tables:\n");
        for (String t : allTables) {
            prompt.append("  - ").append(t).append("\n");
        }
        for (String v : allViews) {
            prompt.append("  - ").append(v).append("\n");
        }
        prompt.append("\nWhich additional tables/views are needed to fix this error? ");
        prompt.append("Return ONLY a comma-separated list of table names, nothing else. ");
        prompt.append("If no additional tables can help, return NONE.");

        String response = aiClient.execute(new LLMRequest(prompt.toString(), userQuery, null, modelName));
        List<String> additional = new ArrayList<>();
        if (response != null && !response.isBlank() && !response.trim().equalsIgnoreCase("NONE")) {
            for (String name : response.split(",")) {
                String trimmed = name.trim();
                if (!trimmed.isEmpty() && !containsIgnoreCase(currentTables, trimmed)) {
                    additional.add(trimmed);
                }
            }
        }
        return additional;
    }

    private String loadSchemaForTables(Connection connection, DbIntrospector introspector,
                                       List<String> schemas, String dbName, List<String> tables) {
        String cacheKey = buildSchemaCacheKey(dbName, schemas, tables, List.of());
        return schemaCache.computeIfAbsent(cacheKey, k -> {
            try {
                return introspector.introspectSchema(connection, schemas, tables, List.of());
            } catch (SQLException e) {
                throw new RuntimeException("Schema introspection failed", e);
            }
        });
    }

    private String buildStepContext(List<StepResult> previousResults, ExecutionContext ctx) {
        StringBuilder sb = new StringBuilder();
        String ctxVars = buildContextVariables(ctx);
        if (!ctxVars.isBlank()) {
            sb.append(ctxVars).append("\n");
        }
        for (StepResult prev : previousResults) {
            sb.append("Query '").append(prev.resultKey).append("' (").append(prev.description).append("):\n");
            String data = prev.data.toString();
            if (data.length() > 2000) {
                data = data.substring(0, 2000) + "... (truncated)";
            }
            sb.append(data).append("\n\n");
        }
        return sb.toString();
    }

    private String cleanSqlResponse(String result) {
        if (result != null) {
            result = result.trim();
            if (result.startsWith("```sql")) {
                result = result.substring(6);
            }
            if (result.startsWith("```")) {
                result = result.substring(3);
            }
            if (result.endsWith("```")) {
                result = result.substring(0, result.length() - 3);
            }
            result = result.trim();
            if (result.endsWith(";")) {
                result = result.substring(0, result.length() - 1).trim();
            }
        }
        return result;
    }

    // ==================== STEP RESULT ====================

    private static class StepResult {
        final String description;
        final String resultKey;
        final ArrayNode data;

        StepResult(String description, String resultKey, ArrayNode data) {
            this.description = description;
            this.resultKey = resultKey;
            this.data = data;
        }
    }
    // ==================== SCHEMA DISCOVERY ====================

    private String buildSchemaCacheKey(String dbName, List<String> schemas, List<String> tables, List<String> views) {
        return String.valueOf(dbName) + "|" + schemas + "|" + tables + "|" + views;
    }

    /**
     * Creates a JDBC connection. If {@code dbName} is null or blank, the default
     * JPA {@link DataSource} is used. Otherwise, properties are resolved from
     * the Spring Environment with prefix {@code symphony.db.<dbname>.*}.
     */
    private Connection createConnection(String dbName) throws Exception {
        if (dbName == null || dbName.isBlank()) {
            if (dataSource == null) {
                throw new IllegalStateException(
                        "No dbname specified and no default DataSource is available");
            }
            logger.info("Using default JPA DataSource");
            return dataSource.getConnection();
        }

        String prefix = "symphony.db." + dbName + ".";
        String url = environment.getProperty(prefix + "url");
        String username = environment.getProperty(prefix + "username");
        String password = environment.getProperty(prefix + "password");
        String driverClass = environment.getProperty(prefix + "driver-class-name");

        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("No database URL configured for symphony.db." + dbName + ".url");
        }

        if (driverClass != null && !driverClass.isBlank()) {
            Class.forName(driverClass);
        }

        logger.info("Connecting to database '{}' at {}", dbName, url);
        return DriverManager.getConnection(url, username, password);
    }

    /**
     * Generates a SQL SELECT query using the LLM based on the user's question,
     * database schema description, context variables, chat history, and past learnings.
     */
    private String generateQuery(String userQuery, String schemaDescription,
                                  String contextVariables, String knowledgePrompt,
                                  String chatHistoryText, String learnings,
                                  String userDirections, String modelName) {
        String systemPrompt = "You are an expert SQL query generator. Generate a single read-only SQL SELECT statement.\n\n"
                + "Rules:\n"
                + "- Output ONLY the SELECT statement, nothing else\n"
                + "- Do not include ```sql markers or code fences\n"
                + "- Do not add a semicolon at the end\n"
                + SQL_LITERAL_RULE
                + "- Use friendly column aliases with underscores (e.g., Order_Count instead of COUNT(*))\n"
                + "- For string comparisons, use UPPER() on both sides\n"
                + "- Always include the schema name prefix for tables and views\n"
                + "- Only include columns relevant to the question\n"
                + "- NEVER generate INSERT, UPDATE, DELETE, DROP, ALTER, CREATE, TRUNCATE, or EXEC statements\n"
                + "- Make sure column and table names exactly match the schema provided\n\n"
                + (knowledgePrompt != null && !knowledgePrompt.isBlank()
                        ? "Additional Instructions:\n" + knowledgePrompt + "\n\n" : "")
                + "Database Schema:\n" + schemaDescription;

        if (learnings != null && !learnings.isBlank()) {
            systemPrompt += "\n\nPast Correction Learnings (avoid these mistakes):\n" + learnings;
        }

        StringBuilder userPrompt = new StringBuilder();
        if (chatHistoryText != null && !chatHistoryText.isBlank()) {
            userPrompt.append("Chat History Context:\n").append(chatHistoryText).append("\n\n");
        }
        userPrompt.append("Question: ").append(userQuery);
        if (contextVariables != null && !contextVariables.isBlank()) {
            userPrompt.append("\n\nAvailable context variables (use these values in WHERE clauses when relevant):\n")
                    .append(contextVariables);
        }

        String result = aiClient.execute(new LLMRequest(systemPrompt, userPrompt.append(userDirections).toString(), null, modelName));
        return cleanSqlResponse(result);
    }

    // ==================== QUESTION REWRITING & CHAT HISTORY ====================

    /**
     * Rewrites the user's question using chat history context to make it self-contained
     * and more suitable for SQL query generation. Resolves pronouns, references, and
     * follow-up context from previous conversation turns.
     */
    private String rewriteQuestion(String originalQuestion, String chatHistoryText, String modelName) {
        if (chatHistoryText == null || chatHistoryText.isBlank()) {
            return originalQuestion; // No history to contextualize with
        }

        String systemPrompt = "You are a query analysis assistant. Your job is to analyze the user's question "
                + "and rewrite it for optimal SQL query generation against a relational database.\n\n"
                + "Instructions:\n"
                + "1. Analyze the current question in the context of the chat history.\n"
                + "2. Resolve any pronouns or references (e.g., 'those', 'that table', 'the same customer') "
                + "using chat history context.\n"
                + "3. Expand abbreviations or vague terms into precise database-friendly language.\n"
                + "4. If the question is a follow-up, incorporate the relevant context from previous messages "
                + "to make it self-contained.\n"
                + "5. Preserve the original intent — do not add assumptions beyond what the chat history supports.\n"
                + "6. Output ONLY the rewritten question, nothing else. No explanation.";

        String userPrompt = "Chat History:\n" + chatHistoryText + "\n\nCurrent Question: " + originalQuestion;

        String rewritten = aiClient.execute(new LLMRequest(systemPrompt, userPrompt, null, modelName));
        if (rewritten != null && !rewritten.isBlank()) {
            return rewritten.trim();
        }
        return originalQuestion;
    }

    /**
     * Builds a text representation of the recent chat history, limited by
     * the {@code symphony.agentic.chat-history-count} configuration.
     */
    private String buildChatHistoryText(List<Message> chatHistory) {
        if (chatHistory == null || chatHistory.isEmpty()) {
            return "";
        }
        int start = Math.max(0, chatHistory.size() - chatHistoryCount);
        List<Message> recentHistory = chatHistory.subList(start, chatHistory.size());
        StringBuilder sb = new StringBuilder();
        for (Message msg : recentHistory) {
            sb.append(msg.getMessageType()).append(": ").append(msg.getText()).append("\n");
        }
        return sb.toString();
    }

    // ==================== ERROR CORRECTION WITH LLM ====================

    /**
     * Uses the LLM to correct a failed SQL query based on the error message,
     * schema description, and past correction learnings.
     */
    private String correctFailedQuery(String userQuery, String failedSql, String errorMessage,
                           String schemaDescription, String knowledgePrompt, String learnings,
                           String contextVariables, String userDirections, String modelName) {
        String systemPrompt = "You are an expert SQL debugger. A SQL query failed with an error. "
                + "Analyze the error and generate a corrected query.\n\n"
                + "Database Schema:\n" + schemaDescription + "\n\n"
            + (knowledgePrompt != null && !knowledgePrompt.isBlank()
                ? "Additional Instructions:\n" + knowledgePrompt + "\n\n" : "")
                + "Rules:\n"
                + "- Output ONLY the corrected SELECT statement, nothing else\n"
                + "- Do not include ```sql markers or code fences\n"
                + "- Do not add a semicolon at the end\n"
                + SQL_LITERAL_RULE
                + "- Analyze the error carefully — common issues include:\n"
                + "  - Wrong column names (check schema for exact names)\n"
                + "  - Missing schema prefix on table/view names\n"
                + "  - Incorrect JOIN conditions (use foreign key relationships)\n"
                + "  - Data type mismatches in comparisons\n"
                + "  - Missing UPPER() for case-insensitive string comparisons\n"
                + "  - Ambiguous column references (add table alias)\n"
                + "- Use the foreign key relationships in the schema for correct JOINs\n"
                + "- NEVER generate INSERT, UPDATE, DELETE, DROP, ALTER, CREATE, TRUNCATE, or EXEC statements";

        if (learnings != null && !learnings.isBlank()) {
            systemPrompt += "\n\nPast Correction Learnings (apply these lessons):\n" + learnings;
        }

        String userPrompt = "Original Question: " + userQuery
                + "\n\nFailed SQL:\n" + failedSql
                + "\n\nError Message: " + errorMessage
            + (contextVariables.isBlank() ? "" : "\n\nAvailable context values:\n" + contextVariables)
                + userDirections
                + "\n\nGenerate the CORRECTED SQL query that fixes this error.";

        String result = aiClient.execute(new LLMRequest(systemPrompt, userPrompt, null, modelName));
        return cleanSqlResponse(result);
    }

    // ==================== CORRECTION LEARNINGS ====================

    private ArrayNode executeGeneratedQuery(Connection connection, String sql, int maxRows, String database,
                                            String requestId) throws SQLException {
        long start = System.nanoTime();
        if (logger.isInfoEnabled()) {
            logger.info("Database query started: requestId={} database={} maxRows={} sql={}",
                    singleLine(requestId), singleLine(database), maxRows, singleLine(sql));
        }
        ArrayNode result;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setMaxRows(maxRows);
            try (ResultSet rows = statement.executeQuery()) {
                result = resultSetToJson(rows);
            }
        } catch (SQLException e) {
            if (logger.isInfoEnabled()) {
                logger.info("Database query failed: requestId={} database={} elapsedMs={} sqlState={} vendorCode={} error={}",
                        singleLine(requestId), singleLine(database), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start),
                        e.getSQLState(), e.getErrorCode(), singleLine(e.getMessage()));
            }
            throw e;
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        if (logger.isInfoEnabled()) {
            logger.info("Database query succeeded: requestId={} database={} elapsedMs={} rowsReturned={}",
                    singleLine(requestId), singleLine(database), elapsedMs, result.size());
            if (logResultPreview) {
                logger.info("Database query result preview: requestId={} rows={}", singleLine(requestId), resultPreview(result));
            }
        }
        if (failureLearningProvider != null) {
            try {
                failureLearningProvider.recordSlowQuery(database, requestId, elapsedMs);
            } catch (RuntimeException ex) {
                logger.warn("Shared slow SQL observation could not be recorded");
            }
        }
        return result;
    }

    private static String resultPreview(ArrayNode rows) {
        final int maxCharacters = 2_000;
        final int maxPreviewRows = 3;
        StringBuilder preview = new StringBuilder("[");
        int count = 0;
        while (count < rows.size() && count < maxPreviewRows) {
            String row = singleLine(rows.get(count).toString());
            if (preview.length() + row.length() + 2 > maxCharacters) {
                break;
            }
            if (count > 0) {
                preview.append(',');
            }
            preview.append(row);
            count++;
        }
        preview.append(']');
        if (count < rows.size()) {
            preview.append(" (preview limited)");
        }
        return preview.toString();
    }

    private static String singleLine(String value) {
        return value == null ? null : value.replace("\r", "\\r").replace("\n", "\\n");
    }

    private void recordSharedFailure(String database, SQLException error) {
        if (failureLearningProvider != null) {
            try {
                failureLearningProvider.recordFailure(database, error.getErrorCode(), error.getSQLState());
            } catch (RuntimeException e) {
                logger.warn("SQL failure learning write unavailable");
            }
        }
    }

    private Optional<List<FriendlyName>> loadSharedFriendlyNames(String database) {
        if (failureLearningProvider == null) {
            return Optional.empty();
        }
        try {
            return failureLearningProvider.findFriendlyNames(database);
        } catch (RuntimeException ex) {
            logger.warn("Shared SQL friendly names unavailable");
            return Optional.of(List.of());
        }
    }

    private String loadSharedFailureHints(String database) {
        if (failureLearningProvider != null) {
            try {
                return String.join("\n", failureLearningProvider.findHints(database, MAX_LEARNINGS_PER_QUERY));
            } catch (RuntimeException e) {
                logger.warn("SQL failure learning lookup unavailable");
            }
        }
        return "";
    }

    /**
     * Saves a query correction learning to the repository for future reference.
     * Silently skips if no {@link IQueryCorrectionRepository} is configured.
     */
    private void saveCorrectionLearning(String dbName, String question, String failedSql,
                                         String errorMessage, String correctedSql,
                                         List<String> tables) {
        if (failureLearningProvider != null) {
            return;
        }
        if (correctionRepository == null) {
            logger.debug("No IQueryCorrectionRepository configured, skipping correction learning save");
            return;
        }
        try {
            String tablesTouched = tables != null ? String.join(",", tables) : "";
            QueryCorrectionLearning learning = new QueryCorrectionLearning(
                    dbName, question, failedSql, errorMessage, correctedSql, tablesTouched);
            correctionRepository.save(learning);
            logger.info("Saved query correction learning for tables: {}", tablesTouched);
        } catch (Exception e) {
            logger.warn("Failed to save correction learning: {}", e.getMessage());
        }
    }

    /**
     * Loads past correction learnings relevant to the current query context.
     * Returns a formatted string of learnings, or empty string if none found.
     */
    private String loadRelevantLearnings(String dbName, List<String> tables) {
        if (failureLearningProvider != null) {
            return loadSharedFailureHints(dbName);
        }
        if (correctionRepository == null || tables == null || tables.isEmpty()) {
            return "";
        }
        try {
            List<QueryCorrectionLearning> learnings =
                    correctionRepository.findRelevantLearnings(dbName, tables, MAX_LEARNINGS_PER_QUERY);
            if (learnings == null || learnings.isEmpty()) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < learnings.size(); i++) {
                QueryCorrectionLearning l = learnings.get(i);
                sb.append("Learning ").append(i + 1).append(":\n");
                sb.append("  Question: ").append(l.getOriginalQuestion()).append("\n");
                sb.append("  Failed SQL: ").append(l.getFailedSql()).append("\n");
                sb.append("  Error: ").append(l.getErrorMessage()).append("\n");
                sb.append("  Corrected SQL: ").append(l.getCorrectedSql()).append("\n\n");
            }
            return sb.toString();
        } catch (Exception e) {
            logger.warn("Failed to load correction learnings: {}", e.getMessage());
            return "";
        }
    }

    // ==================== VALIDATION ====================

    void reportExecutingQuery(String sql, Consumer<String> progress) {
        validateReadOnly(sql);
        progress.accept(streamQuery ? "Executing database query:\n" + sql : "Executing database query...");
    }

    /**
     * Validates that the generated SQL is a read-only SELECT statement.
     *
     * @throws SecurityException if the SQL contains forbidden DML/DDL operations
     */
    private void validateReadOnly(String sql) {
        if (sql == null || sql.isBlank()) {
            throw new SecurityException("Generated SQL is empty");
        }

        String normalized = sql.trim().toUpperCase(Locale.ROOT);

        if (!normalized.startsWith("SELECT") && !normalized.startsWith("WITH")) {
            throw new SecurityException("Only SELECT queries are allowed. Generated SQL starts with: "
                    + normalized.substring(0, Math.min(20, normalized.length())));
        }

        if (FORBIDDEN_SQL_PATTERN.matcher(sql).find()) {
            throw new SecurityException("Generated SQL contains forbidden operations. Only read-only SELECT is allowed.");
        }
        var tokens = SQL_PARAMETER_TOKEN.matcher(sql);
        while (tokens.find()) {
            if (tokens.group(2) != null) {
                throw new SecurityException("Generated SQL contains unfilled parameters. Use supplied values as SQL literals, not placeholders.");
            }
        }
    }

    /**
     * Converts a JDBC {@link ResultSet} into a Jackson {@link ArrayNode}.
     */
    private ArrayNode resultSetToJson(ResultSet rs) throws SQLException {
        ArrayNode jsonArray = objectMapper.createArrayNode();
        ResultSetMetaData metaData = rs.getMetaData();
        int columnCount = metaData.getColumnCount();

        while (rs.next()) {
            ObjectNode row = objectMapper.createObjectNode();
            for (int i = 1; i <= columnCount; i++) {
                String colName = metaData.getColumnLabel(i);
                Object value = rs.getObject(i);
                if (value != null) {
                    row.put(colName, value.toString());
                } else {
                    row.putNull(colName);
                }
            }
            jsonArray.add(row);
        }

        return jsonArray;
    }

    /**
     * Extracts the user's question from the execution context.
     * Checks the user's query first, then falls back to variables.
     */
    private String extractUserQuery(ExecutionContext ctx) {
        String query = ctx.getUsersQuery();
        if (query != null && !query.isBlank()) {
            return query;
        }
        JsonNode variables = ctx.getVariables();
        if (variables != null) {
            for (String field : new String[]{"question", "query", "userQuery", "prompt"}) {
                if (variables.has(field)) {
                    return variables.get(field).asText();
                }
            }
        }
        return null;
    }

    /**
     * Builds a string representation of available context variables for the LLM prompt.
     */
    private String buildContextVariables(ExecutionContext ctx) {
        JsonNode variables = ctx.getVariables();
        if (variables == null || variables.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        Iterator<Map.Entry<String, JsonNode>> fields = variables.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            sb.append(entry.getKey()).append(" = ").append(entry.getValue().asText()).append("\n");
        }

        Map<String, JsonNode> resolved = ctx.getResolvedValues();
        if (resolved != null && !resolved.isEmpty()) {
            for (Map.Entry<String, JsonNode> entry : resolved.entrySet()) {
                if (!"input".equals(entry.getKey())) {
                    sb.append(entry.getKey()).append(" = ").append(entry.getValue().asText()).append("\n");
                }
            }
        }
        return sb.toString();
    }

    private List<String> parseStringArray(JsonNode node) {
        List<String> list = new ArrayList<>();
        if (node != null && node.isArray()) {
            for (JsonNode item : node) {
                list.add(item.asText());
            }
        }
        return list;
    }

    private boolean containsIgnoreCase(List<String> list, String value) {
        for (String item : list) {
            if (item.equalsIgnoreCase(value)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public Flux<String> getResponseStream(ExecutionContext ctx) {
        return Flux.<String>create(sink -> {
            var sequence = new AtomicLong();
            Consumer<String> progress = message -> {
                if (!sink.isCancelled()) {
                    sink.next(streamStatus(ctx, "database", message, sequence.incrementAndGet()));
                }
            };
            ChatResponse response = getResponse(ctx, progress);
            if (sink.isCancelled()) {
                return;
            }
            ArrayNode data = response.getData();
            String message = response.getMessage();
            if ("SEMANTIC_UNAVAILABLE".equals(response.getStatusCode()) || "ERROR".equals(response.getStatusCode())) {
                String stage = "SEMANTIC_UNAVAILABLE".equals(response.getStatusCode()) ? "semantic_search" : "database";
                sink.next(streamError(ctx, stage, message, sequence.incrementAndGet()));
                sink.complete();
                return;
            } else if (message != null && !message.isBlank()) {
                progress.accept("Generating output...");
            } else if (data != null && !data.isEmpty()) {
                progress.accept("Generating output...");
                message = jsonArrayToMarkdownTable(data);
            } else {
                message = "No results found.";
            }
            sink.next(streamContent(ctx, "response", message, sequence.incrementAndGet()));
            sink.complete();
        }).subscribeOn(Schedulers.boundedElastic(), false);
    }

    /**
     * Converts a Jackson {@link ArrayNode} of row objects into a Markdown table.
     */
    static String jsonArrayToMarkdownTable(ArrayNode rows) {
        if (rows == null || rows.isEmpty()) {
            return "No results found.";
        }

        // Collect all column names preserving insertion order
        LinkedHashSet<String> columnSet = new LinkedHashSet<>();
        for (JsonNode row : rows) {
            row.fieldNames().forEachRemaining(columnSet::add);
        }
        List<String> columns = new ArrayList<>(columnSet);

        StringBuilder sb = new StringBuilder();

        // Header row
        sb.append("|");
        for (String col : columns) {
            sb.append(" ").append(markdownCell(col)).append(" |");
        }
        sb.append("\n");

        // Separator row
        sb.append("|");
        for (int i = 0; i < columns.size(); i++) {
            sb.append(" --- |");
        }
        sb.append("\n");

        // Data rows
        for (JsonNode row : rows) {
            sb.append("|");
            for (String col : columns) {
                JsonNode value = row.get(col);
                String text = (value == null || value.isNull()) ? ""
                    : value.isContainerNode() ? value.toString() : value.asText();
                sb.append(" ").append(markdownCell(text)).append(" |");
            }
            sb.append("\n");
        }

        return sb.toString();
    }

    private static String markdownCell(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\\", "\\\\").replace("|", "\\|").replace("`", "\\`")
                .replace("*", "\\*").replace("_", "\\_").replace("[", "\\[").replace("]", "\\]")
                .replace("\r\n", " ").replace('\r', ' ').replace('\n', ' ');
    }
}

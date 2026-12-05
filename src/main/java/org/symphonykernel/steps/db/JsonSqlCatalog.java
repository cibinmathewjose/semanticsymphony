package org.symphonykernel.steps.db;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.symphonykernel.core.ISqlFailureLearningProvider.FriendlyName;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.TableFunction;
import net.sf.jsqlparser.statement.select.WithItem;
import net.sf.jsqlparser.util.TablesNamesFinder;

/** A request-scoped catalog that deliberately has no JDBC dependency. */
public final class JsonSqlCatalog {
    private static final Logger LOGGER = LoggerFactory.getLogger(JsonSqlCatalog.class);
        public static final String DB_METADATA_KEY = "dbMetadataKey";
        private static final String CATALOG = DB_METADATA_KEY;
        private static final String EXAMPLES = "cannedQueriesKey";
        private static final String MAPPINGS = "nlsMappingsKey";
        private static final Map<String, String> RETIRED_KEYS = Map.of(
            "dbMetadataPromptKey", CATALOG,
            "predefinedQueriesPromptKey", EXAMPLES,
            "nlMappingsPromptKey", MAPPINGS);
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Z_][A-Z0-9_$#]*");
    private static final Pattern QUALIFIED = Pattern.compile("[A-Z_][A-Z0-9_$#]*\\.[A-Z_][A-Z0-9_$#]*");
    private static final Pattern RELATION = Pattern.compile("([A-Z_][A-Z0-9_$#]*\\.[A-Z_][A-Z0-9_$#]*)\\.");
    private static final Pattern ALIAS_SEPARATOR = Pattern.compile("[^\\p{L}\\p{M}\\p{N}]+");
    private static final Set<String> DEFAULT_STOP = Set.of("THE", "AND", "FOR", "FROM", "SHOW", "FIND", "LIST", "WITH");
    private static final int CATALOG_BUDGET = 38_000;
    private static final int HINT_BUDGET = 7_000;

    private final ObjectMapper mapper;
    private final Map<String, Entry> entries;
    private final JsonNode examples;
    private final JsonNode mappings;
    private final String dialect;
    private final boolean explicitObjects;

    private record Entry(String schema, String name, boolean view, boolean untyped, JsonNode definition) {
        String qualified() { return schema + "." + name; }
    }

    private record Example(String intent, String sql, Set<String> objects, int score) { }

    private record Ranked(String name, int score) { }

    public static final class ConfigurationException extends IllegalArgumentException {
        public ConfigurationException(String message) { super(message); }
    }

    private JsonSqlCatalog(ObjectMapper mapper, Map<String, Entry> entries, JsonNode examples,
                           JsonNode mappings, String dialect, boolean explicitObjects) {
        this.mapper = mapper;
        this.entries = entries;
        this.examples = examples;
        this.mappings = mappings;
        this.dialect = dialect;
        this.explicitObjects = explicitObjects;
    }

    /** Returns null only when no static catalog is configured. */
    public static JsonSqlCatalog load(ObjectMapper mapper, JsonNode config, List<String> schemas,
                                      List<String> tables, List<String> views, Function<String, String> lookup) {
        RETIRED_KEYS.forEach((oldKey, newKey) -> {
            if (config.has(oldKey)) {
                throw new ConfigurationException("Replace " + oldKey + " with " + newKey + " in the database knowledge configuration.");
            }
        });
        if (!config.has(CATALOG)) {
            if (config.has(EXAMPLES) || config.has(MAPPINGS)) {
                throw new ConfigurationException("Example and mapping keys require " + CATALOG + ".");
            }
            return null;
        }
        for (String field : List.of("schemas", "tables", "views")) {
            if (config.has(field) && (!config.get(field).isArray()
                    || strings(config.get(field)).size() != config.get(field).size())) {
                throw new ConfigurationException(field + " must be an array of nonblank names in JSON catalog mode.");
            }
        }
        JsonNode catalog = readDocument(mapper, config, CATALOG, lookup, true, false).path("schemas");
        if (!catalog.isObject() || catalog.isEmpty()) {
            throw new ConfigurationException(CATALOG + " must contain a nonempty schemas object.");
        }
        Map<String, Entry> allowed = new LinkedHashMap<>();
        Set<String> requestedSchemas = new LinkedHashSet<>();
        schemas.forEach(schema -> requestedSchemas.add(normalize(schema.strip())));
        Set<String> foundSchemas = new LinkedHashSet<>();
        catalog.fields().forEachRemaining(field -> {
            String schema = catalogIdentifier(field.getKey());
            if (requestedSchemas.isEmpty() || requestedSchemas.contains(schema)) {
                foundSchemas.add(schema);
                JsonNode definition = field.getValue();
                if (!definition.isObject()) {
                    throw new ConfigurationException(CATALOG + " contains an invalid schema definition.");
                }
                addEntries(allowed, schema, definition.get("tables"), false, !definition.has("views"));
                addEntries(allowed, schema, definition.get("views"), true, false);
            }
        });
        if (!foundSchemas.containsAll(requestedSchemas)) {
            throw new ConfigurationException("A configured schema is not present in the JSON catalog.");
        }
        boolean explicit = !tables.isEmpty() || !views.isEmpty();
        Map<String, Entry> scoped = new LinkedHashMap<>();
        if (explicit) {
            tables.forEach(name -> addFilter(allowed, scoped, name, false));
            views.forEach(name -> addFilter(allowed, scoped, name, true));
        } else {
            scoped.putAll(allowed);
        }
        if (scoped.isEmpty()) {
            throw new ConfigurationException("The configured JSON catalog scope contains no tables or views.");
        }
        String dialect = config.path("sqlDialect").asText("").strip();
        return new JsonSqlCatalog(mapper, scoped,
                readDocument(mapper, config, EXAMPLES, lookup, false, true),
                readDocument(mapper, config, MAPPINGS, lookup, false, false), dialect, explicit);
    }

    private static JsonNode readDocument(ObjectMapper mapper, JsonNode config, String field,
                                         Function<String, String> lookup, boolean required, boolean array) {
        if (!config.has(field)) {
            return mapper.missingNode();
        }
        JsonNode key = config.get(field);
        String content = key.isTextual() && !key.asText().isBlank() ? lookup.apply(key.asText().strip()) : null;
        String reason = "must reference a nonempty named prompt";
        if (content != null && !content.isBlank()) {
            try {
                JsonNode doc = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(content);
                if (array ? doc.isArray() : doc.isObject()) {
                    return doc;
                }
                reason = array ? "must contain a JSON array" : "must contain a JSON object";
            } catch (JsonProcessingException e) {
                reason = "contains invalid JSON";
            }
        }
        if (required) {
            throw new ConfigurationException(field + " " + reason + ".");
        }
        LOGGER.warn("Ignoring optional {}: {}", field, reason);
        return mapper.missingNode();
    }

    private static void addEntries(Map<String, Entry> entries, String schema, JsonNode bucket,
                                   boolean view, boolean untyped) {
        if (bucket == null) {
            return;
        }
        if (!bucket.isObject()) {
            throw new ConfigurationException(CATALOG + " tables and views must be JSON objects.");
        }
        bucket.fields().forEachRemaining(field -> {
            String name = catalogIdentifier(field.getKey());
            JsonNode object = field.getValue();
            JsonNode columns = object.path("columns");
            if (!columns.isObject() || columns.isEmpty()
                    || !values(columns).allMatch(group -> group.isArray() && strings(group).size() == group.size())
                    || !values(columns).anyMatch(group -> !group.isEmpty())) {
                throw new ConfigurationException(CATALOG + " contains an invalid columns definition for " + schema + "." + name + ".");
            }
            String type = object.path("type").asText("");
            Entry entry = new Entry(schema, name, view || type.equalsIgnoreCase("VIEW"), untyped && type.isBlank(), object);
            if (entries.putIfAbsent(entry.qualified(), entry) != null) {
                throw new ConfigurationException(CATALOG + " contains duplicate table or view names.");
            }
        });
    }

    private static void addFilter(Map<String, Entry> allowed, Map<String, Entry> scoped, String name, boolean view) {
        String requested = normalize(name.strip());
        List<Entry> matches = allowed.values().stream()
                .filter(entry -> entry.untyped() || entry.view() == view)
                .filter(entry -> requested.equals(entry.qualified()) || requested.equals(entry.name())).toList();
        if (matches.size() != 1) {
            throw new ConfigurationException("A configured table or view is missing or ambiguous in the JSON catalog.");
        }
        Entry entry = matches.get(0);
        scoped.put(entry.qualified(), new Entry(entry.schema(), entry.name(), view, false, entry.definition()));
    }

    /** Explicit semantic opt-ins. The existing column type buckets remain unchanged. */
    public List<VectorColumn> vectorColumns() {
        List<VectorColumn> result = new ArrayList<>();
        Set<String> keys = new LinkedHashSet<>();
        for (Entry entry : entries.values()) {
            JsonNode options = entry.definition().path("columnOptions");
            if (!options.isObject() && !options.isMissingNode()) {
                throw new ConfigurationException("columnOptions must be an object.");
            }
            options.fields().forEachRemaining(field -> {
                JsonNode option = field.getValue();
                if (!option.isObject() || (option.has("vectorize") && !option.get("vectorize").isBoolean())) {
                    throw new ConfigurationException("Invalid column vector options.");
                }
                if (!option.path("vectorize").asBoolean()) {
                    return;
                }
                if (!entry.view() || !option.path("sharedReadOnlyAudience").isBoolean()
                        || !option.path("sharedReadOnlyAudience").asBoolean()) {
                    throw new ConfigurationException("Vector indexing requires an approved shared read-only view.");
                }
                String key = option.path("snapshotKey").asText("");
                String revision = option.path("scopeRevision").asText("");
                if (!key.matches("[A-Za-z0-9._-]{1,100}") || !revision.matches("[A-Za-z0-9._-]{1,100}") || !keys.add(key)) {
                    throw new ConfigurationException("Vector columns require unique snapshotKey and valid scopeRevision.");
                }
                String column = declaredColumn(entry, field.getKey());
                String rowKey = declaredColumn(entry, option.path("rowKey").asText(""));
                JsonNode filters = option.path("filterColumns");
                if (!filters.isMissingNode() && (!filters.isArray() || strings(filters).size() != filters.size())) {
                    throw new ConfigurationException("filterColumns must be an array of declared columns.");
                }
                List<String> filterColumns = strings(filters).stream().map(name -> declaredColumn(entry, name)).distinct().toList();
                result.add(new VectorColumn(key, revision, entry.qualified(), rowKey, column, filterColumns));
            });
        }
        return List.copyOf(result);
    }

    private static String declaredColumn(Entry entry, String name) {
        String column = catalogIdentifier(name);
        if (values(entry.definition().path("columns")).flatMap(group -> strings(group).stream())
                .noneMatch(value -> column.equals(normalize(value.split(":", 2)[0].strip())))) {
            throw new ConfigurationException("Vector options refer to an undeclared column.");
        }
        return column;
    }

    public record VectorColumn(String snapshotKey, String scopeRevision, String view, String rowKey,
                               String column, List<String> filterColumns) { }

    /** Builds bounded context; retries can broaden the selection, but never its source or scope. */
    public String promptContext(String question, boolean retry) {
        return promptContext(question, retry, Optional.empty());
    }

    /** An authoritative alias list replaces legacy JSON column mappings, even when empty. */
    public String promptContext(String question, boolean retry, Optional<List<FriendlyName>> friendlyNames) {
        Set<String> stop = new LinkedHashSet<>(DEFAULT_STOP);
        strings(field(mappings, "stopWords", "stop_words")).forEach(word -> stop.add(normalize(word)));
        Set<String> terms = tokens(question);
        terms.removeAll(stop);
        JsonNode synonyms = field(mappings, "domainSynonyms", "domain_synonyms");
        ObjectNode matchedSynonyms = mapper.createObjectNode();
        synonyms.fields().forEachRemaining(rule -> {
            List<String> aliases = strings(rule.getValue());
            if (phrase(question, rule.getKey()) || aliases.stream().anyMatch(alias -> phrase(question, alias))) {
                terms.addAll(tokens(rule.getKey()));
                aliases.forEach(alias -> terms.addAll(tokens(alias)));
                matchedSynonyms.set(rule.getKey(), rule.getValue());
            }
        });
        terms.removeAll(stop);
        List<JsonNode> labels = new ArrayList<>();
        Set<String> preferred = new LinkedHashSet<>();
        JsonNode columnMappings = friendlyNames.<JsonNode>map(mapper::valueToTree)
            .orElseGet(() -> field(mappings, "defaultColumnMappings", "default_column_mappings"));
        String aliasQuestion = " " + aliasWords(question) + " ";
        for (JsonNode mapping : columnMappings) {
            if (friendlyNames.isPresent() && labels.size() >= 12) {
                break;
            }
            String object = normalize(mapping.path("table").asText());
            String column = mapping.path("column").asText();
            String friendly = mapping.path("friendly").asText();
            String alias = aliasWords(friendly);
            boolean matches = friendlyNames.isPresent()
                    ? !alias.isEmpty() && aliasQuestion.contains(" " + alias + " ")
                    : phrase(question, friendly);
            Entry entry = entries.get(object);
            if (entry != null && matches
                    && values(entry.definition().path("columns")).flatMap(group -> strings(group).stream())
                    .anyMatch(name -> name.split(":", 2)[0].equalsIgnoreCase(column))) {
                preferred.add(object);
                labels.add(mapping);
            }
        }
        List<Example> relevant = relevantExamples(tokens(question), stop);
        Set<String> fallback = new LinkedHashSet<>();
        strings(field(mappings, "coreFallbackTables", "core_fallback_tables"))
                .forEach(name -> fallback.add(normalize(name)));
        List<String> ranked = entries.values().stream().map(entry -> new Ranked(entry.qualified(), score(entry, terms, fallback)))
            .sorted(Comparator.comparingInt(Ranked::score).reversed()).map(Ranked::name).toList();

        Set<String> candidates = new LinkedHashSet<>();
        if (explicitObjects && entries.size() <= 12) {
            candidates.addAll(entries.keySet());
        } else {
            candidates.addAll(preferred);
            relevant.forEach(example -> candidates.addAll(example.objects()));
            candidates.addAll(ranked.subList(0, Math.min(ranked.size(), retry ? 16 : 8)));
            List.copyOf(candidates).forEach(name -> candidates.addAll(related(entries.get(name))));
        }

        ObjectNode supplied = mapper.createObjectNode();
        int remaining = CATALOG_BUDGET;
        for (String name : candidates) {
            Entry entry = entries.get(name);
            ObjectNode definition = mapper.createObjectNode();
            definition.put("kind", entry.view() ? "view" : entry.untyped() ? "table or view" : "table");
            for (String field : List.of("columns", "description", "indexed", "composite_indexes", "primary_key")) {
                if (entry.definition().has(field)) {
                    definition.set(field, entry.definition().get(field));
                }
            }
            var relationships = definition.putArray("relationships");
            strings(entry.definition().path("relationships")).stream()
                    .filter(rule -> candidates.containsAll(relationshipObjects(rule))).forEach(relationships::add);
            int cost = name.length() + definition.toString().length() + 8;
            if (cost <= remaining) {
                supplied.set(name, definition);
                remaining -= cost;
            }
        }
        if (supplied.isEmpty()) {
            throw new ConfigurationException("The configured JSON catalog has no definitions within the SQL context limit.");
        }
        // Trim relationships after budgeting; a join target may have been skipped.
        Set<String> included = new LinkedHashSet<>();
        supplied.fieldNames().forEachRemaining(included::add);
        supplied.elements().forEachRemaining(definition -> {
            List<String> rules = strings(definition.path("relationships"));
            var relationships = ((ObjectNode) definition).putArray("relationships");
            rules.stream().filter(rule -> included.containsAll(relationshipObjects(rule))).forEach(relationships::add);
        });

        StringBuilder context = new StringBuilder("Use only the tables, views, and columns in this JSON catalog. "
                + "Use schema-qualified physical object names. Do not query database dictionaries or invent objects.\n");
        if (!dialect.isBlank()) {
            context.append("SQL dialect: ").append(dialect).append('\n');
        }
        context.append(supplied);
        int hintLimit = context.length() + HINT_BUDGET;
        if (!matchedSynonyms.isEmpty()) {
            appendHint(context, "\nRelevant business synonyms: " + matchedSynonyms, hintLimit);
        }
        labels.stream().filter(mapping -> included.contains(normalize(mapping.path("table").asText())))
                .forEach(mapping -> appendHint(context, "\nRelevant business column mapping: " + mapping, hintLimit));
        relevant.stream().filter(example -> included.containsAll(example.objects())).forEach(example ->
                appendHint(context, "\nIllustrative SQL (adapt to the question; do not copy bind parameters):\n"
                        + example.intent() + "\n" + example.sql(), hintLimit));
        return context.toString();
    }

    private List<Example> relevantExamples(Set<String> question, Set<String> stop) {
        List<Example> result = new ArrayList<>();
        for (JsonNode node : examples) {
            String intent = node.path("intent").asText("");
            String sql = field(node, "sql_query", "sqlQuery").asText("");
            Set<String> matches = tokens(intent);
            matches.retainAll(question);
            matches.removeAll(stop);
            if (sql.isBlank() || sql.length() > HINT_BUDGET || matches.isEmpty()) {
                continue;
            }
            try {
                Set<String> objects = sqlObjects(sql);
                if (entries.keySet().containsAll(objects)) {
                    result.add(new Example(intent, sql, objects, matches.size()));
                }
            } catch (SecurityException ignored) {
                // Unsupported or out-of-scope examples are never passed to the model.
            }
        }
        return result.stream().sorted(Comparator.comparingInt(Example::score).reversed()).limit(3).toList();
    }

    /** Validates every execution attempt, independently of what the model saw in the prompt. */
    public void validateSql(String sql) {
        if (!entries.keySet().containsAll(sqlObjects(sql))) {
            throw new SecurityException("SQL references a table or view outside the configured JSON catalog.");
        }
    }

    private static Set<String> sqlObjects(String sql) {
        try {
            var statements = CCJSqlParserUtil.parseStatements(sql);
            if (statements.size() != 1 || !(statements.get(0) instanceof Select)) {
                throw new SecurityException("Only one SELECT statement may use the JSON catalog.");
            }
            Set<String> objects = new LinkedHashSet<>();
            TablesNamesFinder<Void> finder = new TablesNamesFinder<>() {
                @Override
                public <S> Void visit(Table table, S context) {
                    String name = table.getFullyQualifiedName();
                    if (name.contains("@")) {
                        throw new SecurityException("SQL database links are not supported in JSON catalog mode.");
                    }
                    if (table.getSchemaName() != null) {
                        objects.add(qualifiedTable(name));
                    }
                    return super.visit(table, context);
                }

                @Override
                public <S> Void visit(PlainSelect select, S context) {
                    if (select.getForMode() != null || select.getIntoTables() != null || select.getIntoTempTable() != null) {
                        throw new SecurityException("SQL must not lock or write rows in JSON catalog mode.");
                    }
                    return super.visit(select, context);
                }

                @Override
                public <S> Void visit(WithItem<?> item, S context) {
                    if (!(item.getParenthesedStatement() instanceof ParenthesedSelect)) {
                        throw new SecurityException("SQL common table expressions must be read-only.");
                    }
                    return super.visit(item, context);
                }

                @Override
                public <S> Void visit(TableFunction function, S context) {
                    throw new SecurityException("SQL table functions are not supported in JSON catalog mode.");
                }
            };
            for (String table : finder.getTables(statements.get(0))) {
                objects.add(qualifiedTable(table));
            }
            if (objects.isEmpty()) {
                throw new SecurityException("SQL must reference a table or view from the configured JSON catalog.");
            }
            return objects;
        } catch (JSQLParserException | UnsupportedOperationException e) {
            throw new SecurityException("SQL could not be validated against the configured JSON catalog.");
        }
    }

    private static String qualifiedTable(String table) {
        String[] parts = table.split("\\.", -1);
        if (parts.length != 2) {
            throw new SecurityException("Use schema-qualified names for all physical SQL tables and views.");
        }
        String qualified = sqlIdentifier(parts[0]) + "." + sqlIdentifier(parts[1]);
        if (!QUALIFIED.matcher(qualified).matches()) {
            throw new SecurityException("Unsupported SQL table or view name.");
        }
        return qualified;
    }

    private static String sqlIdentifier(String value) {
        return value.startsWith("\"") && value.endsWith("\"") && value.length() > 2
                ? value.substring(1, value.length() - 1) : normalize(value);
    }

    private Set<String> related(Entry entry) {
        Set<String> names = new LinkedHashSet<>();
        strings(entry.definition().path("relationships")).forEach(rule -> names.addAll(relationshipObjects(rule)));
        names.retainAll(entries.keySet());
        return names;
    }

    private static Set<String> relationshipObjects(String rule) {
        Set<String> names = new LinkedHashSet<>();
        RELATION.matcher(normalize(rule)).results().forEach(match -> names.add(match.group(1)));
        return names;
    }

    private static int score(Entry entry, Set<String> terms, Set<String> fallback) {
        Set<String> name = tokens(entry.name());
        Set<String> columns = tokens(entry.definition().path("columns").toString());
        Set<String> description = tokens(entry.definition().path("description").asText());
        int score = fallback.contains(entry.qualified()) ? 1 : 0;
        for (String term : terms) {
            score += (name.contains(term) ? 5 : 0) + (columns.contains(term) ? 2 : 0)
                    + (description.contains(term) ? 1 : 0);
        }
        return score;
    }

    private static boolean phrase(String text, String value) {
        String normalizedValue = normalize(value).replaceAll("[^A-Z0-9]+", " ").strip();
        return !normalizedValue.isBlank() && (" " + normalize(text).replaceAll("[^A-Z0-9]+", " ") + " ")
                .contains(" " + normalizedValue + " ");
    }

    private static String aliasWords(String text) {
        return ALIAS_SEPARATOR.matcher(text.toLowerCase(Locale.ROOT)).replaceAll(" ").strip();
    }

    private static Set<String> tokens(String text) {
        Set<String> result = new LinkedHashSet<>();
        Arrays.stream(normalize(text).split("[^A-Z0-9]+")).filter(word -> word.length() >= 2).forEach(result::add);
        return result;
    }

    private static String normalize(String text) { return text.toUpperCase(Locale.ROOT); }

    private static String catalogIdentifier(String text) {
        String value = normalize(text);
        if (!IDENTIFIER.matcher(value).matches()) {
            throw new ConfigurationException(CATALOG + " contains an unsupported schema or object identifier.");
        }
        return value;
    }

    private static JsonNode field(JsonNode object, String camel, String snake) {
        return object.has(camel) ? object.path(camel) : object.path(snake);
    }

    private static List<String> strings(JsonNode node) {
        List<String> result = new ArrayList<>();
        if (node.isArray()) {
            node.forEach(value -> {
                if (value.isTextual() && !value.asText().isBlank()) {
                    result.add(value.asText());
                }
            });
        }
        return result;
    }

    private static Stream<JsonNode> values(JsonNode node) {
        return StreamSupport.stream(node.spliterator(), false);
    }

    private static void appendHint(StringBuilder context, String hint, int limit) {
        if (context.length() + hint.length() <= limit) {
            context.append(hint);
        }
    }
}
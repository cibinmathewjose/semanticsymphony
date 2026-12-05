package org.symphonykernel.steps;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.cache.annotation.Cacheable;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.util.UriUtils;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.http.client.reactive.JdkClientHttpConnector;
import org.symphonykernel.ChatResponse;
import org.symphonykernel.ExecutionContext;
import org.symphonykernel.Knowledge;
import org.symphonykernel.RestRequestTemplate;
import org.symphonykernel.config.Constants;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import reactor.core.publisher.Mono;

/**
 * RESTStep is a step implementation for executing REST API calls.
 * It provides methods to create request headers, process API responses, and invoke APIs.
 */
@Service("RESTStep")
public class RESTStep extends BaseStep {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\$([a-zA-Z0-9_\\-]+)\\}\\}");
    private static final Duration PUBLIC_TIMEOUT = Duration.ofSeconds(5);

    private final RestTemplate restTemplate;
    private final WebClient publicClient;

    /** Constructs a RESTStep with a default RestTemplate. */
    public RESTStep() {
        this(WebClient.builder()
            .clientConnector(new JdkClientHttpConnector(HttpClient.newBuilder().connectTimeout(PUBLIC_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER).build()))
            .codecs(config -> config.defaultCodecs().maxInMemorySize(64 * 1024)).build());
    }

    RESTStep(WebClient publicClient) {
        this.publicClient = publicClient;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(30000);
        factory.setReadTimeout(60000);
        this.restTemplate = new RestTemplate(factory);
    }

    @Override
    public ChatResponse getResponse(ExecutionContext ctx) {
        ArrayNode jsonArray = objectMapper.createArrayNode();

        Knowledge kb = ctx.getKnowledge();
        try {
            if (kb != null && kb.getUrl() != null && !kb.getUrl().isEmpty()) {
              
                    logger.info("Executing REST step: {}", kb.getName());
                    ctx.setTmplate(getTemplate(ctx));
                    JsonNode root;
                    if (ctx.getTmplate().publicReadOnly) {
                        root = invokePublicReadOnly(ctx);
                    } else {
                        ctx
                            .setBody(createRequestBody(ctx))
                            .setHeaders(createRequestHeader(ctx))
                            .setMethod(ctx.getTmplate().getMethod())
                            .setUrl(createUrl(ctx));
                        root = invokeAPI(ctx);
                    }
                    JsonNode res = processResponse(ctx, root);
                    jsonArray.add(res);
                    saveStepData(ctx, jsonArray);              
            }

        } catch (RuntimeException | JsonProcessingException e) {
            ObjectNode err = objectMapper.createObjectNode();
            if (kb != null && ctx.getTmplate() != null && ctx.getTmplate().publicReadOnly) {
                logger.warn("Public REST step '{}' failed ({})", kb.getName(), e.getClass().getSimpleName());
                err.put("errors", "Public REST request failed.");
            } else {
                logger.error("Error executing REST step: {}", kb != null ? kb.getName() : "unknown", e);
                err.put("errors", e.getMessage());
            }
            jsonArray.add(err);
        }
        ChatResponse a = new ChatResponse();
        a.setData(jsonArray);
        return a;
    }

    /**
     * Checks whether a trusted REST definition opts into the restricted agent tool mode.
     * @param knowledge the REST knowledge definition
     * @param mapper JSON mapper for template settings
     * @return whether the definition permits agent use
     */
    public static boolean isPublicReadOnly(Knowledge knowledge, ObjectMapper mapper) {
        try {
            if (knowledge.getData() == null) {
                return false;
            }
            RestRequestTemplate template = mapper.readValue(knowledge.getData(), RestRequestTemplate.class);
            if (template == null || !template.publicReadOnly) {
                return false;
            }
            publicBaseUrl(knowledge, template);
            return true;
        } catch (IllegalArgumentException | JsonProcessingException ex) {
            return false;
        }
    }

    private static URI publicBaseUrl(Knowledge knowledge, RestRequestTemplate template) {
        if (!HttpMethod.GET.equals(template.getMethod()) || template.isIncludeRequestBody()
                || knowledge.getUrl() == null) {
            throw new IllegalArgumentException("Public REST tools require a fixed HTTPS GET URL and no request body");
        }
        URI base = URI.create(knowledge.getUrl());
        String query = template.getUrlParams();
        if (!"https".equalsIgnoreCase(base.getScheme()) || base.getHost() == null
                || base.getRawUserInfo() != null || base.getRawFragment() != null
                || (query != null && (!query.startsWith("?") || query.contains("#") || base.getRawQuery() != null))) {
            throw new IllegalArgumentException("Public REST tools require a fixed HTTPS URL and query-only UrlParams");
        }
        return base;
    }

    private JsonNode invokePublicReadOnly(ExecutionContext ctx) throws JsonProcessingException {
        RestRequestTemplate template = ctx.getTmplate();
        URI base = publicBaseUrl(ctx.getKnowledge(), template);
        String query = template.getUrlParams();
        URI uri = query == null ? base : URI.create(base + replacePlaceholders(query, ctx.getVariables(), true));
        HttpHeaders headers = new HttpHeaders();
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        addTemplateHeaders(ctx, headers, false);
        return publicClient.get().uri(uri).headers(target -> target.addAll(headers))
                .exchangeToMono(response -> response.statusCode().value() == 200 ? response.bodyToMono(JsonNode.class)
                        : Mono.error(new IllegalStateException("Public REST provider returned an unsuccessful status")))
                .switchIfEmpty(Mono.error(new IllegalStateException("Public REST provider returned no data")))
                .block(PUBLIC_TIMEOUT);
    }

    private String createUrl(ExecutionContext ctx) {
        if (ctx.getTmplate() == null || ctx.getTmplate().getUrlParams() == null) {
            return ctx.getKnowledge().getUrl();
        } else {
            String urlParamsTemplate = ctx.getTmplate().getUrlParams();
            String output = replacePlaceholders(urlParamsTemplate, ctx.getVariables());
            return ctx.getKnowledge().getUrl() + output;
        }
    }

    private String replacePlaceholders(String inputString, JsonNode jsonNode) {
        return replacePlaceholders(inputString, jsonNode, false);
    }

    private String replacePlaceholders(String inputString, JsonNode jsonNode, boolean encodeQueryValue) {
        if (inputString == null || inputString.isEmpty()) {
            return inputString;
        }

        Matcher matcher = PLACEHOLDER.matcher(inputString);
        StringBuffer output = new StringBuffer();

        while (matcher.find()) {
            String key = matcher.group(1);
            if (encodeQueryValue) {
                JsonNode value = jsonNode == null ? null : jsonNode.get(key);
                if (value == null || !(value.isTextual() || value.isNumber() || value.isBoolean())) {
                    throw new IllegalArgumentException("Expected scalar query argument: " + key);
                }
                matcher.appendReplacement(output, Matcher.quoteReplacement(UriUtils.encode(value.asText(), StandardCharsets.UTF_8)));
            } else if (jsonNode != null && jsonNode.has(key)) {
                String replacement = jsonNode.get(key).asText();
                matcher.appendReplacement(output, Matcher.quoteReplacement(replacement));
            } else {
                logger.warn("Key not found in JSON: {}", key);
                matcher.appendReplacement(output, Matcher.quoteReplacement(matcher.group(0)));
            }
        }
        matcher.appendTail(output);
        return output.toString();
    }

    /**
     * Invokes the API based on the execution context.
     *
     * @param ctx the execution context containing the API details
     * @return the JSON node representing the API response
     */
    @Cacheable(value = Constants.CACHE_NAME, key = "T(org.apache.commons.codec.digest.DigestUtils).sha256Hex(#ctx.toString())")
    protected JsonNode invokeAPI(ExecutionContext ctx) {

        String url = ctx.getUrl();
        if (url == null || url.isEmpty()) {
            throw new IllegalArgumentException("URL cannot be null or empty");
        }
        String body = ctx.getBody() != null ? ctx.getBody().toString() : null;
        HttpHeaders headers = ctx.getHeaders();
        HttpMethod method = ctx.getMethod();
        JsonNode root = call(url, body, headers, method);
        return root;
    }
    
    
	private JsonNode call(String url, String body, HttpHeaders headers, HttpMethod method) {
		final HttpEntity<String> requestEntity = new HttpEntity<>(body,headers );
        ResponseEntity<JsonNode> response;
        if (method == HttpMethod.POST) {
            response = restTemplate.postForEntity(url, requestEntity, JsonNode.class);
        } else if (method == HttpMethod.GET) {
            response = restTemplate.exchange(url, HttpMethod.GET, requestEntity, JsonNode.class);
        } else if (method == HttpMethod.PUT) {
            response = restTemplate.exchange(url, HttpMethod.PUT, requestEntity, JsonNode.class);
        } else if (method == HttpMethod.DELETE) {
            response = restTemplate.exchange(url, HttpMethod.DELETE, requestEntity, JsonNode.class);
        } else {
            throw new UnsupportedOperationException("HTTP method not supported: " + method);
        }

        JsonNode root = response.getBody();
        
        logger.info("url: {} method: {} responseStatus: {}", url, method, response.getStatusCode());
		return root;
	}

    /**
     * Processes the response from the API based on the result selectors in the template.
     *
     * @param ctx  the execution context containing the template and variables
     * @param root the root JSON node of the API response
     * @return the processed JSON node based on the result selectors
     */
    protected JsonNode processResponse(ExecutionContext ctx, JsonNode root) {
        JsonNode node = root;
        if (ctx.getTmplate().getResultSelectors() != null) {
            String selector= ctx.getTmplate().getResultSelectors();
                node = root.path(selector);
                if (node.isMissingNode()) {
                    throw new IllegalArgumentException("Invalid selector: " + selector);
                }
        }
        List<String> fields = ctx.getTmplate().resultFields;
        if (fields == null || fields.isEmpty()) {
            return node;
        }
        if (node.isArray()) {
            ArrayNode rows = objectMapper.createArrayNode();
            node.forEach(item -> rows.add(project(item, fields)));
            return rows;
        }
        return project(node, fields);
    }

    private ObjectNode project(JsonNode node, List<String> fields) {
        if (!node.isObject()) {
            throw new IllegalArgumentException("ResultFields requires response objects");
        }
        ObjectNode result = objectMapper.createObjectNode();
        for (String field : fields) {
            if (node.hasNonNull(field)) {
                result.set(field, node.get(field));
            }
        }
        return result;
    }

    /**
     * Creates the request headers for the API call.
     *
     * @param ctx the execution context containing the template and variables
     * @return the HTTP headers for the API call
     */
    protected HttpHeaders createRequestHeader(ExecutionContext ctx) throws JsonProcessingException {
        HttpHeaders headers = ctx.getHttpHeaderProvider() != null ? ctx.getHttpHeaderProvider().getHeader() : null;
        if (headers == null) {
            headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
        }
        addTemplateHeaders(ctx, headers, true);
        return headers;
    }

    private void addTemplateHeaders(ExecutionContext ctx, HttpHeaders headers, boolean expand) throws JsonProcessingException {
        JsonNode template = ctx.getTmplate().getHeaderTemplate();
        if (template != null) {
            JsonNode values = expand ? objectMapper.readTree(replacePlaceholders(template.toString(), ctx.getVariables())) : template;
            values.fields().forEachRemaining(entry -> headers.set(entry.getKey(), entry.getValue().asText()));
        }
    }

    /**
     * Creates the request body for the API call based on the template and variables.
     *
     * @param ctx the execution context containing the template and variables
     * @return the JSON node representing the request body
     */
    protected JsonNode createRequestBody(ExecutionContext ctx) throws JsonProcessingException {

        if (ctx.getTmplate().isIncludeRequestBody()) {
            if (ctx.getTmplate().getBodyTemplate() != null) {
                String resolved = replacePlaceholders(ctx.getTmplate().getBodyTemplate().toString(), ctx.getVariables());
                return objectMapper.readTree(resolved);
            } else {
                return ctx.getVariables();
            }
        } else {
            return objectMapper.createObjectNode();
        }
    }

    /**
     * Retrieves the REST request template for the given execution context.
     *
     * @param ctx the execution context containing knowledge and variables
     * @return the REST request template
     * @throws JsonProcessingException if there is an error processing the JSON data
     */
    protected RestRequestTemplate getTemplate(ExecutionContext ctx) throws JsonProcessingException {
        String data = ctx.getKnowledge().getData();
        RestRequestTemplate tmp = RestRequestTemplate.getDefault();

        if (data != null && !data.isEmpty()) {
            JsonNode templateNode = objectMapper.readTree(data);
            tmp = objectMapper.convertValue(templateNode, RestRequestTemplate.class);
        }

        return tmp;
    }
}

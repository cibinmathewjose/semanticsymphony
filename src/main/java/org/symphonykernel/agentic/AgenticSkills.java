package org.symphonykernel.agentic;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.JdkClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.symphonykernel.QueryType;
import org.symphonykernel.core.IknowledgeBase;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Startup-only cache of explicitly approved Markdown references for registered agents. */
@Component
public class AgenticSkills {
    private static final Logger LOG = LoggerFactory.getLogger(AgenticSkills.class);
    private static final int MAX_PER_AGENT = 4;
    private static final int MAX_URLS = 24;
    private static final int MAX_BYTES = 16_384;
    private static final int MAX_GUIDANCE_LENGTH = 72_000;
    private static final Duration FETCH_TIMEOUT = Duration.ofSeconds(5);
    private static final MediaType MARKDOWN = MediaType.parseMediaType("text/markdown");

    private final IknowledgeBase knowledge;
    private final ObjectMapper mapper;
    private final WebClient http;
    private final Set<URI> approved;
    private volatile Map<URI, String> ready = Map.of();

    @Autowired
    public AgenticSkills(IknowledgeBase knowledge, ObjectMapper mapper,
            @Value("${symphony.agentic.skills.allowed-urls:}") String allowedUrls) {
        this(knowledge, mapper, allowedUrls, WebClient.builder()
                .clientConnector(new JdkClientHttpConnector(HttpClient.newBuilder().connectTimeout(FETCH_TIMEOUT)
                        .followRedirects(HttpClient.Redirect.NEVER).build()))
                .codecs(codec -> codec.defaultCodecs().maxInMemorySize(MAX_BYTES)).build());
    }

    AgenticSkills(IknowledgeBase knowledge, ObjectMapper mapper, String allowedUrls, WebClient http) {
        this.knowledge = knowledge;
        this.mapper = mapper;
        this.http = http;
        this.approved = Set.copyOf(Arrays.stream(allowedUrls.split(",")).map(String::strip)
                .filter(s -> !s.isEmpty()).map(AgenticSkills::skillUri).toList());
        if (approved.size() > MAX_URLS) throw new IllegalArgumentException("Too many approved agent skill URLs.");
    }

    @EventListener(ApplicationReadyEvent.class)
    void preload() {
        if (approved.isEmpty()) {
            LOG.debug("Agent skill preload disabled: no approved URLs are configured");
            return;
        }
        Map<String, List<URI>> agents = new LinkedHashMap<>();
        try {
            var descriptions = knowledge.getActiveKnowledgeDescriptions();
            if (descriptions == null) return;
            for (String name : descriptions.keySet()) {
                var entry = knowledge.GetByName(name);
                if (entry == null || !entry.isActive() || entry.getType() != QueryType.AGENTIC || entry.getData() == null
                        || entry.getData().isBlank()) continue;
                try {
                    var urls = configuredUrls(mapper.readTree(entry.getData()).path("skills"));
                    if (!urls.isEmpty()) agents.put(name, urls);
                } catch (Exception ex) {
                    LOG.warn("Agent skill documents NOT_READY: agent={} (invalid Knowledge data or skills)", name);
                }
            }
        } catch (RuntimeException ex) {
            LOG.warn("Agent skill preload could not finish Knowledge discovery ({})", ex.getClass().getSimpleName());
        }
        var urls = new LinkedHashSet<URI>();
        agents.values().forEach(urls::addAll);
        Map<URI, String> loaded = Flux.fromIterable(urls).filter(approved::contains)
                .flatMap(url -> fetch(url).map(markdown -> Map.entry(url, markdown))
                        .onErrorResume(ex -> {
                                LOG.warn("Agent skill document NOT_READY: url={} ({})", url,
                                    ex instanceof InvalidDocument ? ex.getMessage() : ex.getClass().getSimpleName());
                            return Mono.empty();
                        }), 4)
                .collectMap(Map.Entry::getKey, Map.Entry::getValue).block();
        ready = Map.copyOf(loaded);
        agents.forEach((name, configured) -> {
            long count = configured.stream().filter(ready::containsKey).count();
            if (count != configured.size()) {
                LOG.warn("Agent skill documents NOT_READY: agent={} loaded={}/{} (check approved URLs and download logs)",
                        name, count, configured.size());
                return;
            }
            try {
                guidance(configured);
                LOG.info("Agent skill documents READY: agent={} loaded={}/{}", name, count, configured.size());
            } catch (IllegalArgumentException ex) {
                LOG.warn("Agent skill documents NOT_READY: agent={} ({})", name, ex.getMessage());
            }
        });
    }

    String guidance(List<URI> urls) {
        var snapshot = ready;
        var documents = mapper.createArrayNode();
        for (URI url : urls) {
            String markdown = snapshot.get(url);
            if (markdown == null) throw new IllegalArgumentException("Configured agent skill documents are not ready.");
            documents.addObject().put("url", url.toASCIIString()).put("markdown", markdown);
        }
        // Protect the AI client's inline split/chunk directives.
        String guidance = documents.toString().replace("<!", "< !");
        if (guidance.length() > MAX_GUIDANCE_LENGTH) {
            throw new IllegalArgumentException("Configured agent skill guidance is too large.");
        }
        return guidance;
    }

    private Mono<String> fetch(URI url) {
        return http.get().uri(url).accept(MARKDOWN, MediaType.TEXT_PLAIN).exchangeToMono(response -> {
            if (response.statusCode().value() != 200) {
                return Mono.error(new InvalidDocument("HTTP " + response.statusCode().value()));
            }
            var type = response.headers().contentType();
            if (type.isEmpty() || !(MARKDOWN.isCompatibleWith(type.get()) || MediaType.TEXT_PLAIN.isCompatibleWith(type.get()))) {
                return Mono.error(new InvalidDocument("Expected a Markdown or plain-text response"));
            }
            return response.bodyToMono(byte[].class).map(bytes -> {
                if (bytes.length > MAX_BYTES) throw new InvalidDocument("Document exceeds size limit");
                String text = new String(bytes, StandardCharsets.UTF_8).strip();
                String start = text.toLowerCase(Locale.ROOT);
                if (text.isBlank() || start.startsWith("<!doctype html") || start.startsWith("<html")) {
                    throw new InvalidDocument("Empty or HTML document");
                }
                return text;
            }).switchIfEmpty(Mono.error(new InvalidDocument("Empty document")));
        }).timeout(FETCH_TIMEOUT);
    }

    static List<URI> configuredUrls(JsonNode skills) {
        if (skills.isMissingNode()) return List.of();
        if (!skills.isArray() || skills.size() > MAX_PER_AGENT) {
            throw new IllegalArgumentException("Agent skills must be an array of at most four Markdown URLs.");
        }
        List<URI> urls = new ArrayList<>();
        for (JsonNode value : skills) {
            if (!value.isTextual()) throw new IllegalArgumentException("Agent skills must contain Markdown URLs.");
            URI url = skillUri(value.textValue());
            if (!urls.contains(url)) urls.add(url);
        }
        return List.copyOf(urls);
    }

    private static URI skillUri(String value) {
        String text = value.strip();
        String error = "Agent skill URLs must be HTTPS Markdown URLs without credentials, ports, queries or fragments.";
        try {
            URI uri = URI.create(text.contains("://") ? text : "https://" + text);
            String host = uri.getHost();
            String path = uri.getRawPath();
            if (text.length() <= 512 && "https".equalsIgnoreCase(uri.getScheme()) && host != null
                    && host.matches("[A-Za-z0-9.-]+\\.[A-Za-z][A-Za-z0-9-]*") && uri.getPort() == -1
                    && uri.getRawUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null
                    && path != null && path.matches("(/[A-Za-z0-9_-][A-Za-z0-9_.-]*)+\\.md")) {
                return URI.create("https://" + host.toLowerCase(Locale.ROOT) + path);
            }
        } catch (IllegalArgumentException ex) {
            // Do not echo invalid URLs; they may contain credentials.
        }
        throw new IllegalArgumentException(error);
    }

    private static final class InvalidDocument extends RuntimeException {
        private InvalidDocument(String message) { super(message); }
    }
}
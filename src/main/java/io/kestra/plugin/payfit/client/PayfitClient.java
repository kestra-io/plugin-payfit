package io.kestra.plugin.payfit.client;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;

import io.kestra.core.http.HttpRequest;
import io.kestra.core.http.HttpResponse;
import io.kestra.core.http.client.HttpClient;
import io.kestra.core.http.client.HttpClientException;
import io.kestra.core.http.client.HttpClientResponseException;
import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.retrys.AbstractRetry;
import io.kestra.core.models.tasks.retrys.Exponential;
import io.kestra.core.runners.RunContext;
import io.kestra.core.serializers.JacksonMapper;
import io.kestra.plugin.payfit.model.Company;

/**
 * HTTP client for the PayFit Partner API ({@code https://partner-api.payfit.com}) and the OAuth host.
 */
public final class PayfitClient implements AutoCloseable {
    public static final String DEFAULT_BASE_URL = "https://partner-api.payfit.com";
    public static final String DEFAULT_OAUTH_URL = "https://oauth.payfit.com";

    /**
     * Default retry policy handed to the HTTP client when the user leaves {@code options.retry} unset. It keeps the
     * values the former {@link io.kestra.core.utils.RetryUtils} loop used.
     */
    private static final Exponential RETRY_POLICY = Exponential.builder()
        .interval(Duration.ofMillis(200))
        .maxInterval(Duration.ofSeconds(2))
        .delayFactor(2.0)
        .maxAttempts(5)
        .maxDuration(Duration.ofSeconds(30))
        .build();

    /**
     * Status codes retried for read-safe and idempotent methods (GET, PUT, PATCH, DELETE): 408, 425, 429 and any 5xx
     * except 501 (Not Implemented), which never succeeds on a retry.
     */
    private static final List<Integer> READ_RETRIABLE_CODES = Stream.concat(
        Stream.of(408, 425, 429),
        IntStream.rangeClosed(500, 599).filter(code -> code != 501).boxed()
    ).toList();

    /** A non-idempotent POST is only retried when PayFit rejected it before handling, i.e. a 429. */
    private static final List<Integer> POST_RETRIABLE_CODES = List.of(429);

    private static final Map<String, List<Integer>> RETRY_ON_STATUS_BY_METHOD = Map.of(
        "GET", READ_RETRIABLE_CODES,
        "PUT", READ_RETRIABLE_CODES,
        "PATCH", READ_RETRIABLE_CODES,
        "DELETE", READ_RETRIABLE_CODES,
        "POST", POST_RETRIABLE_CODES
    );

    /** Methods whose transport failures (connection resets, socket errors) are retried. POST is excluded. */
    private static final List<String> RETRIABLE_TRANSPORT_METHODS = List.of("GET", "PUT", "PATCH", "DELETE");

    private final RunContext runContext;
    private final String apiKey;
    private final String configuredCompanyId;
    private final String baseUrl;
    private final String oauthUrl;
    private final HttpConfiguration options;
    private final com.fasterxml.jackson.databind.ObjectMapper mapper = JacksonMapper.ofJson();
    private String resolvedCompanyId;
    private Map<String, Object> introspection;

    public PayfitClient(
        RunContext runContext,
        String apiKey,
        String companyId,
        String baseUrl,
        String oauthUrl,
        HttpConfiguration options
    ) {
        this(runContext, apiKey, companyId, baseUrl, oauthUrl, options, true);
    }

    /**
     * @param requireApiKey when false, the client can call the OAuth token endpoint without a bearer token
     */
    public PayfitClient(
        RunContext runContext,
        String apiKey,
        String companyId,
        String baseUrl,
        String oauthUrl,
        HttpConfiguration options,
        boolean requireApiKey
    ) {
        if (requireApiKey && (apiKey == null || apiKey.isBlank())) {
            throw new IllegalArgumentException("apiKey is required");
        }
        this.runContext = runContext;
        this.apiKey = apiKey;
        this.configuredCompanyId = blankToNull(companyId);
        this.baseUrl = stripTrailingSlash(baseUrl == null || baseUrl.isBlank() ? DEFAULT_BASE_URL : baseUrl);
        this.oauthUrl = stripTrailingSlash(oauthUrl == null || oauthUrl.isBlank() ? DEFAULT_OAUTH_URL : oauthUrl);
        this.options = effectiveOptions(options);
    }

    public String companyId() {
        if (configuredCompanyId != null) {
            return configuredCompanyId;
        }
        if (resolvedCompanyId != null) {
            return resolvedCompanyId;
        }
        Object id = introspect().get("company_id");
        if (id == null || id.toString().isBlank()) {
            throw new PayfitException("PayFit token introspection did not return company_id");
        }
        resolvedCompanyId = id.toString();
        return resolvedCompanyId;
    }

    public Map<String, Object> introspect() {
        if (introspection != null) {
            return introspection;
        }
        Map<String, Object> body = asMap(send("POST", URI.create(oauthUrl + "/introspect"), Map.of("token", apiKey), Map.of(), true, false));
        Object active = body.get("active");
        if (Boolean.FALSE.equals(active) || "false".equalsIgnoreCase(Objects.toString(active, ""))) {
            throw new PayfitException(401, "PayFit token is not active. Check the API key or access token.", null);
        }
        introspection = body;
        return body;
    }

    public Map<String, Object> accessToken(Map<String, Object> form) {
        return asMap(send("POST", URI.create(oauthUrl + "/token"), form, Map.of(), false, true));
    }

    public Map<String, Object> get(String path, Map<String, String> query) {
        return asMap(send("GET", partnerUri(path, query), null, Map.of()));
    }

    public Map<String, Object> post(String path, Object body) {
        return asMap(send("POST", partnerUri(path, Map.of()), body, Map.of()));
    }

    public Map<String, Object> delete(String path, Object body) {
        return asMap(send("DELETE", partnerUri(path, Map.of()), body, Map.of()));
    }

    public byte[] getBytes(String path, Map<String, String> query, Map<String, String> headers) {
        return sendBytes("GET", partnerUri(path, query), headers);
    }

    public Company company() {
        return read(companyPath(""), Map.of(), Company.class);
    }

    public void requireCountry(String country) {
        Company company = company();
        if (company.getCountry() == null || !country.equals(company.getCountry())) {
            throw new PayfitException(
                "PayFit endpoint is available for " + country + " companies only. This company is " + company.getCountry() + ". PayFit country codes are FR, ES, and GB"
            );
        }
    }

    public <T> T read(String path, Map<String, String> query, Class<T> type) {
        return mapper.convertValue(send("GET", partnerUri(path, query), null, Map.of()), type);
    }

    public <T> T readValue(JsonNode node, Class<T> type) {
        return mapper.convertValue(node, type);
    }

    public <T> List<T> readList(String path, Map<String, String> query, Class<T> type) {
        JsonNode node = send("GET", partnerUri(path, query), null, Map.of());
        if (node == null || node.isNull()) {
            return List.of();
        }
        if (!node.isArray()) {
            throw new PayfitException("Expected a JSON array from PayFit");
        }
        List<T> items = new ArrayList<>();
        node.forEach(item -> items.add(mapper.convertValue(item, type)));
        return List.copyOf(items);
    }

    public <T> Page<T> list(String path, String collection, Map<String, String> query, boolean fetchAll, Integer pageSize, int maxPages, Class<T> type) {
        PayfitValidators.pageSize(pageSize);
        PayfitValidators.maxPages(maxPages);
        Map<String, String> params = new LinkedHashMap<>();
        if (query != null) {
            query.forEach((key, value) -> {
                if (value != null && !value.isBlank()) {
                    params.put(key, value);
                }
            });
        }
        if (pageSize != null) {
            params.put("maxResults", Integer.toString(pageSize));
        } else if (fetchAll) {
            params.put("maxResults", Integer.toString(PayfitValidators.MAX_PAGE_SIZE));
        }

        List<T> items = new ArrayList<>();
        Set<String> seenTokens = new LinkedHashSet<>();
        String token = params.get("nextPageToken");
        String next = null;
        int pages = 0;
        while (true) {
            if (token != null) {
                if (!seenTokens.add(token)) {
                    throw new PayfitException("PayFit returned a repeated pagination token; aborting to avoid a loop");
                }
                params.put("nextPageToken", token);
            }
            JsonNode body = send("GET", partnerUri(path, params), null, Map.of());
            pages++;
            items.addAll(collection(body, collection, type));
            next = nextToken(body);
            if (!fetchAll || next == null) {
                break;
            }
            if (pages >= maxPages) {
                runContext.logger().warn("Stopped PayFit pagination after {} pages because maxPages was reached", pages);
                break;
            }
            token = next;
        }
        boolean truncated = fetchAll && pages >= maxPages && next != null;
        return new Page(List.copyOf(items), !fetchAll || truncated ? next : null, pages);
    }

    public String companyPath(String suffix) {
        String path = "/companies/" + encode(companyId());
        if (suffix == null || suffix.isBlank()) {
            return path;
        }
        return path + (suffix.startsWith("/") ? suffix : "/" + suffix);
    }

    @Override
    public void close() throws IOException {
        // A client is opened per request so connection pools are not retained on the task.
    }

    private JsonNode send(String method, URI uri, Object body, Map<String, String> headers) {
        return send(method, uri, body, headers, true, false);
    }

    private JsonNode send(String method, URI uri, Object body, Map<String, String> headers, boolean bearer, boolean formEncoded) {
        try {
            String raw = execute(method, uri, body, headers, bearer, formEncoded);
            if (raw == null || raw.isBlank()) {
                return mapper.createObjectNode();
            }
            return mapper.readTree(raw);
        } catch (PayfitException e) {
            throw e;
        } catch (RuntimeException e) {
            HttpClientResponseException response = find(e, HttpClientResponseException.class);
            if (response != null) {
                throw toException(response);
            }
            throw e;
        } catch (Throwable e) {
            HttpClientResponseException response = find(e, HttpClientResponseException.class);
            if (response != null) {
                throw toException(response);
            }
            throw new PayfitException("PayFit request failed for " + method + " " + uri.getPath(), e);
        }
    }

    private byte[] sendBytes(String method, URI uri, Map<String, String> headers) {
        try {
            return executeBytes(method, uri, headers);
        } catch (PayfitException e) {
            throw e;
        } catch (RuntimeException e) {
            HttpClientResponseException response = find(e, HttpClientResponseException.class);
            if (response != null) {
                throw toException(response);
            }
            throw e;
        } catch (Throwable e) {
            HttpClientResponseException response = find(e, HttpClientResponseException.class);
            if (response != null) {
                throw toException(response);
            }
            throw new PayfitException("PayFit request failed for " + method + " " + uri.getPath(), e);
        }
    }

    private String execute(String method, URI uri, Object body, Map<String, String> headers, boolean bearer, boolean formEncoded) throws Exception {
        HttpRequest request = request(method, uri, body, headers, bearer, formEncoded);
        try (HttpClient client = new HttpClient(runContext, options)) {
            HttpResponse<String> response = client.request(request, String.class);
            return response.getBody();
        } catch (HttpClientResponseException e) {
            throw e;
        } catch (Exception e) {
            if (e instanceof HttpClientException || e instanceof IOException || e instanceof RuntimeException) {
                if (e instanceof HttpClientException httpClientException) {
                    throw httpClientException;
                }
                if (e instanceof IOException ioException) {
                    throw ioException;
                }
                throw (RuntimeException) e;
            }
            throw new IOException(e);
        }
    }

    private byte[] executeBytes(String method, URI uri, Map<String, String> headers) throws Exception {
        HttpRequest request = request(method, uri, null, headers, true, false);
        try (HttpClient client = new HttpClient(runContext, options)) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            client.request(request, response -> {
                if (response.getBody() != null) {
                    try {
                        response.getBody().transferTo(output);
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                }
            });
            return output.toByteArray();
        } catch (HttpClientResponseException e) {
            throw e;
        } catch (Exception e) {
            if (e instanceof HttpClientException httpClientException) {
                throw httpClientException;
            }
            if (e instanceof IOException ioException) {
                throw ioException;
            }
            if (e instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new IOException(e);
        }
    }

    private HttpRequest request(String method, URI uri, Object body, Map<String, String> headers, boolean bearer, boolean formEncoded) {
        HttpRequest.HttpRequestBuilder builder = HttpRequest.builder()
            .method(method)
            .uri(uri);
        if (bearer) {
            builder.addHeader("Authorization", "Bearer " + apiKey);
        }
        String accept = headers != null && headers.get("Accept") != null ? headers.get("Accept") : "application/json";
        builder.addHeader("Accept", accept);
        if (headers != null) {
            headers.forEach((key, value) -> {
                if (value != null && !"Authorization".equalsIgnoreCase(key) && !"Accept".equalsIgnoreCase(key)) {
                    builder.addHeader(key, value);
                }
            });
        }
        if (body != null) {
            if (formEncoded) {
                @SuppressWarnings("unchecked")
                Map<String, Object> form = (Map<String, Object>) body;
                builder.body(HttpRequest.UrlEncodedRequestBody.of(form));
            } else {
                builder.addHeader("Content-Type", "application/json");
                builder.body(HttpRequest.JsonRequestBody.builder().content(body).build());
            }
        }
        return builder.build();
    }

    /**
     * Builds the HTTP configuration the client runs with: the HTTP client owns the retry now, instead of a
     * {@link io.kestra.core.utils.RetryUtils} loop. Anything the user set in {@code options} is kept; each unset retry
     * field is filled with the plugin's former behavior so the default policy is unchanged.
     */
    private static HttpConfiguration effectiveOptions(HttpConfiguration options) {
        var builder = options != null ? options.toBuilder() : HttpConfiguration.builder();
        // Core's builder fills the retry fields with its own defaults, so a field equal to that default counts as unset.
        var defaults = HttpConfiguration.builder().build();

        if (options == null || isUnsetRetry(options.getRetry(), defaults.getRetry())) {
            builder.retry(RETRY_POLICY);
        }

        if (
            options == null || (options.getRetryOnStatusCodesByMethod() == null
                && Objects.equals(options.getRetryOnStatusCodes(), defaults.getRetryOnStatusCodes()))
        ) {
            // Core never retries a status code without a per-method entry; POST is restricted to 429 here.
            builder.retryOnStatusCodesByMethod(Property.ofValue(RETRY_ON_STATUS_BY_METHOD));
        }

        if (options == null || Objects.equals(options.getRetryableTransportFailureMethods(), defaults.getRetryableTransportFailureMethods())) {
            builder.retryableTransportFailureMethods(Property.ofValue(RETRIABLE_TRANSPORT_METHODS));
        }

        // Core retries a status code only when the response is not allowed, so a failed response must throw.
        return builder
            .allowFailed(Property.ofValue(false))
            .allowedResponseCodes(null)
            .build();
    }

    private static boolean isUnsetRetry(AbstractRetry retry, AbstractRetry coreDefault) {
        if (retry == null) {
            return true;
        }
        return retry instanceof Exponential e && coreDefault instanceof Exponential d
            && Objects.equals(e.getInterval(), d.getInterval())
            && Objects.equals(e.getMaxInterval(), d.getMaxInterval())
            && Objects.equals(e.getDelayFactor(), d.getDelayFactor())
            && Objects.equals(e.getMaxAttempts(), d.getMaxAttempts());
    }

    private PayfitException toException(HttpClientResponseException exception) {
        int code = exception.getResponse() == null || exception.getResponse().getStatus() == null
            ? 0
            : exception.getResponse().getStatus().getCode();
        String detail = payfitErrorMessage(bodyOf(exception));
        String action = switch (code) {
            case 401 -> " Check the API key or access token.";
            case 403 -> " Check that the token includes the required PayFit scope.";
            default -> "";
        };
        String message = "PayFit API request failed with status " + code + "." + action;
        if (detail != null) {
            message = message + " PayFit reported: " + detail;
        }
        return new PayfitException(code, message, detail, exception);
    }

    private static String payfitErrorMessage(String raw) {
        if (raw == null || raw.isBlank() || !raw.trim().startsWith("{")) {
            return null;
        }
        try {
            JsonNode node = JacksonMapper.ofJson().readTree(raw);
            for (String field : new String[]{"message", "error_description", "error"}) {
                JsonNode value = node.get(field);
                if (value != null && value.isTextual() && !value.asText().isBlank()) {
                    String text = value.asText().trim();
                    return text.length() <= 300 ? text : text.substring(0, 300);
                }
            }
        } catch (Exception ignored) {
            return null;
        }
        return null;
    }

    private static String bodyOf(HttpClientResponseException exception) {
        if (exception.getResponse() == null) {
            return "";
        }
        Object body = exception.getResponse().getBody();
        if (body == null) {
            return Objects.toString(exception.getMessage(), "");
        }
        if (body instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return body.toString();
    }

    private URI partnerUri(String path, Map<String, String> query) {
        String suffix = path.startsWith("/") ? path : "/" + path;
        StringBuilder builder = new StringBuilder(baseUrl).append(suffix);
        if (query != null && !query.isEmpty()) {
            String rendered = query.entrySet().stream()
                .filter(entry -> entry.getValue() != null && !entry.getValue().isBlank())
                .map(entry -> encode(entry.getKey()) + "=" + encode(entry.getValue()))
                .reduce((left, right) -> left + "&" + right)
                .orElse("");
            if (!rendered.isEmpty()) {
                builder.append('?').append(rendered);
            }
        }
        return URI.create(builder.toString());
    }

    private <T> List<T> collection(JsonNode body, String name, Class<T> type) {
        JsonNode node = locate(body, name);
        if (node == null || node.isNull() || node.isMissingNode()) {
            return List.of();
        }
        if (!node.isArray()) {
            throw new PayfitException("Expected PayFit response field '" + name + "' to be an array");
        }
        List<T> items = new ArrayList<>();
        node.forEach(item -> items.add(mapper.convertValue(item, type)));
        return items;
    }

    private JsonNode locate(JsonNode body, String name) {
        if (body == null) {
            return null;
        }
        if (body.has(name)) {
            return body.get(name);
        }
        if (body.has("data") && body.get("data").isObject() && body.get("data").has(name)) {
            return body.get("data").get(name);
        }
        return null;
    }

    private String nextToken(JsonNode body) {
        if (body == null) {
            return null;
        }
        String direct = text(body.get("nextPageToken"));
        if (direct != null) {
            return direct;
        }
        if (body.has("meta")) {
            String meta = text(body.get("meta").get("nextPageToken"));
            if (meta != null) {
                return meta;
            }
        }
        if (body.has("pagination")) {
            return text(body.get("pagination").get("nextPageToken"));
        }
        return null;
    }

    private Map<String, Object> asMap(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return Map.of();
        }
        if (node.isObject()) {
            return mapper.convertValue(node, new TypeReference<>() {});
        }
        return Map.of("value", mapper.convertValue(node, Object.class));
    }

    private static String text(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        String value = node.asText(null);
        return value == null || value.isBlank() ? null : value;
    }

    public static String pathSegment(String value) {
        PayfitValidators.requiredText(value, "path segment");
        return encode(value);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String stripTrailingSlash(String value) {
        String stripped = value;
        while (stripped.endsWith("/")) {
            stripped = stripped.substring(0, stripped.length() - 1);
        }
        return stripped;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static <T> T find(Throwable throwable, Class<T> type) {
        Throwable current = throwable;
        while (current != null) {
            if (type.isInstance(current)) {
                return type.cast(current);
            }
            if (current.getCause() == current) {
                return null;
            }
            current = current.getCause();
        }
        return null;
    }

    public record Page<T>(List<T> items, String nextPageToken, int pages) {
    }
}

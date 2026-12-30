package io.kestra.plugin.payfit;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.payfit.client.PayfitClient;
import io.kestra.plugin.payfit.client.PayfitConnections;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
public abstract class AbstractPayfitTask extends Task {
    @Schema(
        title = "API key",
        description = "PayFit API key or OAuth access token, sent as a bearer token. Create a customer key in the PayFit app under Integrations > API Access, or use the access token returned by `auth.AccessToken`. Store this value in a Kestra secret."
    )
    @NotNull
    @PluginProperty(secret = true, group = "connection")
    @ToString.Exclude
    private Property<String> apiKey;

    @Schema(
        title = "Company ID",
        description = "PayFit company identifier used in `/companies/{companyId}` paths. When omitted, the task calls `POST https://oauth.payfit.com/introspect` and uses `company_id` from the token."
    )
    @PluginProperty(group = "connection")
    private Property<String> companyId;

    @Schema(
        title = "Partner API base URL",
        description = "Base URL of the PayFit Partner API. Defaults to `https://partner-api.payfit.com`."
    )
    @Builder.Default
    @PluginProperty(group = "connection")
    private Property<String> baseUrl = Property.ofValue(PayfitClient.DEFAULT_BASE_URL);

    @Schema(
        title = "OAuth base URL",
        description = "Base URL used for token introspection and authorization-code exchange. Defaults to `https://oauth.payfit.com`."
    )
    @Builder.Default
    @PluginProperty(group = "connection")
    private Property<String> oauthUrl = Property.ofValue(PayfitClient.DEFAULT_OAUTH_URL);

    @Schema(
        title = "HTTP client options",
        description = """
            Optional HTTP client configuration (timeouts, proxy, retry) applied to PayFit requests. Set `options.retry` \
            to customize the retry policy; when it is unset, an exponential policy is used (200 ms, doubling, capped at \
            2 s, up to 5 attempts within 30 s). User-set `retryOnStatusCodesByMethod`, `retryOnStatusCodes` and \
            `retryableTransportFailureMethods` are kept; unset ones default to retrying `GET`, `PUT`, `PATCH` and \
            `DELETE` on 408, 425, 429 or any 5xx except 501, retrying `POST` on 429 only, and retrying a transport \
            failure for every method except `POST`. Two notes on the retry now being run by Kestra's HTTP client: a \
            read timeout is no longer retried (only connection resets and other socket failures are), and the plugin no \
            longer adds its own wait on a `Retry-After` header (Kestra's HTTP client still honors it once on a 429 or \
            503)."""
    )
    private HttpConfiguration options;

    protected PayfitClient client(RunContext runContext) throws IllegalVariableEvaluationException {
        return PayfitConnections.open(runContext, apiKey, companyId, baseUrl, oauthUrl, options);
    }
}

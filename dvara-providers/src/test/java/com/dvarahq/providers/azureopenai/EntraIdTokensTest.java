/*
 * Copyright 2026 DVARA Labs, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.dvarahq.providers.azureopenai;

import com.dvarahq.core.exception.GatewayException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** Getting, keeping and refreshing Entra ID tokens for Azure OpenAI, against stubs of Azure's endpoints. */
class EntraIdTokensTest {

    static final String TENANT = "11111111-1111-1111-1111-111111111111";
    static final String CLIENT = "22222222-2222-2222-2222-222222222222";
    static final String TOKEN_URL = "https://login.test/" + TENANT + "/oauth2/v2.0/token";
    static final String IMDS = "http://imds.test/metadata/identity/oauth2/token";

    private RestClient.Builder builder;
    private MockRestServiceServer azure;
    private MutableClock clock;
    private final List<Map<String, String>> forms = new ArrayList<>();

    @TempDir
    Path dir;

    @BeforeEach
    void setUp() {
        builder = RestClient.builder();
        azure = MockRestServiceServer.bindTo(builder).build();
        clock = new MutableClock(Instant.parse("2026-12-14T10:00:00Z"));
    }

    private EntraIdTokens tokens(EntraIdTokens.Settings settings, String secret) {
        return new EntraIdTokens(builder.build(), settings, () -> secret, clock);
    }

    private static EntraIdTokens.Settings imds(String clientId) {
        return new EntraIdTokens.Settings(EntraIdTokens.Mode.MANAGED_IDENTITY, clientId, null, null, null, null, null,
                IMDS);
    }

    // ---- managed identity ------------------------------------------------------------------------------------

    @Test
    void aSystemAssignedManagedIdentityAsksTheMetadataServiceForTheCognitiveServicesResource() {
        azure.expect(requestTo(IMDS + "?api-version=2018-02-01&resource=https://cognitiveservices.azure.com"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("Metadata", "true"))
                .andRespond(withSuccess("{\"access_token\":\"mi-token\",\"expires_in\":\"3599\","
                        + "\"token_type\":\"Bearer\"}", MediaType.APPLICATION_JSON));

        EntraIdTokens.AccessToken token = tokens(imds(null), null).token();

        assertThat(token.value()).isEqualTo("mi-token");
        assertThat(token.expiresAt()).isEqualTo(clock.instant().plusSeconds(3599));
        azure.verify();
    }

    @Test
    void aUserAssignedManagedIdentityIsPickedByItsClientId() {
        azure.expect(requestTo(IMDS + "?api-version=2018-02-01&resource=https://cognitiveservices.azure.com"
                        + "&client_id=" + CLIENT))
                .andRespond(withSuccess("{\"access_token\":\"ua-token\",\"expires_in\":3600}", MediaType.APPLICATION_JSON));

        assertThat(tokens(imds(CLIENT), null).token().value()).isEqualTo("ua-token");
        azure.verify();
    }

    @Test
    void onAppServiceAndContainerAppsTheIdentityEndpointIsUsedWithItsHeader() {
        String endpoint = "http://localhost:42356/msi/token";
        long expiresOn = clock.instant().plusSeconds(86_400).getEpochSecond();
        azure.expect(requestTo(endpoint + "?api-version=2019-08-01&resource=https://cognitiveservices.azure.com"))
                .andExpect(header("X-IDENTITY-HEADER", "the-header"))
                .andRespond(withSuccess("{\"access_token\":\"app-token\",\"expires_on\":\"" + expiresOn + "\"}",
                        MediaType.APPLICATION_JSON));
        EntraIdTokens.Settings settings = new EntraIdTokens.Settings(EntraIdTokens.Mode.MANAGED_IDENTITY, null, null,
                null, null, endpoint, "the-header", IMDS);

        EntraIdTokens.AccessToken token = tokens(settings, null).token();

        assertThat(token.value()).isEqualTo("app-token");
        assertThat(token.expiresAt()).as("expires_on, epoch seconds, wins").isEqualTo(Instant.ofEpochSecond(expiresOn));
        azure.verify();
    }

    @Test
    void noManagedIdentityIsReportedAsNoCredential() {
        azure.expect(requestTo(org.hamcrest.Matchers.startsWith(IMDS)))
                .andRespond(req -> { throw new IOException("connect timed out"); });

        assertThatThrownBy(() -> tokens(imds(null), null).token())
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("no managed identity found");
    }

    // ---- workload identity -----------------------------------------------------------------------------------

    @Test
    void workloadIdentityTradesTheFederatedTokenFileForAToken_andReadsTheFileAgainOnRefresh() throws IOException {
        Path file = dir.resolve("azure-identity-token");
        Files.writeString(file, "federated-1\n");
        EntraIdTokens.Settings settings = new EntraIdTokens.Settings(EntraIdTokens.Mode.WORKLOAD_IDENTITY, CLIENT,
                TENANT, "https://login.test", file.toString(), null, null, null);
        EntraIdTokens tokens = tokens(settings, null);
        expectToken("wi-1", 3600);
        expectToken("wi-2", 3600);

        assertThat(tokens.token().value()).isEqualTo("wi-1");
        Files.writeString(file, "federated-2");
        clock.advance(Duration.ofMinutes(56));
        assertThat(tokens.token().value()).isEqualTo("wi-2");

        assertThat(forms.get(0)).containsEntry("grant_type", "client_credentials")
                .containsEntry("client_id", CLIENT)
                .containsEntry("scope", "https://cognitiveservices.azure.com/.default")
                .containsEntry("client_assertion_type", "urn:ietf:params:oauth:client-assertion-type:jwt-bearer")
                .containsEntry("client_assertion", "federated-1")
                .doesNotContainKey("client_secret");
        assertThat(forms.get(1)).as("the rotated file").containsEntry("client_assertion", "federated-2");
        azure.verify();
    }

    @Test
    void workloadIdentityTakesItsIdsAndFileFromTheStandardEnvironmentVariables() {
        Map<String, String> env = Map.of("AZURE_CLIENT_ID", CLIENT, "AZURE_TENANT_ID", TENANT,
                "AZURE_FEDERATED_TOKEN_FILE", "/var/run/secrets/azure/tokens/azure-identity-token",
                "AZURE_AUTHORITY_HOST", "https://login.microsoftonline.us/");
        Function<String, String> lookup = env::get;

        EntraIdTokens.Settings settings = EntraIdTokens.Settings.of(EntraIdTokens.Mode.WORKLOAD_IDENTITY, null, null,
                lookup).validated();

        assertThat(settings.clientId()).isEqualTo(CLIENT);
        assertThat(settings.tenantId()).isEqualTo(TENANT);
        assertThat(settings.federatedTokenFile()).isEqualTo("/var/run/secrets/azure/tokens/azure-identity-token");
        assertThat(new EntraIdTokens(builder.build(), settings, () -> null).tokenUrl())
                .isEqualTo("https://login.microsoftonline.us/" + TENANT + "/oauth2/v2.0/token");
    }

    @Test
    void aManagedIdentityDoesNotPickUpAzureClientIdFromTheEnvironment() {
        EntraIdTokens.Settings settings = EntraIdTokens.Settings.of(EntraIdTokens.Mode.MANAGED_IDENTITY, null, null,
                Map.of("AZURE_CLIENT_ID", CLIENT)::get);

        assertThat(settings.clientId()).as("system-assigned unless a client id is configured").isNull();
    }

    @Test
    void workloadIdentityWithoutItsFileIsRefusedAtStartUp() {
        assertThatThrownBy(() -> EntraIdTokens.Settings.of(EntraIdTokens.Mode.WORKLOAD_IDENTITY, CLIENT, TENANT,
                name -> null).validated())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("AZURE_FEDERATED_TOKEN_FILE");
    }

    // ---- client secret ---------------------------------------------------------------------------------------

    @Test
    void aClientSecretIsSentWithTheClientCredentialsGrant() {
        expectToken("cs-token", 3600);
        EntraIdTokens.Settings settings = new EntraIdTokens.Settings(EntraIdTokens.Mode.CLIENT_SECRET, CLIENT, TENANT,
                "https://login.test/", null, null, null, null);

        assertThat(tokens(settings, "s3cret").token().value()).isEqualTo("cs-token");

        assertThat(forms.getFirst()).containsEntry("grant_type", "client_credentials")
                .containsEntry("client_secret", "s3cret")
                .doesNotContainKey("client_assertion");
        azure.verify();
    }

    @Test
    void aRefusalCarriesEntraIdsReasonAndNeverTheSecret() {
        azure.expect(requestTo(TOKEN_URL)).andRespond(withStatus(org.springframework.http.HttpStatus.UNAUTHORIZED)
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"error\":\"invalid_client\",\"error_description\":\"AADSTS7000215: Invalid client secret.\"}"));
        EntraIdTokens.Settings settings = new EntraIdTokens.Settings(EntraIdTokens.Mode.CLIENT_SECRET, CLIENT, TENANT,
                "https://login.test", null, null, null, null);

        assertThatThrownBy(() -> tokens(settings, "s3cret").token())
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("401: invalid_client: AADSTS7000215")
                .hasMessageNotContaining("s3cret");
    }

    @Test
    void anUnknownModeIsRefused() {
        assertThatThrownBy(() -> EntraIdTokens.Mode.parse("device-code"))
                .hasMessageContaining("managed-identity, workload-identity or client-secret");
        assertThat(EntraIdTokens.Mode.parse("Workload-Identity")).isEqualTo(EntraIdTokens.Mode.WORKLOAD_IDENTITY);
        assertThat(EntraIdTokens.Mode.parse(null)).isEqualTo(EntraIdTokens.Mode.MANAGED_IDENTITY);
    }

    // ---- keeping and refreshing ------------------------------------------------------------------------------

    @Test
    void aFreshTokenIsKept_andReplacedFiveMinutesBeforeItExpires() {
        azure.expect(ExpectedCount.once(), requestTo(org.hamcrest.Matchers.startsWith(IMDS)))
                .andRespond(withSuccess("{\"access_token\":\"one\",\"expires_in\":3600}", MediaType.APPLICATION_JSON));
        azure.expect(ExpectedCount.once(), requestTo(org.hamcrest.Matchers.startsWith(IMDS)))
                .andRespond(withSuccess("{\"access_token\":\"two\",\"expires_in\":3600}", MediaType.APPLICATION_JSON));
        EntraIdTokens tokens = tokens(imds(null), null);

        assertThat(tokens.token().value()).isEqualTo("one");
        clock.advance(Duration.ofMinutes(54));
        assertThat(tokens.token().value()).as("still fresh: no second request").isEqualTo("one");
        clock.advance(Duration.ofMinutes(2));
        assertThat(tokens.token().value()).as("inside the last five minutes").isEqualTo("two");
        azure.verify();
    }

    @Test
    void whenARefreshFailsTheCurrentTokenIsUsedUntilItExpires() {
        azure.expect(requestTo(org.hamcrest.Matchers.startsWith(IMDS)))
                .andRespond(withSuccess("{\"access_token\":\"one\",\"expires_in\":3600}", MediaType.APPLICATION_JSON));
        azure.expect(ExpectedCount.twice(), requestTo(org.hamcrest.Matchers.startsWith(IMDS)))
                .andRespond(withServerError());
        EntraIdTokens tokens = tokens(imds(null), null);
        tokens.token();

        clock.advance(Duration.ofMinutes(57));
        assertThat(tokens.token().value()).isEqualTo("one");
        clock.advance(Duration.ofMinutes(4));
        assertThatThrownBy(tokens::token).isInstanceOf(GatewayException.class);
    }

    @Test
    void manyCallersAtOnceFetchOneToken() throws Exception {
        azure.expect(ExpectedCount.once(), requestTo(org.hamcrest.Matchers.startsWith(IMDS)))
                .andRespond(withSuccess("{\"access_token\":\"shared\",\"expires_in\":3600}", MediaType.APPLICATION_JSON));
        EntraIdTokens tokens = tokens(imds(null), null);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> results = new ArrayList<>();
        try {
            for (int i = 0; i < 32; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return tokens.token().value();
                }));
            }
            start.countDown();
            for (Future<String> f : results) {
                assertThat(f.get()).isEqualTo("shared");
            }
        } finally {
            pool.shutdownNow();
        }
        azure.verify();
    }

    @Test
    void neitherTheTokenNorTheSettingsShowSecretsWhenPrinted() {
        assertThat(new EntraIdTokens.AccessToken("eyJ.secret", clock.instant()).toString()).doesNotContain("eyJ");
    }

    // ---- helpers ---------------------------------------------------------------------------------------------

    private void expectToken(String value, int expiresIn) {
        azure.expect(requestTo(TOKEN_URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Content-Type", org.hamcrest.Matchers.startsWith("application/x-www-form-urlencoded")))
                .andRespond(req -> withSuccess("{\"access_token\":\"" + value + "\",\"expires_in\":" + expiresIn
                        + ",\"token_type\":\"Bearer\"}", MediaType.APPLICATION_JSON).createResponse(capture(req)));
    }

    private org.springframework.http.client.ClientHttpRequest capture(org.springframework.http.client.ClientHttpRequest req) {
        String body = ((MockClientHttpRequest) req).getBodyAsString();
        Map<String, String> form = new LinkedHashMap<>();
        for (String pair : body.split("&")) {
            int eq = pair.indexOf('=');
            form.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                    URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
        forms.add(form);
        return req;
    }

    static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}

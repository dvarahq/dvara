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
package com.dvarahq.gateway.core.aws;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Function;

/**
 * The gateway's own AWS identity, for upstreams set to sign with it ({@link UpstreamSigV4.Source#GATEWAY}).
 *
 * <p>Looked for in the order the AWS SDKs use, stopping at the first that is configured:
 * <ol>
 *   <li>Environment: {@code AWS_ACCESS_KEY_ID}, {@code AWS_SECRET_ACCESS_KEY}, {@code AWS_SESSION_TOKEN}.</li>
 *   <li>Web identity (IRSA on EKS): {@code AWS_WEB_IDENTITY_TOKEN_FILE} and {@code AWS_ROLE_ARN}, exchanged with
 *   STS {@code AssumeRoleWithWebIdentity}, which needs no signature.</li>
 *   <li>Container credentials (ECS, EKS Pod Identity): {@code AWS_CONTAINER_CREDENTIALS_RELATIVE_URI} or
 *   {@code AWS_CONTAINER_CREDENTIALS_FULL_URI}, with {@code AWS_CONTAINER_AUTHORIZATION_TOKEN} or
 *   {@code AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE}.</li>
 *   <li>The EC2 instance profile through IMDSv2, unless {@code AWS_EC2_METADATA_DISABLED} is true.</li>
 * </ol>
 * Profiles in {@code ~/.aws} are not read: a gateway runs in a container. Temporary credentials are kept in memory
 * until five minutes before they expire, and renewed by one caller at a time.
 *
 * <p>Off unless {@code dvara.upstream-sigv4.gateway-credentials.enabled} is true: a disabled instance answers every
 * call with a failure, so a workspace cannot borrow the platform's IAM role unless an operator meant it to.
 *
 * <p>The metadata and STS addresses are the operator's own environment, not a registered upstream, so they are called
 * with a plain client: no redirects, short timeouts, at most 64 KiB read. Secrets are never logged.
 */
public class AwsGatewayCredentials {

    private static final Logger log = LoggerFactory.getLogger(AwsGatewayCredentials.class);

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final int MAX_ANSWER = 64 * 1024;

    /** Renewed this long before it expires. */
    static final Duration REFRESH_BEFORE = Duration.ofMinutes(5);

    /** Why no credentials could be had. Never holds a secret. */
    public static final class Unavailable extends Exception {

        private final String reason;

        Unavailable(String reason, String message) {
            super(message);
            this.reason = reason;
        }

        /** A short stable reason: {@code disabled}, {@code none_configured} or {@code <source>_failed}. */
        public String reason() {
            return reason;
        }
    }

    /** Where the credentials in use came from, for the evidence record. */
    public enum Origin { ENVIRONMENT, WEB_IDENTITY, CONTAINER, INSTANCE_PROFILE }

    /** Credentials and where they came from. */
    public record Found(AwsSigV4Signer.Credentials credentials, Origin origin, Instant expiresAt) {
    }

    private final boolean enabled;
    private final Function<String, String> env;
    private final HttpClient http;
    private final Clock clock;
    private final String imdsBase;
    private final String containerBase;
    private final String stsEndpoint;

    private Found cached;

    /** The gateway's own identity, from the process environment. */
    public AwsGatewayCredentials(boolean enabled) {
        this(enabled, System::getenv, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
                        .followRedirects(HttpClient.Redirect.NEVER).build(), Clock.systemUTC(),
                "http://169.254.169.254", "http://169.254.170.2", null);
    }

    /**
     * For tests: another environment, client and addresses.
     *
     * @param stsEndpoint null is the regional STS endpoint for {@code AWS_REGION}, or the global one
     */
    public AwsGatewayCredentials(boolean enabled, Function<String, String> env, HttpClient http, Clock clock,
                                 String imdsBase, String containerBase, String stsEndpoint) {
        this.enabled = enabled;
        this.env = env;
        this.http = http;
        this.clock = clock;
        this.imdsBase = imdsBase;
        this.containerBase = containerBase;
        this.stsEndpoint = stsEndpoint;
    }

    /** Whether an operator switched the gateway's identity on for upstream signing. */
    public boolean enabled() {
        return enabled;
    }

    /** The credentials to sign with now. */
    public synchronized Found get() throws Unavailable {
        if (!enabled) {
            throw new Unavailable("disabled", "Signing with the gateway's own AWS identity is switched off "
                    + "(dvara.upstream-sigv4.gateway-credentials.enabled)");
        }
        Instant now = clock.instant();
        if (cached != null && (cached.expiresAt() == null || now.isBefore(cached.expiresAt().minus(REFRESH_BEFORE)))) {
            return cached;
        }
        Found fresh = load();
        if (fresh.expiresAt() != null && !now.isBefore(fresh.expiresAt())) {
            throw new Unavailable(fresh.origin().name().toLowerCase() + "_failed",
                    "The gateway's AWS credentials from " + fresh.origin() + " have already expired");
        }
        if (cached == null || cached.origin() != fresh.origin()
                || !cached.credentials().accessKeyId().equals(fresh.credentials().accessKeyId())) {
            log.info("Gateway AWS credentials loaded: source={} access_key_id={} expires_at={}",
                    fresh.origin(), fresh.credentials().accessKeyId(), fresh.expiresAt());
        }
        cached = fresh;
        return fresh;
    }

    private Found load() throws Unavailable {
        AwsSigV4Signer.Credentials fromEnv = AwsSigV4Signer.Credentials.of(env.apply("AWS_ACCESS_KEY_ID"),
                env.apply("AWS_SECRET_ACCESS_KEY"), env.apply("AWS_SESSION_TOKEN"));
        if (fromEnv != null) {
            return new Found(fromEnv, Origin.ENVIRONMENT, null);
        }
        if (set("AWS_WEB_IDENTITY_TOKEN_FILE") && set("AWS_ROLE_ARN")) {
            return webIdentity();
        }
        if (set("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI") || set("AWS_CONTAINER_CREDENTIALS_FULL_URI")) {
            return container();
        }
        if (!"true".equalsIgnoreCase(trim(env.apply("AWS_EC2_METADATA_DISABLED")))) {
            return instanceProfile();
        }
        throw new Unavailable("none_configured", "The gateway has no AWS credentials: no environment keys, web "
                + "identity, container credentials or instance profile");
    }

    private Found webIdentity() throws Unavailable {
        try {
            String token = Files.readString(Path.of(env.apply("AWS_WEB_IDENTITY_TOKEN_FILE").trim())).strip();
            String session = set("AWS_ROLE_SESSION_NAME") ? env.apply("AWS_ROLE_SESSION_NAME").trim()
                    : "dvara-gateway-" + clock.millis();
            String endpoint = stsEndpoint != null ? stsEndpoint
                    : set("AWS_REGION") ? "https://sts." + env.apply("AWS_REGION").trim() + ".amazonaws.com"
                    : "https://sts.amazonaws.com";
            String form = "Action=AssumeRoleWithWebIdentity&Version=2011-06-15"
                    + "&RoleArn=" + URLEncoder.encode(env.apply("AWS_ROLE_ARN").trim(), StandardCharsets.UTF_8)
                    + "&RoleSessionName=" + URLEncoder.encode(session, StandardCharsets.UTF_8)
                    + "&WebIdentityToken=" + URLEncoder.encode(token, StandardCharsets.UTF_8);
            HttpResponse<InputStream> answer = http.send(HttpRequest.newBuilder(URI.create(endpoint + "/"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Accept", "application/xml")
                    .POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofInputStream());
            byte[] body = read(answer);
            if (answer.statusCode() != 200) {
                throw new Unavailable("web_identity_failed", "STS refused AssumeRoleWithWebIdentity with status "
                        + answer.statusCode());
            }
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setExpandEntityReferences(false);
            Document doc = factory.newDocumentBuilder().parse(new ByteArrayInputStream(body));
            AwsSigV4Signer.Credentials credentials = AwsSigV4Signer.Credentials.of(xml(doc, "AccessKeyId"),
                    xml(doc, "SecretAccessKey"), xml(doc, "SessionToken"));
            if (credentials == null) {
                throw new Unavailable("web_identity_failed", "STS answered with no credentials");
            }
            return new Found(credentials, Origin.WEB_IDENTITY, instant(xml(doc, "Expiration")));
        } catch (Unavailable e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Unavailable("web_identity_failed", "Interrupted while asking STS for credentials");
        } catch (Exception e) {
            throw new Unavailable("web_identity_failed", "The web identity credentials could not be obtained: "
                    + e.getClass().getSimpleName());
        }
    }

    private Found container() throws Unavailable {
        try {
            String url = set("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI")
                    ? containerBase + env.apply("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI").trim()
                    : env.apply("AWS_CONTAINER_CREDENTIALS_FULL_URI").trim();
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5)).GET();
            String authorization = set("AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE")
                    ? Files.readString(Path.of(env.apply("AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE").trim())).strip()
                    : trim(env.apply("AWS_CONTAINER_AUTHORIZATION_TOKEN"));
            if (authorization != null && !authorization.isEmpty()) {
                request.header("Authorization", authorization);
            }
            HttpResponse<InputStream> answer = http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            byte[] body = read(answer);
            if (answer.statusCode() != 200) {
                throw new Unavailable("container_failed", "The container credentials endpoint answered status "
                        + answer.statusCode());
            }
            return fromJson(JSON.readTree(body), Origin.CONTAINER, "container_failed");
        } catch (Unavailable e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Unavailable("container_failed", "Interrupted while reading container credentials");
        } catch (Exception e) {
            throw new Unavailable("container_failed", "The container credentials could not be read: "
                    + e.getClass().getSimpleName());
        }
    }

    private Found instanceProfile() throws Unavailable {
        try {
            HttpResponse<InputStream> tokenAnswer = http.send(HttpRequest.newBuilder(
                            URI.create(imdsBase + "/latest/api/token"))
                    .timeout(Duration.ofSeconds(2))
                    .header("X-aws-ec2-metadata-token-ttl-seconds", "21600")
                    .PUT(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofInputStream());
            String token = new String(read(tokenAnswer), StandardCharsets.UTF_8).strip();
            if (tokenAnswer.statusCode() != 200 || token.isEmpty()) {
                throw new Unavailable("instance_profile_failed", "IMDSv2 gave no session token (status "
                        + tokenAnswer.statusCode() + ")");
            }
            String base = imdsBase + "/latest/meta-data/iam/security-credentials/";
            HttpResponse<InputStream> roleAnswer = http.send(HttpRequest.newBuilder(URI.create(base))
                    .timeout(Duration.ofSeconds(2)).header("X-aws-ec2-metadata-token", token).GET().build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            String role = new String(read(roleAnswer), StandardCharsets.UTF_8).strip().split("\\s+")[0];
            if (roleAnswer.statusCode() != 200 || role.isEmpty() || !role.matches("[\\w+=,.@-]{1,128}")) {
                throw new Unavailable("instance_profile_failed", "The instance has no IAM role");
            }
            HttpResponse<InputStream> credsAnswer = http.send(HttpRequest.newBuilder(URI.create(base + role))
                    .timeout(Duration.ofSeconds(2)).header("X-aws-ec2-metadata-token", token).GET().build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            byte[] body = read(credsAnswer);
            if (credsAnswer.statusCode() != 200) {
                throw new Unavailable("instance_profile_failed", "IMDS answered status " + credsAnswer.statusCode());
            }
            return fromJson(JSON.readTree(body), Origin.INSTANCE_PROFILE, "instance_profile_failed");
        } catch (Unavailable e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Unavailable("instance_profile_failed", "Interrupted while reading the instance profile");
        } catch (Exception e) {
            throw new Unavailable("instance_profile_failed", "The instance profile could not be read: "
                    + e.getClass().getSimpleName());
        }
    }

    private static Found fromJson(JsonNode node, Origin origin, String reason) throws Unavailable {
        AwsSigV4Signer.Credentials credentials = AwsSigV4Signer.Credentials.of(node.path("AccessKeyId").asText(null),
                node.path("SecretAccessKey").asText(null), node.path("Token").asText(null));
        if (credentials == null) {
            throw new Unavailable(reason, origin + " answered with no credentials");
        }
        return new Found(credentials, origin, instant(node.path("Expiration").asText(null)));
    }

    private static byte[] read(HttpResponse<InputStream> answer) throws IOException {
        try (InputStream in = answer.body()) {
            byte[] body = in.readNBytes(MAX_ANSWER + 1);
            if (body.length > MAX_ANSWER) {
                throw new IOException("answer larger than " + MAX_ANSWER + " bytes");
            }
            return body;
        }
    }

    private static String xml(Document doc, String tag) {
        NodeList nodes = doc.getElementsByTagNameNS("*", tag);
        if (nodes.getLength() == 0) {
            nodes = doc.getElementsByTagName(tag);
        }
        return nodes.getLength() == 0 ? null : nodes.item(0).getTextContent();
    }

    private static Instant instant(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(text.trim());
        } catch (RuntimeException e) {
            return null;
        }
    }

    private boolean set(String name) {
        String value = env.apply(name);
        return value != null && !value.isBlank();
    }

    private static String trim(String value) {
        return value == null ? null : value.trim();
    }
}

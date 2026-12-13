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
package com.dvarahq.mcp.core.upstream;

import com.fasterxml.jackson.core.JsonParseException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

import javax.net.ssl.SSLHandshakeException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every reason is a sentence we wrote. The library text in each fixture names an internal
 * address, and none of it may appear in what is shown.
 */
class UpstreamFailureReasonTest {

    private static final String INTERNAL = "10.0.4.17";

    @Test
    void connectionRefused_insideASpringWrapper() {
        var e = new ResourceAccessException("I/O error on POST request for \"https://" + INTERNAL + "/mcp\"",
                new ConnectException("Connection refused: " + INTERNAL));

        assertThat(UpstreamFailureReason.describe(e))
                .isEqualTo("the connection to the MCP server was refused")
                .doesNotContain(INTERNAL);
    }

    @Test
    void unknownHost() {
        var e = new ResourceAccessException("I/O error", new UnknownHostException("mcp.internal." + INTERNAL));

        assertThat(UpstreamFailureReason.describe(e))
                .isEqualTo("the MCP server's host name could not be resolved");
    }

    @Test
    void timeout() {
        var e = new ResourceAccessException("I/O error", new SocketTimeoutException("Read timed out " + INTERNAL));

        assertThat(UpstreamFailureReason.describe(e)).isEqualTo("the MCP server did not answer in time");
    }

    /** SDK 2.1.0 ends a legacy SSE session itself when its stream closes before the first event. */
    @Test
    void sdkReportsTheEventStreamClosed_insideTheFailedHandshake() {
        var e = new RuntimeException("Client failed to initialize by explicit API call",
                new io.modelcontextprotocol.spec.McpTransportException(
                        "SSE stream closed before any event was received from " + INTERNAL));

        assertThat(UpstreamFailureReason.describe(e))
                .isEqualTo("the MCP server closed its event stream")
                .doesNotContain(INTERNAL);
    }

    @Test
    void untrustedCertificate() {
        var e = new RuntimeException("sync", new SSLHandshakeException(
                "PKIX path building failed for https://" + INTERNAL + "/mcp"));

        assertThat(UpstreamFailureReason.describe(e))
                .startsWith("the TLS connection to the MCP server failed")
                .doesNotContain(INTERNAL);
    }

    @Test
    void httpStatus_givesTheStatusOnly() {
        var e = HttpServerErrorException.create(HttpStatus.BAD_GATEWAY, "upstream " + INTERNAL + " down",
                null, null, null);

        assertThat(UpstreamFailureReason.describe(e)).isEqualTo("the MCP server answered HTTP 502");
    }

    @Test
    void unreadableAnswer() {
        var e = new JsonParseException(null, "Unexpected character at " + INTERNAL);

        assertThat(UpstreamFailureReason.describe(e)).isEqualTo("the MCP server's answer could not be read");
    }

    /** The SDK refuses a protocol revision it does not implement with this text. */
    @Test
    void failedHandshake_namesTheLikelyCauseWithoutTheSdkText() {
        var e = new RuntimeException("Client failed to initialize by explicit API call",
                new IllegalStateException("Unsupported protocol version 2099-01-01 from " + INTERNAL));

        assertThat(UpstreamFailureReason.describe(e))
                .startsWith("the MCP session could not start")
                .doesNotContain(INTERNAL)
                .doesNotContain("2099");
    }

    /** A handshake that failed because nothing answered is reported as the network failure. */
    @Test
    void failedHandshakeOverARefusedConnection_isTheConnectionFailure() {
        var e = new RuntimeException("Client failed to initialize by explicit API call",
                new ConnectException("Connection refused"));

        assertThat(UpstreamFailureReason.describe(e)).isEqualTo("the connection to the MCP server was refused");
    }

    @Test
    void anythingElse_getsTheGeneralSentence() {
        assertThat(UpstreamFailureReason.describe(new RuntimeException("boom at " + INTERNAL)))
                .isEqualTo("the MCP server could not be reached, or its answer could not be read");
        assertThat(UpstreamFailureReason.describe(null))
                .isEqualTo("the MCP server could not be reached, or its answer could not be read");
    }

    @Test
    void aCauseCycleEnds() {
        var a = new RuntimeException("a");
        var b = new RuntimeException("b", a);
        a.initCause(b);

        assertThat(UpstreamFailureReason.describe(a))
                .isEqualTo("the MCP server could not be reached, or its answer could not be read");
    }
}

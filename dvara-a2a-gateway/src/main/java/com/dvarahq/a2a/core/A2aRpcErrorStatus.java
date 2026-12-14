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
package com.dvarahq.a2a.core;

/**
 * The HTTP status a JSON-RPC error on {@code /a2a} is answered with. See {@code docs/adr/A2A-ERROR-MODEL.md},
 * decision 8.
 *
 * <p>The JSON-RPC binding defines no HTTP status for an error (A2A v1.0.1 § 9; only the HTTP+JSON binding, § 11.6,
 * maps errors to statuses). The reference SDK's server answers every JSON-RPC error with 200, and its client raises on
 * any other status before it reads the body, so a refusal sent with 403 reached an SDK caller as a bare HTTP error.
 * By default ({@link Mode#OK}) the plane answers a JSON-RPC error with 200 too. {@link Mode#REFUSAL} restores the
 * status in the plane's table ({@link A2aRpcErrors#httpStatus}): 403 for a policy denial, 401 for a bad key, and so on.
 *
 * <p><b>Authentication keeps 401.</b> A request whose credential is missing, invalid, revoked or expired is refused at
 * the HTTP layer, as A2A v0.3.0 § 4.4 asks ("SHOULD use standard HTTP status codes like 401 Unauthorized ... for
 * authentication challenges or rejections") and the A2A 0.3 TCK checks; v1.0.1 § 7.4 leaves it to the binding. So a
 * refusal whose status is 401 keeps it in both modes, with the same JSON-RPC body.</p>
 *
 * <p>Either way the refusal keeps its class where operators read it: the access log and {@code a2a_requests_total}
 * carry the plane's code and the JSON-RPC code, and the hop rows and the audit record the plane's code and the
 * refusal's status from the table, never the status on the wire. A refusal made before the request is read as a
 * JSON-RPC call (a wrong HTTP method, media type or {@code Accept}, or a path no route serves) is plain HTTP and keeps
 * its status in both modes, as does every answer that is not a JSON-RPC error (the Agent Card, push notifications).
 */
public final class A2aRpcErrorStatus {

    /** How a JSON-RPC error is answered: {@code a2a.protocol.json-rpc-error-status}. */
    public enum Mode {
        /** HTTP 200, as the reference SDK's server answers; the default. */
        OK,
        /** The refusal's status from the plane's table (the behaviour ). */
        REFUSAL
    }

    /** The status of an authentication refusal, kept in both modes. */
    public static final int AUTHENTICATION = 401;

    /** The default: every JSON-RPC error is answered with 200, except an authentication refusal. */
    public static final A2aRpcErrorStatus DEFAULT = new A2aRpcErrorStatus(Mode.OK);

    private final Mode mode;

    public A2aRpcErrorStatus(Mode mode) {
        this.mode = mode != null ? mode : Mode.OK;
    }

    /** The policy to use when there is no bean: the default. */
    public static A2aRpcErrorStatus orDefault(A2aRpcErrorStatus status) {
        return status != null ? status : DEFAULT;
    }

    public Mode mode() {
        return mode;
    }

    /**
     * The status to answer a JSON-RPC error with, given the refusal's status from the plane's table. An answer that is
     * not an error (below 400), and an authentication refusal (401), are returned as they are.
     */
    public int status(int refusalStatus) {
        if (refusalStatus < 400 || refusalStatus == AUTHENTICATION) {
            return refusalStatus;
        }
        return mode == Mode.OK ? 200 : refusalStatus;
    }
}

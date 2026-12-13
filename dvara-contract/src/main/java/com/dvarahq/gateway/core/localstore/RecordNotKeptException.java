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
package com.dvarahq.gateway.core.localstore;

/**
 * The local spool could not keep the record of a call the gateway was about to answer.
 *
 * <p>Thrown by a save that promises the row is on disk when it returns: a call's usage and cost rows, its MCP-call row,
 * its A2A-hop row and its stored prompt. The rule is the same on every path: a call whose record cannot be kept is not
 * answered as a success. So the code that records a call lets this one through, where it swallows and logs every other
 * failure of its bookkeeping, and the plane answers the call with its internal error.
 */
public class RecordNotKeptException extends RuntimeException {

    public RecordNotKeptException(String message, Throwable cause) {
        super(message, cause);
    }
}

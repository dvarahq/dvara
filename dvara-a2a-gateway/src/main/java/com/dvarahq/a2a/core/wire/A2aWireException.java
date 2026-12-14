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
package com.dvarahq.a2a.core.wire;

/**
 * A body the gateway would not read or translate. It is always an error, never a skip: a part, an enum value
 * or a stream event the gateway does not know is content no check would see.
 *
 * <p>{@link Kind#INVALID}: the body is not a valid A2A object at its version (an unknown part member, an unknown
 * enum value, an unknown stream wrapper, a missing required field). {@link Kind#UNTRANSLATABLE}: the body is valid,
 * but the other side's version has no field for some of it, so translating it would lose content.</p>
 *
 * <p>The message names a path ({@code params.message.parts[1]}) and a reason the gateway wrote. A member name the
 * sender chose is quoted only after {@link #echo}, so the sender's text is never returned as it came.</p>
 */
public class A2aWireException extends RuntimeException {

    /** What kind of refusal it is. */
    public enum Kind { INVALID, UNTRANSLATABLE }

    private static final int MAX_ECHO = 64;

    private final Kind kind;
    private final String path;
    private final String reason;

    public A2aWireException(Kind kind, String path, String reason) {
        super(path + ": " + reason);
        this.kind = kind;
        this.path = path;
        this.reason = reason;
    }

    public static A2aWireException invalid(String path, String reason) {
        return new A2aWireException(Kind.INVALID, path, reason);
    }

    public static A2aWireException untranslatable(String path, String reason) {
        return new A2aWireException(Kind.UNTRANSLATABLE, path, reason);
    }

    public Kind kind() {
        return kind;
    }

    public String path() {
        return path;
    }

    public String reason() {
        return reason;
    }

    /** A name the sender chose, safe to return and log: printable ASCII only, at most 64 characters. */
    static String echo(String raw) {
        if (raw == null) {
            return "(none)";
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < raw.length() && out.length() < MAX_ECHO; i++) {
            char c = raw.charAt(i);
            out.append(c >= 0x20 && c < 0x7f ? c : '?');
        }
        return out.toString();
    }
}

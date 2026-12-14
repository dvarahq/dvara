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
package com.dvarahq.a2a.core.delegation;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A stream event loses the delegation token however the peer spells its key. JSON lets a peer escape any
 * character of {@code dvara.delegation} as a backslash-u escape, and every client decodes it back to the reserved key.
 */
class A2aDelegationEscapedKeyTest {

    private static final String TOKEN = "SECRET-TOKEN";
    /** The reserved key with its dot escaped, as it appears on the wire. */
    private static final String DOT_ESCAPED = "dvara\\u002edelegation";
    /** The reserved key with its first letter escaped. */
    private static final String D_ESCAPED = "\\u0064vara.delegation";

    @Test
    void anEscapedKeyIsTakenOutOfAStreamEvent() {
        String event = "{\"jsonrpc\":\"2.0\",\"result\":{\"kind\":\"message\",\"metadata\":{\"" + DOT_ESCAPED
                + "\":\"" + TOKEN + "\",\"skill\":\"price\"}}}";

        assertThat(A2aDelegation.eventWithoutToken(event)).doesNotContain(TOKEN).contains("\"skill\":\"price\"");
    }

    @Test
    void anyEscapedCharacterAtAnyDepthIsCaught() {
        String event = "{\"result\":{\"history\":[{\"metadata\":{\"" + D_ESCAPED + "\":\"" + TOKEN + "\"}},"
                + "{\"metadata\":{\"" + DOT_ESCAPED + "\":\"" + TOKEN + "\"}}],\"kind\":\"task\"}}";

        assertThat(A2aDelegation.eventWithoutToken(event)).doesNotContain(TOKEN).contains("\"kind\":\"task\"");
    }

    @Test
    void anOrdinaryEventWithEscapesIsPassedOnAsItCame() {
        String event = "{\"result\":{\"text\":\"caf\\u00e9\\nline two\",\"kind\":\"status-update\"}}";

        assertThat(A2aDelegation.eventWithoutToken(event)).isSameAs(event);
    }

    @Test
    void malformedDataNamingAnEscapedKeyHasItsValueBlanked() {
        String event = "not json {\"" + DOT_ESCAPED + "\": \"" + TOKEN + "\", \"skill\":\"price\"";

        String cleaned = A2aDelegation.eventWithoutToken(event);

        assertThat(cleaned).doesNotContain(TOKEN).contains("\"skill\":\"price\"");
    }

    @Test
    void malformedDataWhoseKeyCannotBeBlankedIsDropped() {
        String cutOff = "{\"result\":{\"" + DOT_ESCAPED + "\":\"" + TOKEN;
        String objectValue = "not json {\"" + DOT_ESCAPED + "\": {\"t\":\"" + TOKEN + "\"}";

        assertThat(A2aDelegation.eventWithoutToken(cutOff)).isEqualTo(A2aDelegation.EMPTY_EVENT);
        assertThat(A2aDelegation.eventWithoutToken(objectValue)).isEqualTo(A2aDelegation.EMPTY_EVENT);
    }

    @Test
    void malformedDataWithAnEscapeButNoKeyIsPassedOnAsItCame() {
        String event = "not json \"caf\\u00e9\"";

        assertThat(A2aDelegation.eventWithoutToken(event)).isSameAs(event);
    }

    @Test
    void theEscapeDecoderLeavesOtherTextAlone() {
        assertThat(A2aDelegation.decodeUnicodeEscapes("a\\u002eb\\n\\u12")).isEqualTo("a.b\\n\\u12");
    }
}

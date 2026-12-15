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
package com.dvarahq.server.v1;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.filter.FilterContext;
import com.dvarahq.core.metering.UsageUnits;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.model.SpeechRequest;
import com.dvarahq.core.model.SpeechResponse;
import com.dvarahq.core.ratelimit.RateLimiter;
import com.dvarahq.server.config.TestMetricsConfig;
import com.dvarahq.server.service.ChatExecutionService;
import com.dvarahq.server.service.ProviderDispatcher;
import com.dvarahq.server.web.AuditResponseFilter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(SpeechController.class)
@Import(TestMetricsConfig.class)
class SpeechControllerTest {

    @Autowired
    MockMvc mockMvc;

    @MockitoBean
    ProviderDispatcher dispatcher;

    @MockitoBean
    ChatExecutionService chatExecutionService;

    @MockitoBean
    RateLimiter rateLimiter;

    @BeforeEach
    void passThroughGovernance() {
        when(chatExecutionService.prepare(any(), any(), any(), any()))
                .thenAnswer(inv -> new ChatExecutionService.Prepared(
                        inv.getArgument(0), FilterContext.builder().build()));
    }

    @Test
    void theAudioIsPassedOnMeteredAsCharactersAndHashedForTheRecord() throws Exception {
        byte[] audio = "ID3-some-mp3-bytes".getBytes(StandardCharsets.UTF_8);
        AtomicBoolean released = new AtomicBoolean();
        when(dispatcher.speech(any())).thenReturn(
                new SpeechResponse("audio/mpeg", new ByteArrayInputStream(audio), () -> released.set(true)));

        MvcResult result = mockMvc.perform(post("/v1/audio/speech")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"gpt-4o-mini-tts\",\"input\":\"Hello there\",\"voice\":\"alloy\","
                                + "\"response_format\":\"mp3\",\"speed\":1.25}"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "audio/mpeg"))
                .andReturn();

        assertThat(result.getResponse().getContentAsByteArray()).isEqualTo(audio);
        assertThat(released).isTrue();

        ArgumentCaptor<ChatRequest> governed = ArgumentCaptor.forClass(ChatRequest.class);
        verify(chatExecutionService).prepare(governed.capture(), any(), any(), any());
        assertThat(governed.getValue().getMessages()).singleElement()
                .satisfies(m -> assertThat(m.getContent().getFirst().textContent()).isEqualTo("Hello there"));

        ArgumentCaptor<SpeechRequest> sent = ArgumentCaptor.forClass(SpeechRequest.class);
        verify(dispatcher).speech(sent.capture());
        assertThat(sent.getValue().getVoice()).isEqualTo("alloy");
        assertThat(sent.getValue().getSpeed()).isEqualTo(1.25);

        ArgumentCaptor<UsageUnits> units = ArgumentCaptor.forClass(UsageUnits.class);
        verify(chatExecutionService).persistUnitUsage(any(), any(), units.capture());
        assertThat(units.getValue().characters()).isEqualTo("Hello there".length());

        @SuppressWarnings("unchecked")
        Map<String, Object> record = (Map<String, Object>) result.getRequest().getAttribute(AuditResponseFilter.ATTR_SPEECH);
        assertThat(record).containsEntry("voice", "alloy").containsEntry("response_format", "mp3")
                .containsEntry("audio_bytes", (long) audio.length)
                .containsEntry("audio_sha256", sha256(audio));
        assertThat(record).doesNotContainKey("audio_complete");
        assertThat(record.toString()).doesNotContain("Hello there");
        verify(chatExecutionService).releasePriority(any());
    }

    @Test
    void whatTheModelSpeaksIsTheGovernedText() throws Exception {
        when(chatExecutionService.prepare(any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    ChatRequest in = inv.getArgument(0);
                    return new ChatExecutionService.Prepared(in.toBuilder()
                            .messages(List.of(MultimodalMessage.user("Call [PHONE] now")))
                            .build(), FilterContext.builder().build());
                });
        when(dispatcher.speech(any())).thenReturn(new SpeechResponse(null, new ByteArrayInputStream(new byte[] {1}), null));

        mockMvc.perform(post("/v1/audio/speech")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"tts-1\",\"input\":\"Call 555-0100 now\",\"voice\":\"nova\",\"response_format\":\"wav\"}"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "audio/wav"));

        ArgumentCaptor<SpeechRequest> sent = ArgumentCaptor.forClass(SpeechRequest.class);
        verify(dispatcher).speech(sent.capture());
        assertThat(sent.getValue().getInput()).isEqualTo("Call [PHONE] now");
        ArgumentCaptor<UsageUnits> units = ArgumentCaptor.forClass(UsageUnits.class);
        verify(chatExecutionService).persistUnitUsage(any(), any(), units.capture());
        assertThat(units.getValue().characters()).isEqualTo("Call [PHONE] now".length());
    }

    @Test
    void aRefusedCallNeverReachesAProvider() throws Exception {
        when(chatExecutionService.prepare(any(), any(), any(), any()))
                .thenThrow(new GatewayException("POLICY_DENIED", "blocked"));

        mockMvc.perform(post("/v1/audio/speech")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"tts-1\",\"input\":\"x\",\"voice\":\"alloy\"}"))
                .andExpect(status().is4xxClientError());

        verifyNoInteractions(dispatcher);
    }

    @Test
    void anUnknownFormatOrServerSentEventsAreRefusedBeforeTheChecks() throws Exception {
        mockMvc.perform(post("/v1/audio/speech")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"tts-1\",\"input\":\"x\",\"voice\":\"alloy\",\"response_format\":\"ogg\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/v1/audio/speech")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"tts-1\",\"input\":\"x\",\"voice\":\"alloy\",\"stream_format\":\"sse\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/v1/audio/speech")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"tts-1\",\"input\":\"x\"}"))
                .andExpect(status().isBadRequest());

        verify(chatExecutionService, never()).prepare(any(), any(), any(), any());
        verifyNoInteractions(dispatcher);
    }

    @Test
    void aStreamThatBreaksStillRecordsWhatWasPassedOn() {
        InputStream breaking = new InputStream() {
            int sent;
            @Override
            public int read() throws IOException {
                if (sent < 3) {
                    return 'a' + sent++;
                }
                throw new IOException("connection reset");
            }
        };
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        SpeechController.Relayed relayed = SpeechController.relay(breaking, out);

        assertThat(out.toString(StandardCharsets.UTF_8)).isEqualTo("abc");
        assertThat(relayed.bytes()).isEqualTo(3);
        assertThat(relayed.complete()).isFalse();
        assertThat(relayed.sha256()).isEqualTo(sha256("abc".getBytes(StandardCharsets.UTF_8)));
        Map<String, Object> record = SpeechController.auditFields(
                SpeechRequest.builder().voice("alloy").build(), relayed, UsageUnits.NONE);
        assertThat(record).containsEntry("audio_complete", false);
    }

    @Test
    void aLargeStreamIsPassedOnInChunksAndHashedWhole() {
        byte[] big = new byte[100_000];
        for (int i = 0; i < big.length; i++) {
            big[i] = (byte) i;
        }
        int[] flushes = {0};
        ByteArrayOutputStream sink = new ByteArrayOutputStream() {
            @Override
            public void flush() {
                flushes[0]++;
            }
        };

        SpeechController.Relayed relayed = SpeechController.relay(new ByteArrayInputStream(big), sink);

        assertThat(sink.toByteArray()).isEqualTo(big);
        assertThat(flushes[0]).isGreaterThan(1);
        assertThat(relayed.complete()).isTrue();
        assertThat(relayed.sha256()).isEqualTo(sha256(big));
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** What the endpoint planned, as the request filters would find it when the checks run. */
    private final java.util.concurrent.atomic.AtomicReference<Object> plannedAtPrepare =
            new java.util.concurrent.atomic.AtomicReference<>();

    private void recordWhatWasPlanned() {
        when(chatExecutionService.prepare(any(), any(), any(), any())).thenAnswer(inv -> {
            plannedAtPrepare.set(((jakarta.servlet.http.HttpServletRequest) inv.getArgument(1))
                    .getAttribute(com.dvarahq.core.metering.UsageUnits.PLANNED_ATTRIBUTE));
            return new ChatExecutionService.Prepared(inv.getArgument(0), FilterContext.builder().build());
        });
    }

    private com.dvarahq.core.metering.UsageUnits planned() {
        assertThat(plannedAtPrepare.get()).isInstanceOf(com.dvarahq.core.metering.UsageUnits.class);
        return (com.dvarahq.core.metering.UsageUnits) plannedAtPrepare.get();
    }

    @Test
    void speechPlansTheCharactersItSends_beforeTheChecksRun() throws Exception {
        recordWhatWasPlanned();
        when(dispatcher.speech(any())).thenReturn(
                new SpeechResponse("audio/mpeg", new ByteArrayInputStream(new byte[] {1, 2}), () -> { }));

        mockMvc.perform(post("/v1/audio/speech")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"tts-1\",\"input\":\"Hello there\",\"voice\":\"alloy\"}"))
                .andExpect(status().isOk());

        assertThat(planned().characters()).isEqualTo("Hello there".length());
        assertThat(planned().images()).isZero();
    }
}

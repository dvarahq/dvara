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
package com.dvarahq.mcp.server.web;

import java.net.URI;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import com.dvarahq.gateway.core.auth.BusinessStreamActor;
import com.dvarahq.gateway.core.mcp.McpGatewayService;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpBusinessTasks;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class McpBusinessStreamControllerTest {
    private static final URI ROUTE = URI.create("https://gateway.example/mcp/ledger/tools/stream");

    @Test
    void reconnectReleasesTheBoundResultWithoutRedispatchAndRevocationStopsIt() throws Exception {
        var leases = mock(McpBusinessTasks.class);
        var tools = mock(McpGatewayService.class);
        var alive = new AtomicBoolean(true);
        var actor = new BusinessStreamActor("ledger", "https://idp.example|binding", UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), alive::get);
        when(leases.openStream(any())).thenReturn(Optional.of(actor));
        when(tools.execute(any())).thenAnswer(invocation -> {
            var request = invocation.<com.dvarahq.gateway.core.mcp.McpRequest>getArgument(0);
            assertThat(request.getBusinessAuthorization()).isNull();
            assertThat(request.getBusinessProof()).isNull();
            assertThat(request.getBusinessStreamActor()).isEqualTo(actor);
            return McpResponse.builder().httpStatus(200).body(Map.of("result", "authorized")).build();
        });
        var mvc = MockMvcBuilders.standaloneSetup(
                new McpBusinessStreamController(leases, tools, JsonMapper.builder().build())).build();
        var opened = mvc.perform(post(ROUTE).accept(MediaType.TEXT_EVENT_STREAM)
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"query\",\"arguments\":{}}")
                .header("Authorization", "DPoP original").header("DPoP", "initial"))
                .andExpect(request().asyncStarted()).andReturn();
        var emitted = mvc.perform(asyncDispatch(opened)).andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsString();
        String cursor = emitted.lines().filter(line -> line.startsWith("id:")).findFirst().orElseThrow().substring(3).trim();
        assertThat(emitted).contains("event:result", "authorized");

        when(leases.reconnect("ledger", ROUTE.toString(), actor, "DPoP original", "fresh"))
                .thenAnswer(ignored -> alive.get());
        mvc.perform(get(ROUTE).with(req -> {
                    req.setServerPort(443);
                    return req;
                }).accept(MediaType.TEXT_EVENT_STREAM).header("Last-Event-ID", cursor)
                .header("Authorization", "DPoP other").header("DPoP", "fresh"))
                .andExpect(status().isForbidden());
        var resumed = mvc.perform(get(ROUTE).with(req -> {
                    req.setServerPort(443);
                    return req;
                }).accept(MediaType.TEXT_EVENT_STREAM).header("Last-Event-ID", cursor)
                .header("Authorization", "DPoP original").header("DPoP", "fresh"))
                .andExpect(status().isOk()).andExpect(request().asyncStarted()).andReturn();
        assertThat(mvc.perform(asyncDispatch(resumed)).andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsString()).contains("event:result", "authorized");

        alive.set(false);
        mvc.perform(get(ROUTE).with(req -> {
                    req.setServerPort(443);
                    return req;
                }).accept(MediaType.TEXT_EVENT_STREAM).header("Last-Event-ID", cursor)
                .header("Authorization", "DPoP original").header("DPoP", "fresh"))
                .andExpect(status().isForbidden());
        verify(tools, times(1)).execute(any());
    }
}

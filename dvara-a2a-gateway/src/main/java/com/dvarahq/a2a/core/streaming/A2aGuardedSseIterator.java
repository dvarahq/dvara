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
package com.dvarahq.a2a.core.streaming;

import com.dvarahq.gateway.core.a2a.A2aStreamEvent;
import com.dvarahq.core.enforcement.EnforcementResult;
import com.dvarahq.core.enforcement.ResponseDocument;
import com.dvarahq.core.enforcement.StreamingEnforcementEngine;
import com.dvarahq.core.enforcement.StreamingEnforcementTelemetry;
import com.dvarahq.policy.streaming.StreamingCancellationFinalizer;
import com.dvarahq.core.enforcement.StreamingPosture;
import com.dvarahq.core.pii.PiiAction;
import com.dvarahq.core.pii.PiiEnforcer;
import com.dvarahq.core.util.JsonMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.function.Consumer;

/**
 * Governs a peer's A2A {@code message/stream} SSE events in flight — the A2A analogue of the
 * LLM plane's {@code GuardedSseIterator}. Runtime callers use the shared
 * {@link StreamingEnforcementEngine}; constructors accepting {@link PiiEnforcer} remain only as the
 * 1.x compatibility adapter required by the contract.
 *
 * <h2>Under a withholding action this buffers the whole reply. That is deliberate.</h2>
 *
 * <p>Three designs have been wrong here, each in the same direction, and each looked right.</p>
 *
 * <p>The first prepended an <b>overlap tail</b> of the previous event, so the combined scan saw a
 * split value and then rewrote only the current event — under REDACT and TOKENIZE neither half
 * changed, and under BLOCK the first half had already gone. The second held <b>one event</b> back and
 * enforced adjacent pairs, which caught a value split in two and nothing else: split across three
 * events it was never held whole, and a metadata event between two fragments put them in different
 * pairs. The third held until an event boundary <b>with whitespace on one side</b>, on the reasoning
 * that no token straddles a space.</p>
 *
 * <p>That last one is the instructive failure, because the reasoning is true of tokens and false of
 * PII. DVARA's own patterns match <em>across</em> whitespace: {@code credit_card} is
 * {@code (?:4\d{3}|…)[\s-]?\d{4}[\s-]?\d{4}[\s-]?\d{1,4}}, and {@code phone_us} and {@code iban} have
 * the same shape. A card sent as {@code 4111 1111 1111 1111} across four events was released a group
 * at a time, each group matching nothing, and arrived whole and unredacted.</p>
 *
 * <p>There is no lexical boundary that is safe in general. Custom workspace regexes, Presidio and
 * Phileas publish no maximum match span, so the guard cannot know how far back a match might reach.
 * So when the workspace's action can withhold — BLOCK, REDACT or TOKENIZE — <b>every event is held
 * until the peer's stream ends</b> and the whole reply is enforced at once. Under {@code LOG} nothing
 * is withheld by definition, and events are released as they arrive.</p>
 *
 * <p><b>The cost is that a withholding workspace does not get incremental delivery.</b> It is the
 * price of not emitting half a value, and it is paid knowingly. Recovering the latency needs a
 * detector that states a maximum match span, which is a change to the detection contract rather than
 * to this class.</p>
 *
 * <p>Memory is bounded three ways — held text, held serialized bytes, held event count — because a
 * hostile peer can otherwise pin one text fragment and follow it with unlimited metadata events,
 * which grows the hold while the text measure stays flat. Exceeding any of them stops the stream.</p>
 */
public class A2aGuardedSseIterator implements Iterator<A2aStreamEvent>, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(A2aGuardedSseIterator.class);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    /**
     * Memory bounds, not tuning knobs. Generous enough that no legitimate agent reply reaches them
     * and small enough that a hostile peer cannot exhaust the heap. Reaching one stops the stream:
     * releasing what is held could cut a value in half, which is the whole thing being prevented.
     */
    private static final int DEFAULT_MAX_HELD_TEXT_CHARS = 1_000_000;
    private static final long DEFAULT_MAX_HELD_BYTES = 8_000_000;
    private static final int DEFAULT_MAX_HELD_EVENTS = 20_000;

    private final Iterator<A2aStreamEvent> upstream;
    private final StreamingEnforcementEngine engine;
    private final StreamingPosture posture;
    private final boolean deferred;
    private final StreamingEnforcementTelemetry telemetry;
    private final com.dvarahq.core.audit.AuditWriter auditWriter;
    private final String workspaceId;
    private final Consumer<Outcome> onComplete;
    private final int maxHeldTextChars;
    private final long maxHeldBytes;
    private final int maxHeldEvents;

    /** Events read but not yet released, in arrival order. */
    private final List<Held> held = new ArrayList<>();
    private final A2aDocumentBuilder.Accumulator deliveredDocument;
    private final Deque<A2aStreamEvent> ready = new ArrayDeque<>();

    private long heldBytes;
    private int heldTextCharacters;
    private int eventCount;
    /** Serialized bytes read from the peer, never reset: the hop's response size. */
    private long upstreamBytes;
    private int enforcedGroupCount;
    private int piiEntityCount;
    private boolean blocked;
    private boolean terminated;

    /** The peer sent a JSON-RPC error event. The stream then ends as a failed one, not a complete one. */
    private boolean peerError;
    private boolean completedNotified;
    private boolean drained;
    private boolean scanIncomplete;
    private boolean scanFailed;
    private boolean enforced;
    private boolean cancellationScheduled;
    private String endCode;

    /** Where this stream's tails are kept for a resume; null when none is kept. */
    private A2aStreamCarry carry;
    private String carryAgentId;
    /** The task this stream belongs to: from the request, or from the first event that names one. */
    private String carryTaskId;
    /** The A2A {@code contextId} the peer's events name: the first one that names one. Null until then. */
    private String peerContextId;
    /** What an earlier stream of the same task ended with, by group. Empty unless this stream is a resume. */
    private Map<com.dvarahq.core.enforcement.ContinuationGroupId, String> carried = Map.of();
    /** The last characters of each group this stream has read, the earlier stream's included. */
    private final Map<com.dvarahq.core.enforcement.ContinuationGroupId, StringBuilder> tails = new LinkedHashMap<>();

    public A2aGuardedSseIterator(Iterator<A2aStreamEvent> upstream, PiiEnforcer piiEnforcer,
                                 String workspaceId, int scanWindowSize, int overlapMargin,
                                 Consumer<Outcome> onComplete) {
        this(upstream, new com.dvarahq.gateway.core.enforcement.PiiEnforcerEngineAdapter(piiEnforcer), null,
                legacyPosture(piiEnforcer, workspaceId), StreamingEnforcementTelemetry.NOOP,
                workspaceId, DEFAULT_MAX_HELD_TEXT_CHARS, DEFAULT_MAX_HELD_BYTES,
                DEFAULT_MAX_HELD_EVENTS, onComplete);
    }

    /**
     * Compatibility form for 1.x embedders. A null engine is adapted from the legacy enforcer;
     * DVARA's runtime wiring uses the native constructor below.
     */
    public A2aGuardedSseIterator(Iterator<A2aStreamEvent> upstream, PiiEnforcer piiEnforcer,
                                 com.dvarahq.core.enforcement.StreamingEnforcementEngine engine,
                                 com.dvarahq.core.audit.AuditWriter auditWriter,
                                 String workspaceId, int scanWindowSize, int overlapMargin,
                                 Consumer<Outcome> onComplete) {
        this(upstream,
                engine != null ? engine : new com.dvarahq.gateway.core.enforcement.PiiEnforcerEngineAdapter(piiEnforcer),
                auditWriter, legacyPosture(piiEnforcer, workspaceId), StreamingEnforcementTelemetry.NOOP,
                workspaceId, DEFAULT_MAX_HELD_TEXT_CHARS, DEFAULT_MAX_HELD_BYTES,
                DEFAULT_MAX_HELD_EVENTS, onComplete);
    }

    /** Native runtime form: posture is resolved once before the first upstream event is read. */
    public A2aGuardedSseIterator(Iterator<A2aStreamEvent> upstream,
                                 StreamingEnforcementEngine engine,
                                 com.dvarahq.core.audit.AuditWriter auditWriter,
                                 StreamingPosture posture,
                                 String workspaceId,
                                 Consumer<Outcome> onComplete) {
        this(upstream, engine, auditWriter, posture, StreamingEnforcementTelemetry.NOOP,
                workspaceId, DEFAULT_MAX_HELD_TEXT_CHARS, DEFAULT_MAX_HELD_BYTES,
                DEFAULT_MAX_HELD_EVENTS, onComplete);
    }

    public A2aGuardedSseIterator(Iterator<A2aStreamEvent> upstream,
                                 StreamingEnforcementEngine engine,
                                 com.dvarahq.core.audit.AuditWriter auditWriter,
                                 StreamingPosture posture,
                                 StreamingEnforcementTelemetry telemetry,
                                 String workspaceId,
                                 Consumer<Outcome> onComplete) {
        this(upstream, engine, auditWriter, posture, telemetry, workspaceId,
                DEFAULT_MAX_HELD_TEXT_CHARS, DEFAULT_MAX_HELD_BYTES, DEFAULT_MAX_HELD_EVENTS,
                onComplete);
    }

    public A2aGuardedSseIterator(Iterator<A2aStreamEvent> upstream,
                                 StreamingEnforcementEngine engine,
                                 com.dvarahq.core.audit.AuditWriter auditWriter,
                                 StreamingPosture posture,
                                 StreamingEnforcementTelemetry telemetry,
                                 String workspaceId,
                                 int maxHeldTextChars,
                                 long maxHeldBytes,
                                 int maxHeldEvents,
                                 Consumer<Outcome> onComplete) {
        this.upstream = upstream;
        this.engine = java.util.Objects.requireNonNull(engine, "engine");
        this.posture = java.util.Objects.requireNonNull(posture, "posture");
        this.deferred = posture.withholds();
        this.telemetry = telemetry == null ? StreamingEnforcementTelemetry.NOOP : telemetry;
        this.auditWriter = auditWriter;
        this.workspaceId = workspaceId;
        this.maxHeldTextChars = maxHeldTextChars > 0
                ? maxHeldTextChars : DEFAULT_MAX_HELD_TEXT_CHARS;
        this.maxHeldBytes = maxHeldBytes > 0 ? maxHeldBytes : DEFAULT_MAX_HELD_BYTES;
        this.maxHeldEvents = maxHeldEvents > 0 ? maxHeldEvents : DEFAULT_MAX_HELD_EVENTS;
        this.deliveredDocument = new A2aDocumentBuilder.Accumulator(this.maxHeldTextChars);
        this.onComplete = onComplete;
    }

    /**
     * Keeps the end of this stream's text for a later resume of its task, and, when this stream is itself a resume,
     * scans what it delivers together with the end of what the task sent before.
     *
     * @param carry   where tails are kept, per workspace, agent and task
     * @param agentId the peer the task runs on
     * @param taskId  the task, when the request names it; otherwise it is read from the first event that does
     * @param resumed true for {@code tasks/resubscribe}: the earlier tails are read and scanned with this stream
     * @return this iterator
     */
    public A2aGuardedSseIterator carryAcrossResume(A2aStreamCarry carry, String agentId, String taskId,
                                                  boolean resumed) {
        if (carry == null || carry.characters() == 0) {
            return this;
        }
        this.carry = carry;
        this.carryAgentId = agentId;
        this.carryTaskId = taskId;
        if (resumed && taskId != null) {
            carried = carry.get(workspaceId, agentId, taskId);
            for (Map.Entry<com.dvarahq.core.enforcement.ContinuationGroupId, String> e : carried.entrySet()) {
                tails.put(e.getKey(), new StringBuilder(e.getValue()));
            }
        }
        return this;
    }

    private static StreamingPosture legacyPosture(PiiEnforcer enforcer, String workspaceId) {
        PiiAction action;
        try {
            action = enforcer.resolvedAction(workspaceId);
        } catch (RuntimeException e) {
            action = PiiAction.BLOCK;
        }
        return new StreamingPosture(true, action, Map.of(), false,
                com.dvarahq.core.guardrail.GuardrailAction.LOG, 1.0, false,
                com.dvarahq.core.guardrail.GuardrailAction.LOG, List.of());
    }

    @Override
    public boolean hasNext() {
        fill();
        return !ready.isEmpty();
    }

    @Override
    public A2aStreamEvent next() {
        fill();
        if (ready.isEmpty()) {
            throw new NoSuchElementException();
        }
        return ready.poll();
    }

    private void fill() {
        while (ready.isEmpty() && !terminated && !drained) {
            if (!upstream.hasNext()) {
                drained = true;
                String upstreamFailure = A2aUpstreamOutcome.of(upstream);
                endCode = upstream instanceof A2aSessionKillStreamGuard k && k.killed()
                        ? A2aSessionKillStreamGuard.CODE   // Ended by a kill
                        // A read error, a stream cut at the response limit, or a peer that answered
                        // with an error status or could not be reached; asked through the wrappers around the reader.
                        : upstreamFailure != null ? upstreamFailure
                        : peerError ? "A2A_UPSTREAM_ERROR" : null;
                finalise();
                break;
            }
            if (!readOne()) {
                return;
            }
            if (!deferred) {
                releaseImmediate();
            } else if (overBounds()) {
                return;
            }
        }
        // Completion is the moment the CLIENT has been given everything, not the moment the peer
        // stopped talking — under a withholding action the peer's stream ends before the client has
        // seen anything, and finalising there would report a clean completion for a stream the client
        // abandoned, losing A2A_STREAM_INTERRUPTED.
        if (drained && ready.isEmpty() && !terminated) {
            notifyComplete(endCode);
        }
    }

    /** Reads one upstream event into the hold. False when the iterator terminated. */
    private boolean readOne() {
        A2aStreamEvent raw = upstream.next();
        eventCount++;
        long bytes = raw.data() == null ? 0 : raw.data().getBytes(StandardCharsets.UTF_8).length;
        heldBytes += bytes;
        upstreamBytes += bytes;
        if (raw.data() == null || raw.data().isBlank()) {
            held.add(new Held(raw, null, List.of(), ""));
            return true;
        }
        Map<String, Object> tree;
        List<A2aStreamText.TextNode> nodes;
        StringBuilder text = new StringBuilder();
        try {
            tree = JsonMapper.instance().readValue(raw.data(), MAP_TYPE);
            nodes = A2aStreamText.textNodes(tree);
            for (A2aStreamText.TextNode node : nodes) {
                text.append((String) node.node().get("text"));
            }
            // The strings in data parts are scanned too, so they count against the same bound.
            for (A2aStreamText.DataLeaf leaf : A2aStreamText.dataLeaves(tree)) {
                text.append(leaf.text());
            }
        } catch (com.fasterxml.jackson.core.JacksonException e) {
            // A non-blank payload the guard cannot read is a payload it cannot enforce — a body
            // nobody parsed, not one known to be empty.
            log.warn("A2A stream event could not be parsed and so could not be enforced for "
                            + "workspace {}; refusing rather than forwarding it unchecked: {}",
                    workspaceId, e.getMessage());
            enforcementFailed(e);
            return false;
        }
        if (tree.containsKey("error") && !tree.containsKey("result")) {
            peerError = true;
        }
        held.add(new Held(raw, tree, nodes, text.toString()));
        heldTextCharacters += text.length();
        rememberTail(tree);
        if (!deferred) {
            deliveredDocument.append(new A2aDocumentBuilder.Event(eventCount - 1, tree));
            telemetry.bufferObserved("A2A", "IMMEDIATE", "HELD_CHARS",
                    deliveredDocument.characterCount(), maxHeldTextChars);
            if (!deliveredDocument.complete() && !scanIncomplete) {
                scanIncomplete = true;
                telemetry.overflow("A2A", "IMMEDIATE", "HELD_CHARS");
                log.warn("A2A Immediate scan prefix for workspace {} reached {} characters; "
                                + "delivery continues and the retained prefix will be scanned once",
                        workspaceId, maxHeldTextChars);
            }
        } else {
            telemetry.bufferObserved("A2A", "DEFERRED", "HELD_CHARS",
                    heldTextCharacters, maxHeldTextChars);
            telemetry.bufferObserved("A2A", "DEFERRED", "HELD_BYTES",
                    heldBytes, maxHeldBytes);
            telemetry.bufferObserved("A2A", "DEFERRED", "HELD_EVENTS",
                    held.size(), maxHeldEvents);
        }
        return true;
    }

    /**
     * Stops the stream when the hold exceeds any of its bounds.
     *
     * <p>All three are needed. Text alone misses the case that motivated them: one unbroken fragment
     * that prevents release, followed by unlimited large metadata-only events, which carry no text at
     * all — the text measure stays flat while the held list and its bytes grow without limit.</p>
     */
    private boolean overBounds() {
        String reason = null;
        if (heldTextCharacters > maxHeldTextChars) {
            reason = heldTextCharacters + " characters of text";
            telemetry.overflow("A2A", "DEFERRED", "HELD_CHARS");
        } else if (heldBytes > maxHeldBytes) {
            reason = heldBytes + " bytes of events";
            telemetry.overflow("A2A", "DEFERRED", "HELD_BYTES");
        } else if (held.size() > maxHeldEvents) {
            reason = held.size() + " events";
            telemetry.overflow("A2A", "DEFERRED", "HELD_EVENTS");
        }
        if (reason == null) {
            return false;
        }
        log.warn("A2A stream for workspace {} held {} without ending, past the bound this guard "
                + "keeps on memory. Stopping rather than releasing text that has not been scanned "
                + "as a whole.", workspaceId, reason);
        terminate("A2A_STREAM_UNSCANNABLE", "a2a_stream_unscannable",
                "Stream stopped: the reply exceeded the size that can be scanned as a whole");
        return true;
    }

    private void finalise() {
        if (!deferred) {
            enforceDelivered();
            return;
        }
        enforceHeld();
    }

    private void releaseImmediate() {
        for (Held h : held) {
            ready.add(h.raw);
        }
        clearHeld();
    }

    private void enforceDelivered() {
        if (enforced) {
            return;
        }
        enforced = true;
        try {
            ResponseDocument document = deliveredDocument.document();
            EnforcementResult result = enforce(document);
            count(document, result);
            writeIntents(result);
        } catch (RuntimeException e) {
            scanFailed = true;
            log.warn("A2A enforcement failed for workspace {} after Immediate delivery: {}",
                    workspaceId, e.getMessage());
        }
    }

    private void enforceHeld() {
        if (held.isEmpty()) {
            return;
        }

        List<A2aDocumentBuilder.Event> events = new ArrayList<>();
        for (int i = 0; i < held.size(); i++) {
            events.add(new A2aDocumentBuilder.Event(i, held.get(i).tree()));
        }
        ResponseDocument document = A2aDocumentBuilder.build(events);

        EnforcementResult result;
        try {
            result = enforce(document);
        } catch (RuntimeException e) {
            enforcementFailed(e);
            return;
        }

        if (result.refused()) {
            count(document, result);
            blocked = true;
            queueTermination("a2a_pii_detected", "Stream blocked: PII detected");
            writeIntents(result);
            notifyComplete("A2A_PII_DETECTED");
            return;
        }
        if (!result.edits().isEmpty()) {
            applyEdits(result.edits());
        }
        if (!emitHeld()) {
            return;
        }
        count(document, result);
        writeIntents(result);
        clearHeld();
    }

    /**
     * Tallies what the stream-end summary reports: {@code pii_entity_count} is the number of PII
     * detections, {@code pii_enforced_group_count} the number of continuation groups holding at least
     * one. {@code result.findings().size()} is neither — it is one per <em>control</em>, so a PII
     * finding with six entities across two groups read {@code 1} under both names.
     */
    private void count(ResponseDocument document, EnforcementResult result) {
        Map<com.dvarahq.core.enforcement.SegmentId, Integer> groupOf = new java.util.HashMap<>();
        for (int g = 0; g < document.groups().size(); g++) {
            for (var segment : document.groups().get(g).segments()) {
                groupOf.put(segment.id(), g);
            }
        }
        java.util.Set<Integer> groupsWithPii = new java.util.HashSet<>();
        for (var finding : result.findings()) {
            if (finding.control() != com.dvarahq.core.enforcement.ControlFinding.Control.PII) {
                continue;
            }
            for (var detection : finding.detections()) {
                piiEntityCount++;
                Integer group = groupOf.get(detection.span().start().segment());
                if (group != null) {
                    groupsWithPii.add(group);
                }
            }
        }
        enforcedGroupCount += groupsWithPii.size();
    }

    /**
     * Writes the enforced text back into the JSON nodes it came from.
     *
     * <p>Edits carry {@link com.dvarahq.core.enforcement.TextSpan}s addressed by segment, so two
     * values that each cross a boundary stay two and an unaffected message, artifact or status keeps
     * its own text. Nothing is recovered by diffing.</p>
     */
    private void applyEdits(List<com.dvarahq.core.enforcement.TextEdit> edits) {
        Map<com.dvarahq.core.enforcement.SegmentId, java.util.function.Consumer<String>> nodes =
                new LinkedHashMap<>();
        for (int i = 0; i < held.size(); i++) {
            Held h = held.get(i);
            for (A2aStreamText.TextNode node : h.nodes()) {
                nodes.put(new com.dvarahq.core.enforcement.SegmentId(i, node.owner(), node.partIndex()),
                        t -> node.node().put("text", t));
            }
            // And each string in a data part, written back where it was found.
            if (h.tree() != null) {
                for (A2aStreamText.DataLeaf leaf : A2aStreamText.dataLeaves(h.tree())) {
                    nodes.put(A2aDocumentBuilder.dataSegmentId(i, leaf), leaf.set());
                }
            }
        }
        List<A2aDocumentBuilder.Event> events = new ArrayList<>();
        for (int i = 0; i < held.size(); i++) {
            events.add(new A2aDocumentBuilder.Event(i, held.get(i).tree()));
        }
        ResponseDocument enforced = com.dvarahq.core.enforcement.EditApplication.apply(
                A2aDocumentBuilder.build(events), edits);
        for (var group : enforced.groups()) {
            for (var segment : group.segments()) {
                java.util.function.Consumer<String> node = nodes.get(segment.id());
                if (node != null) {
                    node.accept(segment.text());
                }
            }
        }
    }

    /** One event per semantic intent, after the disposition has been acted on. */
    private void writeIntents(EnforcementResult result) {
        if (auditWriter == null) {
            return;
        }
        for (var intent : result.auditIntents()) {
            try {
                auditWriter.write(new com.dvarahq.core.audit.AuditEvent(
                        com.dvarahq.core.id.Ids.newId(), java.time.Instant.now(), workspaceId,
                        intent.eventType(), intent.payload()));
            } catch (RuntimeException e) {
                log.warn("Failed to record {} for workspace {}: {}",
                        intent.eventType(), workspaceId, e.getMessage());
            }
        }
    }

    private void clearHeld() {
        held.clear();
        heldTextCharacters = 0;
        heldBytes = 0;
    }

    /** Queues every held event, re-serializing the ones whose tree was rewritten. */
    private boolean emitHeld() {
        for (Held h : held) {
            if (h.tree == null) {
                ready.add(h.raw);
                continue;
            }
            A2aStreamEvent emitted = serialize(h.tree);
            if (emitted == null) {
                return false;
            }
            ready.add(emitted);
        }
        return true;
    }

    private A2aStreamEvent serialize(Map<String, Object> tree) {
        try {
            return A2aStreamEvent.of(JsonMapper.instance().writeValueAsString(tree));
        } catch (com.fasterxml.jackson.core.JacksonException e) {
            enforcementFailed(e);
            return null;
        }
    }

    private void enforcementFailed(Exception e) {
        log.warn("A2A stream enforcement failed for workspace {}; refusing rather than forwarding "
                + "an unenforced event: {}", workspaceId, e.getMessage());
        terminate("A2A_PII_ENFORCEMENT_FAILED", "a2a_pii_enforcement_failed",
                "Stream stopped: PII enforcement could not be completed");
    }

    /** Drops everything held — none of it has been cleared — and queues the refusal. */
    /**
     * Why the upstream side of this stream failed, once it has ended: {@code A2A_UPSTREAM_TRUNCATED} for a read
     * error or a stall, {@code A2A_UPSTREAM_ERROR} for a peer error event, the connector's code for a refused or
     * unreachable peer; null for a clean end. The controller uses it to end the client's stream with an error
     * instead of {@code [DONE]}.
     */
    public String upstreamFailure() {
        return drained ? endCode : null;
    }

    /**
     * The code of a peer's stream that failed before it sent any event: a peer that answered with an error
     * status or a JSON-RPC error instead of a stream, or could not be reached ({@code A2aStreamingConnector}'s
     * {@code UpstreamFailure}, asked through the wrappers). Null for a stream that is open, or once anything was read.
     * The controller then answers the caller with a plain JSON-RPC error instead of opening an event stream.
     */
    public String failedBeforeAnyEvent() {
        return eventCount == 0 && !drained && !terminated ? A2aUpstreamOutcome.of(upstream) : null;
    }

    private void terminate(String outcomeCode, String errorCode, String message) {
        queueTermination(errorCode, message);
        notifyComplete(outcomeCode);
    }

    /** Acts on the refusal before any audit callback is allowed to run (§3). */
    private void queueTermination(String errorCode, String message) {
        terminated = true;
        held.clear();
        heldTextCharacters = 0;
        heldBytes = 0;
        ready.clear();
        ready.add(A2aStreamEvent.blocked(
                "{\"error\":{\"code\":\"" + errorCode + "\",\"message\":\"" + message + "\"}}"));
    }

    private void notifyComplete(String errorCode) {
        if (completedNotified) {
            return;
        }
        completedNotified = true;
        keepTails();
        if (onComplete != null) {
            // `truncated` is a fact about the upstream, not about the disposition: a stream that
            // was cut short and then refused (BLOCK on what arrived) is both refused and truncated,
            // and the summary says so — the same key the LLM plane sets on any upstream error.
            boolean truncated = "A2A_UPSTREAM_TRUNCATED".equals(errorCode)
                    || "A2A_UPSTREAM_TRUNCATED".equals(endCode);
            onComplete.accept(new Outcome(eventCount, enforcedGroupCount, blocked, errorCode,
                    scanIncomplete, scanFailed, truncated, piiEntityCount, upstreamBytes));
        }
    }

    /**
     * Releases the peer connection and, if the stream was abandoned before its natural end, still
     * writes the stream-end summary + metering row (marked {@code A2A_STREAM_INTERRUPTED}).
     * Idempotent.
     *
     * <p>Anything still held is discarded rather than flushed. It was held because it had not been
     * cleared, and an interrupted stream is not a reason to release it unscanned.</p>
     */
    @Override
    public void close() {
        if (upstream instanceof AutoCloseable c) {
            try {
                c.close();
            } catch (Exception ignored) {
                // best-effort
            }
        }
        if (completedNotified || cancellationScheduled) {
            return;
        }
        held.clear();
        heldTextCharacters = 0;
        if (deferred) {
            notifyComplete("A2A_STREAM_INTERRUPTED");
            return;
        }
        cancellationScheduled = true;
        StreamingCancellationFinalizer.submit("A2A", workspaceId, () -> {
            enforceDelivered();
            notifyComplete("A2A_STREAM_INTERRUPTED");
        }, telemetry);
    }

    // ------------------------------------------------------------------ the carry across a resume

    /** Adds this event's text to the tail of each group it belongs to. */
    private void rememberTail(Map<String, Object> tree) {
        // The task is learned with or without a carry, for the summary that meters it.
        if (carryTaskId == null) {
            carryTaskId = taskIdOf(tree);
        }
        if (peerContextId == null) {
            peerContextId = contextIdOf(tree);   // For the hop row, as a unary hop reads its result's
        }
        if (carry == null) {
            return;
        }
        for (com.dvarahq.core.enforcement.ContinuationGroup group
                : A2aDocumentBuilder.build(List.of(new A2aDocumentBuilder.Event(0, tree))).groups()) {
            if (A2aDocumentBuilder.isData(group.segments())) {
                continue;   // A data string is whole in its event; there is nothing to carry
            }
            StringBuilder tail = tails.computeIfAbsent(group.id(), id -> new StringBuilder());
            tail.append(group.text());
            int excess = tail.length() - carry.characters();
            if (excess > 0) {
                tail.delete(0, excess);
            }
        }
    }

    /**
     * The task this stream belongs to: the one the request named, or the first one an event named; null when neither
     * did.
     */
    public String taskId() {
        return carryTaskId;
    }

    /**
     * The conversation this stream belongs to, as the peer's events name it: a new conversation's id is the
     * peer's to give, so the caller's message cannot carry it. Null when no event named one.
     */
    public String contextId() {
        return peerContextId;
    }

    /** Hands this stream's tails to the carry, for a resume of the same task. */
    private void keepTails() {
        if (carry == null || carryTaskId == null || tails.isEmpty()) {
            return;
        }
        Map<com.dvarahq.core.enforcement.ContinuationGroupId, String> out = new LinkedHashMap<>();
        tails.forEach((id, text) -> {
            if (!text.isEmpty()) {
                out.put(id, text.toString());
            }
        });
        try {
            carry.put(workspaceId, carryAgentId, carryTaskId, out);
        } catch (RuntimeException e) {
            log.warn("Could not keep the end of A2A task {}'s stream for a resume: {}", carryTaskId, e.getMessage());
        }
    }

    /** The {@code contextId} an event names, in its {@code result} or at its root (the event's internal form). */
    @SuppressWarnings("unchecked")
    private static String contextIdOf(Map<String, Object> tree) {
        Map<String, Object> result = tree.get("result") instanceof Map<?, ?> r ? (Map<String, Object>) r : tree;
        return result.get("contextId") instanceof String id && !id.isBlank() ? id : null;
    }

    /** The task an event reports on: {@code taskId}, or the id of a task object. */
    @SuppressWarnings("unchecked")
    private static String taskIdOf(Map<String, Object> tree) {
        Map<String, Object> result = tree.get("result") instanceof Map<?, ?> r ? (Map<String, Object>) r : tree;
        if (result.get("taskId") instanceof String id && !id.isBlank()) {
            return id;
        }
        if ("task".equals(result.get("kind")) && result.get("id") instanceof String id && !id.isBlank()) {
            return id;
        }
        return null;
    }

    /**
     * Enforces {@code document}; for a resumed stream, together with the end of what the task sent before.
     *
     * <p>The carried text goes in front of its group as a segment of its own, so a value split at the break is one
     * value to the detector. It is context only. It was either delivered by the earlier stream, which scanned it
     * then, or discarded with that stream and never delivered, so nothing about it is changed, counted or reported
     * here: an edit is clipped to the part that falls in this stream, and a finding wholly inside the carried text
     * is dropped. When nothing found touches this stream's text, the document is enforced on its own, so the result
     * is exactly what it was without a carry. A refusal stands as it is: under a refusing action, text the task
     * sent is a reason to stop the task's stream.
     */
    private EnforcementResult enforce(ResponseDocument document) {
        if (carried.isEmpty()) {
            return engine.enforce(document, posture, workspaceId);
        }
        Map<com.dvarahq.core.enforcement.SegmentId, Integer> carriedLength = new java.util.HashMap<>();
        Map<com.dvarahq.core.enforcement.SegmentId, com.dvarahq.core.enforcement.SegmentId> firstNew =
                new java.util.HashMap<>();
        List<com.dvarahq.core.enforcement.ContinuationGroup> groups = new ArrayList<>();
        int k = 0;
        for (com.dvarahq.core.enforcement.ContinuationGroup group : document.groups()) {
            String before = carried.get(group.id());
            if (before == null || before.isEmpty() || group.segments().isEmpty()) {
                groups.add(group);
                continue;
            }
            // A json path no event has, so the id cannot collide with a real segment's.
            var id = new com.dvarahq.core.enforcement.SegmentId(0, "$resumed/" + k++, 0);
            carriedLength.put(id, before.length());
            firstNew.put(id, group.segments().get(0).id());
            List<com.dvarahq.core.enforcement.Segment> segments = new ArrayList<>();
            segments.add(new com.dvarahq.core.enforcement.Segment(id, before));
            segments.addAll(group.segments());
            groups.add(new com.dvarahq.core.enforcement.ContinuationGroup(group.id(), segments));
        }
        if (carriedLength.isEmpty()) {
            return engine.enforce(document, posture, workspaceId);
        }
        EnforcementResult joined = engine.enforce(new ResponseDocument(groups), posture, workspaceId);
        if (joined.refused()) {
            return new EnforcementResult(document, List.of(), joined.findings(), joined.disposition(),
                    joined.auditIntents());
        }
        List<com.dvarahq.core.enforcement.TextEdit> edits = new ArrayList<>();
        for (com.dvarahq.core.enforcement.TextEdit edit : joined.edits()) {
            var span = clip(edit.span(), carriedLength, firstNew);
            if (span != null) {
                edits.add(new com.dvarahq.core.enforcement.TextEdit(span, edit.replacement()));
            }
        }
        List<com.dvarahq.core.enforcement.ControlFinding> findings = new ArrayList<>();
        boolean touched = !edits.isEmpty();
        for (com.dvarahq.core.enforcement.ControlFinding finding : joined.findings()) {
            List<com.dvarahq.core.enforcement.Detection> kept = new ArrayList<>();
            for (com.dvarahq.core.enforcement.Detection d : finding.detections()) {
                var span = clip(d.span(), carriedLength, firstNew);
                if (span != null) {
                    kept.add(new com.dvarahq.core.enforcement.Detection(d.type(), d.label(), span, d.confidence()));
                }
            }
            touched |= !kept.isEmpty();
            if (!kept.isEmpty() || finding.detections().isEmpty()) {
                findings.add(new com.dvarahq.core.enforcement.ControlFinding(finding.control(),
                        finding.configuredAction(), finding.outcome(), kept));
            }
        }
        if (!touched) {
            return engine.enforce(document, posture, workspaceId);
        }
        return new EnforcementResult(com.dvarahq.core.enforcement.EditApplication.apply(document, edits), edits,
                findings, joined.disposition(), joined.auditIntents());
    }

    /**
     * The part of {@code span} that falls in this stream's text, or null when it lies wholly in the carried text.
     * A span that starts in the carried text starts at the beginning of this stream's first segment instead.
     */
    private static com.dvarahq.core.enforcement.TextSpan clip(com.dvarahq.core.enforcement.TextSpan span,
            Map<com.dvarahq.core.enforcement.SegmentId, Integer> carriedLength,
            Map<com.dvarahq.core.enforcement.SegmentId, com.dvarahq.core.enforcement.SegmentId> firstNew) {
        if (carriedLength.containsKey(span.endExclusive().segment())) {
            return null;
        }
        var start = span.start().segment();
        if (!carriedLength.containsKey(start)) {
            return span;
        }
        var clipped = new com.dvarahq.core.enforcement.SegmentPosition(firstNew.get(start), 0);
        if (clipped.equals(span.endExclusive())) {
            return null;
        }
        return new com.dvarahq.core.enforcement.TextSpan(clipped, span.endExclusive());
    }

    /**
     * One upstream event, with its parsed form, its text nodes in order, and the text it holds (its text nodes and,
     * The strings in its data parts).
     */
    private record Held(A2aStreamEvent raw, Map<String, Object> tree,
                        List<A2aStreamText.TextNode> nodes, String text) {
    }

    /**
     * Enforcement tally handed to the stream-end summary.
     *
     * <p>{@code enforcedGroupCount} is the number of continuation groups that held at least one PII
     * detection; {@code piiEntityCount} is the number of detections. Two terminal states are told
     * apart without a new event type: a provider or read failure sets {@code truncated}; a client
     * cancellation reports {@code errorCode=A2A_STREAM_INTERRUPTED} with {@code truncated} false.</p>
     *
     * <p>{@code responseBytes} is the serialized size of every event read from the peer, the hop's response
     * size; {@code eventCount} is how many there were. They were one number .</p>
     */
    public record Outcome(int eventCount, int enforcedGroupCount, boolean blocked, String errorCode,
                          boolean scanIncomplete, boolean scanFailed, boolean truncated,
                          int piiEntityCount, long responseBytes) {

        /**
         * Compatibility with the eight-component outcome, before the byte total was carried: the size is not
         * known, so it is 0.
         */
        public Outcome(int eventCount, int enforcedGroupCount, boolean blocked, String errorCode,
                       boolean scanIncomplete, boolean scanFailed, boolean truncated, int piiEntityCount) {
            this(eventCount, enforcedGroupCount, blocked, errorCode, scanIncomplete, scanFailed, truncated,
                    piiEntityCount, 0L);
        }

        /** Compatibility with the seven-component outcome: the entity count is not known, so it repeats the group count. */
        public Outcome(int eventCount, int enforcedGroupCount, boolean blocked, String errorCode,
                       boolean scanIncomplete, boolean scanFailed, boolean truncated) {
            this(eventCount, enforcedGroupCount, blocked, errorCode, scanIncomplete, scanFailed,
                    truncated, enforcedGroupCount);
        }

        /** Compatibility with the pre-contract five-component outcome. */
        public Outcome(int eventCount, int enforcedGroupCount, boolean blocked, String errorCode,
                       boolean scanIncomplete) {
            this(eventCount, enforcedGroupCount, blocked, errorCode, scanIncomplete, false,
                    "A2A_UPSTREAM_TRUNCATED".equals(errorCode), enforcedGroupCount);
        }

        /** {@code scanIncomplete} false — for callers that do not construct one from a partial scan. */
        public Outcome(int eventCount, int enforcedGroupCount, boolean blocked, String errorCode) {
            this(eventCount, enforcedGroupCount, blocked, errorCode, false, false,
                    "A2A_UPSTREAM_TRUNCATED".equals(errorCode), enforcedGroupCount);
        }
    }
}

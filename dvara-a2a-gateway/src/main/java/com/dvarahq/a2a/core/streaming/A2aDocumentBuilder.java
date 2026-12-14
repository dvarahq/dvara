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

import com.dvarahq.core.enforcement.ContinuationGroup;
import com.dvarahq.core.enforcement.ContinuationGroupId;
import com.dvarahq.core.enforcement.ResponseDocument;
import com.dvarahq.core.enforcement.Segment;
import com.dvarahq.core.enforcement.SegmentId;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Turns a run of A2A events into a {@link ResponseDocument}, per the accepted contract §7.
 *
 * <h2>Identity is not grouping</h2>
 *
 * <p>{@link SegmentId} carries the event index, the JSON path to the containing {@code parts} array
 * and the part index. It is always unique and never groups — an earlier design put the event index in
 * the grouping key, which made it impossible for segments arriving in different events to be one
 * continued body, the exact opposite of what streamed deltas need.</p>
 *
 * <h2>Grouping</h2>
 *
 * <p>The key is <b>(owner kind, most-specific owner id)</b>: a message groups on {@code messageId},
 * an artifact on {@code artifactId}. {@code taskId} and {@code contextId} are <b>namespace</b> and
 * never group by themselves. A task holds many messages and artifacts; grouping on it would join
 * unrelated bodies of text and invent values at the junction, which is the same failure a sentinel
 * separator produced.</p>
 *
 * <p>The namespace qualifies <b>artifacts only</b>. An {@code artifactId} is scoped to its task, so
 * the same id under two tasks is two owners. A {@code messageId} is the message's identity on its
 * own and {@code taskId} is optional on a message event, so one message whose deltas arrive with and
 * without a {@code taskId} stays one group — qualifying it would split a body of text on a field the
 * peer may omit at will.</p>
 *
 * <p>Without an owner-specific id, <b>consecutive</b> text-bearing segments sharing a structural path
 * form a group. The path excludes the event index, or grouping across events would be impossible
 * again. Metadata-only events neither join nor terminate a group; a different text-bearing owner
 * terminates the fallback group.</p>
 *
 * <h2>Data parts</h2>
 *
 * <p>Every string inside a data part is a group of its own, one segment long. A single answer's data part is
 * scanned string by string, and a stream's is scanned the same way. Data is not streamed in deltas, so it is never
 * joined with text or with another string, and it neither joins nor ends a text group. Its segment's part index is
 * the part's index plus {@link #DATA_PART_BASE}, which no text segment reaches (a parts array that long could not be
 * held), so the two kinds can never share an id whatever keys a peer sends.</p>
 */
final class A2aDocumentBuilder {

    private record GroupBuffer(ContinuationGroupId id, List<Segment> segments) {
    }

    private A2aDocumentBuilder() {
    }

    /** One held event's parsed tree, with the index it arrived in. */
    record Event(int index, Map<String, Object> tree) {
    }

    /**
     * Retains only detector-visible text and identity for Immediate delivery. Raw event trees may
     * contain arbitrarily large metadata, and retaining them after delivery would turn a text bound
     * into an unbounded object graph. Explicit owners are merged across interleaving events and
     * structural fallback groups only across consecutive text, exactly as {@link #build(List)}
     * does; metadata-only events have no effect.
     *
     * <p>The structural run is tracked by index, as {@link #build(List)} tracks it, not by looking
     * at the last group in the list: an explicit owner that already exists is merged into its
     * earlier slot and never becomes the last group, so a last-group check let a structural run
     * survive an explicit owner arriving between two of its segments. Immediate and Deferred then
     * built different documents from the same events.</p>
     */
    static final class Accumulator {
        private final List<GroupBuffer> groups = new ArrayList<>();
        private final Map<ContinuationGroupId, Integer> explicitGroups = new LinkedHashMap<>();
        private int currentStructuralIndex = -1;
        private final int maxCharacters;
        private int characterCount;
        private boolean complete = true;

        Accumulator(int maxCharacters) {
            this.maxCharacters = maxCharacters;
        }

        void append(Event event) {
            if (!complete) {
                return;
            }
            ResponseDocument eventDocument = build(List.of(event));
            for (ContinuationGroup incoming : eventDocument.groups()) {
                List<Segment> accepted = new ArrayList<>();
                for (Segment segment : incoming.segments()) {
                    int remaining = maxCharacters - characterCount;
                    if (remaining <= 0) {
                        complete = false;
                        return;
                    }
                    String text = segment.text();
                    if (text.length() > remaining) {
                        accepted.add(new Segment(segment.id(), text.substring(0, remaining)));
                        characterCount += remaining;
                        appendGroup(incoming.id(), accepted);
                        complete = false;
                        return;
                    }
                    accepted.add(segment);
                    characterCount += text.length();
                }
                appendGroup(incoming.id(), accepted);
            }
        }

        ResponseDocument document() {
            return toDocument(groups);
        }

        boolean complete() {
            return complete;
        }

        int characterCount() {
            return characterCount;
        }

        private void appendGroup(ContinuationGroupId id, List<Segment> segments) {
            if (segments.isEmpty()) {
                return;
            }
            if (isData(segments)) {
                // A data string is its own group and leaves any text run as it was.
                groups.add(new GroupBuffer(id, new ArrayList<>(segments)));
                return;
            }
            if (explicit(id)) {
                Integer existing = explicitGroups.get(id);
                if (existing != null) {
                    groups.get(existing).segments().addAll(segments);
                } else {
                    groups.add(new GroupBuffer(id, new ArrayList<>(segments)));
                    explicitGroups.put(id, groups.size() - 1);
                }
                // Any text-bearing explicit owner terminates a structural fallback run — including
                // one merged into an EARLIER group, which is what a last-group check cannot see.
                currentStructuralIndex = -1;
                return;
            }
            if (currentStructuralIndex >= 0 && groups.get(currentStructuralIndex).id().equals(id)) {
                groups.get(currentStructuralIndex).segments().addAll(segments);
            } else {
                groups.add(new GroupBuffer(id, new ArrayList<>(segments)));
                currentStructuralIndex = groups.size() - 1;
            }
        }
    }

    static ResponseDocument build(List<Event> events) {
        List<GroupBuffer> groups = new ArrayList<>();
        Map<ContinuationGroupId, Integer> explicitGroups = new LinkedHashMap<>();
        ContinuationGroupId currentStructuralId = null;
        int currentStructuralIndex = -1;

        for (Event event : events) {
            if (event.tree() == null) {
                continue; // keep-alive: no payload, so no text and no effect on grouping
            }
            for (A2aStreamText.TextNode node : A2aStreamText.textNodes(event.tree())) {
                String text = (String) node.node().get("text");
                if (text == null || text.isEmpty()) {
                    continue;
                }
                ContinuationGroupId id = groupIdFor(event.tree(), node);
                Segment segment = new Segment(
                        new SegmentId(event.index(), node.owner(), node.partIndex()), text);
                if (explicit(id)) {
                    int index = explicitGroups.computeIfAbsent(id, ignored -> {
                        groups.add(new GroupBuffer(id, new ArrayList<>()));
                        return groups.size() - 1;
                    });
                    groups.get(index).segments().add(segment);
                    // Any text-bearing explicit owner terminates a structural fallback run.
                    currentStructuralId = null;
                    currentStructuralIndex = -1;
                } else {
                    if (!id.equals(currentStructuralId)) {
                        groups.add(new GroupBuffer(id, new ArrayList<>()));
                        currentStructuralId = id;
                        currentStructuralIndex = groups.size() - 1;
                    }
                    groups.get(currentStructuralIndex).segments().add(segment);
                }
            }
            // Each data string on its own; the text runs above are not touched.
            for (A2aStreamText.DataLeaf leaf : A2aStreamText.dataLeaves(event.tree())) {
                groups.add(new GroupBuffer(dataGroupId(event.tree(), event.index(), leaf),
                        new ArrayList<>(List.of(new Segment(dataSegmentId(event.index(), leaf), leaf.text())))));
            }
        }
        return toDocument(groups);
    }

    /** Added to a data string's part index, so its segment id is never a text segment's. */
    static final int DATA_PART_BASE = 1 << 30;

    /** The segment id of a data string: its pointer in the path, its part index past the base. */
    static SegmentId dataSegmentId(int eventIndex, A2aStreamText.DataLeaf leaf) {
        return new SegmentId(eventIndex, leaf.owner() + "#data" + leaf.pointer(), DATA_PART_BASE + leaf.partIndex());
    }

    /** True for a group {@link #build} made from a data string. */
    static boolean isData(List<Segment> segments) {
        return !segments.isEmpty() && segments.get(0).id().partIndex() >= DATA_PART_BASE;
    }

    private static ContinuationGroupId dataGroupId(Map<String, Object> tree, int eventIndex,
                                                   A2aStreamText.DataLeaf leaf) {
        return ContinuationGroupId.structural("data/" + eventIndex + "/" + leaf.owner() + "/" + leaf.partIndex()
                + leaf.pointer(), namespace(tree));
    }

    private static boolean explicit(ContinuationGroupId id) {
        return id.kind() == ContinuationGroupId.Kind.MESSAGE
                || id.kind() == ContinuationGroupId.Kind.ARTIFACT;
    }

    private static ResponseDocument toDocument(List<GroupBuffer> groups) {
        return new ResponseDocument(groups.stream()
                .map(group -> new ContinuationGroup(group.id(), group.segments()))
                .toList());
    }

    private static ContinuationGroupId groupIdFor(Map<String, Object> tree,
                                                  A2aStreamText.TextNode node) {
        String namespace = namespace(tree);

        // Owner-specific first. A broad task or context id present WITHOUT one of these does not
        // substitute — the structural fallback applies.
        String messageId = string(node.ownerObject(), "messageId");
        if (messageId != null) {
            // Unqualified on purpose: messageId is the identity, taskId is optional on a message
            // event, and one message must not split into two groups when a peer sends some deltas
            // with the task and some without.
            return new ContinuationGroupId(ContinuationGroupId.Kind.MESSAGE, messageId, "");
        }
        String artifactId = string(node.ownerObject(), "artifactId");
        if (artifactId != null) {
            return new ContinuationGroupId(ContinuationGroupId.Kind.ARTIFACT, artifactId, namespace);
        }
        return ContinuationGroupId.structural(node.owner(), namespace);
    }

    private static String namespace(Map<String, Object> tree) {
        return firstNonBlank(
                string(tree, "taskId"), string(tree, "contextId"),
                string(result(tree), "taskId"), string(result(tree), "contextId"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> result(Map<String, Object> tree) {
        return tree.get("result") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    private static String string(Map<String, Object> map, String key) {
        if (map == null) {
            return null;
        }
        Object v = map.get(key);
        return v instanceof String s && !s.isBlank() ? s : null;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null) {
                return v;
            }
        }
        return "";
    }
}

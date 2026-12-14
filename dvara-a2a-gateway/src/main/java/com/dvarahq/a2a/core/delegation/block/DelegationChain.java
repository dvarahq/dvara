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
package com.dvarahq.a2a.core.delegation.block;

import java.util.List;

/**
 * A delegation chain: blocks ordered root to leaf (design § 3).
 *
 * <p>{@link #root()} is the only block with no {@code pdig}; every later block has one. That shape is checked here
 * (reason {@code malformed}). Whether each block really links to its parent ({@code iss} equals the parent's
 * {@code sub}, {@code pdig} is the parent's digest), and whether it narrows its parent, is the verifier's: it needs the signatures checked first.
 *
 * <p>Immutable. The leaf's {@code authorization_details} and {@code aud} are the authority used on the hop.
 */
public final class DelegationChain {

    private final List<DelegationBlock> blocks;

    private DelegationChain(List<DelegationBlock> blocks) {
        this.blocks = blocks;
    }

    /** A chain of {@code blocks}, root first. */
    public static DelegationChain of(List<DelegationBlock> blocks) {
        if (blocks == null || blocks.isEmpty()) {
            throw DelegationFormatException.malformed("the chain has no blocks");
        }
        if (blocks.stream().anyMatch(java.util.Objects::isNull)) {
            throw DelegationFormatException.malformed("the chain has an empty block");
        }
        if (!blocks.getFirst().claims().isRoot()) {
            throw DelegationFormatException.malformed("the root block has a pdig");
        }
        for (int i = 1; i < blocks.size(); i++) {
            if (blocks.get(i).claims().isRoot()) {
                throw DelegationFormatException.malformed("block " + i + " has no pdig");
            }
        }
        return new DelegationChain(List.copyOf(blocks));
    }

    /** A chain of {@code blocks}, root first. */
    public static DelegationChain of(DelegationBlock... blocks) {
        return of(List.of(blocks));
    }

    /** The blocks, root first. */
    public List<DelegationBlock> blocks() {
        return blocks;
    }

    public DelegationBlock root() {
        return blocks.getFirst();
    }

    public DelegationBlock leaf() {
        return blocks.getLast();
    }

    /** The number of blocks: the depth of the delegation. */
    public int size() {
        return blocks.size();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof DelegationChain other && blocks.equals(other.blocks);
    }

    @Override
    public int hashCode() {
        return blocks.hashCode();
    }

    @Override
    public String toString() {
        return "DelegationChain" + blocks;
    }
}

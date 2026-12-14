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
package com.dvarahq.a2a.core.file;

import com.dvarahq.gateway.core.a2a.A2aPolicy;
import com.dvarahq.gateway.core.a2a.A2aPolicyRepository;
import com.dvarahq.gateway.core.a2a.A2aPolicyStatus;
import com.dvarahq.gateway.core.a2a.A2aPolicyVersion;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The A2A policies of a gateway that runs alone, from {@code gateway.yaml}. A policy has one version, the one
 * in the file: its history is that version alone.
 */
public class FileA2aPolicyRepository implements A2aPolicyRepository {

    private final Map<String, A2aPolicy> byId = new ConcurrentHashMap<>();

    public FileA2aPolicyRepository(List<A2aPolicy> policies) {
        policies.forEach(p -> byId.put(p.getId(), p));
    }

    @Override
    public Optional<A2aPolicy> findById(String id) {
        return id == null ? Optional.empty() : Optional.ofNullable(byId.get(id));
    }

    @Override
    public List<A2aPolicy> findAll() {
        return byId.values().stream().sorted(A2aPolicy.DISPLAY_ORDER).toList();
    }

    @Override
    public List<A2aPolicy> findByWorkspaceId(String workspaceId) {
        return findAll().stream().filter(p -> Objects.equals(workspaceId, p.getWorkspaceId())).toList();
    }

    @Override
    public List<A2aPolicy> findActiveForWorkspace(String workspaceId) {
        return findByWorkspaceId(workspaceId).stream().filter(p -> p.getStatus() == A2aPolicyStatus.ACTIVE).toList();
    }

    @Override
    public A2aPolicy save(A2aPolicy policy) {
        byId.put(policy.getId(), policy);
        return policy;
    }

    @Override
    public boolean deleteById(String id) {
        return id != null && byId.remove(id) != null;
    }

    @Override
    public List<A2aPolicyVersion> getVersionHistory(String policyId) {
        return findById(policyId).map(p -> List.of(version(p))).orElse(List.of());
    }

    @Override
    public Optional<A2aPolicyVersion> getVersion(String policyId, int version) {
        return findById(policyId).filter(p -> p.getVersion() == version).map(FileA2aPolicyRepository::version);
    }

    private static A2aPolicyVersion version(A2aPolicy p) {
        return new A2aPolicyVersion(p.getVersion(), p.getId(), p.getVersion(), p.getName(), p.getDescription(),
                p.getDsl(), p.getStatus(), p.getCreatedAt());
    }
}

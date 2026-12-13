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
package com.dvarahq.gateway.security.actuator;

import org.springframework.boot.actuate.endpoint.SecurityContext;
import org.springframework.boot.health.actuate.endpoint.AdditionalHealthEndpointPath;
import org.springframework.boot.health.actuate.endpoint.HealthEndpointGroup;
import org.springframework.boot.health.actuate.endpoint.HealthEndpointGroups;
import org.springframework.boot.health.actuate.endpoint.HealthEndpointGroupsPostProcessor;
import org.springframework.boot.health.actuate.endpoint.HttpCodeStatusMapper;
import org.springframework.boot.health.actuate.endpoint.StatusAggregator;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Puts {@code healthShowDetails} into the {@code readiness} health group.
 *
 * <p>The group's membership is configured in each application's YAML — the gateway's readiness group
 * is {@code readinessState,gatewayReadiness} — and that file must not have to name an indicator this
 * module provides. So the module adds itself, the same way {@code BundleReadinessGroup} does: the
 * readiness group is wrapped so it also counts this indicator as a member, and every other group is
 * handed back untouched.
 *
 * <p>Joining the group is what makes the refusal reach the kubelet. An indicator outside it is
 * evaluated for {@code /actuator/health} and ignored by {@code /actuator/health/readiness}, which is
 * the probe Kubernetes actually reads — so it would report the problem on the one endpoint nobody
 * routes on and stay silent on the one that decides whether the pod takes traffic.
 */
public final class HealthShowDetailsReadinessGroup implements HealthEndpointGroupsPostProcessor {

    static final String GROUP = "readiness";

    @Override
    public HealthEndpointGroups postProcessHealthEndpointGroups(HealthEndpointGroups groups) {
        HealthEndpointGroup readiness = groups.get(GROUP);
        if (readiness == null) {
            return groups;
        }
        Map<String, HealthEndpointGroup> all = new LinkedHashMap<>();
        for (String name : groups.getNames()) {
            all.put(name, GROUP.equals(name) ? new IncludingShowDetails(readiness) : groups.get(name));
        }
        return HealthEndpointGroups.of(groups.getPrimary(), all);
    }

    private record IncludingShowDetails(HealthEndpointGroup delegate) implements HealthEndpointGroup {
        @Override
        public boolean isMember(String name) {
            return HealthShowDetailsIndicator.NAME.equals(name) || delegate.isMember(name);
        }

        @Override
        public boolean showComponents(SecurityContext securityContext) {
            return delegate.showComponents(securityContext);
        }

        @Override
        public boolean showDetails(SecurityContext securityContext) {
            return delegate.showDetails(securityContext);
        }

        @Override
        public StatusAggregator getStatusAggregator() {
            return delegate.getStatusAggregator();
        }

        @Override
        public HttpCodeStatusMapper getHttpCodeStatusMapper() {
            return delegate.getHttpCodeStatusMapper();
        }

        @Override
        public AdditionalHealthEndpointPath getAdditionalPath() {
            return delegate.getAdditionalPath();
        }
    }
}

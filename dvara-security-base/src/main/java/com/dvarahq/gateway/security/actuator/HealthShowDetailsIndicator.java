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

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.core.env.Environment;

import java.util.List;

/**
 * Readiness is DOWN for as long as {@code show-details} would leak health detail anonymously.
 *
 * <p><b>Why this exists when a startup guard already does the detection.</b> Because the guard's
 * refusal never took effect. {@link HealthShowDetailsStartupGuard} publishes
 * {@code REFUSING_TRAFFIC} from an {@code ApplicationReadyEvent} listener, and Spring Boot's
 * {@code EventPublishingRunListener.ready()} is two statements:
 *
 * <pre>
 *   context.publishEvent(new ApplicationReadyEvent(...));            // the guard runs here
 *   AvailabilityChangeEvent.publish(context, ACCEPTING_TRAFFIC);     // ...and this undoes it
 * </pre>
 *
 * <p>So the pod logged <em>REFUSING TRAFFIC</em>, reported {@code 200 UP}, joined the load balancer
 * and served the anonymous breakdown the guard exists to prevent. Measured on 1.8.0-rc2: 40
 * readiness responses, never once not-200, while {@code GET /actuator/health} returned every
 * component's details to a caller with no credentials.
 *
 * <p><b>This is the same correction {@code BundleReadinessIndicator} needed for the same cause.</b>
 * That class's javadoc records both failed attempts — the listener, and then a listener on Boot's
 * <em>second</em> event, which loses because the correction is published inside Boot's own dispatch
 * and Boot's {@code ACCEPTING_TRAFFIC} is recorded last. What works is a health indicator in the
 * readiness group, evaluated per probe rather than once at startup. A probe cannot be overwritten by
 * a later instruction because there is no later instruction: it is asked, and it answers.
 *
 * <p><b>It reads the Environment on every probe, deliberately.</b> The settings are fixed at boot,
 * so caching the verdict would be equivalent — and would reintroduce exactly the decide-once shape
 * that failed here twice. The read is a handful of property lookups against an already-resolved
 * Environment, on a path called once a second by a kubelet.
 *
 * <p><b>{@code OUT_OF_SERVICE}, not {@code DOWN}.</b> Nothing is broken: the process is healthy and
 * would serve correctly. It is being deliberately held out of rotation until an operator corrects a
 * setting, which is what that status means — and the readiness group maps both to a non-200 anyway,
 * so the probe behaves identically while the word stays accurate.
 */
public final class HealthShowDetailsIndicator implements HealthIndicator {

    /** The bean name, and therefore the component name the readiness group must admit. */
    static final String NAME = "healthShowDetails";

    private final Environment environment;

    public HealthShowDetailsIndicator(Environment environment) {
        this.environment = environment;
    }

    @Override
    public Health health() {
        List<String> unsafe = HealthShowDetailsSettings.unsafe(environment);
        if (unsafe.isEmpty()) {
            return Health.up().build();
        }
        return Health.outOfService()
                .withDetail("reason", "health details would be exposed anonymously")
                .withDetail("unsafe", unsafe)
                .withDetail("detail", HealthShowDetailsSettings.reason(unsafe))
                .build();
    }
}

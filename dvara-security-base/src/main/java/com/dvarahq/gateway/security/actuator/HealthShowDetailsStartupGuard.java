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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.Environment;

import java.util.List;

/**
 * Boot-time guardrail for {@code management.endpoint.health.show-details}.
 *
 * <p>The actuator chain in {@link ActuatorSecurityAutoConfiguration} makes
 * {@code /actuator/health} {@code permitAll} — under the default {@code when-authorized} show-details
 * setting, anonymous callers see only {@code {"status":"UP"|"DOWN"}}; that's not a leak. But if an
 * operator flips {@code show-details: always}, suddenly every per-indicator JSON (cluster
 * state, DB pool internals, custom {@code gatewayReadiness} breakdown) is exposed anonymously.
 *
 * <p><b>Every health group is checked too.</b> A group carries its own
 * {@code management.endpoint.health.group.<name>.show-details}, which wins over the endpoint value,
 * and {@code /actuator/health/readiness} and {@code /liveness} are as open as
 * {@code /actuator/health}. The detection lives in {@link HealthShowDetailsSettings} so that this
 * class and the indicator below cannot disagree about what counts as unsafe.
 *
 * <h2>This class no longer decides readiness — {@link HealthShowDetailsIndicator} does</h2>
 *
 * <p><b>Publishing {@code REFUSING_TRAFFIC} from an {@link ApplicationReadyEvent} listener does not
 * work, and that is all this class used to do.</b> Spring Boot's
 * {@code EventPublishingRunListener.ready()} is two statements:
 *
 * <pre>
 *   context.publishEvent(new ApplicationReadyEvent(...));            // this listener runs here
 *   AvailabilityChangeEvent.publish(context, ACCEPTING_TRAFFIC);     // ...and this undoes it
 * </pre>
 *
 * <p>So the refusal was overwritten one instruction later, every time. Measured on 1.8.0-rc2 with
 * {@code MANAGEMENT_ENDPOINT_HEALTH_SHOW_DETAILS=always}: this ERROR logged exactly once, readiness
 * answered {@code 200 UP} on all 40 probes, the container stayed {@code healthy}, and
 * {@code GET /actuator/health} served every component's details to a caller with no credentials —
 * the single thing the guard exists to prevent. The detection half was closed first; the refusal half
 * had never worked.
 *
 * <p>{@code BundleReadinessGuard} hit precisely this and its javadoc records the whole diagnosis,
 * including that correcting it from a listener on Boot's <em>second</em> event fails too: that
 * correction is published inside Boot's own dispatch, so {@code ApplicationAvailabilityBean} records
 * it first and Boot's {@code ACCEPTING_TRAFFIC} last. The fix there, and here, is a health indicator
 * in the readiness group, evaluated per probe.
 *
 * <p><b>Why the tests stayed green.</b> {@code HealthShowDetailsStartupGuardTest} drives a real
 * context, calls this listener and asserts a recorder saw {@code REFUSING_TRAFFIC} — which it does.
 * What no test reproduced was Boot's next statement, or the probe. A test of a mechanism is not a
 * test of the system it sits in; {@code HealthShowDetailsIndicatorTest} now asserts the answer the
 * kubelet actually gets.
 *
 * <p><b>What remains here is the log line, and it earns its place.</b> The indicator explains itself
 * only to whoever queries the probe; this states the cause once, at startup, in the place an
 * operator reads after a deployment stalls. The availability event is kept as advisory — it keeps
 * {@code ApplicationAvailability} truthful for anything reading it directly — and is explicitly not
 * what the kubelet sees. <b>Do not move the refusal back here.</b>
 */
public class HealthShowDetailsStartupGuard implements ApplicationListener<ApplicationReadyEvent> {

    private static final Logger log = LoggerFactory.getLogger(HealthShowDetailsStartupGuard.class);

    @Override
    public void onApplicationEvent(ApplicationReadyEvent event) {
        Environment env = event.getApplicationContext().getEnvironment();
        List<String> unsafe = HealthShowDetailsSettings.unsafe(env);
        if (unsafe.isEmpty()) {
            return;
        }

        log.error("REFUSING TRAFFIC: {}", HealthShowDetailsSettings.reason(unsafe));

        // Advisory only. Boot publishes ACCEPTING_TRAFFIC on the instruction after this event, so
        // this does not hold the pod out of rotation and never did — HealthShowDetailsIndicator is
        // what the readiness probe asks. Kept so ApplicationAvailability agrees with the log.
        AvailabilityChangeEvent.publish(event.getApplicationContext(), ReadinessState.REFUSING_TRAFFIC);
    }
}

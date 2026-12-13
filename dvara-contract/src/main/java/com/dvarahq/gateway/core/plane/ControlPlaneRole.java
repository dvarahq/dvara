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
package com.dvarahq.gateway.core.plane;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Whether this application is the control plane, and may therefore run the maintenance jobs that
 * mutate rows nobody's request asked to change.
 *
 * <h2>The problem this answers</h2>
 *
 * <p>{@code PersistenceAutoConfiguration} is shared by every app with a datasource, so the
 * maintenance jobs — credential grace expiry, MCP and A2A approval orphan sweeps, PII key retention,
 * personal-access-token expiry, and an audit retention prune since deleted
 * — used to register on the gateway (then three servers, now one) as well as
 * on the control plane. Every one is a control-plane responsibility, and none needs to be beside the
 * request path.
 *
 * <p>Three consequences, and the last two are the ones that bite:
 *
 * <ul>
 *   <li><b>The fleet raced itself.</b> Four gateway replicas plus the control plane meant five processes
 *       running the same sweep over the same rows on the same interval. Harmless only because each
 *       sweep happens to be idempotent — a property nobody chose, and one the audit-retention
 *       {@code DELETE} was relying on across the whole fleet.</li>
 *   <li><b>A data-plane pod held {@code DELETE} on {@code audit_events}</b>, purely to run a
 *       retention prune, since deleted. An attached pod still <em>holds</em> that privilege — it
 *       connects as the database owner, with no least-privilege role to withhold it — but it no longer <em>runs</em> the job that uses it. The exposure
 *       matters because this is the most exposed process in the deployment: the one that also
 *       carries every workspace's provider credentials and PII DEKs.</li>
 *   <li><b>And it held write access to {@code personal_access_tokens}</b>, to expire them. Those are
 *       credentials for the <em>admin</em> API. The data plane is meant to have no access to that table at
 *       all, so a gateway pod was holding write access to the credential store an attacker reaching
 *       that pod would most want, for a job with no bearing on serving a request.</li>
 * </ul>
 *
 * <h2>Why a build-time marker rather than a property</h2>
 *
 * <p>The same mechanism as {@code META-INF/dvara/community-boot.marker}, since deleted: a
 * marker, so a deployment environment variable could not change how an application boots. Here the
 * stake is that whether a process runs destructive sweeps
 * should not be operator-flippable, because getting it wrong is silent and the blast radius is the
 * audit trail.
 *
 * <p>A property is also wrong because it has no defensible default. Default-on changes nothing.
 * Default-off silently stops retention on an install that has no the control plane — and a retention job
 * that has stopped is invisible until a table is far larger than anyone intended.
 *
 * <p><b>The marker travels with the artifact, not the environment</b>, which is what makes this a
 * property of the image rather than of a values file someone can copy wrong.
 */
public final class ControlPlaneRole {

    private static final Logger log = LoggerFactory.getLogger(ControlPlaneRole.class);

    /** Shipped by the control plane only. Absent from every data-plane app, deliberately. */
    public static final String MARKER = "META-INF/dvara/control-plane.marker";

    private static volatile Boolean cached;

    private ControlPlaneRole() {}

    /**
     * True when this application is the control plane.
     *
     * <p>Resolved from the classpath once and cached — it cannot change within a JVM, and the
     * schedulers ask at bean-definition time where a repeated classpath scan would be wasted work.
     */
    public static boolean isControlPlane() {
        Boolean known = cached;
        if (known == null) {
            known = ControlPlaneRole.class.getClassLoader().getResource(MARKER) != null;
            cached = known;
        }
        return known;
    }

    /**
     * Says out loud what this process will and will not maintain.
     *
     * <p>Called once from {@code PersistenceAutoConfiguration}. Worth a log line rather than silence
     * because the interesting case is the one nobody deployed on purpose: an install running only
     * data-plane apps against a database, where the sweeps now run <em>nowhere</em>. Retention
     * quietly not happening is exactly the failure this programme keeps finding, so it is named at
     * startup instead of being discovered from a table size months later.
     */
    public static void logPosture() {
        if (isControlPlane()) {
            log.info("Control-plane maintenance jobs are active on this application: credential "
                    + "grace expiry, MCP and A2A approval sweeps, audit retention, PII key "
                    + "retention, PAT expiry.");
        } else {
            log.info("Control-plane maintenance jobs are NOT run by this application — they "
                    + "belong to the control plane, which must be deployed against the same database. "
                    + "Without a control plane, credential grace expiry, approval orphan sweeps, audit "
                    + "retention, PII key retention and PAT expiry do not run anywhere.");
        }
    }

    /** Test seam. Production code never calls this; the marker is fixed for a JVM's lifetime. */
    public static void resetForTest() {
        cached = null;
    }
}

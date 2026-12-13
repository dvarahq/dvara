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
package com.dvarahq.mcp.core;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Matches on an app that is <em>not</em> the control plane — i.e. everywhere the MCP governance
 * chain should actually run.
 *
 * <p><b>Why this exists.</b> This module is now on the control plane's classpath, so
 * that the tool catalog can be populated by the process that owns the database. Without a gate
 * that would also start the entire MCP <em>data-plane</em> chain — filters, routing, the proxy
 * service, the session tracker — inside the control plane, where no controller serves
 * {@code /mcp/**} and nothing would ever call it. Registering a governance chain in a process
 * that cannot use it is how a bean graph becomes something nobody can reason about.</p>
 *
 * <p><b>Why a classpath marker rather than a property.</b> Same reasoning as
 * {@code META-INF/dvara/community-boot.marker} and {@code control-plane.marker}:
 * whether a process is a data plane is a property of the <em>image</em>, not of an environment
 * variable someone can set on the wrong workload. A property would also default badly in both
 * directions.</p>
 *
 * <p><b>It reads the control-plane marker, and deliberately does not define a second one.</b>
 * "Data plane" is defined here as "not the control plane", so there is exactly one marker to keep
 * correct. A dedicated {@code mcp-data-plane.marker} would have to be added to every future MCP
 * data-plane app, and the failure mode of forgetting it is silent: the chain simply does not
 * register and every call falls through to the NoOp.</p>
 *
 * <p>The duplication of the marker path with
 * {@code ControlPlaneRole} is intentional and is three lines. The alternative is a dependency on the
 * persistence layer, a much heavier module, pulled in for a classpath-resource lookup.</p>
 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Conditional(ConditionalOnMcpDataPlane.McpDataPlaneCondition.class)
public @interface ConditionalOnMcpDataPlane {

    class McpDataPlaneCondition implements Condition {

        /** Shipped by the control plane only — see {@code ControlPlaneRole.MARKER}. */
        static final String CONTROL_PLANE_MARKER = "META-INF/dvara/control-plane.marker";

        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            ClassLoader loader = context.getClassLoader() != null
                    ? context.getClassLoader() : getClass().getClassLoader();
            return loader.getResource(CONTROL_PLANE_MARKER) == null;
        }
    }
}

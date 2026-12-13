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
 * Registers a bean only on a data-plane application — the exact inverse of
 * {@link ConditionalOnControlPlane}.
 *
 * <p>"Data plane" means any application <em>without</em> {@code META-INF/dvara/control-plane.marker}
 * on its classpath: the gateway, which serves the LLM, MCP and A2A planes, and any other
 * application that is not the control plane.
 *
 * <p>Deliberately defined as the inverse of the same marker rather than as a second marker of its
 * own. Two independent markers can disagree — an app could carry both, or neither — and the states
 * that produces are exactly the ones nobody tests.
 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Conditional(ConditionalOnDataPlane.DataPlaneCondition.class)
public @interface ConditionalOnDataPlane {

    class DataPlaneCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return !ControlPlaneRole.isControlPlane();
        }
    }
}

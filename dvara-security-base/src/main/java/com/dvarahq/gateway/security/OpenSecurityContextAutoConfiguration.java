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
package com.dvarahq.gateway.security;

import com.dvarahq.core.security.SecurityContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * Who is acting, on a gateway with only the open modules: the caller from the Spring Security principal,
 * a JWT read with the default claims ({@link IdentityClaims#DEFAULT}). It is primary over the open anonymous
 * context. An application that declares the same bean first, with the claims of its own OIDC settings, wins; this
 * one then backs off.
 */
@AutoConfiguration
public class OpenSecurityContextAutoConfiguration {

    @Bean
    @Primary
    @ConditionalOnMissingBean(name = "springSecurityContext")
    SecurityContext springSecurityContext(ObjectProvider<PrincipalIdentityResolver> identityResolvers) {
        return new SpringSecurityContext(IdentityClaims.DEFAULT, () -> identityResolvers.orderedStream().toList());
    }
}

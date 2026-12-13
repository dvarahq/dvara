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
package com.dvarahq.gateway.core.cost;


import java.util.List;
import java.util.Optional;

/**
 * Hand-entered model prices: none. A price is set only on the install's model list and
 * reaches every reader through the model catalogue, so the readers that used to consult hand entries first get
 * {@link #NONE}: it holds nothing and refuses a write. The interface stays so their signatures and the order they
 * apply (a hand entry, then the catalogue) need no change.
 */
public interface ModelPricingRepository {

    /** Why a write is refused. */
    String SET_ON_MODEL_LIST = "Prices are set on each provider's Models page (the model list), not entered by hand.";

    /** No hand-entered prices: reads find nothing, writes are refused. */
    ModelPricingRepository NONE = new ModelPricingRepository() {
        @Override
        public ModelPricing save(ModelPricing pricing) {
            throw new UnsupportedOperationException(SET_ON_MODEL_LIST);
        }

        @Override
        public Optional<ModelPricing> findById(String id) {
            return Optional.empty();
        }

        @Override
        public List<ModelPricing> findAll() {
            return List.of();
        }

        @Override
        public List<ModelPricing> findByProvider(String provider) {
            return List.of();
        }

        @Override
        public boolean deleteById(String id) {
            return false;
        }
    };


    ModelPricing save(ModelPricing pricing);

    Optional<ModelPricing> findById(String id);

    List<ModelPricing> findAll();

    List<ModelPricing> findByProvider(String provider);

    boolean deleteById(String id);
}
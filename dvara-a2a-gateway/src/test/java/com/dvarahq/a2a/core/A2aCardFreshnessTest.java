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
package com.dvarahq.a2a.core;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

import static org.assertj.core.api.Assertions.assertThat;

/** A peer's caching headers, read and bounded (A2A v1.0.1 §8.6.2, RFC 9111 §4.2.1). */
class A2aCardFreshnessTest {

    private static HttpHeaders headers(String... nameValue) {
        HttpHeaders h = new HttpHeaders();
        for (int i = 0; i < nameValue.length; i += 2) {
            h.add(nameValue[i], nameValue[i + 1]);
        }
        return h;
    }

    @Test
    void maxAgeInsideTheBoundsIsKept() {
        A2aCardFreshness.Lifetime l = A2aCardFreshness.of(headers("Cache-Control", "public, max-age=600"), 3600, 30, 3600);
        assertThat(l.seconds()).isEqualTo(600);
        assertThat(l.fromPeer()).isTrue();
        assertThat(l.store()).isTrue();
    }

    @Test
    void ageIsTakenOffTheMaxAge() {
        assertThat(A2aCardFreshness.of(headers("Cache-Control", "max-age=600", "Age", "100"), 3600, 30, 3600).seconds())
                .isEqualTo(500);
    }

    @Test
    void aHostileMaxAgeIsCutToTheCeiling() {
        assertThat(A2aCardFreshness.of(headers("Cache-Control", "max-age=2592000"), 3600, 30, 3600).seconds())
                .isEqualTo(3600);
    }

    @Test
    void maxAgeZeroNoCacheAndNoStoreAreRaisedToTheFloor() {
        assertThat(A2aCardFreshness.of(headers("Cache-Control", "max-age=0"), 3600, 30, 3600).seconds()).isEqualTo(30);
        assertThat(A2aCardFreshness.of(headers("Cache-Control", "no-cache, max-age=600"), 3600, 30, 3600).seconds())
                .isEqualTo(30);
        A2aCardFreshness.Lifetime noStore = A2aCardFreshness.of(headers("Cache-Control", "no-store"), 3600, 30, 3600);
        assertThat(noStore.seconds()).isEqualTo(30);
        assertThat(noStore.store()).isFalse();
    }

    @Test
    void anUnreadableMaxAgeCountsAsExpired() {
        assertThat(A2aCardFreshness.of(headers("Cache-Control", "max-age=soon"), 3600, 30, 3600).seconds())
                .isEqualTo(30);
    }

    @Test
    void expiresLessDateIsUsedWhenThereIsNoMaxAge() {
        ZonedDateTime date = ZonedDateTime.of(2026, 10, 9, 12, 0, 0, 0, ZoneOffset.UTC);
        HttpHeaders h = headers("Date", DateTimeFormatter.RFC_1123_DATE_TIME.format(date),
                "Expires", DateTimeFormatter.RFC_1123_DATE_TIME.format(date.plusSeconds(900)));
        assertThat(A2aCardFreshness.of(h, 3600, 30, 3600).seconds()).isEqualTo(900);
        assertThat(A2aCardFreshness.of(headers("Expires", "0"), 3600, 30, 3600).seconds()).isEqualTo(30);
    }

    @Test
    void noHeadersGiveTheConfiguredDefaultCutToTheCeiling() {
        A2aCardFreshness.Lifetime l = A2aCardFreshness.of(new HttpHeaders(), 3600, 30, 3600);
        assertThat(l.seconds()).isEqualTo(3600);
        assertThat(l.fromPeer()).isFalse();
        assertThat(A2aCardFreshness.of(new HttpHeaders(), 7200, 30, 1800).seconds()).isEqualTo(1800);
    }

    @Test
    void theFloorNeverExceedsTheCeiling() {
        assertThat(A2aCardFreshness.of(headers("Cache-Control", "max-age=0"), 3600, 600, 60).seconds()).isEqualTo(60);
    }
}

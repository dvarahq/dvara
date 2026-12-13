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
package com.dvarahq.gateway.core.aws;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The time a signature carries, per upstream host.
 *
 * <p>AWS refuses a signature more than about five minutes from its own clock. The gateway's clock is the operator's to
 * keep right, so a signature normally carries it. When an upstream refuses a request (401 or 403) and its {@code Date}
 * header is more than {@link #THRESHOLD} from the gateway's clock, the difference is kept for that host, at most
 * {@link #MAX_OFFSET} either way, and later signatures for that host use it. The refused call is not sent again: a tool
 * call or an agent hop may already have had an effect. One host's answer never moves another host's time.
 */
public class AwsClockSkew {

    private static final Logger log = LoggerFactory.getLogger(AwsClockSkew.class);

    /** A difference smaller than this is left alone. */
    static final Duration THRESHOLD = Duration.ofMinutes(4);

    /** The largest offset kept. */
    static final Duration MAX_OFFSET = Duration.ofMinutes(15);

    private final Clock clock;
    private final Map<String, Duration> offsets = new ConcurrentHashMap<>();

    public AwsClockSkew() {
        this(Clock.systemUTC());
    }

    public AwsClockSkew(Clock clock) {
        this.clock = clock;
    }

    /** The time to sign a request to {@code host} with. */
    public Instant now(String host) {
        Duration offset = host == null ? null : offsets.get(host.toLowerCase(Locale.ROOT));
        return offset == null ? clock.instant() : clock.instant().plus(offset);
    }

    /**
     * Reads an answer from {@code host}: on a 401 or 403 whose {@code Date} is far from the gateway's clock, the
     * difference is kept for that host. Any other answer from the host clears what was kept once the clocks agree.
     */
    public void observe(String host, int status, String dateHeader) {
        if (host == null || dateHeader == null || dateHeader.isBlank()) {
            return;
        }
        Instant theirs;
        try {
            theirs = ZonedDateTime.parse(dateHeader.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        } catch (RuntimeException e) {
            return;
        }
        String key = host.toLowerCase(Locale.ROOT);
        Duration difference = Duration.between(clock.instant(), theirs);
        if (difference.abs().compareTo(THRESHOLD) < 0) {
            if (status < 400) {
                offsets.remove(key);
            }
            return;
        }
        if (status != 401 && status != 403) {
            return;
        }
        Duration kept = difference.isNegative()
                ? (difference.compareTo(MAX_OFFSET.negated()) < 0 ? MAX_OFFSET.negated() : difference)
                : (difference.compareTo(MAX_OFFSET) > 0 ? MAX_OFFSET : difference);
        Duration previous = offsets.put(key, kept);
        if (previous == null || !previous.equals(kept)) {
            log.warn("AWS signature clock skew: host={} offset_seconds={} (the gateway's clock differs from the "
                    + "upstream's; later signatures for this host use the upstream's time)", host, kept.toSeconds());
        }
    }

    /** For tests and the evidence record: the offset kept for a host, or zero. */
    public Duration offset(String host) {
        return host == null ? Duration.ZERO : offsets.getOrDefault(host.toLowerCase(Locale.ROOT), Duration.ZERO);
    }
}

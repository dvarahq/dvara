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
package com.dvarahq.a2a.core.tls;

import com.dvarahq.gateway.core.net.ClientCertificate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Reading a client certificate and key from one credential value: PEM in either key form, PEM pasted into a
 * one-line field, PKCS12 without a password; and every way a credential is not a usable certificate, named by a
 * reason that never echoes the content.
 */
class ClientCertificateTest {

    private static TestPki.Issued ca;

    @BeforeAll
    static void makeCa() throws Exception {
        ca = TestPki.ca("Client CA");
    }

    @Test
    void pemWithAPkcs8KeyIsReadLeafFirstWithItsSha256() throws Exception {
        TestPki.Issued leaf = TestPki.leaf("gw", ca);
        // the chain is given CA first: the leaf is found by its key, not its place
        ClientCertificate cert = ClientCertificate.parse(TestPki.pem(leaf.keys().getPrivate(), ca.cert(), leaf.cert()));

        assertThat(cert.subject()).isEqualTo("CN=gw");
        assertThat(cert.chain()).hasSize(2);
        assertThat(cert.sha256()).isEqualTo(
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(leaf.cert().getEncoded())));
        assertThat(cert.toString()).contains(cert.sha256()).doesNotContain("PRIVATE");
        assertThat(cert.keyManagers()).isNotEmpty();
    }

    @Test
    void anRsaKeyInItsTraditionalFormIsRead() throws Exception {
        KeyPair rsa = TestPki.rsa();
        TestPki.Issued leaf = TestPki.leaf("gw-rsa", rsa, ca, null, Instant.now().minusSeconds(60),
                Instant.now().plus(Duration.ofDays(1)));
        String pem = TestPki.pem(null, leaf.cert()) + TestPki.traditionalKeyPem(rsa);
        assertThat(pem).contains("BEGIN RSA PRIVATE KEY");

        assertThat(ClientCertificate.parse(pem).subject()).isEqualTo("CN=gw-rsa");
    }

    @Test
    void pemWhoseLineBreaksWereLostIsRead() throws Exception {
        TestPki.Issued leaf = TestPki.leaf("gw", ca);
        String oneLine = TestPki.pem(leaf.keys().getPrivate(), leaf.cert()).replace("\n", "");

        assertThat(ClientCertificate.parse(oneLine).subject()).isEqualTo("CN=gw");
    }

    @Test
    void aPkcs12FileWithoutAPasswordIsRead() throws Exception {
        TestPki.Issued leaf = TestPki.leaf("gw-p12", ca);

        ClientCertificate cert = ClientCertificate.parse(
                TestPki.pkcs12(leaf.keys().getPrivate(), null, leaf.cert(), ca.cert()));

        assertThat(cert.subject()).isEqualTo("CN=gw-p12");
        assertThat(cert.chain()).hasSize(2);
    }

    @Test
    void aPasswordProtectedPkcs12FileIsRefused() throws Exception {
        TestPki.Issued leaf = TestPki.leaf("gw-p12", ca);
        String p12 = TestPki.pkcs12(leaf.keys().getPrivate(), "changeit".toCharArray(), leaf.cert());

        assertThatThrownBy(() -> ClientCertificate.parse(p12)).isInstanceOf(ClientCertificate.Invalid.class)
                .extracting(e -> ((ClientCertificate.Invalid) e).reason()).isEqualTo("unreadable");
    }

    @Test
    void eachUnusableCredentialIsNamedByItsReason() throws Exception {
        TestPki.Issued leaf = TestPki.leaf("gw", ca);
        String certOnly = TestPki.pem(null, leaf.cert());
        String keyOnly = TestPki.pem(leaf.keys().getPrivate());
        String otherKey = TestPki.pem(TestPki.ec().getPrivate(), leaf.cert());
        String encrypted = TestPki.pem(null, leaf.cert()) + TestPki.block("ENCRYPTED PRIVATE KEY", new byte[] {1, 2});

        assertThat(reason(certOnly)).isEqualTo("no_private_key");
        assertThat(reason(keyOnly)).isEqualTo("no_certificate");
        assertThat(reason(otherKey)).isEqualTo("key_mismatch");
        assertThat(reason(encrypted)).isEqualTo("unsupported_key");
        assertThat(reason("a plain api key")).isEqualTo("unreadable");
        assertThat(reason("")).isEqualTo("no_certificate");
    }

    @Test
    void validityIsReadFromTheLeaf() throws Exception {
        Instant until = Instant.now().plus(Duration.ofDays(10));
        TestPki.Issued leaf = TestPki.leaf("gw", TestPki.ec(), ca, null, Instant.now().minusSeconds(60), until);
        ClientCertificate cert = ClientCertificate.parse(TestPki.pem(leaf.keys().getPrivate(), leaf.cert()));

        assertThat(cert.expiresWithin(Duration.ofDays(30), Instant.now())).isTrue();
        assertThat(cert.expiresWithin(Duration.ofDays(5), Instant.now())).isFalse();
        assertThat(cert.isOutsideValidity(Instant.now())).isFalse();
        assertThat(cert.isOutsideValidity(until.plusSeconds(5))).isTrue();
    }

    private static String reason(String value) {
        try {
            ClientCertificate.parse(value);
            throw new AssertionError("parsed: " + value);
        } catch (ClientCertificate.Invalid e) {
            assertThat(e.getMessage()).doesNotContain("MII");
            return e.reason();
        }
    }
}

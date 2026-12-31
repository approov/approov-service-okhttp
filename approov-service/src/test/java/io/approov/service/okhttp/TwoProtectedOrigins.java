//
// MIT License
//
// Copyright (c) 2016-present, Approov Ltd.
//
// Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files
// (the "Software"), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge,
// publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so,
// subject to the following conditions:
//
// The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.
//
// THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF
// MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR
// ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH
// THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
package io.approov.service.okhttp;

import android.content.Context;

import androidx.test.core.app.ApplicationProvider;

import io.approov.mocksdk.testing.AttesterProxyController;

import java.net.InetAddress;
import java.util.UUID;

import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.tls.HandshakeCertificates;
import okhttp3.tls.HeldCertificate;

/**
 * Two local HTTPS origins that Approov both protects, with no pins (OS trust): {@code a} on localhost and {@code b}
 * on 127.0.0.1. Each origin gets a token of its own. Secure strings are set as {@code key: value} pairs. For a host
 * that is not an Approov API domain, use TwoOriginFixture.
 */
final class TwoProtectedOrigins {
    static final String CONFIG = LocalHttpsFixture.CONFIG;
    static final String TOKEN_A = "token-for-host-a";
    static final String TOKEN_B = "token-for-host-b";

    final Context context = ApplicationProvider.getApplicationContext();
    final MockWebServer a = new MockWebServer();
    final MockWebServer b = new MockWebServer();
    private final HandshakeCertificates clientHandshake;

    TwoProtectedOrigins(String... secureStrings) throws Exception {
        HeldCertificate certificate = new HeldCertificate.Builder()
                .addSubjectAlternativeName("localhost")
                .addSubjectAlternativeName("127.0.0.1")
                .build();
        HandshakeCertificates serverHandshake = new HandshakeCertificates.Builder()
                .heldCertificate(certificate)
                .build();
        a.useHttps(serverHandshake.sslSocketFactory(), false);
        a.start(InetAddress.getByName("localhost"), 0);
        b.useHttps(serverHandshake.sslSocketFactory(), false);
        b.start(InetAddress.getByName("127.0.0.1"), 0);
        clientHandshake = new HandshakeCertificates.Builder()
                .addTrustedCertificate(certificate.certificate())
                .build();

        StringBuilder strings = new StringBuilder();
        for (int i = 0; i + 1 < secureStrings.length; i += 2) {
            if (strings.length() > 0)
                strings.append(", ");
            strings.append('"').append(secureStrings[i]).append("\": \"").append(secureStrings[i + 1]).append('"');
        }
        String name = "two-protected-" + UUID.randomUUID();
        AttesterProxyController.resetSdkForTesting();
        AttesterProxyController.reset();
        AttesterProxyController.loadScenarioJson("{\"activeCase\": \"" + name + "\", \"cases\": {\"" + name + "\": {"
                + "\"protectedDomains\": [\"localhost\", \"127.0.0.1\"],"
                + "\"pins\": {\"public-key-sha256\": {\"localhost\": [], \"127.0.0.1\": []}},"
                + "\"fetchApproovToken\": ["
                + "{\"urlRegex\": \"https://localhost:.*\", \"token\": \"" + TOKEN_A + "\"},"
                + "{\"urlRegex\": \"https://127.0.0.1:.*\", \"token\": \"" + TOKEN_B + "\"}],"
                + "\"initialSecureStrings\": {" + strings + "}}}}");
    }

    /** A URL on origin b, named by its IP address: MockWebServer names every server "localhost". */
    HttpUrl bUrl(String path) {
        return b.url(path).newBuilder().host("127.0.0.1").build();
    }

    /** A builder whose TLS trusts every local server, as OS trust would. */
    OkHttpClient.Builder trustingBuilder() {
        return new OkHttpClient.Builder()
                .sslSocketFactory(clientHandshake.sslSocketFactory(), clientHandshake.trustManager());
    }

    /** Initializes the package with Approov protection enabled. */
    void initialize() {
        ApproovService.initialize(context, CONFIG);
    }

    /** Makes the next fetch of the given SDK operation return the given status. */
    static void nextStatus(String operation, String status) {
        AttesterProxyController.setNextAttestationDirectiveJson("{\"operation\": \"" + operation
                + "\", \"response\": {\"status\": \"" + status + "\"}}");
    }

    void shutdown() throws Exception {
        a.shutdown();
        b.shutdown();
        AttesterProxyController.reset();
    }
}

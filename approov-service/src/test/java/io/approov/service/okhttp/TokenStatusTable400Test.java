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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import io.approov.mocksdk.testing.AttesterProxyController;
import io.approov.sdk.Approov;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * One table per request policy, with one row for each token fetch status, for a request to an Approov API domain
 * over https that carries a header placeholder and a query placeholder. Each row says whether the request is
 * delivered, and what it carries: the token, status, trace and signature headers, and the placeholders.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class TokenStatusTable400Test {
    private static final String PLACEHOLDER = "api-key-placeholder";
    private static final String SECRET = "real-api-key-value";

    // what a row expects
    private static final String TOKEN = "token";              // the token, status, trace, signatures, secrets
    private static final String SECRETS = "secrets only";     // secure strings, and no Approov header
    private static final String UNTOUCHED = "untouched";      // nothing added, placeholders left
    private static final String EMPTY = "empty token";        // empty token, status, trace, signatures, no secrets
    private static final String NETWORK = "ApproovNetworkException";
    private static final String REJECTION = "ApproovRejectionException";
    private static final String STATUS = "ApproovFetchStatusException";

    private static final String[][] ALWAYS_PROCEED = {
            {"SUCCESS", TOKEN},
            {"UNPROTECTED_URL", SECRETS},
            {"UNKNOWN_URL", UNTOUCHED},
            {"NO_APPROOV_SERVICE", EMPTY},
            {"NO_NETWORK", EMPTY},
            {"POOR_NETWORK", EMPTY},
            {"UNTRUSTED_NETWORK", EMPTY},
            {"CAPTIVE_PORTAL", EMPTY},
            {"REJECTED", EMPTY},
            {"INTERNAL_ERROR", EMPTY},
            {"DISABLED", EMPTY},
            {"NO_NETWORK_PERMISSION", EMPTY},
            {"MISSING_LIB_DEPENDENCY", EMPTY},
            {"BAD_URL", UNTOUCHED},
    };

    private static final String[][] CLOSE_FAILURE = {
            {"SUCCESS", TOKEN},
            {"UNPROTECTED_URL", SECRETS},
            {"UNKNOWN_URL", UNTOUCHED},
            {"NO_APPROOV_SERVICE", EMPTY},
            {"NO_NETWORK", NETWORK},
            {"POOR_NETWORK", NETWORK},
            {"UNTRUSTED_NETWORK", NETWORK},
            {"CAPTIVE_PORTAL", NETWORK},
            {"REJECTED", REJECTION},
            {"INTERNAL_ERROR", STATUS},
            {"DISABLED", STATUS},
            {"NO_NETWORK_PERMISSION", STATUS},
            {"MISSING_LIB_DEPENDENCY", STATUS},
            {"BAD_URL", STATUS},
    };

    private TwoOriginFixture fixture;

    @Before
    public void setUp() throws Exception {
        fixture = new TwoOriginFixture(true, PLACEHOLDER, SECRET);
        ApproovService.reset();
        fixture.initialize();
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder());
        ApproovService.addSubstitutionHeader("Api-Key", null);
        ApproovService.addSubstitutionQueryParam("key");
    }

    @After
    public void tearDown() throws Exception {
        fixture.shutdown();
        ApproovService.reset();
    }

    @Test
    public void alwaysProceedTable() throws Exception {
        runTable(ApproovRequestPolicy.ALWAYS_PROCEED, ALWAYS_PROCEED);
    }

    @Test
    public void closeFailureTable() throws Exception {
        runTable(ApproovRequestPolicy.CLOSE_FAILURE, CLOSE_FAILURE);
    }

    private void runTable(ApproovRequestPolicy policy, String[][] table) throws Exception {
        ApproovService.setRequestPolicy(policy);
        for (String[] row : table)
            assertRow(policy + " " + row[0], row[0], row[1]);
    }

    private void assertRow(String what, String status, String expected) throws Exception {
        String trace = "trace-" + status;
        AttesterProxyController.setNextAttestationDirectiveJson("{\"operation\": \"fetchApproovToken\","
                + " \"response\": {\"status\": \"" + status + "\", \"traceID\": \"" + trace + "\"}}");
        int before = fixture.protectedServer.getRequestCount();
        boolean fails = expected.startsWith("Approov");
        if (!fails)
            fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        Request request = new Request.Builder().url(fixture.protectedServer.url("/p").newBuilder()
                .addQueryParameter("key", PLACEHOLDER).build()).header("Api-Key", PLACEHOLDER).build();
        IOException failure = null;
        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            assertEquals(what, 200, response.code());
        } catch (IOException e) {
            failure = e;
        }
        if (fails) {
            assertNotNull(what + ": the request must fail", failure);
            assertEquals(what, expected, failure.getClass().getSimpleName());
            assertSame(what, Approov.TokenFetchStatus.valueOf(status),
                    ((ApproovFetchStatusException) failure).getTokenFetchStatus());
            assertEquals(what + ": nothing is delivered", before, fixture.protectedServer.getRequestCount());
            return;
        }
        if (failure != null)
            throw new AssertionError(what + ": the request must be delivered", failure);
        RecordedRequest recorded = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(what, recorded);
        String token = recorded.getHeader("Approov-Token");
        String input = recorded.getHeader("Signature-Input");
        String header = recorded.getHeader("Api-Key");
        String query = recorded.getRequestUrl().queryParameter("key");
        switch (expected) {
            case TOKEN:
                assertNotNull(what + ": token", token);
                assertFalse(what + ": token", token.isEmpty());
                assertEquals(what + ": status", status, recorded.getHeader("Approov-Status"));
                assertEquals(what + ": trace", trace, recorded.getHeader("Approov-TraceID"));
                assertTrue(what + ": both signatures: " + input,
                        (input != null) && input.startsWith("install=(") && input.contains(", account=("));
                assertEquals(what + ": header secret", SECRET, header);
                assertEquals(what + ": query secret", SECRET, query);
                break;
            case EMPTY:
                assertEquals(what + ": empty token", "", token);
                assertEquals(what + ": status", status, recorded.getHeader("Approov-Status"));
                assertEquals(what + ": trace", trace, recorded.getHeader("Approov-TraceID"));
                // the account key arrives only with a successful attestation, so the install signature may be alone
                assertTrue(what + ": signed: " + input, (input != null) && input.startsWith("install=("));
                assertEquals(what + ": header placeholder", PLACEHOLDER, header);
                assertEquals(what + ": query placeholder", PLACEHOLDER, query);
                break;
            case SECRETS:
                LocalHttpsFixture.assertNoApproovHeaders(recorded);
                assertEquals(what + ": header secret", SECRET, header);
                assertEquals(what + ": query secret", SECRET, query);
                break;
            case UNTOUCHED:
                LocalHttpsFixture.assertNoApproovHeaders(recorded);
                assertEquals(what + ": header placeholder", PLACEHOLDER, header);
                assertEquals(what + ": query placeholder", PLACEHOLDER, query);
                break;
            default:
                fail("unknown row " + expected);
        }
    }

    // sends one request to the protected origin with the given token fetch response, and returns what the server
    // received
    private RecordedRequest sendWith(String response) throws Exception {
        AttesterProxyController.setNextAttestationDirectiveJson("{\"operation\": \"fetchApproovToken\","
                + " \"response\": " + response + "}");
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response1 = ApproovService.getOkHttpClient().newCall(
                new Request.Builder().url(fixture.protectedServer.url("/p")).build()).execute()) {
            assertEquals(200, response1.code());
        }
        RecordedRequest recorded = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(recorded);
        return recorded;
    }

    @Test
    public void anEmptyTraceIDIsNoTraceID() throws Exception {
        for (String status : new String[] {"SUCCESS", "NO_NETWORK"}) {
            RecordedRequest recorded = sendWith("{\"status\": \"" + status + "\", \"traceID\": \"\"}");
            assertEquals(status + ": status", status, recorded.getHeader("Approov-Status"));
            assertNull(status + ": no trace header", recorded.getHeader("Approov-TraceID"));
            String input = recorded.getHeader("Signature-Input");
            assertNotNull(status + ": signed", input);
            assertFalse(status + ": the trace header is not covered: " + input,
                    input.toLowerCase(java.util.Locale.ROOT).contains("approov-traceid"));
        }
    }

    @Test
    public void aTokenGivenWithAFailureStatusIsNotSent() throws Exception {
        RecordedRequest recorded = sendWith("{\"status\": \"NO_NETWORK\", \"token\": \"TOKENMARK\"}");
        assertEquals("the token header is empty", "", recorded.getHeader("Approov-Token"));
        assertEquals("NO_NETWORK", recorded.getHeader("Approov-Status"));
    }
}

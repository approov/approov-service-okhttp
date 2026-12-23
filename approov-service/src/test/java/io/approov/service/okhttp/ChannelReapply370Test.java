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
import static org.junit.Assert.assertTrue;

import io.approov.mocksdk.testing.AttesterProxyController;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemClock;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * The channel rules on every path that applies protection at the network layer:
 * a request held before it is sent, and a redirect. Each attempt is classified
 * afresh by its own token fetch, made at send time: a fetch reporting
 * UNPROTECTED_URL carries no token, trace headers or signatures and has the
 * secure strings substituted from the placeholders; one reporting UNKNOWN_URL
 * carries nothing and leaves the placeholders; one reporting a failure the request
 * policy lets proceed carries the token header with an empty token, the status
 * header with the status and the trace ID, with both message signatures. A redirect to another
 * origin is classified for its target: a secrets-only target gets its
 * secure strings and nothing else, a target not added to Approov gets nothing.
 * The query of a redirect target is the server's and is never substituted.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class ChannelReapply370Test {
    private static final String PLACEHOLDER = "api-key-placeholder";
    private static final String SECRET = "real-api-key-value";

    private TwoOriginFixture fixture;
    private RecordingSdk sdk;

    private void start(String extraScenario) throws Exception {
        fixture = new TwoOriginFixture(extraScenario, true, PLACEHOLDER, SECRET);
        ApproovService.reset();
        sdk = RecordingSdk.install();
        fixture.initialize();
        ApproovService.addSubstitutionHeader("Api-Key", null);
        ApproovService.addSubstitutionQueryParam("key");
        TestSigning.install();
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder());
    }

    @After
    public void tearDown() throws Exception {
        if (fixture != null)
            fixture.shutdown();
        ApproovService.reset();
        RecordingSdk.uninstall();
    }

    private Request request(String path) {
        HttpUrl url = fixture.protectedServer.url(path).newBuilder()
                .addQueryParameter("key", PLACEHOLDER).build();
        return new Request.Builder().url(url).header("Api-Key", PLACEHOLDER)
                .header("Authorization", "Bearer app-credential").build();
    }

    private static void nextTokenFetch(String status) {
        AttesterProxyController.setNextAttestationDirectiveJson(
                "{\"operation\": \"fetchApproovToken\", \"response\": {\"status\": \"" + status + "\"}}");
    }

    // a client whose network layer holds every attempt for 10 seconds, and
    // answers the token fetch, which is made after the hold, with the status
    private static OkHttpClient heldClient(String fetchStatus) {
        Interceptor hold = chain -> {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(10));
            nextTokenFetch(fetchStatus);
            return chain.proceed(chain.request());
        };
        OkHttpClient.Builder builder = ApproovService.getOkHttpClient().newBuilder();
        builder.networkInterceptors().add(0, hold);
        return builder.build();
    }

    private RecordedRequest sendHeld(String fetchStatus) throws Exception {
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = heldClient(fetchStatus).newCall(request("/data")).execute()) {
            assertEquals(200, response.code());
        }
        return fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
    }

    private static void assertSecretsOnly(String what, RecordedRequest recorded) {
        assertSecretsOnly(what, recorded, SECRET);
    }

    // a secrets-only request carrying the secret in the header and the expected query value, which is the
    // server's own on a redirect target
    private static void assertSecretsOnly(String what, RecordedRequest recorded, String query) {
        assertNotNull(what + ": not delivered", recorded);
        LocalHttpsFixture.assertNoApproovHeaders(recorded);
        assertEquals(what + ": secret in the header", SECRET, recorded.getHeader("Api-Key"));
        assertEquals(what + ": query", query, recorded.getRequestUrl().queryParameter("key"));
    }

    // ---------------------------------------------------------------------------
    // a request held before it is sent
    // ---------------------------------------------------------------------------

    @Test
    public void aHeldRequestReportingUnprotectedUrlKeepsTheSecretsAndNothingElse() throws Exception {
        start(null);
        RecordedRequest recorded = sendHeld("UNPROTECTED_URL");
        assertSecretsOnly("held, UNPROTECTED_URL", recorded);
        // the secrets are substituted once, at send time
        assertEquals("secure strings fetched", 2, sdk.count("fetchSecureStringAndWait"));
    }

    @Test
    public void aHeldRequestReportingUnknownUrlKeepsThePlaceholders() throws Exception {
        start(null);
        RecordedRequest recorded = sendHeld("UNKNOWN_URL");
        LocalHttpsFixture.assertNoApproovHeaders(recorded);
        assertEquals(PLACEHOLDER, recorded.getHeader("Api-Key"));
        assertEquals(PLACEHOLDER, recorded.getRequestUrl().queryParameter("key"));
    }

    @Test
    public void aHeldRequestReportingAProceedingFailureCarriesAnEmptyTokenHeader() throws Exception {
        start(null);
        // NO_APPROOV_SERVICE proceeds under both request policies, and the request is signed over the empty
        // token header and the status header
        // control: a successful fetch first, after which the SDK holds the account signing key
        assertEquals("SUCCESS", sendHeld("SUCCESS").getHeader("Approov-Status"));
        for (ApproovRequestPolicy policy : ApproovRequestPolicy.values()) {
            ApproovService.setRequestPolicy(policy);
            RecordedRequest recorded = sendHeld("NO_APPROOV_SERVICE");
            assertEquals(policy + ": the header holds an empty token", "", recorded.getHeader("Approov-Token"));
            assertEquals(policy + ": the status header holds the status", "NO_APPROOV_SERVICE",
                    recorded.getHeader("Approov-Status"));
            assertNotNull(policy + ": trace header", recorded.getHeader("Approov-TraceID"));
            String input = recorded.getHeader("Signature-Input");
            String signature = recorded.getHeader("Signature");
            assertNotNull(policy + ": signed", input);
            assertNotNull(policy + ": signed", signature);
            assertTrue(policy + ": the token header is covered: " + input, input.contains("\"approov-token\""));
            assertTrue(policy + ": the status header is covered: " + input, input.contains("\"approov-status\""));
            assertTrue(policy + ": both members: " + input,
                    input.startsWith("install=(") && input.contains(", account=("));
            assertTrue(policy + ": both members: " + signature,
                    signature.startsWith("install=:") && signature.contains(", account=:"));
            assertEquals(PLACEHOLDER, recorded.getHeader("Api-Key"));
            assertEquals(PLACEHOLDER, recorded.getRequestUrl().queryParameter("key"));
        }
    }

    @Test
    public void aHeldSecretsOnlyRequestIsSecretsOnly() throws Exception {
        start(null);
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = heldClient("UNPROTECTED_URL").newCall(request("/data")).execute()) {
            assertEquals(200, response.code());
        }
        assertSecretsOnly("held secrets-only", fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS));
        assertEquals("the request substitutes once", 2, sdk.count("fetchSecureStringAndWait"));
    }

    @Test
    public void aHeldRequestWhoseFetchSucceedsGetsTheFullProtection() throws Exception {
        start(null);
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = heldClient("SUCCESS").newCall(request("/data")).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest recorded = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertEquals("a token: " + recorded.getHeader("Approov-Token"), 3,
                recorded.getHeader("Approov-Token").split("\\.").length);
        assertNotNull(recorded.getHeader("Signature-Input"));
        assertEquals(SECRET, recorded.getHeader("Api-Key"));
        assertEquals(SECRET, recorded.getRequestUrl().queryParameter("key"));
    }

    // ---------------------------------------------------------------------------
    // redirects
    // ---------------------------------------------------------------------------

    @Test
    public void aRedirectFromATokenProtectedHostToASecretsOnlyHostCarriesTheSecretsOnly() throws Exception {
        start("\"fetchApproovToken\": ["
                + "{\"urlRegex\": \"https://localhost:.*\"},"
                + "{\"urlRegex\": \"https://127.0.0.1:.*\", \"status\": \"UNPROTECTED_URL\"}]");
        HttpUrl target = fixture.otherUrl("/other").newBuilder().addQueryParameter("key", PLACEHOLDER).build();
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", target));
        fixture.otherServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(request("/start")).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest first = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertEquals("control: the first hop is token-protected", 3, first.getHeader("Approov-Token").split("\\.").length);
        RecordedRequest second = fixture.otherServer.takeRequest(5, TimeUnit.SECONDS);
        // the target query is the server's, so it is never looked up, even under a substitution parameter
        assertSecretsOnly("secrets-only redirect target", second, PLACEHOLDER);
        assertNull("Authorization is not carried to another origin", second.getHeader("Authorization"));
    }

    @Test
    public void aRedirectFromASecretsOnlyHostToAHostNotInApproovRestoresThePlaceholder() throws Exception {
        start("\"fetchApproovToken\": ["
                + "{\"urlRegex\": \"https://localhost:.*\", \"status\": \"UNPROTECTED_URL\"},"
                + "{\"urlRegex\": \"https://127.0.0.1:.*\", \"status\": \"UNKNOWN_URL\"}]");
        HttpUrl target = fixture.otherUrl("/other");
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", target));
        fixture.otherServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(request("/start")).execute()) {
            assertEquals(200, response.code());
        }
        assertSecretsOnly("control: the secrets-only first hop", fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS));
        RecordedRequest second = fixture.otherServer.takeRequest(5, TimeUnit.SECONDS);
        LocalHttpsFixture.assertNoApproovHeaders(second);
        assertEquals("the substituted header goes back to the app's placeholder", PLACEHOLDER,
                second.getHeader("Api-Key"));
    }

    @Test
    public void aSameOriginRedirectOnASecretsOnlyHostSubstitutesAgain() throws Exception {
        start("\"fetchApproovToken\": [{\"urlRegex\": \"https://localhost:.*\", \"status\": \"UNPROTECTED_URL\"}]");
        HttpUrl target = fixture.protectedServer.url("/next").newBuilder()
                .addQueryParameter("key", PLACEHOLDER).build();
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", target));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(request("/start")).execute()) {
            assertEquals(200, response.code());
        }
        assertSecretsOnly("first hop", fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS));
        RecordedRequest second = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertEquals("/next", second.getRequestUrl().encodedPath());
        assertSecretsOnly("same-origin redirect, the target query the server's", second, PLACEHOLDER);
        assertEquals("Authorization stays on the same origin", "Bearer app-credential",
                second.getHeader("Authorization"));
    }
}

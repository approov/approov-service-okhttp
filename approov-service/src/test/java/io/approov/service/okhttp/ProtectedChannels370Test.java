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

import io.approov.sdk.Approov;
import io.approov.mocksdk.testing.AttesterProxyController;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import okhttp3.HttpUrl;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * Protected channels and failure decisions. The token
 * fetch status of the request URL decides the channel:
 *
 * - SUCCESS (a token-protected API): token, trace and status headers, secure
 *   strings, signatures.
 * - UNPROTECTED_URL (an API added with -noApproovToken, a secrets-only API):
 *   secure strings only; no token, trace or status header and no signatures.
 * - UNKNOWN_URL (a host not added to Approov): nothing at all.
 * - any failure status: the request policy of the host fails the request or
 *   lets it proceed. CLOSE_FAILURE fails every failure status except
 *   NO_APPROOV_SERVICE. A request that proceeds carries the token header with the
 *   prefix and an empty token, the trace ID of the failure and the status header
 *   with the status name, and no secure string. It is signed while message
 *   signing is on, and the signature covers the token and status headers. All
 *   this only if the host is an Approov API domain, a key of the SDK pin set; any
 *   other host gets nothing at all, whatever the policy. A BAD_URL request that
 *   proceeds is sent untouched, with no header and no signature.
 *
 * A secure string fetch decides only its own substitution: under both request
 * policies SUCCESS substitutes, every other status is written in place of the
 * placeholder, and the request proceeds. The token and status headers always
 * describe the token fetch.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class ProtectedChannels370Test {
    private static final String PLACEHOLDER = "api-key-placeholder";
    private static final String SECRET = "real-api-key-value";

    // every token fetch status other than SUCCESS, UNKNOWN_URL and UNPROTECTED_URL
    // that the SDK can report on the request path
    private static final String[] NETWORK_FAILURES = {"NO_NETWORK", "POOR_NETWORK", "UNTRUSTED_NETWORK", "CAPTIVE_PORTAL"};
    private static final String[] OTHER_FAILURES = {"REJECTED", "INTERNAL_ERROR", "BAD_URL",
            "NO_NETWORK_PERMISSION", "MISSING_LIB_DEPENDENCY", "DISABLED"};

    // every secure string fetch status other than SUCCESS
    private static final String[] SECURE_STRING_FAILURES = {"UNKNOWN_KEY", "REJECTED", "NO_APPROOV_SERVICE",
            "NO_NETWORK", "POOR_NETWORK", "UNTRUSTED_NETWORK", "CAPTIVE_PORTAL", "INTERNAL_ERROR", "DISABLED", "BAD_URL",
            "NO_NETWORK_PERMISSION", "MISSING_LIB_DEPENDENCY"};

    private static final ApproovRequestPolicy[] POLICIES = ApproovRequestPolicy.values();

    private TwoOriginFixture fixture;
    private RecordingSdk sdk;

    private void start(String extraScenario) throws Exception {
        fixture = new TwoOriginFixture(extraScenario, true, PLACEHOLDER, SECRET);
        ApproovService.reset();
        sdk = RecordingSdk.install();
        fixture.initialize();
        configure();
    }

    // the configuration of every test
    private void configure() {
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

    private Request request() {
        HttpUrl url = fixture.protectedServer.url("/data").newBuilder()
                .addQueryParameter("key", PLACEHOLDER).build();
        return new Request.Builder().url(url).header("Api-Key", PLACEHOLDER).build();
    }

    // the next token fetch reports the status, with a trace ID named after it
    private static void nextTokenFetch(String status) {
        AttesterProxyController.setNextAttestationDirectiveJson(
                "{\"operation\": \"fetchApproovToken\", \"response\": {\"status\": \"" + status + "\","
                        + " \"traceID\": \"" + traceID(status) + "\"}}");
    }

    private static String traceID(String status) {
        return "trace-" + status;
    }

    private static void nextSecureStringFetch(String status) {
        AttesterProxyController.setNextAttestationDirectiveJson(
                "{\"operation\": \"fetchSecureString\", \"response\": {\"status\": \"" + status + "\"}}");
    }

    private RecordedRequest sendAndTake(Request request) throws Exception {
        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            assertEquals(200, response.code());
        }
        return fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
    }

    // a request that carries both signature members, over the token and status headers
    private static void assertSigned(String what, RecordedRequest recorded, boolean accountRequired) {
        String input = recorded.getHeader("Signature-Input");
        String signature = recorded.getHeader("Signature");
        assertNotNull(what + ": Signature-Input", input);
        assertNotNull(what + ": Signature", signature);
        assertTrue(what + ": the install member: " + input, input.startsWith("install=("));
        assertTrue(what + ": the install member: " + signature, signature.startsWith("install=:"));
        if (accountRequired) {
            assertTrue(what + ": both members: " + input, input.contains(", account=("));
            assertTrue(what + ": both members: " + signature, signature.contains(", account=:"));
        }
        String components = input.toLowerCase(java.util.Locale.ROOT);
        assertTrue(what + ": the signature covers the token header: " + input,
                components.contains("\"approov-token\""));
        assertTrue(what + ": the signature covers the status header: " + input,
                components.contains("\"approov-status\""));
    }

    // a request that proceeds on a failure status: the token header with an empty token, the status header with
    // the status, the trace ID of the failure, no secure string, and both signatures while message signing is on
    private void assertFailureProceeds(String what, String status) throws Exception {
        boolean signing = ApproovService.isMessageSigningEnabled();
        what = what + (signing ? " (signing)" : " (no signing)");
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        int fetches = sdk.count("fetchSecureStringAndWait");
        nextTokenFetch(status);
        RecordedRequest recorded = sendAndTake(request());
        assertNotNull(what + " " + status + ": not delivered", recorded);
        assertEquals(what + " " + status + ": token header", "", recorded.getHeader("Approov-Token"));
        assertEquals(what + " " + status + ": status header", status, recorded.getHeader("Approov-Status"));
        assertEquals(what + " " + status + ": trace header", traceID(status), recorded.getHeader("Approov-TraceID"));
        if (signing) {
            // the account key arrives only with a successful attestation, so a request that proceeds on a failure
            // status may carry the install signature alone
            assertSigned(what + " " + status, recorded, false);
        } else {
            assertNull(what + " " + status + ": Signature", recorded.getHeader("Signature"));
            assertNull(what + " " + status + ": Signature-Input", recorded.getHeader("Signature-Input"));
        }
        assertNull(what + " " + status + ": Content-Digest", recorded.getHeader("Content-Digest"));
        assertEquals(what + " " + status + ": secret in the header", PLACEHOLDER, recorded.getHeader("Api-Key"));
        assertEquals(what + " " + status + ": secret in the query", PLACEHOLDER,
                recorded.getRequestUrl().queryParameter("key"));
        assertEquals(what + " " + status + ": a secure string was fetched", fetches,
                sdk.count("fetchSecureStringAndWait"));
    }

    // a request that proceeds on BAD_URL: sent as the app wrote it, with no Approov header, no secure string
    // and no signature
    private void assertFailureUntouched(String what, String status) throws Exception {
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        int fetches = sdk.count("fetchSecureStringAndWait");
        nextTokenFetch(status);
        RecordedRequest recorded = sendAndTake(request());
        assertNotNull(what + " " + status + ": not delivered", recorded);
        LocalHttpsFixture.assertNoApproovHeaders(recorded);
        assertEquals(what + " " + status + ": secret in the header", PLACEHOLDER, recorded.getHeader("Api-Key"));
        assertEquals(what + " " + status + ": secret in the query", PLACEHOLDER,
                recorded.getRequestUrl().queryParameter("key"));
        assertEquals(what + " " + status + ": a secure string was fetched", fetches,
                sdk.count("fetchSecureStringAndWait"));
    }

    // the exception type that CLOSE_FAILURE gives for a status
    private static Class<? extends ApproovFetchStatusException> failureType(String status) {
        if (Arrays.asList(NETWORK_FAILURES).contains(status))
            return ApproovNetworkException.class;
        if (status.equals("REJECTED"))
            return ApproovRejectionException.class;
        return ApproovFetchStatusException.class;
    }

    // a request that the request policy fails: the exception type and message of the status, nothing sent
    private void assertTokenFailureFails(String what, String status) throws Exception {
        int before = fixture.protectedServer.getRequestCount();
        nextTokenFetch(status);
        try (Response response = ApproovService.getOkHttpClient().newCall(request()).execute()) {
            fail(what + " " + status + " must fail the request, got " + response.code());
        } catch (IOException e) {
            assertEquals(what + " " + status + ": " + e, failureType(status), e.getClass());
            assertSame(Approov.TokenFetchStatus.valueOf(status),
                    ((ApproovFetchStatusException) e).getTokenFetchStatus());
            String expected = "Approov token fetch for localhost: " + status;
            if (e instanceof ApproovRejectionException) {
                ApproovRejectionException rejection = (ApproovRejectionException) e;
                // the ARC and the reasons are added only when the SDK gives them
                String separator = ": ";
                for (String part : new String[] {rejection.getARC(), rejection.getRejectionReasons()}) {
                    if ((part != null) && !part.isEmpty()) {
                        expected = expected + separator + part;
                        separator = " ";
                    }
                }
            }
            assertEquals(what + " " + status, expected, e.getMessage());
        }
        assertEquals(what + " " + status + ": nothing sent", before, fixture.protectedServer.getRequestCount());
    }

    // a secrets-only request: secure strings and nothing else
    private static void assertSecretsOnly(String what, RecordedRequest recorded) {
        assertNotNull(what + ": not delivered", recorded);
        LocalHttpsFixture.assertNoApproovHeaders(recorded);
        assertEquals(what + ": secret in the header", SECRET, recorded.getHeader("Api-Key"));
        assertEquals(what + ": secret in the query", SECRET, recorded.getRequestUrl().queryParameter("key"));
    }

    // ---------------------------------------------------------------------------
    // token fetch status: fail or proceed, and exactly what a proceeding request
    // carries
    // ---------------------------------------------------------------------------

    @Test
    public void control_successCarriesEverything() throws Exception {
        start(null);
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        RecordedRequest recorded = sendAndTake(request());
        assertEquals("a token: " + recorded.getHeader("Approov-Token"), 3,
                recorded.getHeader("Approov-Token").split("\\.").length);
        assertEquals("status", "SUCCESS", recorded.getHeader("Approov-Status"));
        assertNotNull("trace", recorded.getHeader("Approov-TraceID"));
        assertSigned("signatures", recorded, true);
        assertEquals(SECRET, recorded.getHeader("Api-Key"));
        assertEquals(SECRET, recorded.getRequestUrl().queryParameter("key"));
    }

    @Test
    public void closeFailureTokenFailuresAbortOrProceedWithAnEmptyTokenHeader() throws Exception {
        start(null);
        // CLOSE_FAILURE as the policy for every host, and as the policy of the host only
        for (boolean hostPolicy : new boolean[] {false, true}) {
            if (hostPolicy) {
                ApproovService.setRequestPolicy(ApproovRequestPolicy.ALWAYS_PROCEED);
                ApproovService.setRequestPolicy("localhost", ApproovRequestPolicy.CLOSE_FAILURE);
            } else {
                ApproovService.setRequestPolicy(ApproovRequestPolicy.CLOSE_FAILURE);
            }
            String what = hostPolicy ? "CLOSE_FAILURE for the host" : "CLOSE_FAILURE";
            assertFailureProceeds(what, "NO_APPROOV_SERVICE");
            for (String status : NETWORK_FAILURES)
                assertTokenFailureFails(what, status);
            for (String status : OTHER_FAILURES)
                assertTokenFailureFails(what, status);
        }
    }

    @Test
    public void alwaysProceedTokenFailuresProceedWithAnEmptyTokenAndTheStatusHeader() throws Exception {
        start(null);
        ApproovService.setRequestPolicy(ApproovRequestPolicy.ALWAYS_PROCEED);
        for (boolean signing : new boolean[] {true, false}) {
            ApproovService.setMessageSigningEnabled(signing);
            String what = "ALWAYS_PROCEED";
            assertFailureProceeds(what, "NO_APPROOV_SERVICE");
            for (String status : NETWORK_FAILURES)
                assertFailureProceeds(what, status);
            for (String status : OTHER_FAILURES) {
                if (status.equals("BAD_URL"))
                    assertFailureUntouched(what, status);
                else
                    assertFailureProceeds(what, status);
            }
        }
    }

    @Test
    public void aHostPolicyProceedingOnAFailureGetsAnEmptyTokenHeader() throws Exception {
        start(null);
        // the policy of the host wins over CLOSE_FAILURE for every host, matched without regard to case or a
        // trailing dot
        ApproovService.setRequestPolicy(ApproovRequestPolicy.CLOSE_FAILURE);
        ApproovService.setRequestPolicy("LocalHost.", ApproovRequestPolicy.ALWAYS_PROCEED);
        assertFailureProceeds("host ALWAYS_PROCEED", "NO_APPROOV_SERVICE");
        assertFailureProceeds("host ALWAYS_PROCEED", "NO_NETWORK");
        assertFailureProceeds("host ALWAYS_PROCEED", "REJECTED");
        assertFailureUntouched("host ALWAYS_PROCEED", "BAD_URL");

        // control: with the policy of the host removed, CLOSE_FAILURE applies again
        ApproovService.setRequestPolicy("localhost", null);
        assertTokenFailureFails("CLOSE_FAILURE", "NO_NETWORK");
    }

    // ---------------------------------------------------------------------------
    // a failure status the policy lets proceed: the token header goes only to a
    // host that is an Approov API domain, recognised by being a key of the SDK pin
    // set (the "*" Managed Trust Roots key excluded, case-insensitive, one trailing
    // dot ignored); any other host, or an empty pin set, gets nothing at all
    // ---------------------------------------------------------------------------

    // replaces the fixture's scenario with one whose pin set is given, keeping its
    // secure strings, and reinitializes so that the SDK takes it
    private void pinSet(String pinEntries) {
        ApproovRequestPolicy policy = ApproovService.getRequestPolicy();
        String name = "pins-" + java.util.UUID.randomUUID();
        AttesterProxyController.resetSdkForTesting();
        AttesterProxyController.reset();
        AttesterProxyController.loadScenarioJson("{\"activeCase\": \"" + name + "\", \"cases\": {\"" + name + "\": {"
                + "\"protectedDomains\": [\"localhost\"],"
                + "\"pins\": {\"public-key-sha256\": {" + pinEntries + "}},"
                + "\"initialSecureStrings\": {\"" + PLACEHOLDER + "\": \"" + SECRET + "\"}}}}");
        ApproovService.initialize(fixture.context, TwoOriginFixture.CONFIG);
        // the test's configuration and request policy are set again after the new scenario
        configure();
        ApproovService.setRequestPolicy(policy);
    }

    // a request that proceeds on a failure status with nothing at all
    private void assertFailureGetsNothing(String what, String status, HttpUrl base,
            okhttp3.mockwebserver.MockWebServer server) throws Exception {
        server.enqueue(new MockResponse().setBody("ok"));
        nextTokenFetch(status);
        HttpUrl url = base.newBuilder().addQueryParameter("key", PLACEHOLDER).build();
        try (Response response = ApproovService.getOkHttpClient().newCall(
                new Request.Builder().url(url).header("Api-Key", PLACEHOLDER).build()).execute()) {
            assertEquals(what + " " + status, 200, response.code());
        }
        RecordedRequest recorded = server.takeRequest(5, TimeUnit.SECONDS);
        LocalHttpsFixture.assertNoApproovHeaders(recorded);
        assertEquals(what + " " + status + ": header", PLACEHOLDER, recorded.getHeader("Api-Key"));
        assertEquals(what + " " + status + ": query", PLACEHOLDER, recorded.getRequestUrl().queryParameter("key"));
    }

    @Test
    public void aFailureToAHostNotInThePinSetGetsNothing() throws Exception {
        start(null);
        // 127.0.0.1 is not a key of the pin set
        ApproovService.setRequestPolicy(ApproovRequestPolicy.CLOSE_FAILURE);
        assertFailureGetsNothing("CLOSE_FAILURE unlisted", "NO_APPROOV_SERVICE", fixture.otherUrl("/data"),
                fixture.otherServer);
        ApproovService.setRequestPolicy(ApproovRequestPolicy.ALWAYS_PROCEED);
        for (String status : new String[] {"NO_APPROOV_SERVICE", "NO_NETWORK", "REJECTED"})
            assertFailureGetsNothing("ALWAYS_PROCEED unlisted", status, fixture.otherUrl("/data"),
                    fixture.otherServer);
        assertEquals("a secure string was fetched", 0, sdk.count("fetchSecureStringAndWait"));
    }

    @Test
    public void aFailureWithAnEmptyPinSetGetsNothing() throws Exception {
        start(null);
        ApproovService.setRequestPolicy(ApproovRequestPolicy.ALWAYS_PROCEED);
        pinSet("");
        assertFailureGetsNothing("empty pin set", "NO_APPROOV_SERVICE", fixture.protectedServer.url("/data"),
                fixture.protectedServer);
        assertFailureGetsNothing("empty pin set", "NO_NETWORK", fixture.protectedServer.url("/data"),
                fixture.protectedServer);
    }

    // the request policy applies only to a host in the pin set; a failure on any
    // other host never fails the request and goes out untouched, like UNKNOWN_URL

    @Test
    public void closeFailureNeverAbortsAFailureToAHostNotInThePinSet() throws Exception {
        start(null);
        // CLOSE_FAILURE as the policy for every host, and as the policy of the unlisted host itself
        ApproovService.setRequestPolicy(ApproovRequestPolicy.CLOSE_FAILURE);
        for (boolean hostPolicy : new boolean[] {false, true}) {
            if (hostPolicy)
                ApproovService.setRequestPolicy("127.0.0.1", ApproovRequestPolicy.CLOSE_FAILURE);
            for (String status : new String[] {"NO_NETWORK", "REJECTED", "INTERNAL_ERROR"})
                assertFailureGetsNothing("CLOSE_FAILURE unlisted", status, fixture.otherUrl("/data"),
                        fixture.otherServer);
        }
        // control: the listed host still fails
        assertTokenFailureFails("CLOSE_FAILURE listed", "NO_NETWORK");
        assertTokenFailureFails("CLOSE_FAILURE listed", "REJECTED");
    }

    @Test
    public void closeFailureNeverAbortsAFailureWithAnEmptyPinSet() throws Exception {
        start(null);
        ApproovService.setRequestPolicy(ApproovRequestPolicy.CLOSE_FAILURE);
        pinSet("");
        for (String status : new String[] {"NO_NETWORK", "REJECTED"})
            assertFailureGetsNothing("CLOSE_FAILURE empty pin set", status, fixture.protectedServer.url("/data"),
                    fixture.protectedServer);
    }

    @Test
    public void anUnreadablePinSetListsNoHost() throws Exception {
        start(null);
        RecordingSdk.install(new RecordingSdk() {
            @Override
            public java.util.Map<String, java.util.List<String>> getPins(String pinType) {
                throw new IllegalStateException("no pins");
            }
        });
        assertFalse(ApproovService.isApproovApiHost("localhost"));
        RecordingSdk.install(new RecordingSdk() {
            @Override
            public java.util.Map<String, java.util.List<String>> getPins(String pinType) {
                return null;
            }
        });
        assertFalse(ApproovService.isApproovApiHost("localhost"));
    }

    @Test
    public void theManagedTrustRootsKeyDoesNotListAHost() throws Exception {
        start(null);
        ApproovService.setRequestPolicy(ApproovRequestPolicy.ALWAYS_PROCEED);
        pinSet("\"*\": []");
        assertFailureGetsNothing("only the * key", "NO_APPROOV_SERVICE", fixture.protectedServer.url("/data"),
                fixture.protectedServer);
    }

    @Test
    public void aPinKeyListsItsHostWithoutRegardToCaseOrATrailingDot() throws Exception {
        start(null);
        ApproovService.setRequestPolicy(ApproovRequestPolicy.ALWAYS_PROCEED);
        for (String key : new String[] {"LocalHost", "localhost."}) {
            pinSet("\"" + key + "\": []");
            assertFailureProceeds("key " + key, "NO_APPROOV_SERVICE");
        }
    }

    @Test
    public void unprotectedUrlIsASecretsOnlyChannelUnderEveryRequestPolicy() throws Exception {
        start(null);
        for (ApproovRequestPolicy policy : POLICIES) {
            ApproovService.setRequestPolicy(policy);
            fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
            nextTokenFetch("UNPROTECTED_URL");
            assertSecretsOnly(String.valueOf(policy), sendAndTake(request()));
        }
    }

    @Test
    public void unknownUrlIsUntouchedUnderEveryRequestPolicy() throws Exception {
        start(null);
        for (ApproovRequestPolicy policy : POLICIES) {
            ApproovService.setRequestPolicy(policy);
            fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
            nextTokenFetch("UNKNOWN_URL");
            RecordedRequest recorded = sendAndTake(request());
            LocalHttpsFixture.assertNoApproovHeaders(recorded);
            assertEquals(policy + ": header", PLACEHOLDER, recorded.getHeader("Api-Key"));
            assertEquals(policy + ": query", PLACEHOLDER, recorded.getRequestUrl().queryParameter("key"));
        }
        assertEquals("a secure string was fetched", 0, sdk.count("fetchSecureStringAndWait"));
    }

    @Test
    public void unprotectedUrlOverCleartextKeepsThePlaceholders() throws Exception {
        // the SDK answers BAD_URL for every http URL, so this SDK hook answers
        // UNPROTECTED_URL for one itself, to show that the layer's own https check
        // keeps a secret out of cleartext on the secrets-only channel too
        fixture = new TwoOriginFixture(false, PLACEHOLDER, SECRET);
        ApproovService.reset();
        RecordingSdk answering = new RecordingSdk() {
            @Override
            public Approov.TokenFetchResult fetchApproovTokenAndWait(String url) {
                calls.add("fetchApproovTokenAndWait:" + url);
                return tokenResult(Approov.TokenFetchStatus.UNPROTECTED_URL);
            }
        };
        RecordingSdk.install(answering);
        sdk = answering;
        fixture.initialize();
        ApproovService.addSubstitutionHeader("Api-Key", null);
        ApproovService.addSubstitutionQueryParam("key");
        fixture.otherServer.enqueue(new MockResponse().setBody("ok"));
        HttpUrl url = fixture.otherUrl("/data").newBuilder().addQueryParameter("key", PLACEHOLDER).build();
        try (Response response = ApproovService.getOkHttpClient().newCall(
                new Request.Builder().url(url).header("Api-Key", PLACEHOLDER).build()).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest recorded = fixture.otherServer.takeRequest(5, TimeUnit.SECONDS);
        LocalHttpsFixture.assertNoApproovHeaders(recorded);
        assertEquals(PLACEHOLDER, recorded.getHeader("Api-Key"));
        assertEquals(PLACEHOLDER, recorded.getRequestUrl().queryParameter("key"));
        assertEquals("the SDK was asked", 1, sdk.count("fetchApproovTokenAndWait"));
        assertEquals("a secure string was fetched", 0, sdk.count("fetchSecureStringAndWait"));
    }

    // a token fetch result with the given status and no token, built as the SDK
    // builds it (its constructor is package private)
    private static Approov.TokenFetchResult tokenResult(Approov.TokenFetchStatus status) {
        try {
            java.lang.reflect.Constructor<Approov.TokenFetchResult> constructor =
                    Approov.TokenFetchResult.class.getDeclaredConstructor(Approov.TokenFetchStatus.class,
                            String.class, String.class, String.class, String.class, String.class,
                            boolean.class, boolean.class, byte[].class);
            constructor.setAccessible(true);
            return constructor.newInstance(status, "", null, null, "", "", false, false, null);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("the mini-SDK TokenFetchResult constructor changed", e);
        }
    }

    // ---------------------------------------------------------------------------
    // secure string fetch status: SUCCESS substitutes, everything else is written
    // in place of the placeholder and the request proceeds under both request
    // policies
    // ---------------------------------------------------------------------------

    private void assertSecureStringFailureProceeds(String what, String status, boolean header,
            String tokenStatus) throws Exception {
        // UNKNOWN_KEY leaves the value as the app wrote it
        String expected = "UNKNOWN_KEY".equals(status) ? PLACEHOLDER : status;
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        HttpUrl.Builder url = fixture.protectedServer.url("/data").newBuilder();
        Request.Builder builder = new Request.Builder();
        if (header)
            builder.header("Api-Key", PLACEHOLDER);
        else
            url.addQueryParameter("key", PLACEHOLDER);
        nextSecureStringFetch(status);
        RecordedRequest recorded;
        try (Response response = ApproovService.getOkHttpClient().newCall(builder.url(url.build()).build()).execute()) {
            assertEquals(what + " " + status, 200, response.code());
        } catch (IOException e) {
            throw new AssertionError(what + " " + status + " must not abort the request", e);
        }
        recorded = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        if (header)
            assertEquals(what + " " + status + ": header", expected, recorded.getHeader("Api-Key"));
        else
            assertEquals(what + " " + status + ": query", expected, recorded.getRequestUrl().queryParameter("key"));
        if ("SUCCESS".equals(tokenStatus)) {
            assertEquals(what + " " + status + ": the token header reports the token fetch, a token", 3,
                    recorded.getHeader("Approov-Token").split("\\.").length);
            assertEquals(what + " " + status + ": the status header reports the token fetch", "SUCCESS",
                    recorded.getHeader("Approov-Status"));
        } else {
            LocalHttpsFixture.assertNoApproovHeaders(recorded);
        }
    }

    @Test
    public void secureStringFailuresNeverAbortUnderEveryRequestPolicy() throws Exception {
        start(null);
        for (ApproovRequestPolicy policy : POLICIES) {
            ApproovService.setRequestPolicy(policy);
            for (String status : SECURE_STRING_FAILURES) {
                assertSecureStringFailureProceeds(String.valueOf(policy), status, true, "SUCCESS");
                assertSecureStringFailureProceeds(String.valueOf(policy), status, false, "SUCCESS");
            }
        }
    }

    @Test
    public void secureStringFailuresOnASecretsOnlyChannelNeverAbort() throws Exception {
        // localhost is a secrets-only API for every token fetch
        start("\"fetchApproovToken\": [{\"urlRegex\": \"https://localhost:.*\", \"status\": \"UNPROTECTED_URL\"}]");
        for (ApproovRequestPolicy policy : POLICIES) {
            ApproovService.setRequestPolicy(policy);
            for (String status : new String[] {"NO_NETWORK", "REJECTED", "INTERNAL_ERROR"}) {
                assertSecureStringFailureProceeds(String.valueOf(policy), status, true, null);
                assertSecureStringFailureProceeds(String.valueOf(policy), status, false, null);
            }
        }
        // control: a successful secure string fetch on that channel substitutes
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        assertSecretsOnly("control", sendAndTake(request()));
    }
}

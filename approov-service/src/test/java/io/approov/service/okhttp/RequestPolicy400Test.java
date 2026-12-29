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

import io.approov.sdk.Approov;
import io.approov.mocksdk.testing.AttesterProxyController;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * The request policy replaces the service mutator. ALWAYS_PROCEED is the default and no token fetch status fails a
 * request. CLOSE_FAILURE fails a request to an Approov API domain on a failure status other than NO_APPROOV_SERVICE,
 * with ApproovNetworkException for a network status and ApproovFetchStatusException with the status otherwise, and
 * the server receives nothing. A failure for a host that is not an Approov API domain never fails a request. A host
 * policy wins over the policy for all hosts, and a call reads the policy once, at its first network attempt.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class RequestPolicy400Test {
    private static final String[] NETWORK = {"NO_NETWORK", "POOR_NETWORK", "UNTRUSTED_NETWORK", "CAPTIVE_PORTAL"};
    private static final String[] OTHER = {"REJECTED", "INTERNAL_ERROR", "DISABLED", "NO_NETWORK_PERMISSION",
            "MISSING_LIB_DEPENDENCY"};

    private TwoProtectedOrigins two;
    private TwoOriginFixture fixture;

    private void startTwo() throws Exception {
        two = new TwoProtectedOrigins();
        ApproovService.reset();
        two.initialize();
        ApproovService.setOkHttpClientBuilder(two.trustingBuilder());
    }

    @After
    public void tearDown() throws Exception {
        if (two != null)
            two.shutdown();
        if (fixture != null)
            fixture.shutdown();
        ApproovService.reset();
    }

    private static RecordedRequest send(OkHttpClient client, HttpUrl url, okhttp3.mockwebserver.MockWebServer server)
            throws Exception {
        server.enqueue(new MockResponse().setBody("ok"));
        try (Response response = client.newCall(new Request.Builder().url(url).build()).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest recorded = server.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull("the request reached the server", recorded);
        return recorded;
    }

    private static IOException failed(OkHttpClient client, HttpUrl url) {
        try (Response response = client.newCall(new Request.Builder().url(url).build()).execute()) {
            throw new AssertionError("the request must fail, got " + response.code());
        } catch (IOException e) {
            return e;
        }
    }

    @Test
    public void theDefaultIsAlwaysProceed() throws Exception {
        startTwo();
        assertSame(ApproovRequestPolicy.ALWAYS_PROCEED, ApproovService.getRequestPolicy());
        assertSame(ApproovRequestPolicy.ALWAYS_PROCEED, ApproovService.getRequestPolicy("localhost"));

        TwoProtectedOrigins.nextStatus("fetchApproovToken", "INTERNAL_ERROR");
        RecordedRequest recorded = send(ApproovService.getOkHttpClient(), two.a.url("/p"), two.a);
        assertNull("no token header", recorded.getHeader("Approov-Token"));
        assertEquals("INTERNAL_ERROR", recorded.getHeader("Approov-Status"));
    }

    @Test
    public void closeFailureFailsEachFailureStatusWithItsExceptionAndSendsNothing() throws Exception {
        startTwo();
        ApproovService.setRequestPolicy(ApproovRequestPolicy.CLOSE_FAILURE);
        assertSame(ApproovRequestPolicy.CLOSE_FAILURE, ApproovService.getRequestPolicy());
        OkHttpClient client = ApproovService.getOkHttpClient();
        for (String status : NETWORK) {
            TwoProtectedOrigins.nextStatus("fetchApproovToken", status);
            IOException e = failed(client, two.a.url("/p"));
            assertTrue(status + ": " + e, e instanceof ApproovNetworkException);
            assertSame(status, Approov.TokenFetchStatus.valueOf(status),
                    ((ApproovFetchStatusException) e).getTokenFetchStatus());
        }
        for (String status : OTHER) {
            TwoProtectedOrigins.nextStatus("fetchApproovToken", status);
            IOException e = failed(client, two.a.url("/p"));
            assertTrue(status + ": " + e, e instanceof ApproovFetchStatusException);
            assertFalse(status + ": " + e, e instanceof ApproovNetworkException);
            assertSame(status, Approov.TokenFetchStatus.valueOf(status),
                    ((ApproovFetchStatusException) e).getTokenFetchStatus());
            assertTrue(status + ": " + e.getMessage(), e.getMessage().contains(status));
        }
        assertEquals("the server received nothing", 0, two.a.getRequestCount());
    }

    @Test
    public void closeFailureLetsNoApproovServiceProceed() throws Exception {
        startTwo();
        ApproovService.setRequestPolicy(ApproovRequestPolicy.CLOSE_FAILURE);
        TwoProtectedOrigins.nextStatus("fetchApproovToken", "NO_APPROOV_SERVICE");
        RecordedRequest recorded = send(ApproovService.getOkHttpClient(), two.a.url("/p"), two.a);
        assertNull(recorded.getHeader("Approov-Token"));
        assertEquals("NO_APPROOV_SERVICE", recorded.getHeader("Approov-Status"));
    }

    @Test
    public void aFailureForAHostThatIsNotListedGoesOutUntouched() throws Exception {
        fixture = new TwoOriginFixture(true);
        ApproovService.reset();
        fixture.initialize();
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder());
        ApproovService.setRequestPolicy(ApproovRequestPolicy.CLOSE_FAILURE);
        for (String status : new String[] {"INTERNAL_ERROR", "NO_NETWORK"}) {
            TwoProtectedOrigins.nextStatus("fetchApproovToken", status);
            RecordedRequest recorded = send(ApproovService.getOkHttpClient(), fixture.otherUrl("/p"),
                    fixture.otherServer);
            LocalHttpsFixture.assertNoApproovHeaders(recorded);
        }
    }

    @Test
    public void aHostPolicyWinsOverThePolicyForAllHosts() throws Exception {
        startTwo();
        ApproovService.setRequestPolicy(ApproovRequestPolicy.ALWAYS_PROCEED);
        ApproovService.setRequestPolicy("localhost", ApproovRequestPolicy.CLOSE_FAILURE);
        assertSame(ApproovRequestPolicy.CLOSE_FAILURE, ApproovService.getRequestPolicy("localhost"));
        assertSame(ApproovRequestPolicy.ALWAYS_PROCEED, ApproovService.getRequestPolicy("127.0.0.1"));
        assertSame(ApproovRequestPolicy.ALWAYS_PROCEED, ApproovService.getRequestPolicy());
        OkHttpClient client = ApproovService.getOkHttpClient();

        TwoProtectedOrigins.nextStatus("fetchApproovToken", "INTERNAL_ERROR");
        IOException e = failed(client, two.a.url("/p"));
        assertTrue(e.toString(), e instanceof ApproovFetchStatusException);
        assertEquals("host a received nothing", 0, two.a.getRequestCount());

        TwoProtectedOrigins.nextStatus("fetchApproovToken", "INTERNAL_ERROR");
        RecordedRequest recorded = send(client, two.bUrl("/p"), two.b);
        assertNull(recorded.getHeader("Approov-Token"));
        assertEquals("INTERNAL_ERROR", recorded.getHeader("Approov-Status"));
    }

    @Test
    public void aHostPolicyMatchesWithoutCaseAndOneTrailingDotAndNullRemovesIt() throws Exception {
        startTwo();
        OkHttpClient client = ApproovService.getOkHttpClient();
        for (String spelling : new String[] {"LOCALHOST", "localhost.", "LocalHost."}) {
            ApproovService.setRequestPolicy(spelling, ApproovRequestPolicy.CLOSE_FAILURE);
            assertSame(spelling, ApproovRequestPolicy.CLOSE_FAILURE, ApproovService.getRequestPolicy("localhost"));
            assertSame(spelling, ApproovRequestPolicy.CLOSE_FAILURE, ApproovService.getRequestPolicy("LOCALHOST."));
            TwoProtectedOrigins.nextStatus("fetchApproovToken", "REJECTED");
            IOException e = failed(client, two.a.url("/p"));
            assertTrue(spelling + ": " + e, e instanceof ApproovFetchStatusException);
            ApproovService.setRequestPolicy(spelling, null);
            assertSame(spelling, ApproovRequestPolicy.ALWAYS_PROCEED, ApproovService.getRequestPolicy("localhost"));
        }
        // the host is never a pattern
        ApproovService.setRequestPolicy("local.*", ApproovRequestPolicy.CLOSE_FAILURE);
        assertSame(ApproovRequestPolicy.ALWAYS_PROCEED, ApproovService.getRequestPolicy("localhost"));
        // null for all hosts is ALWAYS_PROCEED
        ApproovService.setRequestPolicy(ApproovRequestPolicy.CLOSE_FAILURE);
        ApproovService.setRequestPolicy((ApproovRequestPolicy) null);
        assertSame(ApproovRequestPolicy.ALWAYS_PROCEED, ApproovService.getRequestPolicy());
    }

    @Test
    public void aSubdomainOfAHostUsesThePolicyForAllHosts() throws Exception {
        startTwo();
        ApproovService.setRequestPolicy(ApproovRequestPolicy.ALWAYS_PROCEED);
        ApproovService.setRequestPolicy("example.com", ApproovRequestPolicy.CLOSE_FAILURE);
        assertSame(ApproovRequestPolicy.CLOSE_FAILURE, ApproovService.getRequestPolicy("example.com"));
        for (String subdomain : new String[] {"api.example.com", "a.b.example.com", "www.example.com."}) {
            assertSame(subdomain, ApproovRequestPolicy.ALWAYS_PROCEED, ApproovService.getRequestPolicy(subdomain));
            assertSame(subdomain, ApproovRequestPolicy.ALWAYS_PROCEED,
                    ApproovService.snapshotRequestConfig().policyFor(subdomain));
        }
    }

    @Test
    public void getLastARCReturnsTheArcOfARejectedRequest() throws Exception {
        startTwo();
        OkHttpClient client = ApproovService.getOkHttpClient();
        AttesterProxyController.setNextAttestationDirectiveJson("{\"operation\": \"fetchApproovToken\","
                + " \"response\": {\"status\": \"REJECTED\", \"arc\": \"ARCREJECTEDONE\"}}");
        RecordedRequest recorded = send(client, two.a.url("/p"), two.a);
        assertEquals("REJECTED", recorded.getHeader("Approov-Status"));
        assertEquals("ARCREJECTEDONE", ApproovService.getLastARC());

        ApproovService.setRequestPolicy(ApproovRequestPolicy.CLOSE_FAILURE);
        AttesterProxyController.setNextAttestationDirectiveJson("{\"operation\": \"fetchApproovToken\","
                + " \"response\": {\"status\": \"REJECTED\", \"arc\": \"ARCREJECTEDTWO\"}}");
        IOException e = failed(client, two.a.url("/p"));
        assertTrue(e.toString(), e instanceof ApproovRejectionException);
        assertEquals("ARCREJECTEDTWO", ((ApproovRejectionException) e).getARC());
        assertEquals("ARCREJECTEDTWO", ApproovService.getLastARC());
    }

    @Test
    public void aPolicyChangeDuringACallDoesNotChangeThatCall() throws Exception {
        startTwo();
        // an app network interceptor changes the policy once the first attempt has its response, which is a
        // redirect, and makes the token fetch of the follow-up fail
        AtomicBoolean changed = new AtomicBoolean();
        ApproovService.setOkHttpClientBuilder(two.trustingBuilder().addNetworkInterceptor(chain -> {
            Response response = chain.proceed(chain.request());
            if (response.isRedirect() && changed.compareAndSet(false, true)) {
                ApproovService.setRequestPolicy(ApproovRequestPolicy.CLOSE_FAILURE);
                TwoProtectedOrigins.nextStatus("fetchApproovToken", "REJECTED");
            }
            return response;
        }));
        OkHttpClient client = ApproovService.getOkHttpClient();
        two.a.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", "/next"));
        two.a.enqueue(new MockResponse().setBody("ok"));
        try (Response response = client.newCall(new Request.Builder().url(two.a.url("/first")).build()).execute()) {
            assertEquals("the call keeps ALWAYS_PROCEED", 200, response.code());
        }
        assertTrue(changed.get());
        two.a.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest followUp = two.a.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(followUp);
        assertEquals("/next", followUp.getPath());
        assertEquals("REJECTED", followUp.getHeader("Approov-Status"));

        // a call that starts after the change uses it
        TwoProtectedOrigins.nextStatus("fetchApproovToken", "REJECTED");
        IOException e = failed(client, two.a.url("/after"));
        assertTrue(e.toString(), e instanceof ApproovFetchStatusException);
    }

    @Test
    public void eachSetLogsOneDebugLine() throws Exception {
        startTwo();
        ApproovService.setLoggingLevel(ApproovLogLevel.DEBUG);
        ShadowLog.reset();
        ApproovService.setRequestPolicy(ApproovRequestPolicy.CLOSE_FAILURE);
        assertEquals(1, policyLines().size());
        assertTrue(policyLines().get(0).contains("CLOSE_FAILURE"));

        ShadowLog.reset();
        ApproovService.setRequestPolicy("Example.COM", ApproovRequestPolicy.ALWAYS_PROCEED);
        List<String> lines = policyLines();
        assertEquals(lines.toString(), 1, lines.size());
        assertTrue(lines.get(0), lines.get(0).contains("example.com") && lines.get(0).contains("ALWAYS_PROCEED"));

        ShadowLog.reset();
        ApproovService.setRequestPolicy("example.com", null);
        lines = policyLines();
        assertEquals(lines.toString(), 1, lines.size());
        assertTrue(lines.get(0), lines.get(0).contains("example.com"));
    }

    // the debug lines that name setRequestPolicy
    private static List<String> policyLines() {
        List<String> lines = new ArrayList<>();
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            if ((item.type == android.util.Log.DEBUG) && item.msg.contains("setRequestPolicy"))
                lines.add(item.msg);
        }
        return lines;
    }

    @Test
    public void theDirectMethodsDoNotUseThePolicy() throws Exception {
        startTwo();
        // ALWAYS_PROCEED does not make a direct method return on a failure status
        ApproovService.setRequestPolicy(ApproovRequestPolicy.ALWAYS_PROCEED);
        TwoProtectedOrigins.nextStatus("fetchApproovToken", "REJECTED");
        try {
            ApproovService.fetchToken(two.a.url("/p").toString());
            org.junit.Assert.fail("fetchToken must throw on REJECTED");
        } catch (ApproovRejectionException e) {
            assertSame(Approov.TokenFetchStatus.REJECTED, e.getTokenFetchStatus());
        }
        // NO_APPROOV_SERVICE is a failure for a direct method too, while UNKNOWN_KEY means no secure string
        TwoProtectedOrigins.nextStatus("fetchApproovToken", "NO_APPROOV_SERVICE");
        try {
            ApproovService.fetchToken(two.a.url("/p").toString());
            org.junit.Assert.fail("fetchToken must throw on NO_APPROOV_SERVICE");
        } catch (ApproovFetchStatusException e) {
            assertSame(Approov.TokenFetchStatus.NO_APPROOV_SERVICE, e.getTokenFetchStatus());
        }
        TwoProtectedOrigins.nextStatus("fetchSecureString", "UNKNOWN_KEY");
        org.junit.Assert.assertNull(ApproovService.fetchSecureString("no-such-key", null));
    }
}

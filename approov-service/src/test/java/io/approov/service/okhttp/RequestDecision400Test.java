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
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.util.Log;

import io.approov.mocksdk.testing.AttesterProxyController;
import io.approov.sdk.Approov;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * The request decision of the app. It is called once for each network attempt to an Approov API domain over https,
 * after the token fetch and the secure string fetches and before the signatures, for SUCCESS, UNPROTECTED_URL and a
 * failure status. It is never called for NO_APPROOV_SERVICE, BAD_URL, UNKNOWN_URL, a failure for a host that is not
 * an Approov API domain, a request that is not https, an excluded request, before initialize or in bypass mode. The
 * outcome holds the host, the token fetch status, the ARC and one entry for each secure string looked up, and never
 * a value. FAIL stops the attempt with the token fetch status; a function that throws or returns null stops it with
 * ApproovException.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class RequestDecision400Test {
    private static final String PLACEHOLDER = "api-key-placeholder";
    private static final String SECRET = "real-api-key-value";
    private static final String SECRETS_ONLY =
            "\"fetchApproovToken\": [{\"urlRegex\": \"https://localhost:.*\", \"status\": \"UNPROTECTED_URL\"}]";

    // a request decision that records each outcome and answers with the given decision
    private static final class Recorder implements ApproovRequestDecision {
        final List<ApproovRequestOutcome> outcomes = Collections.synchronizedList(new ArrayList<>());
        volatile ApproovDecision answer = ApproovDecision.PROCEED;

        @Override
        public ApproovDecision decide(ApproovRequestOutcome outcome) {
            outcomes.add(outcome);
            return answer;
        }
    }

    private TwoOriginFixture fixture;
    private RecordingSdk sdk;
    private final Recorder recorder = new Recorder();

    private void start(String extraScenario, boolean initialize) throws Exception {
        fixture = new TwoOriginFixture(extraScenario, true, PLACEHOLDER, SECRET);
        ApproovService.reset();
        sdk = RecordingSdk.install();
        if (initialize)
            fixture.initialize();
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder());
        ApproovService.addSubstitutionHeader("Api-Key", null);
        ApproovService.addSubstitutionQueryParam("key");
        ApproovService.setRequestDecision(recorder);
    }

    private void start() throws Exception {
        start(null, true);
    }

    @After
    public void tearDown() throws Exception {
        if (fixture != null)
            fixture.shutdown();
        ApproovService.reset();
        RecordingSdk.uninstall();
    }

    private static void nextTokenStatus(String status) {
        AttesterProxyController.setNextAttestationDirectiveJson("{\"operation\": \"fetchApproovToken\","
                + " \"response\": {\"status\": \"" + status + "\", \"arc\": \"ARC" + status.length() + "\"}}");
    }

    private Request request(HttpUrl base) {
        return new Request.Builder().url(base.newBuilder().addQueryParameter("key", PLACEHOLDER).build())
                .header("Api-Key", PLACEHOLDER).build();
    }

    private Request request() {
        return request(fixture.protectedServer.url("/data"));
    }

    // sends a request that must reach the server, and returns what the server received
    private RecordedRequest sent(Request request, okhttp3.mockwebserver.MockWebServer server) throws Exception {
        server.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest recorded = server.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull("the request reached the server", recorded);
        return recorded;
    }

    // sends a request that must fail, and returns the failure
    private IOException failed(Request request) {
        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            throw new AssertionError("the request must fail, got " + response.code());
        } catch (IOException e) {
            return e;
        }
    }

    // ---- When ----

    @Test
    public void aSuccessIsDecidedOnceWithItsOutcome() throws Exception {
        start();
        RecordedRequest recorded = sent(request(), fixture.protectedServer);
        assertEquals("one call", 1, recorder.outcomes.size());
        ApproovRequestOutcome outcome = recorder.outcomes.get(0);
        assertEquals("localhost", outcome.getHost());
        assertSame(Approov.TokenFetchStatus.SUCCESS, outcome.getTokenFetchStatus());
        assertNotNull(outcome.getARC());
        assertEquals("the secrets are substituted", SECRET, recorded.getHeader("Api-Key"));
        assertNotNull("signed after the decision", recorded.getHeader("Signature"));
    }

    @Test
    public void aSecretsOnlyRequestIsDecided() throws Exception {
        start(SECRETS_ONLY, true);
        sent(request(), fixture.protectedServer);
        assertEquals(1, recorder.outcomes.size());
        assertSame(Approov.TokenFetchStatus.UNPROTECTED_URL, recorder.outcomes.get(0).getTokenFetchStatus());
    }

    @Test
    public void aFailureForAnApproovApiDomainIsDecided() throws Exception {
        start();
        nextTokenStatus("INTERNAL_ERROR");
        sent(request(), fixture.protectedServer);
        assertEquals(1, recorder.outcomes.size());
        ApproovRequestOutcome outcome = recorder.outcomes.get(0);
        assertSame(Approov.TokenFetchStatus.INTERNAL_ERROR, outcome.getTokenFetchStatus());
        assertEquals("the ARC of the token fetch", "ARC14", outcome.getARC());
        assertTrue("no secure string is looked up for a failure", outcome.getPlaceholders().isEmpty());
    }

    @Test
    public void aRedirectAndARetryGetACallOfTheirOwn() throws Exception {
        start();
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder().authenticator((route, response) ->
                (response.request().header("Authorization") != null) ? null
                        : response.request().newBuilder().header("Authorization", "Basic retried").build()));
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", "/next"));
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(401));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(request()).execute()) {
            assertEquals(200, response.code());
        }
        assertEquals("one call for each attempt", 3, recorder.outcomes.size());
    }

    // ---- Never ----

    @Test
    public void noApproovServiceAlwaysProceedsAndIsNeverDecided() throws Exception {
        start();
        recorder.answer = ApproovDecision.FAIL;
        nextTokenStatus("NO_APPROOV_SERVICE");
        RecordedRequest recorded = sent(request(), fixture.protectedServer);
        assertEquals("NO_APPROOV_SERVICE", recorded.getHeader("Approov-Status"));
        assertTrue("never called: " + recorder.outcomes, recorder.outcomes.isEmpty());
    }

    @Test
    public void badUrlAndUnknownUrlAreNeverDecided() throws Exception {
        start();
        recorder.answer = ApproovDecision.FAIL;
        nextTokenStatus("BAD_URL");
        LocalHttpsFixture.assertNoApproovHeaders(sent(request(), fixture.protectedServer));
        // 127.0.0.1 is not added to Approov, so its token fetch returns UNKNOWN_URL
        LocalHttpsFixture.assertNoApproovHeaders(sent(request(fixture.otherUrl("/data")), fixture.otherServer));
        assertTrue("never called: " + recorder.outcomes, recorder.outcomes.isEmpty());
    }

    @Test
    public void aFailureForAHostThatIsNotAnApproovApiDomainIsNeverDecided() throws Exception {
        start();
        recorder.answer = ApproovDecision.FAIL;
        nextTokenStatus("INTERNAL_ERROR");
        LocalHttpsFixture.assertNoApproovHeaders(sent(request(fixture.otherUrl("/data")), fixture.otherServer));
        assertTrue("never called: " + recorder.outcomes, recorder.outcomes.isEmpty());
    }

    @Test
    public void anExcludedRequestIsNeverDecided() throws Exception {
        start();
        recorder.answer = ApproovDecision.FAIL;
        ApproovService.addExclusionURLRegex("/excluded");
        LocalHttpsFixture.assertNoApproovHeaders(sent(request(fixture.protectedServer.url("/excluded")),
                fixture.protectedServer));
        assertTrue("never called: " + recorder.outcomes, recorder.outcomes.isEmpty());
    }

    @Test
    public void nothingIsDecidedBeforeInitialize() throws Exception {
        start(null, false);
        recorder.answer = ApproovDecision.FAIL;
        LocalHttpsFixture.assertNoApproovHeaders(sent(request(), fixture.protectedServer));
        assertTrue("never called: " + recorder.outcomes, recorder.outcomes.isEmpty());
    }

    @Test
    public void nothingIsDecidedInBypassMode() throws Exception {
        start(null, false);
        ApproovService.initialize(fixture.context, "");
        recorder.answer = ApproovDecision.FAIL;
        LocalHttpsFixture.assertNoApproovHeaders(sent(request(), fixture.protectedServer));
        assertTrue("never called: " + recorder.outcomes, recorder.outcomes.isEmpty());
    }

    // ---- The outcome ----

    @Test
    public void theOutcomeListsEachSecureStringLookedUpAndNoValue() throws Exception {
        start();
        RecordedRequest wire = sent(request(), fixture.protectedServer);
        ApproovRequestOutcome outcome = recorder.outcomes.get(0);
        List<ApproovPlaceholderOutcome> placeholders = outcome.getPlaceholders();
        assertEquals(2, placeholders.size());
        assertSame(ApproovPlaceholderOutcome.Kind.HEADER, placeholders.get(0).getKind());
        assertEquals("Api-Key", placeholders.get(0).getName());
        assertSame(Approov.TokenFetchStatus.SUCCESS, placeholders.get(0).getStatus());
        assertSame(ApproovPlaceholderOutcome.Kind.QUERY_PARAMETER, placeholders.get(1).getKind());
        assertEquals("key", placeholders.get(1).getName());
        assertSame(Approov.TokenFetchStatus.SUCCESS, placeholders.get(1).getStatus());
        assertThrows(UnsupportedOperationException.class, () -> placeholders.add(placeholders.get(0)));

        // the outcome never holds a value: the placeholder, the secret, the token or the URL
        String text = outcome.toString();
        String token = wire.getHeader("Approov-Token");
        for (String value : new String[] {PLACEHOLDER, SECRET, token, "/data"})
            assertFalse("the outcome holds " + value + ": " + text, text.contains(value));
    }

    @Test
    public void aValueThatIsNotLookedUpHasNoEntry() throws Exception {
        start();
        AttesterProxyController.setNextAttestationDirectiveJson(
                "{\"operation\": \"fetchSecureString\", \"response\": {\"status\": \"UNKNOWN_KEY\"}}");
        // "not a key" cannot be a secure string key, so it is not looked up; the query value is looked up
        sent(new Request.Builder().url(fixture.protectedServer.url("/data").newBuilder()
                .addQueryParameter("key", "ordinary-value").build()).header("Api-Key", "not a key").build(),
                fixture.protectedServer);
        List<ApproovPlaceholderOutcome> placeholders = recorder.outcomes.get(0).getPlaceholders();
        assertEquals("only the query value is looked up: " + placeholders, 1, placeholders.size());
        assertSame(ApproovPlaceholderOutcome.Kind.QUERY_PARAMETER, placeholders.get(0).getKind());
        assertSame("an ordinary value gives UNKNOWN_KEY", Approov.TokenFetchStatus.UNKNOWN_KEY,
                placeholders.get(0).getStatus());
    }

    @Test
    public void theOutcomeShowsARejectedSecureString() throws Exception {
        start();
        AttesterProxyController.setNextAttestationDirectiveJson(
                "{\"operation\": \"fetchSecureString\", \"response\": {\"status\": \"REJECTED\"}}");
        sent(new Request.Builder().url(fixture.protectedServer.url("/data")).header("Api-Key", PLACEHOLDER).build(),
                fixture.protectedServer);
        ApproovRequestOutcome outcome = recorder.outcomes.get(0);
        assertSame("a failed attestation gives SUCCESS for the token", Approov.TokenFetchStatus.SUCCESS,
                outcome.getTokenFetchStatus());
        assertSame(Approov.TokenFetchStatus.REJECTED, outcome.getPlaceholders().get(0).getStatus());
    }

    // ---- FAIL ----

    @Test
    public void failStopsTheAttemptWithTheTokenFetchStatus() throws Exception {
        start();
        ApproovService.setLoggingLevel(ApproovLogLevel.DEBUG);
        recorder.answer = ApproovDecision.FAIL;
        String[][] rows = {{"SUCCESS", "ApproovFetchStatusException"}, {"POOR_NETWORK", "ApproovNetworkException"},
                {"UNTRUSTED_NETWORK", "ApproovNetworkException"}, {"INTERNAL_ERROR", "ApproovFetchStatusException"}};
        for (String[] row : rows) {
            if (!row[0].equals("SUCCESS"))
                nextTokenStatus(row[0]);
            int fetches = sdk.count("fetchApproovTokenAndWait");
            ShadowLog.reset();
            IOException e = failed(request());
            assertEquals(row[0], row[1], e.getClass().getSimpleName());
            assertSame(row[0], Approov.TokenFetchStatus.valueOf(row[0]),
                    ((ApproovFetchStatusException) e).getTokenFetchStatus());
            assertEquals("Approov request decision of the app stopped the request to localhost: " + row[0],
                    e.getMessage());
            assertEquals(row[0] + ": one token fetch", fetches + 1, sdk.count("fetchApproovTokenAndWait"));
            int lines = 0;
            for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
                if (item.msg.startsWith("Request decision of the app stopped the request to localhost: " + row[0]))
                    lines++;
            }
            assertEquals(row[0] + ": one debug line", 1, lines);
        }
        assertEquals("nothing reached the server", 0, fixture.protectedServer.getRequestCount());
    }

    // ---- The function throws or returns null ----

    @Test
    public void aFunctionThatThrowsStopsTheAttempt() throws Exception {
        start();
        IllegalStateException thrown = new IllegalStateException("secret-in-the-message");
        ApproovService.setRequestDecision(outcome -> {
            throw thrown;
        });
        ShadowLog.reset();
        IOException e = failed(request());
        assertSame(ApproovException.class, e.getClass());
        assertSame("the original is the cause", thrown, e.getCause());
        int errors = 0;
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            assertFalse("the message of the exception is logged: " + item.msg,
                    item.msg.contains("secret-in-the-message"));
            if ((item.type == Log.ERROR) && item.msg.contains(IllegalStateException.class.getName()))
                errors++;
        }
        assertEquals("one error line with the class name", 1, errors);
        assertEquals("nothing reached the server", 0, fixture.protectedServer.getRequestCount());
    }

    // throws any exception, also a checked one, without declaring it, as Kotlin or a sneaky throw in Java can
    @SuppressWarnings("unchecked")
    private static <T extends Throwable> ApproovDecision sneakyThrow(Throwable t) throws T {
        throw (T) t;
    }

    // sends a request with enqueue, and returns the failure that onFailure receives
    private IOException failedEnqueued(Request request) throws Exception {
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        AtomicReference<Object> result = new AtomicReference<>();
        ApproovService.getOkHttpClient().newCall(request).enqueue(new okhttp3.Callback() {
            @Override
            public void onFailure(Call c, IOException e) {
                result.set(e);
                done.countDown();
            }

            @Override
            public void onResponse(Call c, Response response) {
                result.set(response.code());
                response.close();
                done.countDown();
            }
        });
        assertTrue("the call ended through its callback", done.await(10, TimeUnit.SECONDS));
        assertTrue("the call must fail: " + result.get(), result.get() instanceof IOException);
        return (IOException) result.get();
    }

    @Test
    public void aFunctionThatThrowsACheckedExceptionOrAnIOExceptionStopsTheAttempt() throws Exception {
        start();
        for (Exception thrown : new Exception[] {new Exception("checked"), new IOException("io")}) {
            ApproovService.setRequestDecision(outcome -> sneakyThrow(thrown));
            for (boolean enqueued : new boolean[] {false, true}) {
                String what = thrown.getClass().getSimpleName() + (enqueued ? " enqueue" : " execute");
                ShadowLog.reset();
                IOException e = enqueued ? failedEnqueued(request()) : failed(request());
                assertSame(what, ApproovException.class, e.getClass());
                assertSame(what + ": the original is the cause", thrown, e.getCause());
                int errors = 0;
                for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
                    if ((item.type == Log.ERROR) && item.msg.contains(thrown.getClass().getName()))
                        errors++;
                }
                assertEquals(what + ": one error line with the class name", 1, errors);
            }
        }
        assertEquals("nothing reached the server", 0, fixture.protectedServer.getRequestCount());
    }

    @Test
    public void aFunctionThatReturnsNullStopsTheAttempt() throws Exception {
        start();
        ApproovService.setRequestDecision(outcome -> null);
        ShadowLog.reset();
        IOException e = failed(request());
        assertSame(ApproovException.class, e.getClass());
        int errors = 0;
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            if ((item.type == Log.ERROR) && item.msg.contains("returned null"))
                errors++;
        }
        assertEquals("one error line", 1, errors);
        assertEquals("nothing reached the server", 0, fixture.protectedServer.getRequestCount());
    }

    // ---- Threads ----

    @Test
    public void eachAttemptReadsTheFunctionSetAtThatTime() throws Exception {
        start();
        // the first attempt proceeds and sets a function that stops the redirect
        ApproovService.setRequestDecision(outcome -> {
            ApproovService.setRequestDecision(next -> ApproovDecision.FAIL);
            return ApproovDecision.PROCEED;
        });
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", "/next"));
        fixture.protectedServer.enqueue(new MockResponse().setBody("must-not-be-sent"));
        IOException e = failed(request());
        assertTrue(e.toString(), e instanceof ApproovFetchStatusException);
        assertEquals("only the first attempt was sent", 1, fixture.protectedServer.getRequestCount());
    }

    @Test
    public void theFunctionRunsOnTheThreadOfEachAttemptAtTheSameTime() throws Exception {
        start();
        // each call waits in the function until the other call is in it too, so they must run at the same time
        java.util.concurrent.CountDownLatch both = new java.util.concurrent.CountDownLatch(2);
        // OkHttp names its threads after the URL, so the threads themselves are compared
        List<Thread> threads = Collections.synchronizedList(new ArrayList<>());
        ApproovService.setRequestDecision(outcome -> {
            threads.add(Thread.currentThread());
            both.countDown();
            try {
                return both.await(10, TimeUnit.SECONDS) ? ApproovDecision.PROCEED : ApproovDecision.FAIL;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return ApproovDecision.FAIL;
            }
        });
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(2);
        List<Object> results = Collections.synchronizedList(new ArrayList<>());
        for (int i = 0; i < 2; i++) {
            ApproovService.getOkHttpClient().newCall(request()).enqueue(new okhttp3.Callback() {
                @Override
                public void onFailure(Call c, IOException e) {
                    results.add(e);
                    done.countDown();
                }

                @Override
                public void onResponse(Call c, Response response) {
                    results.add(response.code());
                    response.close();
                    done.countDown();
                }
            });
        }
        assertTrue("both calls ended", done.await(20, TimeUnit.SECONDS));
        assertEquals("both calls proceeded: " + results, java.util.Arrays.asList(200, 200), results);
        assertEquals("two threads: " + threads, 2, new java.util.HashSet<>(threads).size());
    }

    @Test
    public void aCallCanceledDuringTheDecisionIsNotSent() throws Exception {
        start();
        AtomicReference<Call> call = new AtomicReference<>();
        ApproovService.setRequestDecision(outcome -> {
            call.get().cancel();
            return ApproovDecision.PROCEED;
        });
        Call started = ApproovService.getOkHttpClient().newCall(request());
        call.set(started);
        try (Response response = started.execute()) {
            fail("a canceled call must not be sent, got " + response.code());
        } catch (IOException expected) {
            assertEquals("Canceled", expected.getMessage());
        }
        assertEquals("nothing reached the server", 0, fixture.protectedServer.getRequestCount());
    }

    @Test
    public void nullRemovesTheFunction() throws Exception {
        start();
        recorder.answer = ApproovDecision.FAIL;
        ApproovService.setRequestDecision(null);
        nextTokenStatus("INTERNAL_ERROR");
        RecordedRequest recorded = sent(request(), fixture.protectedServer);
        assertEquals("INTERNAL_ERROR", recorded.getHeader("Approov-Status"));
        assertTrue(recorder.outcomes.isEmpty());
        assertNull(ApproovService.getRequestDecision());
    }
}

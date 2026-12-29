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
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;

import io.approov.sdk.Approov;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemClock;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.Interceptor;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * Each network attempt reads the request decision of the app and the exclusions as they are at that attempt. A change
 * applies from the next attempt, also when that is a redirect of a call in flight. A request held before its first
 * attempt reads them when it is sent.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class EachAttemptReads400Test {
    // an SDK hook that runs an action just after the next token fetch
    private static final class ChangingSdk extends RecordingSdk {
        // runs after the next token fetch is answered
        volatile Runnable afterFetch;

        @Override
        public Approov.TokenFetchResult fetchApproovTokenAndWait(String url) {
            Approov.TokenFetchResult result = super.fetchApproovTokenAndWait(url);
            Runnable after = afterFetch;
            afterFetch = null;
            if (after != null)
                after.run();
            return result;
        }
    }

    private TwoOriginFixture fixture;
    private ChangingSdk sdk;

    // starts the package without a request decision; if held, an app network interceptor holds the first attempt and
    // runs the given action before the Approov interceptor reads the decision
    private void start(boolean held, Runnable duringHold) throws Exception {
        fixture = new TwoOriginFixture(true);
        ApproovService.reset();
        sdk = RecordingSdk.install(new ChangingSdk());
        fixture.initialize();
        AtomicInteger attempts = new AtomicInteger();
        Interceptor holder = chain -> {
            if ((attempts.getAndIncrement() == 0) && held) {
                ShadowSystemClock.advanceBy(Duration.ofSeconds(10));
                if (duringHold != null)
                    duringHold.run();
            }
            return chain.proceed(chain.request());
        };
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder().addNetworkInterceptor(holder));
    }

    @After
    public void tearDown() throws Exception {
        if (fixture != null)
            fixture.shutdown();
        ApproovService.reset();
        RecordingSdk.uninstall();
    }

    // sets a request decision that stops a request whose token fetch fails with INTERNAL_ERROR, and makes the next
    // token fetch fail so
    private static void changeToStopAFailure() {
        ApproovService.setRequestDecision(outcome ->
                (outcome.getTokenFetchStatus() == Approov.TokenFetchStatus.INTERNAL_ERROR)
                        ? ApproovDecision.FAIL : ApproovDecision.PROCEED);
        TwoProtectedOrigins.nextStatus("fetchApproovToken", "INTERNAL_ERROR");
    }

    @Test
    public void aRedirectAfterADecisionIsSetFailsAndIsNotSent() throws Exception {
        start(false, null);
        // the change is made once the first attempt has its token, so the redirect is the first attempt after it
        sdk.afterFetch = EachAttemptReads400Test::changeToStopAFailure;
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", "/next"));
        fixture.protectedServer.enqueue(new MockResponse().setBody("must-not-be-sent"));
        ApproovFetchStatusException e = assertThrows(ApproovFetchStatusException.class,
                () -> ApproovService.getOkHttpClient().newCall(
                        new Request.Builder().url(fixture.protectedServer.url("/start")).build()).execute().close());
        assertSame(Approov.TokenFetchStatus.INTERNAL_ERROR, e.getTokenFetchStatus());
        RecordedRequest start = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertEquals("control: the first attempt has a token", "SUCCESS", start.getHeader("Approov-Status"));
        assertEquals("the redirect is not sent", 1, fixture.protectedServer.getRequestCount());
        assertEquals("one token fetch for each attempt", 2, sdk.count("fetchApproovTokenAndWait"));
    }

    @Test
    public void anExclusionSetBetweenTwoAttemptsAppliesToTheNext() throws Exception {
        start(false, null);
        sdk.afterFetch = () -> ApproovService.addExclusionURLRegex("/next");
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", "/next"));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(
                new Request.Builder().url(fixture.protectedServer.url("/start")).build()).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest start = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest next = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertEquals("control: the first attempt has a token", "SUCCESS", start.getHeader("Approov-Status"));
        assertEquals("/next", next.getPath());
        LocalHttpsFixture.assertNoApproovHeaders(next);
        assertEquals("no token fetch for the excluded attempt", 1, sdk.count("fetchApproovTokenAndWait"));
    }

    @Test
    public void aHeldRequestIsDecidedByTheDecisionAtSendTime() throws Exception {
        // the change is made while the request is held, before its first attempt reads the decision
        start(true, EachAttemptReads400Test::changeToStopAFailure);
        ApproovFetchStatusException e = assertThrows(ApproovFetchStatusException.class,
                () -> ApproovService.getOkHttpClient().newCall(
                        new Request.Builder().url(fixture.protectedServer.url("/held")).build()).execute().close());
        assertSame(Approov.TokenFetchStatus.INTERNAL_ERROR, e.getTokenFetchStatus());
        assertEquals("nothing sent", 0, fixture.protectedServer.getRequestCount());
        assertEquals("one token fetch, at send time", 1, sdk.count("fetchApproovTokenAndWait"));
    }

    @Test
    public void aDecisionSetBeforeTheRequestGovernsIt() throws Exception {
        // control: a change made before the request is processed applies to it
        start(false, null);
        changeToStopAFailure();
        assertThrows(ApproovFetchStatusException.class, () -> ApproovService.getOkHttpClient().newCall(
                new Request.Builder().url(fixture.protectedServer.url("/later")).build()).execute().close());
        assertEquals("nothing sent", 0, fixture.protectedServer.getRequestCount());
    }
}

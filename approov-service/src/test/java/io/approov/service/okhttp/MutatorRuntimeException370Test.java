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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.util.Log;

import com.criticalblue.approovsdk.Approov;
import com.criticalblue.minisdk.testing.AttesterProxyController;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;
import org.robolectric.shadows.ShadowSystemClock;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import okhttp3.Request;
import okhttp3.mockwebserver.MockResponse;

/**
 * A RuntimeException thrown by the app's own service mutator
 * never escapes the request path as such. The layer converts it to an
 * ApproovException, an IOException, with the original as its cause, logs it at
 * error level naming the hook, and the request fails through OkHttp's normal
 * error channel: execute() throws it and an enqueued call receives it in
 * onFailure, with nothing rethrown on the dispatcher thread and nothing sent. An
 * app aborts a request from a hook by throwing an ApproovException (the hooks
 * declare ApproovException, as in 3.5.8), which is wrapped the same way: an
 * ApproovException naming the hook with the app's exception as its cause.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class MutatorRuntimeException370Test {
    private LocalHttpsFixture fixture;
    private RequestPathProbe probe;

    /**
     * A mutator with the default decisions that throws from one chosen hook. It
     * also reports support for protection refresh, which the layer must not ask.
     */
    static final class ThrowingMutator implements ApproovServiceMutator {
        final String hook;
        final Supplier<? extends Exception> failure;
        volatile Exception lastThrown;

        ThrowingMutator(String hook, Supplier<? extends Exception> failure) {
            this.hook = hook;
            this.failure = failure;
        }

        // the hooks declare ApproovException, so a hook throws either that or a RuntimeException
        private void trip(String name) throws ApproovException {
            if (!name.equals(hook))
                return;
            Exception e = failure.get();
            lastThrown = e;
            if (e instanceof ApproovException)
                throw (ApproovException) e;
            if (e instanceof RuntimeException)
                throw (RuntimeException) e;
            throw new AssertionError("a hook cannot throw " + e);
        }

        // for the hooks that declare no checked exception
        private void tripUnchecked(String name) {
            try {
                trip(name);
            } catch (ApproovException e) {
                throw new AssertionError("a hook declaring no checked exception cannot throw " + e, e);
            }
        }

        private void tripDirect(String name) throws ApproovException {
            trip(name);
        }

        @Override
        public void handlePrecheckResult(Approov.TokenFetchResult approovResults) throws ApproovException {
            tripDirect("handlePrecheckResult");
            ApproovServiceMutator.super.handlePrecheckResult(approovResults);
        }

        @Override
        public void handleFetchTokenResult(Approov.TokenFetchResult approovResults) throws ApproovException {
            tripDirect("handleFetchTokenResult");
            ApproovServiceMutator.super.handleFetchTokenResult(approovResults);
        }

        @Override
        public void handleFetchSecureStringResult(Approov.TokenFetchResult approovResults, String operation,
                String key) throws ApproovException {
            tripDirect("handleFetchSecureStringResult");
            ApproovServiceMutator.super.handleFetchSecureStringResult(approovResults, operation, key);
        }

        @Override
        public void handleFetchCustomJWTResult(Approov.TokenFetchResult approovResults) throws ApproovException {
            tripDirect("handleFetchCustomJWTResult");
            ApproovServiceMutator.super.handleFetchCustomJWTResult(approovResults);
        }

        @Override
        public boolean handleInterceptorShouldProcessRequest(Request request) throws ApproovException {
            trip("handleInterceptorShouldProcessRequest");
            return ApproovServiceMutator.super.handleInterceptorShouldProcessRequest(request);
        }

        @Override
        public boolean handleInterceptorFetchTokenResult(Approov.TokenFetchResult approovResults, String url)
                throws ApproovException {
            trip("handleInterceptorFetchTokenResult");
            return ApproovServiceMutator.super.handleInterceptorFetchTokenResult(approovResults, url);
        }

        @Override
        public boolean handleInterceptorHeaderSubstitutionResult(Approov.TokenFetchResult approovResults,
                String header) throws ApproovException {
            trip("handleInterceptorHeaderSubstitutionResult");
            return ApproovServiceMutator.super.handleInterceptorHeaderSubstitutionResult(approovResults, header);
        }

        @Override
        public boolean handleInterceptorQueryParamSubstitutionResult(Approov.TokenFetchResult approovResults,
                String queryKey) throws ApproovException {
            trip("handleInterceptorQueryParamSubstitutionResult");
            return ApproovServiceMutator.super.handleInterceptorQueryParamSubstitutionResult(approovResults,
                    queryKey);
        }

        @Override
        public Request handleInterceptorProcessedRequest(Request request, ApproovRequestMutations changes)
                throws ApproovException {
            trip("handleInterceptorProcessedRequest");
            return ApproovServiceMutator.super.handleInterceptorProcessedRequest(request, changes);
        }

        @Override
        public boolean supportsProtectionRefresh() {
            tripUnchecked("supportsProtectionRefresh");
            return true;
        }

        @Override
        public boolean handlePinningShouldProcessRequest(Request request) {
            tripUnchecked("handlePinningShouldProcessRequest");
            return ApproovServiceMutator.super.handlePinningShouldProcessRequest(request);
        }

        @Override
        public String toString() {
            return "ThrowingMutator(" + hook + ")";
        }
    }

    private static final List<Supplier<RuntimeException>> FAILURES = new ArrayList<>();

    static {
        FAILURES.add(() -> new NullPointerException("app null pointer"));
        FAILURES.add(() -> new IllegalStateException("app illegal state"));
    }

    // every hook on the request path, each reached by the request that requestFor gives
    private static final String[] REQUEST_PATH_HOOKS = {
        "handleInterceptorShouldProcessRequest",
        "handleInterceptorFetchTokenResult",
        "handleInterceptorHeaderSubstitutionResult",
        "handleInterceptorQueryParamSubstitutionResult",
        "handleInterceptorProcessedRequest",
        "handlePinningShouldProcessRequest",
    };

    @Before
    public void setUp() throws Exception {
        fixture = new LocalHttpsFixture(false);
        AttesterProxyController.loadScenarioJson("{\"activeCase\": \"local\", \"cases\": {\"local\": {"
                + "\"protectedDomains\": [\"localhost\"],"
                + "\"pins\": {\"public-key-sha256\": {\"localhost\": []}},"
                + "\"initialSecureStrings\": {\"the-key\": \"the-secret\"}}}}");
        ApproovService.reset();
        ApproovService.initialize(fixture.context, LocalHttpsFixture.CONFIG);
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder());
        ApproovService.addSubstitutionHeader("X-Api-Key", null);
        ApproovService.addSubstitutionQueryParam("key");
        probe = new RequestPathProbe(fixture);
    }

    @After
    public void tearDown() throws Exception {
        probe.close();
        fixture.shutdown();
        ApproovService.reset();
    }

    private Request requestFor(String hook) {
        switch (hook) {
            case "handleInterceptorHeaderSubstitutionResult":
                return new Request.Builder().url(fixture.server.url("/p")).header("X-Api-Key", "the-key").build();
            case "handleInterceptorQueryParamSubstitutionResult":
                return new Request.Builder().url(fixture.server.url("/p?key=the-key")).build();
            default:
                RequestPathProbe.networkInterceptor = null;
                return new Request.Builder().url(fixture.server.url("/p")).build();
        }
    }

    private static boolean loggedErrorNaming(String hook) {
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            if ((item.type == Log.ERROR) && (item.msg != null) && item.msg.contains(hook))
                return true;
        }
        return false;
    }

    @Test
    public void runtimeExceptionFromEveryRequestPathHookIsAnApproovExceptionWithItsCause() throws Exception {
        for (String hook : REQUEST_PATH_HOOKS) {
            for (Supplier<RuntimeException> failure : FAILURES) {
                for (boolean enqueued : new boolean[] {true, false}) {
                    ThrowingMutator mutator = new ThrowingMutator(hook, failure);
                    ApproovService.setServiceMutator(mutator);
                    ShadowLog.reset();
                    int before = fixture.server.getRequestCount();
                    RequestPathProbe.Outcome outcome = probe.run(requestFor(hook), enqueued);
                    String what = hook + " " + (enqueued ? "enqueue" : "execute") + " " + mutator.lastThrown;
                    assertNotNull(what + ": the hook was never reached: " + outcome, mutator.lastThrown);
                    ApproovException e = RequestPathProbe.assertFailure(what, outcome, ApproovException.class);
                    assertSame(what + ": the cause is the hook's exception", mutator.lastThrown, e.getCause());
                    assertTrue(what + ": the message names the hook: " + e.getMessage(),
                            e.getMessage().contains(hook));
                    assertTrue(what + ": an error naming the hook is logged", loggedErrorNaming(hook));
                    assertEquals(what + ": requests sent", 0, fixture.server.getRequestCount() - before);
                }
            }
        }
    }

    @Test
    public void anAppAbortFromARequestPathHookIsAnApproovExceptionNamingTheHook() throws Exception {
        for (String hook : REQUEST_PATH_HOOKS) {
            if ("handlePinningShouldProcessRequest".equals(hook))
                continue; // declares no checked exception, so it cannot abort with an ApproovException
            for (boolean enqueued : new boolean[] {true, false}) {
                ThrowingMutator mutator = new ThrowingMutator(hook, () -> new ApproovException("app abort"));
                ApproovService.setServiceMutator(mutator);
                RequestPathProbe.Outcome outcome = probe.run(requestFor(hook), enqueued);
                String what = hook + " " + (enqueued ? "enqueue" : "execute");
                ApproovException e = RequestPathProbe.assertFailure(what, outcome, ApproovException.class);
                assertNotSame(what + ": wrapped, not passed through", mutator.lastThrown, e);
                assertSame(what + ": the layer's own ApproovException: " + e, ApproovException.class, e.getClass());
                assertSame(what + ": the cause is the app's exception", mutator.lastThrown, e.getCause());
                assertTrue(what + ": the message names the hook: " + e.getMessage(), e.getMessage().contains(hook));
            }
        }
        assertEquals(0, fixture.server.getRequestCount());
    }

    @Test
    public void supportsProtectionRefreshIsNeverCalled() throws Exception {
        // a request held past the old refresh period is processed once, at send time,
        // and the layer does not ask the mutator about a refresh
        ApproovService.setStaleProtectionRefreshPeriod(1);
        RequestPathProbe.networkInterceptor = chain -> {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(10));
            return chain.proceed(chain.request());
        };
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder()
                .addNetworkInterceptor(RequestPathProbe.networkInterceptor));
        for (boolean enqueued : new boolean[] {true, false}) {
            ThrowingMutator mutator = new ThrowingMutator("supportsProtectionRefresh",
                    () -> new IllegalStateException("must not be called"));
            ApproovService.setServiceMutator(mutator);
            fixture.server.enqueue(new MockResponse().setBody("ok"));
            RequestPathProbe.Outcome outcome = probe.run(
                    new Request.Builder().url(fixture.server.url("/p")).build(), enqueued);
            assertNull("supportsProtectionRefresh was called: " + outcome, mutator.lastThrown);
            assertNull(outcome.toString(), outcome.failure);
            fixture.server.takeRequest(1, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    @Test
    public void processedRequestCallbackReturningNullFailsTheRequest() throws Exception {
        ApproovService.setServiceMutator(new ApproovServiceMutator() {
            @Override
            public Request handleInterceptorProcessedRequest(Request request, ApproovRequestMutations changes) {
                return null;
            }
        });
        for (boolean enqueued : new boolean[] {true, false}) {
            ApproovException e = RequestPathProbe.assertFailure("null processed request",
                    probe.run(requestFor("handleInterceptorProcessedRequest"), enqueued), ApproovException.class);
            assertTrue(e.getMessage(), e.getMessage().contains("handleInterceptorProcessedRequest"));
        }
        assertEquals(0, fixture.server.getRequestCount());
    }

    private interface DirectCall {
        void call() throws ApproovException;
    }

    @Test
    public void runtimeExceptionFromADirectMethodHookIsAnApproovExceptionWithItsCause() throws Exception {
        Object[][] cases = {
            {"handleFetchTokenResult", (DirectCall) () -> ApproovService.fetchToken(fixture.server.url("/p").toString())},
            {"handleFetchSecureStringResult", (DirectCall) () -> ApproovService.fetchSecureString("the-key", null)},
            {"handleFetchCustomJWTResult", (DirectCall) () -> ApproovService.fetchCustomJWT("{}")},
            {"handlePrecheckResult", (DirectCall) ApproovService::precheck},
        };
        for (Object[] c : cases) {
            String hook = (String) c[0];
            for (Supplier<RuntimeException> failure : FAILURES) {
                ThrowingMutator mutator = new ThrowingMutator(hook, failure);
                ApproovService.setServiceMutator(mutator);
                try {
                    ((DirectCall) c[1]).call();
                    fail(hook + " must throw");
                } catch (ApproovException e) {
                    assertSame(hook, mutator.lastThrown, e.getCause());
                    assertTrue(hook + ": " + e.getMessage(), e.getMessage().contains(hook));
                } catch (RuntimeException e) {
                    throw new AssertionError(hook + " leaked " + e, e);
                }
            }
        }
    }
}

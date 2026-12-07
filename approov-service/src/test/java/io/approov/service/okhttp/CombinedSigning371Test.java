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
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.criticalblue.approovsdk.Approov;
import com.criticalblue.minisdk.testing.AttesterProxyController;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemClock;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.time.Duration;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.Interceptor;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * The signer makes the decisions of another mutator: every decision hook calls the hook of that mutator, and
 * its processed request hook calls the one of that mutator first and then signs the result. A rebuilt attempt,
 * such as a redirect, calls the processed request hook of that mutator again and is signed again. A stale
 * protection refresh signs the request again but calls that hook only if that mutator supports a refresh.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class CombinedSigning371Test {
    private TwoOriginFixture fixture;
    private RecordingSdk sdk;

    private void start() throws Exception {
        fixture = new TwoOriginFixture(true);
        ApproovService.reset();
        sdk = RecordingSdk.install();
        fixture.initialize();
    }

    @After
    public void tearDown() throws Exception {
        if (fixture != null)
            fixture.shutdown();
        ApproovService.reset();
        RecordingSdk.uninstall();
    }

    private Request request(String path) {
        return new Request.Builder().url(fixture.protectedServer.url(path)).build();
    }

    // a SUCCESS token fetch result from the SDK
    private static Approov.TokenFetchResult success() {
        Approov.TokenFetchResult result = Approov.fetchApproovTokenAndWait("https://localhost/data");
        assertSame("control: a SUCCESS result", Approov.TokenFetchStatus.SUCCESS, result.getStatus());
        return result;
    }

    // an app mutator that records every hook call with its arguments and decides the opposite of the interface
    // default for a SUCCESS result, so that a decision the signer made itself is told apart from its own
    static final class RecordingDecisions implements ApproovServiceMutator {
        final List<String> hooks = Collections.synchronizedList(new ArrayList<>());
        final List<Object[]> arguments = Collections.synchronizedList(new ArrayList<>());
        final Request processed = new Request.Builder().url("https://localhost/processed").build();
        Request processedResult = processed;

        private void record(String hook, Object... args) {
            hooks.add(hook);
            arguments.add(args);
        }

        @Override
        public void handlePrecheckResult(Approov.TokenFetchResult approovResults) throws ApproovException {
            record("handlePrecheckResult", approovResults);
            throw new ApproovException("decided by handlePrecheckResult");
        }

        @Override
        public void handleFetchTokenResult(Approov.TokenFetchResult approovResults) throws ApproovException {
            record("handleFetchTokenResult", approovResults);
            throw new ApproovException("decided by handleFetchTokenResult");
        }

        @Override
        public void handleFetchSecureStringResult(Approov.TokenFetchResult approovResults, String operation,
                String key) throws ApproovException {
            record("handleFetchSecureStringResult", approovResults, operation, key);
            throw new ApproovException("decided by handleFetchSecureStringResult");
        }

        @Override
        public void handleFetchCustomJWTResult(Approov.TokenFetchResult approovResults) throws ApproovException {
            record("handleFetchCustomJWTResult", approovResults);
            throw new ApproovException("decided by handleFetchCustomJWTResult");
        }

        @Override
        public boolean handleInterceptorShouldProcessRequest(Request request) {
            record("handleInterceptorShouldProcessRequest", request);
            return false;
        }

        @Override
        public boolean handleInterceptorFetchTokenResult(Approov.TokenFetchResult approovResults, String url) {
            record("handleInterceptorFetchTokenResult", approovResults, url);
            return false;
        }

        @Override
        public boolean handleInterceptorHeaderSubstitutionResult(Approov.TokenFetchResult approovResults,
                String header) {
            record("handleInterceptorHeaderSubstitutionResult", approovResults, header);
            return false;
        }

        @Override
        public boolean handleInterceptorQueryParamSubstitutionResult(Approov.TokenFetchResult approovResults,
                String queryKey) {
            record("handleInterceptorQueryParamSubstitutionResult", approovResults, queryKey);
            return false;
        }

        @Override
        public Request handleInterceptorProcessedRequest(Request request, ApproovRequestMutations changes) {
            record("handleInterceptorProcessedRequest", request, changes);
            return processedResult;
        }

        @Override
        public boolean supportsProtectionRefresh() {
            record("supportsProtectionRefresh");
            return false;
        }

        @Override
        public boolean handlePinningShouldProcessRequest(Request request) {
            record("handlePinningShouldProcessRequest", request);
            return false;
        }
    }

    interface ThrowingCall {
        void run() throws ApproovException;
    }

    private static void assertDecidedBy(String hook, ThrowingCall call) {
        try {
            call.run();
            fail(hook + ": the signer decided itself");
        } catch (ApproovException e) {
            assertEquals(hook, "decided by " + hook, e.getMessage());
        }
    }

    @Test
    public void everyHookOfTheMutatorInterfaceIsForwardedOnTheFirstPassExceptTheRefreshSupport() throws Exception {
        start();
        Approov.TokenFetchResult success = success();
        Request request = request("/data");
        RecordingDecisions decisions = new RecordingDecisions();
        ApproovDefaultMessageSigning signer = new ApproovDefaultMessageSigning(decisions);
        Set<String> hooks = new TreeSet<>();
        for (Method hook : ApproovServiceMutator.class.getDeclaredMethods()) {
            if (!hook.isDefault() || hook.getName().equals("supportsProtectionRefresh"))
                continue;
            hooks.add(hook.getName());
            Class<?>[] types = hook.getParameterTypes();
            Object[] args = new Object[types.length];
            for (int i = 0; i < types.length; i++) {
                if (types[i] == Request.class)
                    args[i] = request;
                else if (types[i] == Approov.TokenFetchResult.class)
                    args[i] = success;
                else if (types[i] == String.class)
                    args[i] = "argument-" + i;
                else if (types[i] == ApproovRequestMutations.class)
                    args[i] = new ApproovRequestMutations();
                else
                    fail(hook.getName() + ": a parameter type the test does not know: " + types[i]);
            }
            decisions.hooks.clear();
            decisions.arguments.clear();
            try {
                signer.getClass().getMethod(hook.getName(), types).invoke(signer, args);
            } catch (InvocationTargetException e) {
                assertTrue(hook.getName() + ": " + e.getCause(), e.getCause() instanceof ApproovException);
            }
            assertEquals(hook.getName() + " is forwarded", Collections.singletonList(hook.getName()),
                    decisions.hooks);
            assertTrue(hook.getName() + " passes its arguments", Arrays.equals(args, decisions.arguments.get(0)));
        }
        assertTrue("the hooks found: " + hooks, hooks.size() >= 10);
    }

    @Test
    public void eachDecisionHookIsTheDecisionsOwn() throws Exception {
        start();
        Approov.TokenFetchResult success = success();
        Request request = request("/data");
        RecordingDecisions decisions = new RecordingDecisions();
        ApproovDefaultMessageSigning signer = new ApproovDefaultMessageSigning(decisions);

        // the interface default on SUCCESS is true for each of these, or no exception
        assertFalse(signer.handleInterceptorShouldProcessRequest(request));
        assertFalse(signer.handleInterceptorFetchTokenResult(success, "https://localhost/data"));
        assertFalse(signer.handleInterceptorHeaderSubstitutionResult(success, "X-Api-Key"));
        assertFalse(signer.handleInterceptorQueryParamSubstitutionResult(success, "key"));
        assertFalse(signer.handlePinningShouldProcessRequest(request));
        assertDecidedBy("handlePrecheckResult", () -> signer.handlePrecheckResult(success));
        assertDecidedBy("handleFetchTokenResult", () -> signer.handleFetchTokenResult(success));
        assertDecidedBy("handleFetchSecureStringResult",
                () -> signer.handleFetchSecureStringResult(success, "lookup", "the-key"));
        assertDecidedBy("handleFetchCustomJWTResult", () -> signer.handleFetchCustomJWTResult(success));
    }

    @Test
    public void theProcessedRequestHookOfTheDecisionsRunsFirstAndItsNullResultPropagates() throws Exception {
        start();
        Request request = request("/data");
        ApproovRequestMutations changes = new ApproovRequestMutations();
        RecordingDecisions decisions = new RecordingDecisions();
        ApproovDefaultMessageSigning signer = new ApproovDefaultMessageSigning(decisions);
        // a request without a token header is not signed, so the processed request is the decisions' own
        assertSame(decisions.processed, signer.handleInterceptorProcessedRequest(request, changes));
        assertSame(request, decisions.arguments.get(0)[0]);
        decisions.processedResult = null;
        assertNull(signer.handleInterceptorProcessedRequest(request, changes));
        assertEquals(Arrays.asList("handleInterceptorProcessedRequest", "handleInterceptorProcessedRequest"),
                decisions.hooks);
    }

    @Test
    public void theSignerSupportsAProtectionRefreshWhateverTheDecisions() {
        RecordingDecisions decisions = new RecordingDecisions();
        assertFalse("control: the app's mutator does not support a refresh", decisions.supportsProtectionRefresh());
        decisions.hooks.clear();
        assertTrue(new ApproovDefaultMessageSigning(decisions).supportsProtectionRefresh());
        assertEquals("the signer answers itself", Collections.emptyList(), decisions.hooks);
    }

    @Test
    public void aRefreshDoesNotCallTheProcessedRequestHookOfDecisionsThatDoNotSupportARefresh() throws Exception {
        start();
        Request request = request("/data");
        ApproovRequestMutations refresh = new ApproovRequestMutations();
        refresh.setProtectionRefresh(true);
        RecordingDecisions decisions = new RecordingDecisions();
        ApproovDefaultMessageSigning signer = new ApproovDefaultMessageSigning(decisions);
        // a request without a token header is not signed, so the result is the request the hook was given
        assertSame("the decisions made no change", request, signer.handleInterceptorProcessedRequest(request, refresh));
        assertEquals("the decisions were only asked whether they support a refresh",
                Collections.singletonList("supportsProtectionRefresh"), decisions.hooks);
    }

    // an app mutator that adds a header in its processed request hook, counts the calls to that hook and answers
    // the refresh question as it is told
    static final class CountingDecisions implements ApproovServiceMutator {
        final boolean refresh;
        final AtomicInteger processed = new AtomicInteger();

        CountingDecisions(boolean refresh) {
            this.refresh = refresh;
        }

        @Override
        public Request handleInterceptorProcessedRequest(Request request, ApproovRequestMutations changes) {
            processed.incrementAndGet();
            return request.newBuilder().header("Decisions", "app").build();
        }

        @Override
        public boolean supportsProtectionRefresh() {
            return refresh;
        }
    }

    // sends a request that the server redirects once to the same origin, under a combined signer that makes the
    // given decisions, and gets both requests as the server received them
    private List<RecordedRequest> sendRedirected(ApproovServiceMutator decisions) throws Exception {
        start();
        ApproovService.setServiceMutator(ApproovDefaultMessageSigning.combined(decisions));
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder());
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", "/next"));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(request("/start")).execute()) {
            assertEquals(200, response.code());
        }
        List<RecordedRequest> recorded = Arrays.asList(fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS),
                fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS));
        assertNotNull(recorded.get(0));
        assertNotNull(recorded.get(1));
        assertEquals("/next", recorded.get(1).getPath());
        return recorded;
    }

    // sends a request that an app network interceptor holds beyond the stale protection refresh period, under a
    // combined signer that makes the given decisions, and gets the request as the server received it
    private RecordedRequest sendHeld(ApproovServiceMutator decisions) throws Exception {
        start();
        ApproovService.setServiceMutator(ApproovDefaultMessageSigning.combined(decisions));
        AtomicInteger attempts = new AtomicInteger();
        Interceptor hold = chain -> {
            if (attempts.getAndIncrement() == 0)
                ShadowSystemClock.advanceBy(Duration.ofSeconds(10));
            return chain.proceed(chain.request());
        };
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder().addNetworkInterceptor(hold));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(request("/data")).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest recorded = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(recorded);
        return recorded;
    }

    private static void assertSignedWithBoth(String what, RecordedRequest recorded) {
        String signature = recorded.getHeader("Signature");
        assertNotNull(what + " is signed", signature);
        assertTrue(what + ": " + signature, signature.contains("install=:") && signature.contains("account=:"));
    }

    @Test
    public void aSameOriginRedirectIsProcessedAgainByDecisionsThatDoNotSupportARefresh() throws Exception {
        CountingDecisions decisions = new CountingDecisions(false);
        List<RecordedRequest> recorded = sendRedirected(decisions);
        assertEquals("the processed request hook of the decisions runs for each request", 2,
                decisions.processed.get());
        assertEquals("app", recorded.get(0).getHeader("Decisions"));
        assertEquals("the redirect keeps the header of the decisions, once", Collections.singletonList("app"),
                recorded.get(1).getHeaders().values("Decisions"));
        assertSignedWithBoth("the first request", recorded.get(0));
        assertSignedWithBoth("the redirect", recorded.get(1));
    }

    @Test
    public void aSameOriginRedirectIsProcessedAgainByDecisionsThatSupportARefresh() throws Exception {
        CountingDecisions decisions = new CountingDecisions(true);
        List<RecordedRequest> recorded = sendRedirected(decisions);
        assertEquals("the processed request hook of the decisions runs for each request", 2,
                decisions.processed.get());
        assertEquals("app", recorded.get(1).getHeader("Decisions"));
        assertSignedWithBoth("the redirect", recorded.get(1));
    }

    @Test
    public void aStaleRequestIsSignedAgainButNotProcessedAgainByDecisionsThatDoNotSupportARefresh()
            throws Exception {
        CountingDecisions decisions = new CountingDecisions(false);
        RecordedRequest recorded = sendHeld(decisions);
        assertEquals("the processed request hook of the decisions runs once", 1, decisions.processed.get());
        assertEquals("the request is signed on the first pass and again on the refresh", 2,
                sdk.count("getInstallMessageSignature"));
        assertEquals("the refresh keeps the header the decisions added, once",
                Collections.singletonList("app"), recorded.getHeaders().values("Decisions"));
        assertSignedWithBoth("the refreshed request", recorded);
    }

    @Test
    public void aStaleRequestThatIsRedirectedIsProcessedAgainForTheRedirect() throws Exception {
        CountingDecisions decisions = new CountingDecisions(false);
        start();
        ApproovService.setServiceMutator(ApproovDefaultMessageSigning.combined(decisions));
        AtomicInteger attempts = new AtomicInteger();
        Interceptor hold = chain -> {
            if (attempts.getAndIncrement() == 0)
                ShadowSystemClock.advanceBy(Duration.ofSeconds(10));
            return chain.proceed(chain.request());
        };
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder().addNetworkInterceptor(hold));
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", "/next"));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(request("/start")).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest held = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest redirect = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(held);
        assertNotNull(redirect);
        assertEquals("the refreshed request keeps the header", "app", held.getHeader("Decisions"));
        assertEquals("the redirect keeps the header of the decisions, once", Collections.singletonList("app"),
                redirect.getHeaders().values("Decisions"));
        assertEquals("the processed request hook of the decisions runs on the first pass and for the redirect,"
                + " not on the stale refresh", 2, decisions.processed.get());
        assertSignedWithBoth("the redirect", redirect);
    }

    @Test
    public void aStaleRequestIsProcessedAgainByDecisionsThatSupportARefresh() throws Exception {
        CountingDecisions decisions = new CountingDecisions(true);
        RecordedRequest recorded = sendHeld(decisions);
        assertEquals("the processed request hook of the decisions runs on the refresh too", 2,
                decisions.processed.get());
        assertEquals("app", recorded.getHeader("Decisions"));
        assertSignedWithBoth("the refreshed request", recorded);
    }

    @Test
    public void theNoArgumentSignerStillMakesCloseFailureDecisions() throws Exception {
        start();
        ApproovDefaultMessageSigning plain = new ApproovDefaultMessageSigning();
        Request request = request("/data");
        Approov.TokenFetchResult success = success();
        assertTrue(plain.handleInterceptorShouldProcessRequest(request));
        assertTrue(plain.handlePinningShouldProcessRequest(request));
        assertTrue(plain.handleInterceptorFetchTokenResult(success, "https://localhost/data"));
        plain.handlePrecheckResult(success);
        assertEquals("ApproovDefaultMessageSigning", plain.toString());
    }

    // a NO_NETWORK token fetch result from the SDK
    private static Approov.TokenFetchResult noNetwork() {
        AttesterProxyController.setNextAttestationDirectiveJson(
                "{\"operation\": \"fetchApproovToken\", \"response\": {\"status\": \"NO_NETWORK\"}}");
        Approov.TokenFetchResult result = Approov.fetchApproovTokenAndWait("https://localhost/data");
        assertSame("control: a NO_NETWORK result", Approov.TokenFetchStatus.NO_NETWORK, result.getStatus());
        return result;
    }

    // the result of the token decision of the signer for a failed fetch, true if the request proceeds
    private static boolean proceedsOnNoNetwork(ApproovDefaultMessageSigning signer) {
        try {
            return signer.handleInterceptorFetchTokenResult(noNetwork(), "https://localhost/data");
        } catch (ApproovException e) {
            return false;
        }
    }

    @Test
    public void combinedMakesTheDecisionsGiven() throws Exception {
        start();
        assertTrue(proceedsOnNoNetwork(ApproovDefaultMessageSigning.combined(ApproovServiceMutator.ALWAYS_PROCEED)));
        assertFalse(proceedsOnNoNetwork(ApproovDefaultMessageSigning.combined(ApproovServiceMutator.CLOSE_FAILURE)));
        assertFalse("the DEFAULT decisions", proceedsOnNoNetwork(ApproovDefaultMessageSigning.combined()));
    }

    @Test
    public void combinedRejectsNullDecisions() {
        try {
            ApproovDefaultMessageSigning.combined(null);
            fail("null decisions must be rejected");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("decisions"));
        }
    }

    @Test
    public void combinedReturnsANewSignerEachTime() {
        assertNotSame(ApproovDefaultMessageSigning.combined(), ApproovDefaultMessageSigning.combined());
    }

    @Test
    public void combinedSignsWithBothTheInstallAndTheAccountSignature() throws Exception {
        start();
        ApproovService.setServiceMutator(ApproovDefaultMessageSigning.combined());
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder());
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(request("/data")).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest recorded = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(recorded);
        String input = recorded.getHeader("Signature-Input");
        String signature = recorded.getHeader("Signature");
        assertNotNull(input);
        assertNotNull(signature);
        assertTrue(input, input.contains("install=(") && input.contains("account=("));
        assertTrue(signature, signature.contains("install=:") && signature.contains("account=:"));
    }
}

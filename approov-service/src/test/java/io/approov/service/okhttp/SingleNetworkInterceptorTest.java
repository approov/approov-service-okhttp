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
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.criticalblue.approovsdk.Approov;
import com.criticalblue.minisdk.testing.AttesterProxyController;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.IOException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.SSLPeerUnverifiedException;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.CertificatePinner;
import okhttp3.EventListener;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;

/**
 * The Approov interceptor is the last network interceptor. It runs once for every network attempt, immediately
 * before the request is sent: a redirect, an Authenticator retry, a retry after a dropped connection and a
 * request held by an app interceptor each get a token fetch and a signature of their own, and the pins of the
 * token fetch of the attempt are the pins that are checked. These tests run in both OkHttp lanes.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class SingleNetworkInterceptorTest {
    private static final String PLACEHOLDER = "api-key-placeholder";
    private static final String SECRET = "real-api-key-value";
    private static final String FIRST_TOKEN = "token-for-the-first-host";
    private static final String TARGET_TOKEN = "token-for-the-target-host";
    private static final String FETCH = "fetchApproovTokenAndWait";
    private static final Pattern CREATED = Pattern.compile("created=(\\d+)");

    private static final String CONFIG_CHANGED = "{\"operation\": \"fetchApproovToken\", \"response\": "
            + "{\"status\": \"SUCCESS\", \"configChanged\": true, \"forceApplyPins\": false}}";

    /**
     * A recording SDK that notes when each token fetch starts and that can make a fetch wait: on a latch that the
     * test releases (block), or for a fixed time (delayMs).
     */
    static final class HookSdk extends RecordingSdk {
        final List<Long> fetchTimes = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch arrived = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        volatile boolean block;
        volatile long delayMs;

        // the pins for localhost that the next token fetch delivers, and those delivered, or null for the pins of
        // the scenario
        volatile String nextPin;
        private volatile String deliveredPin;

        @Override
        public Approov.TokenFetchResult fetchApproovTokenAndWait(String url) {
            fetchTimes.add(System.currentTimeMillis());
            try {
                if (block) {
                    arrived.countDown();
                    release.await(10, TimeUnit.SECONDS);
                }
                if (delayMs > 0)
                    Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (nextPin != null)
                deliveredPin = nextPin;
            return super.fetchApproovTokenAndWait(url);
        }

        @Override
        public Map<String, List<String>> getPins(String pinType) {
            Map<String, List<String>> pins = super.getPins(pinType);
            return (deliveredPin == null) ? pins
                    : Collections.singletonMap("localhost", Collections.singletonList(deliveredPin));
        }
    }

    // a signing mutator that counts how often the processed request hook runs
    static final class CountingSigning extends ApproovDefaultMessageSigning {
        final AtomicInteger hookRuns = new AtomicInteger();

        @Override
        public Request handleInterceptorProcessedRequest(Request request, ApproovRequestMutations changes)
                throws ApproovException {
            hookRuns.incrementAndGet();
            return super.handleInterceptorProcessedRequest(request, changes);
        }
    }

    private TwoOriginFixture two;
    private LocalHttpsFixture local;
    private HookSdk sdk;
    private final AtomicInteger attempts = new AtomicInteger();
    private final AtomicInteger callFailures = new AtomicInteger();

    @After
    public void tearDown() throws Exception {
        if (two != null)
            two.shutdown();
        if (local != null)
            local.shutdown();
        ApproovService.reset();
        RecordingSdk.uninstall();
    }

    // a builder that counts network attempts (an interceptor that runs before the Approov one) and failed calls
    private OkHttpClient.Builder counting(OkHttpClient.Builder builder) {
        return builder
                .addNetworkInterceptor(chain -> {
                    attempts.incrementAndGet();
                    return chain.proceed(chain.request());
                })
                .eventListener(new EventListener() {
                    @Override
                    public void callFailed(Call call, IOException ioe) {
                        callFailures.incrementAndGet();
                    }
                });
    }

    /** Two origins, with the other origin protected too (with a token of its own) or not. */
    private void startTwo(boolean otherProtected, UnaryOperator<OkHttpClient.Builder> customize) throws Exception {
        two = new TwoOriginFixture(true, PLACEHOLDER, SECRET);
        if (otherProtected) {
            String name = "two-protected-" + java.util.UUID.randomUUID();
            AttesterProxyController.reset();
            AttesterProxyController.loadScenarioJson("{\"activeCase\": \"" + name + "\", \"cases\": {\"" + name + "\": {"
                    + "\"protectedDomains\": [\"localhost\", \"127.0.0.1\"],"
                    + "\"pins\": {\"public-key-sha256\": {\"localhost\": [], \"127.0.0.1\": []}},"
                    + "\"fetchApproovToken\": ["
                    + "{\"urlRegex\": \"https://localhost:.*\", \"token\": \"" + FIRST_TOKEN + "\"},"
                    + "{\"urlRegex\": \"https://127.0.0.1:.*\", \"token\": \"" + TARGET_TOKEN + "\"}],"
                    + "\"initialSecureStrings\": {\"" + PLACEHOLDER + "\": \"" + SECRET + "\"}}}}");
        }
        ApproovService.reset();
        sdk = RecordingSdk.install(new HookSdk());
        two.initialize();
        ApproovService.addSubstitutionHeader("Api-Key", null);
        TestSigning.install();
        ApproovService.setOkHttpClientBuilder(customize.apply(counting(two.trustingBuilder())));
    }

    /** One protected origin (localhost) with message signing, and the origin pins it. */
    private void startLocal(boolean wrongPin, UnaryOperator<OkHttpClient.Builder> customize) throws Exception {
        local = new LocalHttpsFixture(wrongPin);
        ApproovService.reset();
        sdk = RecordingSdk.install(new HookSdk());
        ApproovService.initialize(local.context, LocalHttpsFixture.CONFIG);
        TestSigning.install();
        ApproovService.setOkHttpClientBuilder(customize.apply(counting(local.trustingBuilder())));
    }

    private static Request apiRequest(HttpUrl url) {
        return new Request.Builder().url(url).header("Api-Key", PLACEHOLDER).build();
    }

    private static long created(String signatureInput) {
        Matcher m = CREATED.matcher(signatureInput);
        return m.find() ? Long.parseLong(m.group(1)) : -1;
    }

    // ---- order: token fetch, then pin update, then pin check ----

    @Test
    public void pinsDeliveredByTheFetchOfThisAttemptAreTheOnesChecked() throws Exception {
        startLocal(true, b -> b);
        Request request = new Request.Builder().url(local.server.url("/pinned")).build();

        // read the pin of the server certificate with a client that has no Approov interceptor
        local.server.enqueue(new MockResponse().setBody("plain"));
        String pin;
        try (Response response = local.trustingBuilder().build().newCall(request).execute()) {
            pin = CertificatePinner.pin((X509Certificate) response.handshake().peerCertificates().get(0));
        }

        // control: the certificate does not match the pins held, so the connection is refused
        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            fail("the old pins must refuse the connection, got " + response.code());
        } catch (SSLPeerUnverifiedException expected) {
            // as expected
        }
        assertEquals("control: only the plain request reached the server", 1, local.server.getRequestCount());

        // the token fetch of the next attempt delivers the pin that matches, so that attempt succeeds
        sdk.nextPin = pin.substring("sha256/".length());
        AttesterProxyController.setNextAttestationDirectiveJson(CONFIG_CHANGED);
        local.server.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            assertEquals(200, response.code());
        }
        assertEquals(2, local.server.getRequestCount());
    }

    @Test
    public void aCertificateThatTheNewPinsRefuseGetsNoTokenOnTheWire() throws Exception {
        startLocal(false, b -> b);
        local.server.enqueue(new MockResponse().setBody("ok"));
        Request request = new Request.Builder().url(local.server.url("/revoked")).build();

        // control: the pins held accept the certificate
        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest control = local.server.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull("control: a token is sent", control.getHeader("Approov-Token"));

        // the fetch of the next attempt delivers pins that the certificate does not match
        AttesterProxyController.setNextAttestationDirectiveJson(CONFIG_CHANGED);
        AttesterProxyController.setNextPinningDirectiveJson("{\"operation\": \"getPins\", \"shouldFail\": true}");
        local.server.enqueue(new MockResponse().setBody("must-not-be-sent"));
        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            fail("the new pins must refuse the connection, got " + response.code());
        } catch (SSLPeerUnverifiedException expected) {
            // as expected
        }
        assertEquals("the request is not sent", 1, local.server.getRequestCount());
    }

    // ---- cancel during the token fetch ----

    @Test
    public void aCallCanceledDuringTheTokenFetchSendsNothing() throws Exception {
        startTwo(false, b -> b);
        two.protectedServer.enqueue(new MockResponse().setBody("must-not-be-sent"));
        sdk.block = true;
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Object> outcome = new AtomicReference<>();
        Call call = ApproovService.getOkHttpClient().newCall(apiRequest(two.protectedServer.url("/slow")));
        call.enqueue(new Callback() {
            @Override
            public void onFailure(Call c, IOException e) {
                outcome.set(e);
                done.countDown();
            }

            @Override
            public void onResponse(Call c, Response response) {
                outcome.set(response.code());
                response.close();
                done.countDown();
            }
        });
        assertTrue("the fetch started", sdk.arrived.await(10, TimeUnit.SECONDS));
        call.cancel();
        sdk.release.countDown();
        assertTrue("the call ended", done.await(10, TimeUnit.SECONDS));
        assertTrue("the call fails with an IOException: " + outcome.get(), outcome.get() instanceof IOException);
        assertEquals("nothing is on the wire", 0, two.protectedServer.getRequestCount());
    }

    // ---- a redirect, an Authenticator retry: each attempt has its own token and signature ----

    @Test
    public void aRedirectToAnotherProtectedHostGetsItsOwnTokenAndSignature() throws Exception {
        startTwo(true, b -> b);
        HttpUrl target = two.otherUrl("/other");
        two.protectedServer.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", target));
        two.otherServer.enqueue(new MockResponse().setBody("ok"));

        try (Response response = ApproovService.getOkHttpClient().newCall(
                apiRequest(two.protectedServer.url("/start"))).execute()) {
            assertEquals(200, response.code());
            assertNull("the request the app sees has no token", response.request().header("Approov-Token"));
            assertNull("the request the app sees has no signature", response.request().header("Signature"));
            assertEquals(PLACEHOLDER, response.request().header("Api-Key"));
            assertEquals("the request on the wire has the token", TARGET_TOKEN,
                    response.networkResponse().request().header("Approov-Token"));
            assertNull("the first response request has no token",
                    response.priorResponse().request().header("Approov-Token"));
        }

        RecordedRequest first = two.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest second = two.otherServer.takeRequest(5, TimeUnit.SECONDS);
        assertEquals(FIRST_TOKEN, first.getHeader("Approov-Token"));
        assertEquals("the second host has no token of the first", TARGET_TOKEN, second.getHeader("Approov-Token"));
        assertNotNull(first.getHeader("Signature-Input"));
        assertNotNull(second.getHeader("Signature-Input"));
        assertNotEquals("no signature of the first host", first.getHeader("Signature"), second.getHeader("Signature"));
        assertEquals("one token fetch for each attempt: " + sdk.snapshot(), 2, sdk.count(FETCH));
    }

    @Test
    public void aRedirectToAnUnprotectedHostGetsNothingMadeForTheFirst() throws Exception {
        startTwo(false, b -> b);
        two.protectedServer.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", two.otherUrl("/other")));
        two.otherServer.enqueue(new MockResponse().setBody("ok"));

        try (Response response = ApproovService.getOkHttpClient().newCall(
                apiRequest(two.protectedServer.url("/start"))).execute()) {
            assertEquals(200, response.code());
            assertNull(response.request().header("Approov-Token"));
            assertNull(response.networkResponse().request().header("Approov-Token"));
        }

        RecordedRequest first = two.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest second = two.otherServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull("control: the first host is protected", first.getHeader("Approov-Token"));
        assertEquals("control: the first host gets the secure string", SECRET, first.getHeader("Api-Key"));
        LocalHttpsFixture.assertNoApproovHeaders(second);
        assertEquals("no secure string for the other host", PLACEHOLDER, second.getHeader("Api-Key"));
        assertEquals("one secure string fetch only: " + sdk.snapshot(), 1, sdk.count("fetchSecureStringAndWait"));
    }

    @Test
    public void aRedirectToTheSameHostGetsItsOwnTokenAndSignature() throws Exception {
        startTwo(false, b -> b);
        two.protectedServer.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", "/second"));
        two.protectedServer.enqueue(new MockResponse().setBody("ok"));

        try (Response response = ApproovService.getOkHttpClient().newCall(
                apiRequest(two.protectedServer.url("/first"))).execute()) {
            assertEquals(200, response.code());
            assertNull("the request the app sees has no token", response.request().header("Approov-Token"));
            assertNull("the request the app sees has no signature", response.request().header("Signature"));
            assertNotNull("the request on the wire has the token",
                    response.networkResponse().request().header("Approov-Token"));
        }

        RecordedRequest first = two.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest second = two.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertEquals("/second", second.getPath());
        assertNotNull(first.getHeader("Approov-Token"));
        assertNotNull(second.getHeader("Approov-Token"));
        assertNotNull(second.getHeader("Signature-Input"));
        assertEquals("the app's placeholder is substituted for each attempt", SECRET, second.getHeader("Api-Key"));
        assertEquals("one token fetch for each attempt: " + sdk.snapshot(), 2, sdk.count(FETCH));
    }

    @Test
    public void anAuthenticatorRetryGetsItsOwnTokenAndSignature() throws Exception {
        AtomicReference<Request> seen = new AtomicReference<>();
        startTwo(false, b -> b.authenticator((route, response) -> {
            if (response.request().header("Authorization") != null)
                return null;
            seen.set(response.request());
            return response.request().newBuilder().header("Authorization", "Bearer retry").build();
        }));
        two.protectedServer.enqueue(new MockResponse().setResponseCode(401));
        two.protectedServer.enqueue(new MockResponse().setBody("ok"));

        try (Response response = ApproovService.getOkHttpClient().newCall(
                apiRequest(two.protectedServer.url("/auth"))).execute()) {
            assertEquals(200, response.code());
            assertNull(response.request().header("Approov-Token"));
            assertNotNull(response.networkResponse().request().header("Approov-Token"));
        }

        assertNotNull("the Authenticator ran", seen.get());
        assertNull("the Authenticator sees no token", seen.get().header("Approov-Token"));
        assertNull("the Authenticator sees no signature", seen.get().header("Signature"));
        assertEquals("the Authenticator sees the app's placeholder", PLACEHOLDER, seen.get().header("Api-Key"));
        RecordedRequest first = two.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest second = two.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(first.getHeader("Approov-Token"));
        assertNotNull(second.getHeader("Approov-Token"));
        assertEquals("Bearer retry", second.getHeader("Authorization"));
        assertNotNull(second.getHeader("Signature-Input"));
        assertEquals("one token fetch for each attempt: " + sdk.snapshot(), 2, sdk.count(FETCH));
    }

    // ---- a request held by an app interceptor ----

    @Test
    public void theTokenAndSignatureAreMadeAfterAnAppInterceptorHoldsTheRequest() throws Exception {
        AtomicReference<Boolean> hold = new AtomicReference<>(false);
        AtomicReference<Long> holdEnd = new AtomicReference<>(0L);
        startTwo(false, b -> b.addInterceptor(chain -> {
            if (hold.get()) {
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted");
                }
                holdEnd.set(System.currentTimeMillis());
            }
            return chain.proceed(chain.request());
        }));
        two.protectedServer.enqueue(new MockResponse().setBody("one"));
        two.protectedServer.enqueue(new MockResponse().setBody("two"));
        Request request = apiRequest(two.protectedServer.url("/held"));

        // a baseline request that is not held
        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            assertEquals(200, response.code());
        }
        hold.set(true);
        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            assertEquals(200, response.code());
        }

        assertEquals(2, sdk.fetchTimes.size());
        assertTrue("the token is fetched after the hold", sdk.fetchTimes.get(1) >= holdEnd.get());
        RecordedRequest baseline = two.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest held = two.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        long before = created(baseline.getHeader("Signature-Input"));
        long after = created(held.getHeader("Signature-Input"));
        if (before >= 0 && after >= 0)
            assertTrue("the signature is made after the hold: " + before + " " + after, after - before >= 1);
    }

    // ---- a retry after a dropped connection ----

    @Test
    public void aRetryAfterADroppedConnectionGetsANewTokenAndSignature() throws Exception {
        startTwo(false, b -> b.retryOnConnectionFailure(true));
        CountingSigning signing = new CountingSigning();
        signing.setDefaultFactory(ApproovDefaultMessageSigning.generateDefaultSignatureParametersFactory());
        ApproovService.setServiceMutator(signing);
        Request request = apiRequest(two.protectedServer.url("/drop"));

        // a first request, so that its connection is in the pool
        two.protectedServer.enqueue(new MockResponse().setBody("one"));
        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            assertEquals("one", response.body().string());
        }
        int fetchesBefore = sdk.count(FETCH);
        int hooksBefore = signing.hookRuns.get();

        // the server drops the pooled connection after it reads the next request, and OkHttp sends it again
        two.protectedServer.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST));
        two.protectedServer.enqueue(new MockResponse().setBody("two"));
        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            assertEquals(200, response.code());
        }

        assertEquals("the server saw the request twice more", 3, two.protectedServer.getRequestCount());
        assertEquals("a token fetch for each attempt: " + sdk.snapshot(), 2, sdk.count(FETCH) - fetchesBefore);
        assertEquals("the hooks ran for each attempt", 2, signing.hookRuns.get() - hooksBefore);
        two.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest dropped = two.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest retried = two.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(dropped.getHeader("Signature"));
        assertNotNull(retried.getHeader("Signature"));
        assertNotNull(retried.getHeader("Approov-Token"));
    }

    // ---- a hook that changes what OkHttp does not allow it to change ----

    // runs a request whose processed request hook applies the change; the call must fail with a message that
    // names the hook, and nothing must reach the server
    private void assertHookRejects(String path, boolean post, Function<Request, Request> change) throws Exception {
        startTwo(false, b -> b);
        two.protectedServer.enqueue(new MockResponse().setBody("must-not-be-sent"));
        ApproovService.setServiceMutator(new ApproovServiceMutator() {
            @Override
            public Request handleInterceptorProcessedRequest(Request r, ApproovRequestMutations changes) {
                return change.apply(r);
            }
        });
        Request.Builder builder = new Request.Builder().url(two.protectedServer.url(path));
        if (post)
            builder.post(RequestBody.create("a", MediaType.parse("text/plain")));
        try (Response response = ApproovService.getOkHttpClient().newCall(builder.build()).execute()) {
            fail("the request must fail, got " + response.code());
        } catch (ApproovException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("handleInterceptorProcessedRequest"));
        }
        assertEquals("nothing is sent", 0, two.protectedServer.getRequestCount());
        assertEquals("no retry", 1, attempts.get());
    }

    @Test
    public void aHookThatChangesTheHostFailsTheRequest() throws Exception {
        assertHookRejects("/host", false, r -> r.newBuilder()
                .url(r.url().newBuilder().host("example.org").build()).build());
    }

    @Test
    public void aHookThatChangesThePortFailsTheRequest() throws Exception {
        assertHookRejects("/port", false, r -> r.newBuilder()
                .url(r.url().newBuilder().port(r.url().port() == 65535 ? 65534 : r.url().port() + 1).build()).build());
    }

    @Test
    public void aHookThatChangesTheBodyFailsTheRequest() throws Exception {
        assertHookRejects("/body", true, r -> r.newBuilder()
                .post(RequestBody.create("b", MediaType.parse("text/plain"))).build());
    }

    @Test
    public void aHookThatChangesTheMethodFailsTheRequest() throws Exception {
        assertHookRejects("/method", true, r -> r.newBuilder().method("PUT", r.body()).build());
    }

    // ---- an abort reaches the app once ----

    @Test
    public void aCloseFailureAbortReachesTheAppOnceWithoutARetry() throws Exception {
        startTwo(false, b -> b);
        ApproovService.setServiceMutator(ApproovServiceMutator.CLOSE_FAILURE);
        AttesterProxyController.setNextAttestationDirectiveJson(
                "{\"operation\": \"fetchApproovToken\", \"response\": {\"status\": \"MITM_DETECTED\"}}");
        two.protectedServer.enqueue(new MockResponse().setBody("must-not-be-sent"));

        try (Response response = ApproovService.getOkHttpClient().newCall(
                apiRequest(two.protectedServer.url("/abort"))).execute()) {
            fail("CLOSE_FAILURE must abort, got " + response.code());
        } catch (ApproovNetworkException expected) {
            // as expected
        }
        assertEquals("one failure", 1, callFailures.get());
        assertEquals("one token fetch: " + sdk.snapshot(), 1, sdk.count(FETCH));
        assertEquals("one attempt", 1, attempts.get());
        assertEquals("nothing is sent", 0, two.protectedServer.getRequestCount());
    }

    @Test
    public void aPinFailureReachesTheAppOnceWithoutARetry() throws Exception {
        startLocal(true, b -> b);
        local.server.enqueue(new MockResponse().setBody("must-not-be-sent"));

        try (Response response = ApproovService.getOkHttpClient().newCall(
                new Request.Builder().url(local.server.url("/pin")).build()).execute()) {
            fail("the pin must refuse the connection, got " + response.code());
        } catch (SSLPeerUnverifiedException expected) {
            // as expected
        }
        assertEquals("one failure", 1, callFailures.get());
        assertEquals("one token fetch: " + sdk.snapshot(), 1, sdk.count(FETCH));
        assertEquals("one attempt", 1, attempts.get());
        assertEquals("nothing is sent", 0, local.server.getRequestCount());
    }

    // ---- a slow fetch while the server closes the idle connection ----

    @Test
    public void noTokenGoesOutOnAConnectionTheServerClosedDuringASlowFetch() throws Exception {
        startTwo(false, b -> b);
        // the server closes the connection after the first response, while it waits in the pool; no fixture
        // can close one connection at a chosen time, so this relies on the close that follows the response
        two.protectedServer.enqueue(new MockResponse().setBody("one").setSocketPolicy(SocketPolicy.DISCONNECT_AT_END));
        two.protectedServer.enqueue(new MockResponse().setBody("two"));
        two.protectedServer.enqueue(new MockResponse().setBody("three"));
        Request request = apiRequest(two.protectedServer.url("/idle"));

        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            assertEquals(200, response.code());
            assertEquals("one", response.body().string());
        }
        // the next fetch is slow, so the closed connection is noticed while it runs
        sdk.delayMs = 700;
        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            assertEquals("a retry on a new connection succeeds", 200, response.code());
        } catch (IOException e) {
            // a clean failure is also allowed
        }
        sdk.delayMs = 0;

        RecordedRequest recorded;
        int count = 0;
        while ((recorded = two.protectedServer.takeRequest(200, TimeUnit.MILLISECONDS)) != null) {
            count++;
            assertNotNull("every request that arrived is complete", recorded.getPath());
            assertNotNull("every request that arrived has its token", recorded.getHeader("Approov-Token"));
        }
        assertTrue("at least the first request arrived", count >= 1);
    }

    // ---- the query of the app is substituted only on the first attempt of a call ----

    // the Authenticator of these tests adds one credential and then gives up
    private static okhttp3.Authenticator addCredentialOnce() {
        return (route, response) -> {
            if (response.request().header("Authorization") != null)
                return null;
            return response.request().newBuilder().header("Authorization", "Bearer retry").build();
        };
    }

    @Test
    public void aFirstAttemptSubstitutesTheAppQuery() throws Exception {
        startTwo(false, b -> b.authenticator(addCredentialOnce()));
        ApproovService.addSubstitutionQueryParam("key");
        two.protectedServer.enqueue(new MockResponse().setResponseCode(401));
        two.protectedServer.enqueue(new MockResponse().setBody("ok"));
        HttpUrl url = two.protectedServer.url("/app").newBuilder().addQueryParameter("key", PLACEHOLDER).build();

        try (Response response = ApproovService.getOkHttpClient().newCall(
                new Request.Builder().url(url).build()).execute()) {
            assertEquals(200, response.code());
        }

        RecordedRequest first = two.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest retry = two.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertEquals("the first attempt is substituted", SECRET, first.getRequestUrl().queryParameter("key"));
        assertEquals("the retry to the same URL is substituted", SECRET, retry.getRequestUrl().queryParameter("key"));
        assertEquals("Bearer retry", retry.getHeader("Authorization"));
        assertTrue("the secure string is fetched: " + sdk.snapshot(), sdk.count("fetchSecureStringAndWait:" + PLACEHOLDER) >= 1);
    }

    // ---- the interceptor for a client that the app builds ----

    @Test
    public void theFactoryInterceptorProtectsAnAppBuiltClient() throws Exception {
        startLocal(false, b -> b);
        local.server.enqueue(new MockResponse().setBody("ok"));
        OkHttpClient client = local.trustingBuilder().addNetworkInterceptor(ApproovService.networkInterceptor()).build();

        try (Response response = client.newCall(new Request.Builder().url(local.server.url("/own")).build()).execute()) {
            assertEquals(200, response.code());
        }

        RecordedRequest recorded = local.server.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull("a token is sent", recorded.getHeader("Approov-Token"));
        assertNotNull("a signature is sent", recorded.getHeader("Signature"));
        assertEquals("one token fetch: " + sdk.snapshot(), 1, sdk.count(FETCH));
    }

    @Test
    public void theFactoryInterceptorChecksThePinsOfAnAppBuiltClient() throws Exception {
        startLocal(true, b -> b);
        local.server.enqueue(new MockResponse().setBody("must-not-be-sent"));
        OkHttpClient client = local.trustingBuilder().addNetworkInterceptor(ApproovService.networkInterceptor()).build();

        try (Response response = client.newCall(new Request.Builder().url(local.server.url("/own")).build()).execute()) {
            fail("the pin must refuse the connection, got " + response.code());
        } catch (SSLPeerUnverifiedException expected) {
            // as expected
        }
        assertEquals("nothing is sent", 0, local.server.getRequestCount());
    }

    @Test
    public void theFactoryInterceptorAddedAsAnApplicationInterceptorFailsTheRequest() throws Exception {
        startLocal(false, b -> b);
        local.server.enqueue(new MockResponse().setBody("must-not-be-sent"));
        OkHttpClient client = local.trustingBuilder().addInterceptor(ApproovService.networkInterceptor()).build();

        try (Response response = client.newCall(new Request.Builder().url(local.server.url("/own")).build()).execute()) {
            fail("the request must fail, got " + response.code());
        } catch (ApproovException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("addNetworkInterceptor"));
        }
        assertEquals("nothing is sent", 0, local.server.getRequestCount());
    }

    @Test
    public void getOkHttpClientRemovesAnAppAddedApproovInterceptor() throws Exception {
        startLocal(false, b -> b
                .addInterceptor(ApproovService.networkInterceptor())
                .addNetworkInterceptor(ApproovService.networkInterceptor()));

        OkHttpClient client = ApproovService.getOkHttpClient();

        int applicationCount = 0;
        for (okhttp3.Interceptor interceptor : client.interceptors()) {
            if (interceptor instanceof ApproovInterceptor)
                applicationCount++;
        }
        assertEquals("no Approov interceptor is an application interceptor", 0, applicationCount);
        int networkCount = 0;
        for (okhttp3.Interceptor interceptor : client.networkInterceptors()) {
            if (interceptor instanceof ApproovInterceptor)
                networkCount++;
        }
        assertEquals("one Approov network interceptor", 1, networkCount);
        List<okhttp3.Interceptor> network = client.networkInterceptors();
        assertTrue("it is the last network interceptor", network.get(network.size() - 1) instanceof ApproovInterceptor);
    }

    // ---- the WebSocket guard ----

    @Test
    public void aPlainRequestWithAnUpgradeHeaderCarriesNoTokenButIsPinned() throws Exception {
        startLocal(true, b -> b);
        local.server.enqueue(new MockResponse().setBody("must-not-be-sent"));
        Request request = new Request.Builder().url(local.server.url("/upgrade"))
                .header("Upgrade", "websocket").build();

        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            fail("the pin must refuse the connection, got " + response.code());
        } catch (SSLPeerUnverifiedException expected) {
            // as expected
        }
        assertEquals("nothing is sent", 0, local.server.getRequestCount());
        assertEquals("no token fetch: " + sdk.snapshot(), 0, sdk.count(FETCH));
    }

    @Test
    public void aPlainRequestWithAnUpgradeHeaderIsSentWithoutApproovHeaders() throws Exception {
        startLocal(false, b -> b);
        local.server.enqueue(new MockResponse().setBody("ok"));
        Request request = new Request.Builder().url(local.server.url("/upgrade"))
                .header("Upgrade", "websocket").build();

        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            assertEquals(200, response.code());
        }
        LocalHttpsFixture.assertNoApproovHeaders(local.server.takeRequest(5, TimeUnit.SECONDS));
        assertEquals("no token fetch: " + sdk.snapshot(), 0, sdk.count(FETCH));
    }
}

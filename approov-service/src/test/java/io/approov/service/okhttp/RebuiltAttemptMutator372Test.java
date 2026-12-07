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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemClock;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * A network attempt that OkHttp or the app rebuilt (a redirect, an Authenticator retry, or a URL changed by an
 * app interceptor added after the Approov one) calls the processed request callback of the mutator again,
 * whatever supportsProtectionRefresh returns, so a header the callback renamed is kept on the wire. The stale
 * protection refresh still calls the callback again only if the mutator supports a refresh.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class RebuiltAttemptMutator372Test {
    // the header the mutator moves the Approov token to
    private static final String RENAMED = "Attestation";

    private TwoOriginFixture fixture;
    private RecordingSdk sdk;

    private void start() throws Exception {
        fixture = new TwoOriginFixture(true);
        ApproovService.reset();
        sdk = RecordingSdk.install();
        fixture.initialize();
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder());
    }

    @After
    public void tearDown() throws Exception {
        if (fixture != null)
            fixture.shutdown();
        ApproovService.reset();
        RecordingSdk.uninstall();
    }

    // an app mutator that moves the Approov token to another header and counts the calls to its processed
    // request callback; it does not override supportsProtectionRefresh, so the interface default (false) applies
    static final class RenamingMutator implements ApproovServiceMutator {
        final AtomicInteger processed = new AtomicInteger();

        @Override
        public Request handleInterceptorProcessedRequest(Request request, ApproovRequestMutations changes) {
            processed.incrementAndGet();
            String token = request.header("Approov-Token");
            if (token == null)
                return request;
            changes.setTokenHeaderKey(RENAMED);
            return request.newBuilder().removeHeader("Approov-Token").header(RENAMED, token).build();
        }
    }

    private Request request(String path) {
        return new Request.Builder().url(fixture.protectedServer.url(path)).build();
    }

    // sends the request on the client and checks that it completes
    private static void send(OkHttpClient client, Request request) throws Exception {
        try (Response response = client.newCall(request).execute()) {
            assertEquals(200, response.code());
        }
    }

    // takes the next request the protected server received
    private RecordedRequest take() throws Exception {
        RecordedRequest recorded = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull("the server received the request", recorded);
        return recorded;
    }

    // checks that the token is under the renamed header only
    private static void assertRenamed(String what, RecordedRequest recorded) {
        assertNotNull(what + " carries the token under the renamed header", recorded.getHeader(RENAMED));
        assertNull(what + " carries no Approov-Token header", recorded.getHeader("Approov-Token"));
    }

    @Test
    public void aPlainGetAndPostKeepTheRenamedHeader() throws Exception {
        start();
        RenamingMutator mutator = new RenamingMutator();
        ApproovService.setServiceMutator(mutator);
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));

        send(ApproovService.getOkHttpClient(), request("/get"));
        assertRenamed("the GET", take());
        assertEquals("the callback runs once for the GET", 1, mutator.processed.get());

        Request post = new Request.Builder().url(fixture.protectedServer.url("/post"))
                .post(RequestBody.create("{}", MediaType.get("application/json"))).build();
        send(ApproovService.getOkHttpClient(), post);
        assertRenamed("the POST", take());
        assertEquals("the callback runs once for the POST", 2, mutator.processed.get());
    }

    @Test
    public void aSameOriginRedirectCallsTheCallbackAgain() throws Exception {
        start();
        RenamingMutator mutator = new RenamingMutator();
        ApproovService.setServiceMutator(mutator);
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", "/next"));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));

        send(ApproovService.getOkHttpClient(), request("/start"));
        assertRenamed("the first request", take());
        RecordedRequest redirect = take();
        assertEquals("/next", redirect.getPath());
        assertRenamed("the redirect", redirect);
        assertEquals("the callback runs for each attempt", 2, mutator.processed.get());
    }

    @Test
    public void anAuthenticatorRetryCallsTheCallbackAgain() throws Exception {
        start();
        RenamingMutator mutator = new RenamingMutator();
        ApproovService.setServiceMutator(mutator);
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder().authenticator((route, response) -> {
            if (response.request().header("Authorization") != null)
                return null;
            return response.request().newBuilder().header("Authorization", "Bearer retry").build();
        }));
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(401));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));

        send(ApproovService.getOkHttpClient(), request("/data"));
        assertRenamed("the first request", take());
        RecordedRequest retry = take();
        assertEquals("control: the retry carries the new credential", "Bearer retry",
                retry.getHeader("Authorization"));
        assertRenamed("the retry", retry);
        assertEquals("the callback runs for each attempt", 2, mutator.processed.get());
    }

    @Test
    public void aUrlChangedByALaterAppInterceptorCallsTheCallbackAgain() throws Exception {
        start();
        RenamingMutator mutator = new RenamingMutator();
        ApproovService.setServiceMutator(mutator);
        OkHttpClient client = ApproovService.getOkHttpClient().newBuilder()
                .addInterceptor(chain -> chain.proceed(chain.request().newBuilder()
                        .url(fixture.protectedServer.url("/changed")).build()))
                .build();
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));

        send(client, request("/data"));
        RecordedRequest recorded = take();
        assertEquals("control: the interceptor changed the URL", "/changed", recorded.getPath());
        assertRenamed("the changed request", recorded);
        assertEquals("the callback runs on the first pass and on the rebuilt attempt", 2,
                mutator.processed.get());
    }

    @Test
    public void aStaleRequestIsSentUnchangedForAMutatorThatDoesNotSupportARefresh() throws Exception {
        start();
        RenamingMutator mutator = new RenamingMutator();
        ApproovService.setServiceMutator(mutator);
        ApproovService.setStaleProtectionRefreshPeriod(500);
        AtomicInteger attempts = new AtomicInteger();
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder().addNetworkInterceptor(chain -> {
            if (attempts.getAndIncrement() == 0)
                ShadowSystemClock.advanceBy(Duration.ofSeconds(2));
            return chain.proceed(chain.request());
        }));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));

        send(ApproovService.getOkHttpClient(), request("/data"));
        assertRenamed("the held request", take());
        assertEquals("the stale refresh does not call the callback again", 1, mutator.processed.get());
        assertEquals("the stale refresh fetches no new token", 1, sdk.count("fetchApproovTokenAndWait"));
    }

    @Test
    public void aSameOriginRedirectUnderCombinedDecisionsIsRenamedAndSigned() throws Exception {
        start();
        RenamingMutator decisions = new RenamingMutator();
        ApproovService.setServiceMutator(ApproovDefaultMessageSigning.combined(decisions));
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", "/next"));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));

        send(ApproovService.getOkHttpClient(), request("/start"));
        take();
        RecordedRequest redirect = take();
        assertEquals("/next", redirect.getPath());
        assertRenamed("the redirect", redirect);
        assertEquals("the callback of the decisions runs for each attempt", 2, decisions.processed.get());
        String signature = redirect.getHeader("Signature");
        assertNotNull("the redirect is signed", signature);
        assertTrue(signature, signature.contains("install=:") && signature.contains("account=:"));
        String signatureInput = redirect.getHeader("Signature-Input");
        assertNotNull(signatureInput);
        assertTrue("the signature covers the renamed header: " + signatureInput,
                signatureInput.contains("\"attestation\""));
    }
}

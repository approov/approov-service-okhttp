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

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemClock;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * Each network attempt (a redirect or an Authenticator retry) is processed again with a token fetch of its own,
 * for its own URL, so the configured token header is on the wire and signed on every attempt. A URL changed by an
 * app interceptor is changed before the network attempt, so the request is processed once, for the changed URL. A
 * request held before it is sent is processed once, at send time.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class RebuiltAttempt400Test {
    // the header the app puts the Approov token on
    private static final String RENAMED = "Attestation";

    private TwoOriginFixture fixture;
    private RecordingSdk sdk;

    private void start() throws Exception {
        fixture = new TwoOriginFixture(true);
        ApproovService.reset();
        sdk = RecordingSdk.install();
        fixture.initialize();
        ApproovService.setTokenHeader(RENAMED, null);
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

    // checks that the token is under the configured header only, and that the request is signed over it
    private static void assertRenamed(String what, RecordedRequest recorded) {
        assertNotNull(what + " carries the token under the configured header", recorded.getHeader(RENAMED));
        assertNull(what + " carries no Approov-Token header", recorded.getHeader("Approov-Token"));
        String input = recorded.getHeader("Signature-Input");
        assertNotNull(what + " is signed", input);
        assertTrue(what + ": the signature covers the configured header: " + input,
                input.contains("\"attestation\""));
    }

    // the number of token fetches made for the URL
    private int fetchesFor(HttpUrl url) {
        int n = 0;
        for (String call : sdk.snapshot()) {
            if (call.equals("fetchApproovTokenAndWait:" + url))
                n++;
        }
        return n;
    }

    @Test
    public void aPlainGetAndPostKeepTheRenamedHeader() throws Exception {
        start();
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));

        send(ApproovService.getOkHttpClient(), request("/get"));
        assertRenamed("the GET", take());
        assertEquals("one token fetch for the GET", 1, sdk.count("fetchApproovTokenAndWait"));

        Request post = new Request.Builder().url(fixture.protectedServer.url("/post"))
                .post(RequestBody.create("{}", MediaType.get("application/json"))).build();
        send(ApproovService.getOkHttpClient(), post);
        assertRenamed("the POST", take());
        assertEquals("one token fetch for the POST", 2, sdk.count("fetchApproovTokenAndWait"));
    }

    @Test
    public void aSameOriginRedirectIsProcessedAgain() throws Exception {
        start();
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", "/next"));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));

        send(ApproovService.getOkHttpClient(), request("/start"));
        assertRenamed("the first request", take());
        RecordedRequest redirect = take();
        assertEquals("/next", redirect.getPath());
        assertRenamed("the redirect", redirect);
        assertEquals("a token fetch for each attempt", 2, sdk.count("fetchApproovTokenAndWait"));
        assertEquals("the redirect fetches its token for its own URL", 1,
                fetchesFor(fixture.protectedServer.url("/next")));
    }

    @Test
    public void anAuthenticatorRetryIsProcessedAgain() throws Exception {
        start();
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
        assertTrue("the retry signature covers the new credential: " + retry.getHeader("Signature-Input"),
                retry.getHeader("Signature-Input").contains("\"authorization\""));
        assertEquals("a token fetch for each attempt", 2, fetchesFor(fixture.protectedServer.url("/data")));
    }

    @Test
    public void aUrlChangedByALaterAppInterceptorIsProcessedOnce() throws Exception {
        start();
        OkHttpClient client = ApproovService.getOkHttpClient().newBuilder()
                .addInterceptor(chain -> chain.proceed(chain.request().newBuilder()
                        .url(fixture.protectedServer.url("/changed")).build()))
                .build();
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));

        send(client, request("/data"));
        RecordedRequest recorded = take();
        assertEquals("control: the interceptor changed the URL", "/changed", recorded.getPath());
        assertRenamed("the changed request", recorded);
        assertEquals("one token fetch, for the one network attempt", 1, sdk.count("fetchApproovTokenAndWait"));
        assertEquals("the token is fetched for the changed URL", 1,
                fetchesFor(fixture.protectedServer.url("/changed")));
    }

    @Test
    public void aHeldRequestIsProcessedOnceAtSendTime() throws Exception {
        start();
        AtomicInteger attempts = new AtomicInteger();
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder().addNetworkInterceptor(chain -> {
            if (attempts.getAndIncrement() == 0)
                ShadowSystemClock.advanceBy(Duration.ofMillis(3500));
            return chain.proceed(chain.request());
        }));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));

        send(ApproovService.getOkHttpClient(), request("/data"));
        assertRenamed("the held request", take());
        assertEquals("one token fetch", 1, sdk.count("fetchApproovTokenAndWait"));
    }

    @Test
    public void aSameOriginRedirectIsRenamedAndSignedWithBothMembers() throws Exception {
        start();
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", "/next"));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));

        send(ApproovService.getOkHttpClient(), request("/start"));
        take();
        RecordedRequest redirect = take();
        assertEquals("/next", redirect.getPath());
        assertRenamed("the redirect", redirect);
        String signature = redirect.getHeader("Signature");
        assertNotNull("the redirect is signed", signature);
        assertTrue(signature, signature.startsWith("install=:") && signature.contains(", account=:"));
        String signatureInput = redirect.getHeader("Signature-Input");
        assertTrue(signatureInput, signatureInput.startsWith("install=(") && signatureInput.contains(", account=("));
    }

    @Test
    public void aRedirectToAnotherProtectedOriginCarriesItsOwnToken() throws Exception {
        TwoProtectedOrigins origins = new TwoProtectedOrigins();
        try {
            ApproovService.reset();
            sdk = RecordingSdk.install();
            origins.initialize();
            ApproovService.setOkHttpClientBuilder(origins.trustingBuilder());
            HttpUrl target = origins.bUrl("/landing");
            origins.a.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", target));
            origins.b.enqueue(new MockResponse().setBody("ok"));

            send(ApproovService.getOkHttpClient(), new Request.Builder().url(origins.a.url("/start")).build());
            RecordedRequest first = origins.a.takeRequest(5, TimeUnit.SECONDS);
            RecordedRequest second = origins.b.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull("the redirect reached origin b", second);
            assertEquals("the redirect fetches its token for its own URL", 1, fetchesFor(target));
            assertEquals("SUCCESS", second.getHeader("Approov-Status"));
            assertNotNull(second.getHeader("Approov-Token"));
            assertNotEquals("each origin gets a token of its own", first.getHeader("Approov-Token"),
                    second.getHeader("Approov-Token"));
            assertNotNull("the redirect is signed", second.getHeader("Signature"));
        } finally {
            origins.shutdown();
        }
    }
}

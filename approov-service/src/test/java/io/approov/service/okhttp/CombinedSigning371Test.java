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
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemClock;

import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.Interceptor;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * Every request that carries the token header is signed with both the install and the account signature. Each
 * network attempt, such as a redirect, is signed again over its own target URI. A request held before it is sent
 * is signed once, at send time.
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
        TestSigning.install();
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

    // sends a request that the server redirects once to the same origin, and gets both requests as the server
    // received them
    private List<RecordedRequest> sendRedirected() throws Exception {
        start();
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

    // an app network interceptor that holds the first attempt for 10 seconds before it is sent
    private static Interceptor holdFirstAttempt() {
        AtomicInteger attempts = new AtomicInteger();
        return chain -> {
            if (attempts.getAndIncrement() == 0)
                ShadowSystemClock.advanceBy(Duration.ofSeconds(10));
            return chain.proceed(chain.request());
        };
    }

    // sends a request that an app network interceptor holds for 10 seconds, and gets the request as the server
    // received it
    private RecordedRequest sendHeld() throws Exception {
        start();
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder().addNetworkInterceptor(holdFirstAttempt()));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(request("/data")).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest recorded = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(recorded);
        return recorded;
    }

    private static void assertSignedWithBoth(String what, RecordedRequest recorded) {
        String input = recorded.getHeader("Signature-Input");
        String signature = recorded.getHeader("Signature");
        assertNotNull(what + " has Signature-Input", input);
        assertNotNull(what + " is signed", signature);
        assertTrue(what + ": " + input, input.startsWith("install=(") && input.contains("account=("));
        assertTrue(what + ": " + signature, signature.startsWith("install=:") && signature.contains("account=:"));
        assertEquals(what + ": one Signature header", 1, recorded.getHeaders().values("Signature").size());
        assertEquals(what + ": one Signature-Input header", 1,
                recorded.getHeaders().values("Signature-Input").size());
    }

    @Test
    public void aSameOriginRedirectIsSignedAgain() throws Exception {
        List<RecordedRequest> recorded = sendRedirected();
        assertEquals("each request is signed by the package", 2, sdk.count("getInstallMessageSignature"));
        assertEquals(2, sdk.count("getAccountMessageSignature"));
        assertSignedWithBoth("the first request", recorded.get(0));
        assertSignedWithBoth("the redirect", recorded.get(1));
        // the target URI is covered, so the redirect has signatures of its own
        assertNotEquals(recorded.get(0).getHeader("Signature"), recorded.get(1).getHeader("Signature"));
    }

    @Test
    public void aHeldRequestIsSignedOnce() throws Exception {
        RecordedRequest recorded = sendHeld();
        assertEquals("the request is signed once, at send time", 1,
                sdk.count("getInstallMessageSignature"));
        assertEquals(1, sdk.count("getAccountMessageSignature"));
        assertSignedWithBoth("the held request", recorded);
    }

    @Test
    public void aHeldRequestThatIsRedirectedIsSignedOncePerAttempt() throws Exception {
        start();
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder().addNetworkInterceptor(holdFirstAttempt()));
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", "/next"));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(request("/start")).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest held = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest redirect = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(held);
        assertNotNull(redirect);
        assertEquals("the request is signed once for each attempt", 2, sdk.count("getInstallMessageSignature"));
        assertSignedWithBoth("the held request", held);
        assertSignedWithBoth("the redirect", redirect);
        assertEquals("the redirect has one token header", Collections.singletonList(
                redirect.getHeader("Approov-Token")), redirect.getHeaders().values("Approov-Token"));
    }

    @Test
    public void signingUsesBothTheInstallAndTheAccountSignature() throws Exception {
        start();
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder());
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(request("/data")).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest recorded = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(recorded);
        assertSignedWithBoth("the request", recorded);
    }
}

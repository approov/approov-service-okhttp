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
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * A client that has the Approov network interceptor more than once fails each request with an ApproovException, and
 * the server receives nothing. This covers two interceptors, the same interceptor added twice, and a client from
 * newBuilder() of a protected client that adds it again. A client with one interceptor runs it once for each network
 * attempt, a redirect and a retry included, and that is never taken for two.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class DuplicateInterceptor400Test {
    private static final String MESSAGE = "more than one Approov interceptor";

    private TwoOriginFixture fixture;

    @Before
    public void setUp() throws Exception {
        fixture = new TwoOriginFixture(true);
        ApproovService.reset();
        TestClient.reset();
        fixture.initialize();
    }

    @After
    public void tearDown() throws Exception {
        fixture.shutdown();
        ApproovService.reset();
        TestClient.reset();
    }

    private Request request() {
        return new Request.Builder().url(fixture.protectedServer.url("/p")).build();
    }

    // sends a request that must fail because the client has more than one Approov interceptor
    private void assertDuplicateFails(String what, OkHttpClient client) throws Exception {
        try (Response response = client.newCall(request()).execute()) {
            throw new AssertionError(what + ": the request must fail, got " + response.code());
        } catch (IOException e) {
            assertSame(what + ": " + e, ApproovException.class, e.getClass());
            assertTrue(what + ": " + e.getMessage(), e.getMessage().contains(MESSAGE));
        }
        assertEquals(what + ": the server received nothing", 0, fixture.protectedServer.getRequestCount());
    }

    @Test
    public void twoInterceptorsFailEachRequest() throws Exception {
        OkHttpClient client = fixture.trustingBuilder()
                .addNetworkInterceptor(ApproovService.networkInterceptor())
                .addNetworkInterceptor(ApproovService.networkInterceptor())
                .build();
        assertDuplicateFails("two interceptors", client);
        assertDuplicateFails("two interceptors, again", client);
    }

    @Test
    public void twoInterceptorsFailBeforeInitialize() throws Exception {
        ApproovService.reset();
        OkHttpClient client = fixture.trustingBuilder()
                .addNetworkInterceptor(ApproovService.networkInterceptor())
                .addNetworkInterceptor(ApproovService.networkInterceptor())
                .build();
        assertDuplicateFails("two interceptors before initialize", client);
    }

    @Test
    public void theSameInterceptorAddedTwiceFailsEachRequest() throws Exception {
        Interceptor interceptor = ApproovService.networkInterceptor();
        OkHttpClient client = fixture.trustingBuilder()
                .addNetworkInterceptor(interceptor)
                .addNetworkInterceptor(interceptor)
                .build();
        assertDuplicateFails("the same interceptor twice", client);
    }

    @Test
    public void aCopyOfAProtectedClientThatAddsItAgainFailsEachRequest() throws Exception {
        OkHttpClient protectedClient = fixture.trustingBuilder()
                .addNetworkInterceptor(ApproovService.networkInterceptor()).build();
        OkHttpClient copy = protectedClient.newBuilder()
                .addNetworkInterceptor(ApproovService.networkInterceptor()).build();
        assertDuplicateFails("newBuilder() and another interceptor", copy);

        // control: the copy without another interceptor works
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = protectedClient.newBuilder().build().newCall(request()).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest recorded = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(recorded.getHeader("Approov-Token"));
    }

    @Test
    public void anInterceptorBetweenTwoApproovInterceptorsDoesNotHideThem() throws Exception {
        OkHttpClient client = fixture.trustingBuilder()
                .addNetworkInterceptor(ApproovService.networkInterceptor())
                .addNetworkInterceptor(chain -> chain.proceed(chain.request()))
                .addNetworkInterceptor(ApproovService.networkInterceptor())
                .build();
        assertDuplicateFails("an app interceptor between them", client);
    }

    @Test
    public void twoInterceptorsFailAnEnqueuedRequest() throws Exception {
        OkHttpClient client = fixture.trustingBuilder()
                .addNetworkInterceptor(ApproovService.networkInterceptor())
                .addNetworkInterceptor(ApproovService.networkInterceptor())
                .build();
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Object> result = new AtomicReference<>();
        client.newCall(request()).enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                result.set(e);
                done.countDown();
            }

            @Override
            public void onResponse(Call call, Response response) {
                result.set(response.code());
                response.close();
                done.countDown();
            }
        });
        assertTrue("the call ended", done.await(10, TimeUnit.SECONDS));
        assertTrue("an ApproovException: " + result.get(), result.get() instanceof ApproovException);
        assertTrue(((ApproovException) result.get()).getMessage().contains(MESSAGE));
        assertEquals("the server received nothing", 0, fixture.protectedServer.getRequestCount());
    }

    @Test
    public void oneInterceptorOnARedirectAndARetryIsNotTakenForTwo() throws Exception {
        OkHttpClient client = fixture.trustingBuilder()
                .authenticator((route, response) -> (response.request().header("X-Retried") != null) ? null
                        : response.request().newBuilder().header("X-Retried", "1").build())
                .addNetworkInterceptor(ApproovService.networkInterceptor())
                .build();
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", "/next"));
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(401));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = client.newCall(request()).execute()) {
            assertEquals(200, response.code());
        }
        for (String what : new String[] {"first attempt", "redirect", "retry"}) {
            RecordedRequest recorded = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(what, recorded);
            assertNotNull(what + ": protected", recorded.getHeader("Approov-Token"));
        }
    }

    @Test
    public void oneInterceptorOnARedirectAndARetryBeforeInitializeIsNotTakenForTwo() throws Exception {
        ApproovService.reset();
        Interceptor interceptor = ApproovService.networkInterceptor();
        OkHttpClient client = fixture.trustingBuilder()
                .authenticator((route, response) -> (response.request().header("X-Retried") != null) ? null
                        : response.request().newBuilder().header("X-Retried", "1").build())
                .addNetworkInterceptor(interceptor)
                .build();
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", "/next"));
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(401));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = client.newCall(request()).execute()) {
            assertEquals(200, response.code());
        }
        assertEquals("first attempt, redirect and retry are sent", 3, fixture.protectedServer.getRequestCount());
    }

    @Test
    public void twoClientsWithOneInterceptorEachWork() throws Exception {
        Interceptor interceptor = ApproovService.networkInterceptor();
        for (int i = 0; i < 2; i++) {
            OkHttpClient client = fixture.trustingBuilder().addNetworkInterceptor(interceptor).build();
            fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
            try (Response response = client.newCall(request()).execute()) {
                assertEquals(200, response.code());
            }
            assertNotNull(fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS).getHeader("Approov-Token"));
        }
    }
}

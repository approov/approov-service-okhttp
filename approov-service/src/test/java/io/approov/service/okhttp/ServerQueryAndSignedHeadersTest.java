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
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.concurrent.TimeUnit;

import okhttp3.Cache;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * The query of a redirect target is the server's, so its values are never looked up as secure string keys: not on
 * an Authenticator retry of the target, and not when an app network interceptor adds a parameter to it. A redirect
 * that OkHttp follows from its cache never reaches the package, so the next attempt counts as the app's. The
 * signature covers the headers that the server receives.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class ServerQueryAndSignedHeadersTest {
    @Rule public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private static final String TARGET = "/target?key=slot";
    private TwoOriginFixture fixture;
    private OkHttpClient.Builder builder;
    private MockWebServer server;
    private String signatureBase;

    @Before
    public void setUp() throws Exception {
        fixture = new TwoOriginFixture(true, "slot", "sample-value");
        server = fixture.protectedServer;
        ApproovService.reset();
        TestClient.reset();
        RecordingSdk.install(new RecordingSdk() {
            @Override
            public String getInstallMessageSignature(String message) {
                signatureBase = message;
                return super.getInstallMessageSignature(message);
            }
        });
        fixture.initialize();
        TestSigning.install();
        ApproovService.addSubstitutionQueryParam("key");
        builder = fixture.trustingBuilder();
        TestClient.setBuilder(builder);
    }

    @After
    public void tearDown() throws Exception {
        if (fixture != null)
            fixture.shutdown();
        ApproovService.reset();
        TestClient.reset();
        RecordingSdk.uninstall();
    }

    private void followRedirect() throws Exception {
        Request request = new Request.Builder().url(server.url("/initial")).build();
        try (Response response = TestClient.get().newCall(request).execute()) {
            assertEquals(200, response.code());
            response.body().string();
        }
    }

    private RecordedRequest nextRequest() throws Exception {
        RecordedRequest recorded = server.takeRequest(2, TimeUnit.SECONDS);
        assertNotNull("Expected an HTTP request", recorded);
        return recorded;
    }

    private MockResponse redirect() {
        return new MockResponse().setResponseCode(302).setHeader("Location", TARGET);
    }

    @Test
    public void redirectQueryStaysLiteralOnAuthenticationRetry() throws Exception {
        builder.authenticator((route, response) -> response.request().newBuilder()
                .header("Authorization", "test").build());
        server.enqueue(redirect());
        server.enqueue(new MockResponse().setResponseCode(401));
        server.enqueue(new MockResponse().setBody("ok"));

        followRedirect();
        assertEquals("/initial", nextRequest().getPath());
        assertEquals(TARGET, nextRequest().getPath());
        assertEquals(TARGET, nextRequest().getPath());
    }

    @Test
    public void redirectQueryStaysLiteralWhenAnotherNetworkInterceptorAppendsAParameter() throws Exception {
        builder.addNetworkInterceptor(chain -> {
            Request request = chain.request();
            return chain.proceed(request.newBuilder().url(request.url().newBuilder()
                    .addQueryParameter("lang", "en").build()).build());
        });
        server.enqueue(redirect());
        server.enqueue(new MockResponse().setBody("ok"));

        followRedirect();
        assertEquals("/initial?lang=en", nextRequest().getPath());
        assertEquals(TARGET + "&lang=en", nextRequest().getPath());
    }

    @Test
    public void aRedirectFromTheCacheIsNotSeenSoTheTargetQueryCountsAsTheApps() throws Exception {
        // OkHttp follows a cached redirect without a network attempt, so the package does not see it: the first
        // network attempt of the second call goes to the target, and its query counts as the app's
        try (Cache cache = new Cache(temporaryFolder.newFolder(), 1024 * 1024)) {
            builder.cache(cache);
            server.enqueue(redirect().setHeader("Cache-Control", "max-age=3600").setBody("go"));
            server.enqueue(new MockResponse().setBody("ok").setHeader("Cache-Control", "no-store"));
            followRedirect();
            assertEquals("/initial", nextRequest().getPath());
            assertEquals("a redirect the package sees keeps the server's query", TARGET, nextRequest().getPath());

            server.enqueue(new MockResponse().setBody("ok"));
            followRedirect();
            assertEquals(1, cache.hitCount());
            assertEquals("the documented limit: the value is looked up as the app's", "/target?key=sample-value",
                    nextRequest().getPath());
        }
    }

    @Test
    public void signerUsesContentTypeReceivedByTheServer() throws Exception {
        builder.addNetworkInterceptor(chain -> chain.proceed(chain.request().newBuilder()
                .header("Content-Type", "application/vnd.example+json").build()));
        server.enqueue(new MockResponse().setBody("ok"));
        Request request = new Request.Builder().url(server.url("/post"))
                .post(RequestBody.create("{}", MediaType.parse("application/json"))).build();

        try (Response response = TestClient.get().newCall(request).execute()) {
            assertEquals(200, response.code());
        }
        String sent = nextRequest().getHeader("Content-Type");
        assertEquals("application/vnd.example+json", sent);
        assertNotNull(signatureBase);
        assertTrue("The signature base must include the final Content-Type", signatureBase.contains(sent));
    }
}

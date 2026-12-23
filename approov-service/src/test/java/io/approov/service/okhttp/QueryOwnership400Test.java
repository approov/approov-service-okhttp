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

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.concurrent.TimeUnit;

import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * The query of a redirect target is the server's, and so is the query of any follow-up to the same URL as a redirect
 * target: a 401 with an Authenticator, or a 408 that OkHttp retries. The layer never looks up the values of a server's
 * query as secure string keys. Every other attempt has the app's query: the first attempt, and a request that an app
 * interceptor sends, also with a changed host or path.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class QueryOwnership400Test {
    private static final String PLACEHOLDER = "api-key-placeholder";
    private static final String SECRET = "real-api-key-value";

    private TwoProtectedOrigins two;
    private RecordingSdk sdk;

    @Before
    public void setUp() throws Exception {
        two = new TwoProtectedOrigins(PLACEHOLDER, SECRET);
        ApproovService.reset();
        sdk = RecordingSdk.install();
        two.initialize();
        ApproovService.addSubstitutionQueryParam("key");
    }

    @After
    public void tearDown() throws Exception {
        two.shutdown();
        ApproovService.reset();
        RecordingSdk.uninstall();
    }

    private HttpUrl withKey(HttpUrl url) {
        return url.newBuilder().addQueryParameter("key", PLACEHOLDER).build();
    }

    // a redirect from a to a target on b whose query carries a secure string key as its value; b answers the
    // given status first and then 200
    private void redirectThenFollowUp(int firstStatus) throws Exception {
        HttpUrl target = withKey(two.bUrl("/target"));
        two.a.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", target.toString()));
        two.b.enqueue(new MockResponse().setResponseCode(firstStatus));
        two.b.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(
                new Request.Builder().url(two.a.url("/start")).build()).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest first = two.b.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest followUp = two.b.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(first);
        assertNotNull(followUp);
        assertEquals("the redirect target keeps the server's query", target.encodedQuery(),
                first.getRequestUrl().encodedQuery());
        assertEquals("the follow-up keeps the server's query", target.encodedQuery(),
                followUp.getRequestUrl().encodedQuery());
        assertEquals("no secure string is looked up for the server's query: " + sdk.snapshot(), 0,
                sdk.count("fetchSecureStringAndWait"));
    }

    @Test
    public void anAuthenticatorFollowUpToARedirectTargetKeepsTheServersQuery() throws Exception {
        ApproovService.setOkHttpClientBuilder(two.trustingBuilder().authenticator((route, response) ->
                (response.priorResponse() != null) && (response.priorResponse().code() == 401) ? null
                        : response.request().newBuilder().header("Authorization", "Basic retried").build()));
        redirectThenFollowUp(401);
    }

    @Test
    public void a408FollowUpToARedirectTargetKeepsTheServersQuery() throws Exception {
        ApproovService.setOkHttpClientBuilder(two.trustingBuilder());
        redirectThenFollowUp(408);
    }

    @Test
    public void theFirstAttemptHasTheAppsQuery() throws Exception {
        ApproovService.setOkHttpClientBuilder(two.trustingBuilder());
        two.a.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(
                new Request.Builder().url(withKey(two.a.url("/data"))).build()).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest recorded = two.a.takeRequest(5, TimeUnit.SECONDS);
        assertEquals(SECRET, recorded.getRequestUrl().queryParameter("key"));
    }

    private void assertAppInterceptorRewriteIsSubstituted(Interceptor rewrite, boolean toB) throws Exception {
        ApproovService.setOkHttpClientBuilder(two.trustingBuilder().addInterceptor(rewrite));
        (toB ? two.b : two.a).enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(
                new Request.Builder().url(withKey(two.a.url("/old"))).build()).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest recorded = (toB ? two.b : two.a).takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(recorded);
        assertEquals("/new", recorded.getRequestUrl().encodedPath());
        assertEquals("the app's query is substituted", SECRET, recorded.getRequestUrl().queryParameter("key"));
    }

    @Test
    public void anAppInterceptorThatRewritesThePathKeepsTheAppsQuery() throws Exception {
        assertAppInterceptorRewriteIsSubstituted(chain -> chain.proceed(chain.request().newBuilder()
                .url(chain.request().url().newBuilder().encodedPath("/new").build()).build()), false);
    }

    @Test
    public void anAppInterceptorThatRewritesTheHostKeepsTheAppsQuery() throws Exception {
        assertAppInterceptorRewriteIsSubstituted(chain -> chain.proceed(chain.request().newBuilder()
                .url(chain.request().url().newBuilder().host("127.0.0.1").port(two.b.getPort())
                        .encodedPath("/new").build()).build()), true);
    }
}

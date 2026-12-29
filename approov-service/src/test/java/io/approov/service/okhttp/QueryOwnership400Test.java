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
 * The package substitutes query parameters only in an attempt whose URL is equal to the URL of the first attempt of
 * the call, before any substitution. It never looks up a value in any other URL: a redirect target, a follow-up to a
 * redirect target, a request that an app interceptor sends again with another URL, or an attempt whose URL an app
 * network interceptor changes. A 401 retry of the first URL, and a redirect to exactly that URL, are substituted.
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

    // an app interceptor that rewrites the URL once, before the first attempt: that attempt is the first, so its
    // query is substituted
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
        assertEquals("the first attempt is substituted", SECRET, recorded.getRequestUrl().queryParameter("key"));
    }

    @Test
    public void anAppInterceptorThatRewritesThePathBeforeTheFirstAttemptIsSubstituted() throws Exception {
        assertAppInterceptorRewriteIsSubstituted(chain -> chain.proceed(chain.request().newBuilder()
                .url(chain.request().url().newBuilder().encodedPath("/new").build()).build()), false);
    }

    @Test
    public void anAppInterceptorThatRewritesTheHostBeforeTheFirstAttemptIsSubstituted() throws Exception {
        assertAppInterceptorRewriteIsSubstituted(chain -> chain.proceed(chain.request().newBuilder()
                .url(chain.request().url().newBuilder().host("127.0.0.1").port(two.b.getPort())
                        .encodedPath("/new").build()).build()), true);
    }

    // an app interceptor that sends the call again with another URL after a 401: the second attempt is not the
    // URL of the first attempt, so its query stays as the app wrote it
    private void assertAppInterceptorResendKeepsTheQuery(java.util.function.UnaryOperator<HttpUrl> change, boolean toB)
            throws Exception {
        Interceptor resend = chain -> {
            Response response = chain.proceed(chain.request());
            if (response.code() != 401)
                return response;
            response.close();
            return chain.proceed(chain.request().newBuilder().url(change.apply(chain.request().url())).build());
        };
        ApproovService.setOkHttpClientBuilder(two.trustingBuilder().addInterceptor(resend));
        two.a.enqueue(new MockResponse().setResponseCode(401));
        (toB ? two.b : two.a).enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(
                new Request.Builder().url(withKey(two.a.url("/old"))).build()).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest first = two.a.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(first);
        assertEquals("control: the first attempt is substituted", SECRET, first.getRequestUrl().queryParameter("key"));
        RecordedRequest again = (toB ? two.b : two.a).takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(again);
        assertEquals("/new", again.getRequestUrl().encodedPath());
        assertEquals("the query stays", PLACEHOLDER, again.getRequestUrl().queryParameter("key"));
        assertEquals("one secure string fetch, for the first attempt: " + sdk.snapshot(), 1,
                sdk.count("fetchSecureStringAndWait"));
    }

    @Test
    public void anAppInterceptorThatSendsTheCallAgainWithAnotherPathKeepsTheQuery() throws Exception {
        assertAppInterceptorResendKeepsTheQuery(url -> url.newBuilder().encodedPath("/new").build(), false);
    }

    @Test
    public void anAppInterceptorThatSendsTheCallAgainWithAnotherHostKeepsTheQuery() throws Exception {
        assertAppInterceptorResendKeepsTheQuery(url -> url.newBuilder().host("127.0.0.1").port(two.b.getPort())
                .encodedPath("/new").build(), true);
    }

    @Test
    public void a401RetryOfTheFirstUrlIsSubstituted() throws Exception {
        ApproovService.setOkHttpClientBuilder(two.trustingBuilder().authenticator((route, response) ->
                (response.priorResponse() != null) ? null
                        : response.request().newBuilder().header("Authorization", "Basic retried").build()));
        two.a.enqueue(new MockResponse().setResponseCode(401));
        two.a.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(
                new Request.Builder().url(withKey(two.a.url("/data"))).build()).execute()) {
            assertEquals(200, response.code());
        }
        for (String what : new String[] {"the first attempt", "the retry"}) {
            RecordedRequest recorded = two.a.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(what, recorded);
            assertEquals(what + " is substituted", SECRET, recorded.getRequestUrl().queryParameter("key"));
        }
    }

    @Test
    public void anAppNetworkInterceptorThatChangesTheUrlOnEachAttemptKeepsTheQueryAfterTheFirst() throws Exception {
        // the app's network interceptor adds a value that changes on each attempt, so only the first attempt has the
        // URL of the first attempt
        int[] attempt = {0};
        Interceptor nonce = chain -> chain.proceed(chain.request().newBuilder().url(chain.request().url()
                .newBuilder().setQueryParameter("nonce", Integer.toString(++attempt[0])).build()).build());
        ApproovService.setOkHttpClientBuilder(two.trustingBuilder().addNetworkInterceptor(nonce)
                .authenticator((route, response) -> (response.priorResponse() != null) ? null
                        : response.request().newBuilder().header("Authorization", "Basic retried").build()));
        two.a.enqueue(new MockResponse().setResponseCode(401));
        two.a.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(
                new Request.Builder().url(withKey(two.a.url("/data"))).build()).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest first = two.a.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest retry = two.a.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(first);
        assertNotNull(retry);
        assertEquals("the first attempt is substituted", SECRET, first.getRequestUrl().queryParameter("key"));
        assertEquals("the retry keeps the query", PLACEHOLDER, retry.getRequestUrl().queryParameter("key"));
        assertEquals("2", retry.getRequestUrl().queryParameter("nonce"));
    }

    @Test
    public void aRedirectTargetWhosePathAnAppNetworkInterceptorRewritesKeepsTheServersQuery() throws Exception {
        // the app's network interceptor puts a prefix before each path, so the attempt that the package sees differs
        // in its path from the Location that OkHttp resolves
        Interceptor prefix = chain -> chain.proceed(chain.request().newBuilder().url(chain.request().url()
                .newBuilder().encodedPath("/v2" + chain.request().url().encodedPath()).build()).build());
        ApproovService.setOkHttpClientBuilder(two.trustingBuilder().addNetworkInterceptor(prefix));
        two.a.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", "/target?key=" + PLACEHOLDER));
        two.a.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(
                new Request.Builder().url(two.a.url("/start")).build()).execute()) {
            assertEquals(200, response.code());
        }
        two.a.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest target = two.a.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(target);
        assertEquals("/v2/target", target.getRequestUrl().encodedPath());
        assertEquals("the redirect target keeps the server's query", PLACEHOLDER,
                target.getRequestUrl().queryParameter("key"));
        assertEquals("no secure string is looked up for the server's query: " + sdk.snapshot(), 0,
                sdk.count("fetchSecureStringAndWait"));
    }

    @Test
    public void aFollowUpToARedirectTargetWithAChangingAppQueryValueKeepsTheServersQuery() throws Exception {
        // the app's network interceptor adds a value that changes on each attempt
        int[] attempt = {0};
        Interceptor nonce = chain -> chain.proceed(chain.request().newBuilder().url(chain.request().url()
                .newBuilder().setQueryParameter("nonce", Integer.toString(++attempt[0])).build()).build());
        ApproovService.setOkHttpClientBuilder(two.trustingBuilder().addNetworkInterceptor(nonce)
                .authenticator((route, response) ->
                        (response.priorResponse() != null) && (response.priorResponse().code() == 401) ? null
                                : response.request().newBuilder().header("Authorization", "Basic retried").build()));
        redirectThenFollowUpKeepsTheServersKey();
    }

    // a redirect from a to a target on b whose query carries a secure string key as its value; b answers 401 first
    // and then 200, and each attempt to b keeps that value
    private void redirectThenFollowUpKeepsTheServersKey() throws Exception {
        HttpUrl target = withKey(two.bUrl("/target"));
        two.a.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", target.toString()));
        two.b.enqueue(new MockResponse().setResponseCode(401));
        two.b.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(
                new Request.Builder().url(two.a.url("/start")).build()).execute()) {
            assertEquals(200, response.code());
        }
        for (String what : new String[] {"the redirect target", "the follow-up"}) {
            RecordedRequest recorded = two.b.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(what, recorded);
            assertEquals(what + " keeps the server's query", PLACEHOLDER, recorded.getRequestUrl().queryParameter("key"));
        }
        assertEquals("no secure string is looked up for the server's query: " + sdk.snapshot(), 0,
                sdk.count("fetchSecureStringAndWait"));
    }
}

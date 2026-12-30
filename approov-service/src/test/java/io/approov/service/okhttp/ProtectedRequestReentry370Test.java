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
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.concurrent.TimeUnit;

import okhttp3.Interceptor;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * An app interceptor that sends a request again with response.request(), as an
 * auth-refresh interceptor does on a 401, hands the package a request it already
 * protected: its substitution header and query parameter hold the secure string,
 * not the placeholder. The package protects it again from the placeholders and sends
 * one token, one status header and one signature of each kind. A request sent again
 * with a changed URL is not the URL of the first attempt, so its query is sent as it
 * is and never looked up.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class ProtectedRequestReentry370Test {
    private static final String PLACEHOLDER = "api-key-placeholder";
    private static final String SECRET = "real-api-key-value";

    private TwoOriginFixture fixture;
    private RecordingSdk sdk;

    @After
    public void tearDown() throws Exception {
        if (fixture != null)
            fixture.shutdown();
        ApproovService.reset();
        TestClient.reset();
        RecordingSdk.uninstall();
    }

    @Test
    public void aRequestSentAgainFromItsResponseIsProtectedFromThePlaceholders() throws Exception {
        fixture = new TwoOriginFixture(true, PLACEHOLDER, SECRET);
        ApproovService.reset();
        TestClient.reset();
        sdk = RecordingSdk.install();
        fixture.initialize();
        ApproovService.addSubstitutionHeader("Api-Key", null);
        ApproovService.addSubstitutionQueryParam("key");
        TestSigning.install();
        Interceptor resend = chain -> {
            Response response = chain.proceed(chain.request());
            if (response.code() != 401)
                return response;
            Request again = response.request();
            response.close();
            return chain.proceed(again);
        };
        TestClient.setBuilder(fixture.trustingBuilder().addInterceptor(resend));

        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(401));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        Request request = new Request.Builder()
                .url(fixture.protectedServer.url("/data").newBuilder().addQueryParameter("key", PLACEHOLDER).build())
                .header("Api-Key", PLACEHOLDER)
                .build();
        try (Response response = TestClient.get().newCall(request).execute()) {
            assertEquals(200, response.code());
        }

        RecordedRequest first = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest again = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertEquals("control: the first attempt is substituted", SECRET, first.getHeader("Api-Key"));
        assertEquals("the header carries the secret again", SECRET, again.getHeader("Api-Key"));
        assertEquals("the query carries the secret again", SECRET, again.getRequestUrl().queryParameter("key"));
        assertEquals("every secure string fetch is for the placeholder", sdk.count("fetchSecureStringAndWait"),
                sdk.count("fetchSecureStringAndWait:" + PLACEHOLDER));
        assertEquals("one token header", 1, again.getHeaders().values("Approov-Token").size());
        assertEquals("one status header", 1, again.getHeaders().values("Approov-Status").size());
        assertNotNull(again.getHeader("Signature"));
        assertEquals("one signature", 1, again.getHeaders().values("Signature").size());
        assertEquals("one signature input", 1, again.getHeaders().values("Signature-Input").size());
        // each signature member appears once: install first, then account
        String signature = again.getHeader("Signature");
        assertTrue(signature, signature.startsWith("install=:") && signature.contains(", account=:"));
        assertEquals(signature, signature.indexOf("install="), signature.lastIndexOf("install="));
        assertEquals(signature, signature.indexOf("account="), signature.lastIndexOf("account="));
    }

    @Test
    public void aRequestSentAgainWithAChangedURLKeepsItsQuery() throws Exception {
        // an app that builds the next page from response.request() changes the URL: only the URL of the first
        // attempt has its query substituted, so the placeholder of the next page stays
        fixture = new TwoOriginFixture(true, PLACEHOLDER, SECRET);
        ApproovService.reset();
        TestClient.reset();
        sdk = RecordingSdk.install();
        fixture.initialize();
        ApproovService.addSubstitutionQueryParam("key");
        Interceptor nextPage = chain -> {
            Response response = chain.proceed(chain.request());
            if (response.code() != 401)
                return response;
            Request previous = response.request();
            response.close();
            return chain.proceed(previous.newBuilder()
                    .url(previous.url().newBuilder().setQueryParameter("page", "2").build()).build());
        };
        TestClient.setBuilder(fixture.trustingBuilder().addInterceptor(nextPage));

        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(401));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        Request request = new Request.Builder()
                .url(fixture.protectedServer.url("/data").newBuilder().addQueryParameter("key", PLACEHOLDER).build())
                .build();
        try (Response response = TestClient.get().newCall(request).execute()) {
            assertEquals(200, response.code());
        }

        fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest again = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertEquals("2", again.getRequestUrl().queryParameter("page"));
        assertEquals("the placeholder stays", PLACEHOLDER, again.getRequestUrl().queryParameter("key"));
        assertEquals("one secure string fetch, for the first attempt: " + sdk.snapshot(), 1,
                sdk.count("fetchSecureStringAndWait"));
    }
}

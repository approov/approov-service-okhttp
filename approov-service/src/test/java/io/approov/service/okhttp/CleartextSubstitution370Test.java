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
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;

import java.util.concurrent.TimeUnit;

import okhttp3.HttpUrl;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * A secure string never travels in cleartext. Under ALWAYS_PROCEED, the default
 * request policy, the SDK answers BAD_URL for an http URL and the request goes out
 * untouched. On a request the app made, and on a redirect to an http URL, the
 * placeholder stays (a substitution that produces no value) and a warning names
 * the header or parameter.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class CleartextSubstitution370Test {
    private static final String PLACEHOLDER = "api-key-placeholder";
    private static final String SECRET = "real-api-key-value";

    private TwoOriginFixture fixture;

    @Before
    public void setUp() throws Exception {
        // the other origin is cleartext HTTP on 127.0.0.1
        fixture = new TwoOriginFixture(false, PLACEHOLDER, SECRET);
        ApproovService.reset();
        // redaction is checked at the most verbose level, the loggable token included
        ApproovService.setLoggingLevel(ApproovLogLevel.DEBUG);
        fixture.initialize();
        ApproovService.setRequestPolicy(ApproovRequestPolicy.ALWAYS_PROCEED);
        ApproovService.addSubstitutionHeader("Api-Key", null);
        ApproovService.addSubstitutionQueryParam("key");
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder());
        ShadowLog.reset();
    }

    @After
    public void tearDown() throws Exception {
        fixture.shutdown();
        ApproovService.reset();
    }

    private Request request(HttpUrl base) {
        return new Request.Builder()
                .url(base.newBuilder().addQueryParameter("key", PLACEHOLDER).build())
                .header("Api-Key", PLACEHOLDER)
                .build();
    }

    private void send(Request request) throws Exception {
        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            assertEquals(200, response.code());
        }
    }

    @Test
    public void aProtectedHttpsRequestIsSubstituted() throws Exception {
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        send(request(fixture.protectedServer.url("/data")));
        RecordedRequest recorded = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertEquals(SECRET, recorded.getHeader("Api-Key"));
        assertEquals(SECRET, recorded.getRequestUrl().queryParameter("key"));
        assertEquals("a token: " + recorded.getHeader("Approov-Token"), 3,
                recorded.getHeader("Approov-Token").split("\\.").length);
        assertEquals("SUCCESS", recorded.getHeader("Approov-Status"));
    }

    @Test
    public void aCleartextRequestKeepsItsPlaceholders() throws Exception {
        fixture.otherServer.enqueue(new MockResponse().setBody("ok"));
        send(request(fixture.otherUrl("/data")));
        RecordedRequest recorded = fixture.otherServer.takeRequest(5, TimeUnit.SECONDS);
        // BAD_URL proceeds under ALWAYS_PROCEED; 127.0.0.1 is not a key of the SDK pin
        // set, so the failure carries no Approov header at all
        LocalHttpsFixture.assertNoApproovHeaders(recorded);
        assertEquals("secret sent in cleartext", PLACEHOLDER, recorded.getHeader("Api-Key"));
        assertEquals("secret sent in cleartext", PLACEHOLDER, recorded.getRequestUrl().queryParameter("key"));
        assertWarned();
    }

    @Test
    public void aRedirectToCleartextNeverCarriesTheSecret() throws Exception {
        // an open redirect on the protected host to an http URL holding the placeholder
        HttpUrl steal = fixture.otherUrl("/steal").newBuilder().addQueryParameter("key", PLACEHOLDER).build();
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", steal));
        fixture.otherServer.enqueue(new MockResponse().setBody("ok"));

        send(request(fixture.protectedServer.url("/data")));

        RecordedRequest first = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertEquals("control: the protected hop is substituted", SECRET, first.getHeader("Api-Key"));
        RecordedRequest second = fixture.otherServer.takeRequest(5, TimeUnit.SECONDS);
        assertEquals("/steal", second.getRequestUrl().encodedPath());
        assertEquals("secret sent in cleartext", PLACEHOLDER, second.getHeader("Api-Key"));
        assertEquals("secret sent in cleartext", PLACEHOLDER, second.getRequestUrl().queryParameter("key"));
        // the query of the redirect target is the server's, so it holds no placeholder to warn about
        assertWarned(false);
    }

    // a warning names the header and the parameter, never the value
    private void assertWarned() {
        assertWarned(true);
    }

    // a warning names the header and, if the query is the app's own, the parameter, never the value
    private void assertWarned(boolean appQuery) {
        boolean header = false;
        boolean query = false;
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            assertFalse("secret logged: " + item.msg, item.msg.contains(SECRET));
            if (item.type == android.util.Log.WARN && item.msg.contains("placeholder left")
                    && (item.msg.contains("request is not https") || item.msg.contains("BAD_URL"))) {
                header |= item.msg.contains("header Api-Key");
                query |= item.msg.contains("query parameter key");
            }
        }
        assertTrue("no warning naming the header", header);
        assertEquals("a warning naming the query parameter", appQuery, query);
    }
}

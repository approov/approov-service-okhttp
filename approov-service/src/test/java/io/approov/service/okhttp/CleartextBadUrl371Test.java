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

import android.util.Log;

import io.approov.sdk.Approov;
import io.approov.mocksdk.testing.AttesterProxyController;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;

import java.net.InetAddress;
import java.util.concurrent.TimeUnit;

import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * A cleartext (http) request to an Approov API domain that the request policy lets proceed after a failed token
 * fetch goes out exactly as the app wrote it: no token, trace or status header, no secure string and no
 * signature. Under CLOSE_FAILURE the same request fails with the status of the fetch and nothing is sent. The
 * SDK answers BAD_URL for every http URL. The request on the wire is compared with the same request sent by a
 * plain OkHttp client. The SDK hook fetches the token for the https form of the URL, so that the next-fetch
 * directive can give the failure a trace ID.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class CleartextBadUrl371Test {
    private static final String PLACEHOLDER = "api-key-placeholder";
    private static final String SECRET = "real-api-key-value";

    private TwoOriginFixture fixture;
    private MockWebServer cleartext;
    private RecordingSdk sdk;

    @Before
    public void setUp() throws Exception {
        // localhost is an Approov API domain; the pinning interceptor never blocks a cleartext connection
        fixture = new TwoOriginFixture(true, PLACEHOLDER, SECRET);
        cleartext = new MockWebServer();
        cleartext.start(InetAddress.getByName("localhost"), 0);
        ApproovService.reset();
        fixture.initialize();
        sdk = new RecordingSdk() {
            @Override
            public Approov.TokenFetchResult fetchApproovTokenAndWait(String url) {
                return super.fetchApproovTokenAndWait(url.replaceFirst("^http:", "https:"));
            }
        };
        RecordingSdk.install(sdk);
        ApproovService.addSubstitutionHeader("Api-Key", null);
        ApproovService.addSubstitutionQueryParam("key");
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder());
        ShadowLog.reset();
    }

    @After
    public void tearDown() throws Exception {
        cleartext.shutdown();
        fixture.shutdown();
        ApproovService.reset();
        RecordingSdk.uninstall();
        ShadowLog.reset();
    }

    // the request as the app writes it, with a placeholder in a header and in the query
    private Request appRequest() {
        HttpUrl url = cleartext.url("/data").newBuilder().addQueryParameter("key", PLACEHOLDER).build();
        return new Request.Builder().url(url).header("Api-Key", PLACEHOLDER).build();
    }

    // the next token fetch reports the status, with a trace ID
    private static void nextTokenFetch(String status) {
        AttesterProxyController.setNextAttestationDirectiveJson(
                "{\"operation\": \"fetchApproovToken\", \"response\": {\"status\": \"" + status + "\","
                        + " \"traceID\": \"trace-" + status + "\"}}");
    }

    private RecordedRequest send(OkHttpClient client) throws Exception {
        cleartext.enqueue(new MockResponse().setBody("ok"));
        try (Response response = client.newCall(appRequest()).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest recorded = cleartext.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull("not delivered", recorded);
        return recorded;
    }

    // sends the app request through the Approov client after a token fetch with the status, and asserts that
    // it reaches the server as the same request sent by a plain client
    private void assertSentAsWritten(String what, String status) throws Exception {
        RecordedRequest plain = send(new OkHttpClient());
        int tokenFetches = sdk.count("fetchApproovTokenAndWait");
        int secureStringFetches = sdk.count("fetchSecureStringAndWait");
        nextTokenFetch(status);
        RecordedRequest recorded = send(ApproovService.getOkHttpClient());
        assertEquals(what + ": the token fetch was not made", tokenFetches + 1, sdk.count("fetchApproovTokenAndWait"));
        assertEquals(what + ": request line", plain.getRequestLine(), recorded.getRequestLine());
        assertEquals(what + ": headers", plain.getHeaders().toMultimap(), recorded.getHeaders().toMultimap());
        LocalHttpsFixture.assertNoApproovHeaders(recorded);
        assertEquals(what + ": the header placeholder changed", PLACEHOLDER, recorded.getHeader("Api-Key"));
        assertEquals(what + ": the query placeholder changed", PLACEHOLDER,
                recorded.getRequestUrl().queryParameter("key"));
        assertEquals(what + ": a secure string was fetched", secureStringFetches,
                sdk.count("fetchSecureStringAndWait"));
    }

    // asserts that a warning names the placeholder left in the header and in the query, never the value
    private static void assertPlaceholderWarnings() {
        boolean header = false;
        boolean query = false;
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            assertTrue("a placeholder value was logged: " + item.msg, !item.msg.contains(PLACEHOLDER));
            if ((item.type == Log.WARN) && item.msg.contains("placeholder left")) {
                header |= item.msg.contains("header Api-Key");
                query |= item.msg.contains("query parameter key");
            }
        }
        assertTrue("no warning names the header placeholder", header);
        assertTrue("no warning names the query placeholder", query);
    }

    @Test
    public void alwaysProceedSendsABadUrlRequestAsWritten() throws Exception {
        ApproovService.setRequestPolicy(ApproovRequestPolicy.ALWAYS_PROCEED);
        assertSentAsWritten("ALWAYS_PROCEED", "BAD_URL");
        assertPlaceholderWarnings();
    }

    @Test
    public void alwaysProceedIsTheDefaultForABadUrlRequest() throws Exception {
        assertEquals(ApproovRequestPolicy.ALWAYS_PROCEED, ApproovService.getRequestPolicy());
        assertSentAsWritten("default policy", "BAD_URL");
    }

    @Test
    public void messageSigningDoesNotSignABadUrlRequest() throws Exception {
        TestSigning.installAlwaysProceed();
        assertTrue(ApproovService.isMessageSigningEnabled());
        assertSentAsWritten("signing", "BAD_URL");
    }

    @Test
    public void aCleartextRequestIsSentAsWrittenOnAnyFailureStatus() throws Exception {
        // CLOSE_FAILURE lets NO_APPROOV_SERVICE proceed, and the URL then decides that it goes untouched
        ApproovService.setRequestPolicy(ApproovRequestPolicy.CLOSE_FAILURE);
        assertSentAsWritten("CLOSE_FAILURE", "NO_APPROOV_SERVICE");
        TestSigning.installAlwaysProceed();
        assertSentAsWritten("signing", "REJECTED");
    }

    @Test
    public void aRedirectFromCleartextToAnApproovHttpsOriginIsProtected() throws Exception {
        cleartext.enqueue(new MockResponse().setResponseCode(302)
                .setHeader("Location", fixture.protectedServer.url("/next").toString()));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        Request request = new Request.Builder().url(cleartext.url("/start")).build();
        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest first = cleartext.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest redirect = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull("the cleartext request was not delivered", first);
        assertNotNull("the redirect was not delivered", redirect);
        LocalHttpsFixture.assertNoApproovHeaders(first);
        assertNotNull("the https redirect carries the token", redirect.getHeader("Approov-Token"));
        assertEquals("the https redirect carries the status", "SUCCESS", redirect.getHeader("Approov-Status"));
        assertNotNull("the https redirect is signed", redirect.getHeader("Signature"));
        assertNotNull("the https redirect is signed", redirect.getHeader("Signature-Input"));
        assertEquals("one token fetch for each attempt", 2, sdk.count("fetchApproovTokenAndWait"));
    }

    @Test
    public void control_closeFailureStillFailsABadUrlRequest() throws Exception {
        ApproovService.setRequestPolicy(ApproovRequestPolicy.CLOSE_FAILURE);
        nextTokenFetch("BAD_URL");
        try (Response response = ApproovService.getOkHttpClient().newCall(appRequest()).execute()) {
            throw new AssertionError("CLOSE_FAILURE must fail a BAD_URL request, got " + response.code());
        } catch (ApproovFetchStatusException e) {
            assertEquals(Approov.TokenFetchStatus.BAD_URL, e.getTokenFetchStatus());
        }
        assertEquals("nothing sent", 0, cleartext.getRequestCount());
        assertEquals("a secure string was fetched", 0, sdk.count("fetchSecureStringAndWait"));
    }
}

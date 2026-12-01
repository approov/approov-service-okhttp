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
import static org.junit.Assert.assertSame;

import com.criticalblue.approovsdk.Approov;
import com.criticalblue.minisdk.testing.AttesterProxyController;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.net.InetAddress;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * A cleartext (http) request to an Approov API domain that a mutator lets proceed after a failed token
 * fetch goes out exactly as the app wrote it: no token header (empty or with the status), no trace header,
 * no secure string and no signature. The SDK answers BAD_URL for every http URL. The request on the wire
 * is compared with the same request sent by a plain OkHttp client. The SDK hook fetches the token for the
 * https form of the URL, so that the next-fetch directive can give the failure a trace ID.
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
    }

    @After
    public void tearDown() throws Exception {
        cleartext.shutdown();
        fixture.shutdown();
        ApproovService.reset();
        RecordingSdk.uninstall();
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

    @Test
    public void alwaysProceedSendsABadUrlRequestAsWritten() throws Exception {
        ApproovService.setServiceMutator(ApproovServiceMutator.ALWAYS_PROCEED);
        for (boolean useStatus : new boolean[] {false, true}) {
            ApproovService.setUseApproovStatusIfNoToken(useStatus);
            assertSentAsWritten("ALWAYS_PROCEED, status in the token header " + useStatus, "BAD_URL");
        }
    }

    @Test
    public void messageSigningDoesNotSignABadUrlRequest() throws Exception {
        ApproovDefaultMessageSigning signing = TestSigning.installAlwaysProceed();
        assertSame(signing, ApproovService.getServiceMutator());
        for (boolean useStatus : new boolean[] {false, true}) {
            ApproovService.setUseApproovStatusIfNoToken(useStatus);
            assertSentAsWritten("signing, status in the token header " + useStatus, "BAD_URL");
        }
    }

    @Test
    public void aCleartextRequestIsSentAsWrittenOnAnyFailureStatus() throws Exception {
        // the decision is on the URL as well as on the status: CLOSE_FAILURE proceeds on NO_APPROOV_SERVICE
        ApproovService.setServiceMutator(ApproovServiceMutator.CLOSE_FAILURE);
        assertSentAsWritten("CLOSE_FAILURE", "NO_APPROOV_SERVICE");
        TestSigning.installAlwaysProceed();
        assertSentAsWritten("signing", "REJECTED");
    }

    // a mutator that makes the ALWAYS_PROCEED token decisions, does not support a refresh, and adds a header in
    // its processed request hook, counting the calls to it
    static final class ProceedingMutator implements ApproovServiceMutator {
        final AtomicInteger processed = new AtomicInteger();

        @Override
        public boolean handleInterceptorFetchTokenResult(Approov.TokenFetchResult approovResults, String url)
                throws ApproovException {
            return ApproovServiceMutator.ALWAYS_PROCEED.handleInterceptorFetchTokenResult(approovResults, url);
        }

        @Override
        public Request handleInterceptorProcessedRequest(Request request, ApproovRequestMutations changes) {
            processed.incrementAndGet();
            return request.newBuilder().header("Processed", "yes").build();
        }
    }

    @Test
    public void aRedirectFromCleartextToAnApproovHttpsOriginIsProtected() throws Exception {
        ProceedingMutator mutator = new ProceedingMutator();
        ApproovService.setServiceMutator(mutator);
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
        assertNull("the cleartext request was not processed", first.getHeader("Processed"));
        assertNotNull("the https redirect carries the token", redirect.getHeader("Approov-Token"));
        assertEquals("the https redirect is the first protection, so the hook runs for it", "yes",
                redirect.getHeader("Processed"));
        assertEquals("the processed request hook runs once", 1, mutator.processed.get());
    }

    @Test
    public void control_closeFailureStillFailsABadUrlRequest() throws Exception {
        ApproovService.setServiceMutator(ApproovServiceMutator.CLOSE_FAILURE);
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

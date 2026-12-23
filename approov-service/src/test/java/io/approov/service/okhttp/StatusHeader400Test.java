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

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.concurrent.TimeUnit;

import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * The status header replaces setUseApproovStatusIfNoToken. Every request that the layer processes for an Approov API
 * domain carries the token fetch status name on Approov-Status, a successful one included. It is not sent for
 * UNKNOWN_URL, UNPROTECTED_URL, a failure for a host that is not listed, or an excluded request. setStatusHeader
 * renames it, and null disables it. Each attempt carries the status of its own token fetch.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class StatusHeader400Test {
    private TwoOriginFixture fixture;

    private void start() throws Exception {
        fixture = new TwoOriginFixture(true);
        ApproovService.reset();
        fixture.initialize();
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder());
    }

    @After
    public void tearDown() throws Exception {
        if (fixture != null)
            fixture.shutdown();
        ApproovService.reset();
    }

    private static RecordedRequest send(OkHttpClient client, HttpUrl url, MockWebServer server) throws Exception {
        server.enqueue(new MockResponse().setBody("ok"));
        try (Response response = client.newCall(new Request.Builder().url(url).build()).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest recorded = server.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull("the request reached the server", recorded);
        return recorded;
    }

    private RecordedRequest sendProtected() throws Exception {
        return send(ApproovService.getOkHttpClient(), fixture.protectedServer.url("/p"), fixture.protectedServer);
    }

    @Test
    public void theDefaultNameIsApproovStatus() throws Exception {
        start();
        assertEquals("Approov-Status", ApproovService.getStatusHeader());
    }

    @Test
    public void aSuccessfulRequestCarriesTheSuccessStatus() throws Exception {
        start();
        RecordedRequest recorded = sendProtected();
        assertEquals("SUCCESS", recorded.getHeader("Approov-Status"));
        assertNotNull(recorded.getHeader("Approov-Token"));
    }

    @Test
    public void aRejectedRequestUnderAlwaysProceedCarriesAnEmptyTokenAndTheStatus() throws Exception {
        start();
        TwoProtectedOrigins.nextStatus("fetchApproovToken", "REJECTED");
        RecordedRequest recorded = sendProtected();
        assertEquals("", recorded.getHeader("Approov-Token"));
        assertEquals("REJECTED", recorded.getHeader("Approov-Status"));
    }

    @Test
    public void theStatusNeverGoesInTheTokenHeader() throws Exception {
        start();
        ApproovService.setTokenHeader("Authorization", "Bearer ");
        TwoProtectedOrigins.nextStatus("fetchApproovToken", "NO_NETWORK");
        RecordedRequest recorded = sendProtected();
        // OkHttp trims a header value, so the prefix with an empty token reaches the server without its space
        assertEquals("Bearer", recorded.getHeader("Authorization"));
        assertEquals("NO_NETWORK", recorded.getHeader("Approov-Status"));
    }

    @Test
    public void aRenamedHeaderUsesTheNewName() throws Exception {
        start();
        ApproovService.setStatusHeader("X-Approov-Outcome");
        assertEquals("X-Approov-Outcome", ApproovService.getStatusHeader());
        RecordedRequest recorded = sendProtected();
        assertEquals("SUCCESS", recorded.getHeader("X-Approov-Outcome"));
        assertNull(recorded.getHeader("Approov-Status"));
    }

    @Test
    public void aNullNameDisablesTheHeader() throws Exception {
        start();
        ApproovService.setStatusHeader(null);
        assertNull(ApproovService.getStatusHeader());
        TwoProtectedOrigins.nextStatus("fetchApproovToken", "REJECTED");
        RecordedRequest recorded = sendProtected();
        assertEquals("the empty token header, but no reason", "", recorded.getHeader("Approov-Token"));
        assertNull(recorded.getHeader("Approov-Status"));
    }

    @Test
    public void noStatusHeaderForUnknownUrlUnprotectedUrlAnUnlistedHostOrAnExcludedRequest() throws Exception {
        start();
        OkHttpClient client = ApproovService.getOkHttpClient();

        // UNKNOWN_URL: a host not added to Approov
        RecordedRequest recorded = send(client, fixture.otherUrl("/unknown"), fixture.otherServer);
        LocalHttpsFixture.assertNoApproovHeaders(recorded);

        // UNPROTECTED_URL: a secrets-only API
        TwoProtectedOrigins.nextStatus("fetchApproovToken", "UNPROTECTED_URL");
        recorded = send(client, fixture.protectedServer.url("/secrets-only"), fixture.protectedServer);
        LocalHttpsFixture.assertNoApproovHeaders(recorded);

        // a failure status for a host that is not listed
        TwoProtectedOrigins.nextStatus("fetchApproovToken", "REJECTED");
        recorded = send(client, fixture.otherUrl("/unlisted"), fixture.otherServer);
        LocalHttpsFixture.assertNoApproovHeaders(recorded);

        // an excluded request
        ApproovService.addExclusionURLRegex(".*/excluded$");
        recorded = send(client, fixture.protectedServer.url("/excluded"), fixture.protectedServer);
        LocalHttpsFixture.assertNoApproovHeaders(recorded);
    }

    @Test
    public void aRetriedAttemptCarriesTheStatusOfItsOwnFetch() throws Exception {
        start();
        // the first attempt succeeds and gets a 401; the Authenticator retry fetches again and gets NO_NETWORK
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder().authenticator((route, response) -> {
            if (response.priorResponse() != null)
                return null;
            TwoProtectedOrigins.nextStatus("fetchApproovToken", "NO_NETWORK");
            return response.request().newBuilder().header("Authorization", "Basic retried").build();
        }));
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(401));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(
                new Request.Builder().url(fixture.protectedServer.url("/retry")).build()).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest first = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest retry = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(first);
        assertNotNull(retry);
        assertEquals("SUCCESS", first.getHeader("Approov-Status"));
        assertEquals("Basic retried", retry.getHeader("Authorization"));
        assertEquals("NO_NETWORK", retry.getHeader("Approov-Status"));
        assertEquals("", retry.getHeader("Approov-Token"));
    }
}

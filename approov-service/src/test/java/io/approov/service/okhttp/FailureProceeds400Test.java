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

import io.approov.sdk.Approov;
import io.approov.mocksdk.testing.AttesterProxyController;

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
import okhttp3.mockwebserver.RecordedRequest;

/**
 * Without a request decider, no token fetch status fails a request. A request to an Approov API domain goes ahead
 * after a failed token fetch with the status header, and without a token header. A failure for a host that is not an
 * Approov API domain goes out untouched. The direct methods still throw for every status other than SUCCESS.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class FailureProceeds400Test {
    private static final String[] FAILURES = {"NO_NETWORK", "POOR_NETWORK", "UNTRUSTED_NETWORK", "CAPTIVE_PORTAL",
            "NO_APPROOV_SERVICE", "INTERNAL_ERROR", "DISABLED", "NO_NETWORK_PERMISSION", "MISSING_LIB_DEPENDENCY"};

    private TwoProtectedOrigins two;
    private TwoOriginFixture fixture;

    private void startTwo() throws Exception {
        two = new TwoProtectedOrigins();
        ApproovService.reset();
        TestClient.reset();
        two.initialize();
        TestClient.setBuilder(two.trustingBuilder());
    }

    @After
    public void tearDown() throws Exception {
        if (two != null)
            two.shutdown();
        if (fixture != null)
            fixture.shutdown();
        ApproovService.reset();
        TestClient.reset();
    }

    private static RecordedRequest send(OkHttpClient client, HttpUrl url, okhttp3.mockwebserver.MockWebServer server)
            throws Exception {
        server.enqueue(new MockResponse().setBody("ok"));
        try (Response response = client.newCall(new Request.Builder().url(url).build()).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest recorded = server.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull("the request reached the server", recorded);
        return recorded;
    }

    @Test
    public void everyFailureStatusGoesAheadWithTheStatusHeader() throws Exception {
        startTwo();
        for (String status : FAILURES) {
            TwoProtectedOrigins.nextStatus("fetchApproovToken", status);
            RecordedRequest recorded = send(TestClient.get(), two.a.url("/p"), two.a);
            assertNull(status + ": no token header", recorded.getHeader("Approov-Token"));
            assertEquals(status, status, recorded.getHeader("Approov-Status"));
        }
    }

    @Test
    public void aFailureForAHostThatIsNotListedGoesOutUntouched() throws Exception {
        fixture = new TwoOriginFixture(true);
        ApproovService.reset();
        TestClient.reset();
        fixture.initialize();
        TestClient.setBuilder(fixture.trustingBuilder());
        for (String status : new String[] {"INTERNAL_ERROR", "NO_NETWORK"}) {
            TwoProtectedOrigins.nextStatus("fetchApproovToken", status);
            RecordedRequest recorded = send(TestClient.get(), fixture.otherUrl("/p"),
                    fixture.otherServer);
            LocalHttpsFixture.assertNoApproovHeaders(recorded);
        }
    }

    @Test
    public void getLastARCReturnsTheArcOfAFailedRequest() throws Exception {
        startTwo();
        AttesterProxyController.setNextAttestationDirectiveJson("{\"operation\": \"fetchApproovToken\","
                + " \"response\": {\"status\": \"INTERNAL_ERROR\", \"arc\": \"ARCFAILEDONE\"}}");
        RecordedRequest recorded = send(TestClient.get(), two.a.url("/p"), two.a);
        assertEquals("INTERNAL_ERROR", recorded.getHeader("Approov-Status"));
        assertEquals("ARCFAILEDONE", ApproovService.getLastARC());
    }

    @Test
    public void theDirectMethodsThrowOnAFailureStatus() throws Exception {
        startTwo();
        TwoProtectedOrigins.nextStatus("fetchApproovToken", "INTERNAL_ERROR");
        try {
            ApproovService.fetchToken(two.a.url("/p").toString());
            org.junit.Assert.fail("fetchToken must throw on INTERNAL_ERROR");
        } catch (ApproovFetchStatusException e) {
            assertSame(Approov.TokenFetchStatus.INTERNAL_ERROR, e.getTokenFetchStatus());
        }
        // NO_APPROOV_SERVICE is a failure for a direct method too, while UNKNOWN_KEY means no secure string
        TwoProtectedOrigins.nextStatus("fetchApproovToken", "NO_APPROOV_SERVICE");
        try {
            ApproovService.fetchToken(two.a.url("/p").toString());
            org.junit.Assert.fail("fetchToken must throw on NO_APPROOV_SERVICE");
        } catch (ApproovFetchStatusException e) {
            assertSame(Approov.TokenFetchStatus.NO_APPROOV_SERVICE, e.getTokenFetchStatus());
        }
        TwoProtectedOrigins.nextStatus("fetchSecureString", "UNKNOWN_KEY");
        assertNull(ApproovService.fetchSecureString("no-such-key", null));
    }
}

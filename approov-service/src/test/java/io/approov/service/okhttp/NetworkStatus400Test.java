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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import io.approov.sdk.Approov;
import io.approov.mocksdk.testing.AttesterProxyController;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * The Approov SDK 4.0 network statuses are NO_NETWORK, POOR_NETWORK, UNTRUSTED_NETWORK and CAPTIVE_PORTAL. Each one
 * is a network failure that an app can retry: the direct methods throw ApproovNetworkException, and under
 * CLOSE_FAILURE a request to an Approov API domain fails with ApproovNetworkException, sending nothing. Under
 * ALWAYS_PROCEED the request goes ahead with the status in the status header. NO_NETWORK_PERMISSION and
 * MISSING_LIB_DEPENDENCY are failure statuses, but not network statuses.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class NetworkStatus400Test {
    static final String[] NETWORK_STATUSES = {"NO_NETWORK", "POOR_NETWORK", "UNTRUSTED_NETWORK", "CAPTIVE_PORTAL"};
    static final String[] NOT_NETWORK_STATUSES = {"NO_NETWORK_PERMISSION", "MISSING_LIB_DEPENDENCY"};

    private TwoOriginFixture fixture;

    private interface DirectCall {
        void call() throws ApproovException;
    }

    @Before
    public void setUp() throws Exception {
        fixture = new TwoOriginFixture(true, "the-key", "the-secret");
        ApproovService.reset();
        fixture.initialize();
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder());
    }

    @After
    public void tearDown() throws Exception {
        fixture.shutdown();
        ApproovService.reset();
    }

    private static void report(String operation, String status) {
        AttesterProxyController.setNextAttestationDirectiveJson("{\"operation\": \"" + operation
                + "\", \"response\": {\"status\": \"" + status + "\"}}");
    }

    private static void assertFailure(String method, String operation, String status, boolean network,
            DirectCall call) {
        report(operation, status);
        try {
            call.call();
            fail(method + ": " + status + " must throw");
        } catch (ApproovException e) {
            assertTrue(method + ": " + e, e instanceof ApproovFetchStatusException);
            assertEquals(method + ": " + status + " " + e, network, e instanceof ApproovNetworkException);
            assertSame(method, Approov.TokenFetchStatus.valueOf(status),
                    ((ApproovFetchStatusException) e).getTokenFetchStatus());
            assertTrue(method + ": " + e.getMessage(), e.getMessage().contains(status));
        }
    }

    @Test
    public void directMethodsThrowTheNetworkExceptionForEachNetworkStatusOnly() {
        for (String status : NETWORK_STATUSES)
            assertDirectMethods(status, true);
        for (String status : NOT_NETWORK_STATUSES)
            assertDirectMethods(status, false);
    }

    private void assertDirectMethods(String status, boolean network) {
        assertFailure("fetchToken", "fetchApproovToken", status, network,
                () -> ApproovService.fetchToken(fixture.protectedServer.url("/p").toString()));
        assertFailure("fetchSecureString", "fetchSecureString", status, network,
                () -> ApproovService.fetchSecureString("the-key", null));
        assertFailure("fetchCustomJWT", "fetchCustomJWT", status, network,
                () -> ApproovService.fetchCustomJWT("{\"role\":\"tester\"}"));
    }

    @Test
    public void closeFailureFailsARequestToAnApproovApiDomainWithTheNetworkException() throws Exception {
        ApproovService.setRequestPolicy(ApproovRequestPolicy.CLOSE_FAILURE);
        for (String status : NETWORK_STATUSES)
            assertRequestFails(status, true);
        for (String status : NOT_NETWORK_STATUSES)
            assertRequestFails(status, false);
        assertEquals("a request reached the server", 0, fixture.protectedServer.getRequestCount());
    }

    private void assertRequestFails(String status, boolean network) {
        report("fetchApproovToken", status);
        Request request = new Request.Builder().url(fixture.protectedServer.url("/p")).build();
        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            fail(status + " must fail the request, got " + response.code());
        } catch (ApproovFetchStatusException e) {
            assertSame(status, Approov.TokenFetchStatus.valueOf(status), e.getTokenFetchStatus());
            assertEquals(status + ": " + e, network, e instanceof ApproovNetworkException);
        } catch (IOException e) {
            throw new AssertionError(status + ": expected ApproovFetchStatusException, got " + e, e);
        }
    }

    @Test
    public void alwaysProceedSendsEachNetworkStatusInTheStatusHeader() throws Exception {
        ApproovService.setRequestPolicy(ApproovRequestPolicy.ALWAYS_PROCEED);
        for (String status : NETWORK_STATUSES) {
            report("fetchApproovToken", status);
            fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
            Request request = new Request.Builder().url(fixture.protectedServer.url("/p")).build();
            try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
                assertEquals(status, 200, response.code());
            }
            RecordedRequest recorded = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(status, recorded);
            assertNull(status, recorded.getHeader("Approov-Token"));
            assertEquals(status, status, recorded.getHeader("Approov-Status"));
        }
    }

    @Test
    public void theNetworkStatusesAreTheSdk4Ones() {
        for (String status : NETWORK_STATUSES)
            assertTrue(status, ApproovService.isNetworkStatus(Approov.TokenFetchStatus.valueOf(status)));
        for (String status : NOT_NETWORK_STATUSES)
            assertFalse(status, ApproovService.isNetworkStatus(Approov.TokenFetchStatus.valueOf(status)));
    }
}

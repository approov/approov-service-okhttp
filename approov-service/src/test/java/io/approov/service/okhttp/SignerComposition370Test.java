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
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.approov.mocksdk.testing.AttesterProxyController;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.concurrent.TimeUnit;

import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * Message signing under the ALWAYS_PROCEED request policy: a request is signed on SUCCESS, a failure that
 * proceeds to an Approov API domain has no token header and is not signed, and a same-origin redirect is signed
 * again.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class SignerComposition370Test {
    private TwoOriginFixture fixture;

    private void start() throws Exception {
        fixture = new TwoOriginFixture(true);
        ApproovService.reset();
        RecordingSdk.install();
        fixture.initialize();
        TestSigning.installAlwaysProceed();
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder());
    }

    @After
    public void tearDown() throws Exception {
        if (fixture != null)
            fixture.shutdown();
        ApproovService.reset();
        RecordingSdk.uninstall();
    }

    private Request request(String path) {
        return new Request.Builder().url(fixture.protectedServer.url(path)).build();
    }

    // the next token fetch reports the status, with a trace ID named after it
    private static void nextTokenFetch(String status) {
        AttesterProxyController.setNextAttestationDirectiveJson(
                "{\"operation\": \"fetchApproovToken\", \"response\": {\"status\": \"" + status + "\","
                        + " \"traceID\": \"trace-" + status + "\"}}");
    }

    private RecordedRequest sendAndTake(Request request) throws Exception {
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            assertEquals(200, response.code());
        }
        return fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
    }

    // the request carries the install signature, covering the token header
    private static void assertInstallSigned(String what, RecordedRequest recorded) {
        assertNotNull(what + ": not delivered", recorded);
        String input = recorded.getHeader("Signature-Input");
        String signature = recorded.getHeader("Signature");
        assertNotNull(what + ": Signature-Input", input);
        assertNotNull(what + ": Signature", signature);
        assertTrue(what + ": the install member: " + input, input.startsWith("install=("));
        assertTrue(what + ": the install member: " + signature, signature.startsWith("install=:"));
        assertTrue(what + ": the token header is covered: " + input, input.contains("\"approov-token\""));
    }

    // the request carries both the install and the account signature, covering the token header
    private static void assertBothSigned(String what, RecordedRequest recorded) {
        assertInstallSigned(what, recorded);
        assertTrue(what + ": the account member: " + recorded.getHeader("Signature-Input"),
                recorded.getHeader("Signature-Input").contains(", account=("));
        assertTrue(what + ": the account member: " + recorded.getHeader("Signature"),
                recorded.getHeader("Signature").contains(", account=:"));
    }

    @Test
    public void aSuccessfulRequestIsSignedWithBothSignatures() throws Exception {
        start();
        RecordedRequest recorded = sendAndTake(request("/data"));
        assertEquals("a token: " + recorded.getHeader("Approov-Token"), 3,
                recorded.getHeader("Approov-Token").split("\\.").length);
        assertEquals("SUCCESS", recorded.getHeader("Approov-Status"));
        assertBothSigned("SUCCESS", recorded);
    }

    @Test
    public void aNoNetworkRequestToAnApproovApiDomainProceedsWithoutATokenHeaderAndIsNotSigned() throws Exception {
        // localhost is a key of the fixture's pin set, so it is an Approov API domain
        start();
        nextTokenFetch("NO_NETWORK");
        RecordedRequest recorded = sendAndTake(request("/data"));
        assertNotNull("ALWAYS_PROCEED lets NO_NETWORK proceed", recorded);
        assertNull("no token header", recorded.getHeader("Approov-Token"));
        assertEquals("the trace ID of the failure", "trace-NO_NETWORK", recorded.getHeader("Approov-TraceID"));
        assertEquals("the status of the failure", "NO_NETWORK", recorded.getHeader("Approov-Status"));
        assertNull("no Signature", recorded.getHeader("Signature"));
        assertNull("no Signature-Input", recorded.getHeader("Signature-Input"));
        assertNull("no Content-Digest", recorded.getHeader("Content-Digest"));
    }

    @Test
    public void aSameOriginRedirectIsSignedAgain() throws Exception {
        start();
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(302)
                .setHeader("Location", fixture.protectedServer.url("/next")));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(request("/start")).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest first = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest second = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertBothSigned("first hop", first);
        assertNotNull("redirect not followed", second);
        assertEquals("/next", second.getRequestUrl().encodedPath());
        assertBothSigned("same-origin redirect", second);
        // the target URI is covered, so a signature made afresh for the target differs from the first hop's
        assertNotEquals("signed afresh for the target", first.getHeader("Signature"), second.getHeader("Signature"));
    }
}

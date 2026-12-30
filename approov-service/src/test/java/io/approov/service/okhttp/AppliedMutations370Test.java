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
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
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
 * The changes the package applies to an attempt are recorded for message signing, and signing reads them only: a
 * request is signed only if the recorded changes name the token header, and the signature covers that header. Each
 * attempt reaches the package without the changes it made to an earlier attempt, so a redirect to an origin Approov
 * does not protect carries none of them.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class AppliedMutations370Test {
    private TwoOriginFixture fixture;

    @Before
    public void setUp() throws Exception {
        fixture = new TwoOriginFixture(true);
        ApproovService.reset();
        TestClient.reset();
        fixture.initialize();
        TestClient.setBuilder(fixture.trustingBuilder());
    }

    @After
    public void tearDown() throws Exception {
        fixture.shutdown();
        ApproovService.reset();
        TestClient.reset();
    }

    @Test
    public void aRedirectIsStrippedOfWhatTheLayerApplied() throws Exception {
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(302)
                .setHeader("Location", fixture.otherUrl("/landing")));
        fixture.otherServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = TestClient.get().newCall(
                new Request.Builder().url(fixture.protectedServer.url("/start")).build()).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest first = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull("control: the first hop is protected", first.getHeader("Approov-Token"));
        assertNotNull("control: the first hop is signed", first.getHeader("Signature"));
        LocalHttpsFixture.assertNoApproovHeaders(fixture.otherServer.takeRequest(5, TimeUnit.SECONDS));
    }

    @Test
    public void theTokenHeaderIsSigned() throws Exception {
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = TestClient.get().newCall(
                new Request.Builder().url(fixture.protectedServer.url("/start")).build()).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest recorded = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        String input = recorded.getHeader("Signature-Input");
        assertNotNull("a request carrying the token is signed", input);
        assertTrue("the signature covers the token header: " + input, input.contains("\"approov-token\""));
    }

    @Test
    public void signingNeedsTheTokenHeaderKeyOfTheAppliedChanges() throws Exception {
        Request request = new Request.Builder().url("https://api.example.com/p").header("Approov-Token", "t.o.k")
                .build();
        ApproovRequestMutations changes = new ApproovRequestMutations();
        changes.setTokenHeaderKey("Approov-Token");
        changes.setTokenHeaderPrefix("");
        Request signed = ApproovMessageSigning.sign(request, changes);
        String input = signed.header("Signature-Input");
        assertTrue("signed: " + input, (input != null) && input.startsWith("install=(")
                && input.contains("\"approov-token\""));
        assertNotNull("a signature", signed.header("Signature"));

        // without the token header key nothing is signed, even if the request carries the header
        assertSame(request, ApproovMessageSigning.sign(request, new ApproovRequestMutations()));
        assertSame(request, ApproovMessageSigning.sign(request, null));
        Request unsigned = ApproovMessageSigning.sign(request, new ApproovRequestMutations());
        assertNull(unsigned.header("Signature-Input"));
        assertNull(unsigned.header("Signature"));
    }
}

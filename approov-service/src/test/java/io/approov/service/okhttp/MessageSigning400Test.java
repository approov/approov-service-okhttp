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
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * Message signing is on by default and has one switch. While it is on, every request that carries the token header
 * gets both the install and the account signature, as two members of one Signature and one Signature-Input header,
 * over @method, @target-uri, the token, trace and status headers, Authorization, Content-Length and Content-Type
 * when present, and Content-Digest when a digest can be computed, with created and an expires 15 seconds later. With
 * the switch off the package adds no Signature, Signature-Input or Content-Digest.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class MessageSigning400Test {
    private TwoOriginFixture fixture;

    private void start() throws Exception {
        fixture = new TwoOriginFixture(true);
        ApproovService.reset();
        TestClient.reset();
        fixture.initialize();
        TestClient.setBuilder(fixture.trustingBuilder());
    }

    @After
    public void tearDown() throws Exception {
        if (fixture != null)
            fixture.shutdown();
        ApproovService.reset();
        TestClient.reset();
    }

    private RecordedRequest send(Request request) throws Exception {
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = TestClient.get().newCall(request).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest recorded = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull("the request reached the server", recorded);
        return recorded;
    }

    private Request get() {
        return new Request.Builder().url(fixture.protectedServer.url("/p")).build();
    }

    private Request post() {
        return new Request.Builder().url(fixture.protectedServer.url("/p"))
                .header("Authorization", "Bearer app-credential")
                .post(RequestBody.create("{\"a\":1}", MediaType.get("application/json")))
                .build();
    }

    // the covered components of one member of Signature-Input, as they are listed
    private static String components(String signatureInput, String member) {
        Matcher matcher = Pattern.compile(member + "=\\(([^)]*)\\)").matcher(signatureInput);
        assertTrue(member + " member: " + signatureInput, matcher.find());
        return matcher.group(1);
    }

    private static void assertBothMembers(RecordedRequest recorded) {
        String input = recorded.getHeader("Signature-Input");
        String signature = recorded.getHeader("Signature");
        assertNotNull("Signature-Input", input);
        assertNotNull("Signature", signature);
        assertTrue(input, input.startsWith("install=(") && input.contains(", account=("));
        assertTrue(input, input.contains("alg=\"ecdsa-p256-sha256\"") && input.contains("alg=\"hmac-sha256\""));
        assertTrue(signature, signature.startsWith("install=:") && signature.contains(", account=:"));
        // each member covers the same components
        assertEquals(input, components(input, "install"), components(input, "account"));
        // created and an expires 15 seconds later
        Matcher created = Pattern.compile("created=(\\d+)").matcher(input);
        Matcher expires = Pattern.compile("expires=(\\d+)").matcher(input);
        assertTrue(input, created.find() && expires.find());
        assertEquals(input, Long.parseLong(created.group(1)) + 15, Long.parseLong(expires.group(1)));
    }

    private static void assertUnsigned(RecordedRequest recorded) {
        assertNull(recorded.getHeader("Signature"));
        assertNull(recorded.getHeader("Signature-Input"));
        assertNull(recorded.getHeader("Content-Digest"));
    }

    @Test
    public void signatureHeadersThatTheAppSetAreReplacedOnASignedRequest() throws Exception {
        start();
        Request request = post().newBuilder()
                .addHeader("Signature", "app=:YXBw:")
                .addHeader("Signature", "app2=:YXBw:")
                .header("Signature-Input", "app=(\"@method\")")
                .header("Content-Digest", "sha-256=:YXBw:")
                .build();
        RecordedRequest recorded = send(request);
        assertBothMembers(recorded);
        for (String name : new String[] {"Signature", "Signature-Input", "Content-Digest"}) {
            assertEquals(name + " arrives once", 1, recorded.getHeaders().values(name).size());
            assertFalse(name + " has the value of the package", recorded.getHeader(name).contains("YXBw")
                    || recorded.getHeader(name).startsWith("app="));
        }
        assertTrue(recorded.getHeader("Content-Digest"), recorded.getHeader("Content-Digest").startsWith("sha-256=:"));
    }

    @Test
    public void signingIsOnByDefaultWithBothMembers() throws Exception {
        start();
        assertTrue(ApproovService.isMessageSigningEnabled());
        RecordedRequest recorded = send(get());
        assertBothMembers(recorded);
        String covered = components(recorded.getHeader("Signature-Input"), "install");
        assertTrue(covered, covered.startsWith("\"@method\" \"@target-uri\" \"approov-token\""));
        assertTrue(covered, covered.contains("\"approov-status\""));
    }

    @Test
    public void aBodyIsCoveredByItsHeadersAndADigest() throws Exception {
        start();
        RecordedRequest recorded = send(post());
        assertBothMembers(recorded);
        assertNotNull(recorded.getHeader("Content-Digest"));
        String covered = components(recorded.getHeader("Signature-Input"), "install");
        for (String component : new String[] {"\"@method\"", "\"@target-uri\"", "\"approov-token\"",
                "\"approov-status\"", "\"authorization\"", "\"content-length\"", "\"content-type\"",
                "\"content-digest\""})
            assertTrue(component + " in " + covered, covered.contains(component));
    }

    @Test
    public void theSwitchTurnsSigningOffAndOnAgain() throws Exception {
        start();
        ApproovService.setMessageSigningEnabled(false);
        assertFalse(ApproovService.isMessageSigningEnabled());
        RecordedRequest recorded = send(post());
        assertUnsigned(recorded);
        assertNotNull("still protected", recorded.getHeader("Approov-Token"));

        ApproovService.setMessageSigningEnabled(true);
        assertTrue(ApproovService.isMessageSigningEnabled());
        recorded = send(post());
        assertBothMembers(recorded);
        assertNotNull(recorded.getHeader("Content-Digest"));
    }

    @Test
    public void aRequestThatProceedsOnAFailureStatusIsNotSigned() throws Exception {
        start();
        TwoProtectedOrigins.nextStatus("fetchApproovToken", "INTERNAL_ERROR");
        RecordedRequest recorded = send(post());
        assertNull("no token header", recorded.getHeader("Approov-Token"));
        assertEquals("INTERNAL_ERROR", recorded.getHeader("Approov-Status"));
        assertNull("no Signature", recorded.getHeader("Signature"));
        assertNull("no Signature-Input", recorded.getHeader("Signature-Input"));
        assertNull("no Content-Digest", recorded.getHeader("Content-Digest"));
    }

    @Test
    public void theStatusHeaderIsCoveredOnlyWhenTheRequestCarriesIt() throws Exception {
        start();
        RecordedRequest recorded = send(get());
        assertTrue(recorded.getHeader("Signature-Input"),
                components(recorded.getHeader("Signature-Input"), "install").contains("\"approov-status\""));

        ApproovService.setStatusHeader("X-Outcome");
        recorded = send(get());
        String covered = components(recorded.getHeader("Signature-Input"), "install");
        assertTrue(covered, covered.contains("\"x-outcome\""));
        assertFalse(covered, covered.contains("\"approov-status\""));

        ApproovService.setStatusHeader(null);
        recorded = send(get());
        assertNull(recorded.getHeader("Approov-Status"));
        covered = components(recorded.getHeader("Signature-Input"), "install");
        assertFalse(covered, covered.contains("status"));
        assertFalse(covered, covered.contains("x-outcome"));
    }

    @Test
    public void aRequestWithoutTheTokenHeaderIsNotSigned() throws Exception {
        start();
        // a secrets-only API gets no token header
        TwoProtectedOrigins.nextStatus("fetchApproovToken", "UNPROTECTED_URL");
        assertUnsigned(send(get()));
    }

    @Test
    public void aNullTokenHeaderNameLeavesTheTokenAndTheSignatures() throws Exception {
        start();
        ApproovService.setTokenHeader(null, null);
        RecordedRequest recorded = send(get());
        assertNotNull("the token is still sent", recorded.getHeader("Approov-Token"));
        assertBothMembers(recorded);
    }
}

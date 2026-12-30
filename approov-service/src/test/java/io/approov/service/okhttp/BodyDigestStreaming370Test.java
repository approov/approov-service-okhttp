//
// MIT License
//
// Copyright (c) 2016-present, Approov Ltd.
//
// Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated
// documentation files (the "Software"), to deal in the Software without restriction, including without limitation
// the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and
// to permit persons to whom the Software is furnished to do so, subject to the following conditions:
//
// The above copyright notice and this permission notice shall be included in all copies or substantial portions
// of the Software.
//
// THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED
// TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL
// THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF
// CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER
// DEALINGS IN THE SOFTWARE.

package io.approov.service.okhttp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;
import okio.BufferedSink;
import okio.ByteString;

/**
 * The body digest is hashed as the body is written, without a copy of the body
 * in memory. A body that fails while the digest is calculated leaves the request
 * signed without a Content-Digest. A body that can be read twice gets a digest,
 * also when its length is unknown. A one shot body or a duplex body gets no
 * digest, and the request is signed without it.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class BodyDigestStreaming370Test {
    private static final byte[] DATA = "{\"upload\":\"some bytes\"}".getBytes(StandardCharsets.UTF_8);

    // a body that records the sink of its first write and, if set, fails that first write only
    private static final class FirstWriteBody extends RequestBody {
        final Exception firstFailure;
        volatile int writes;
        volatile String firstSink;

        FirstWriteBody(Exception firstFailure) {
            this.firstFailure = firstFailure;
        }

        @Override
        public MediaType contentType() {
            return MediaType.get("application/json");
        }

        @Override
        public long contentLength() {
            return DATA.length;
        }

        @Override
        public void writeTo(BufferedSink sink) throws IOException {
            if (++writes == 1) {
                firstSink = sink.getClass().getName();
                if (firstFailure instanceof IOException)
                    throw (IOException) firstFailure;
                if (firstFailure != null)
                    throw (RuntimeException) firstFailure;
            }
            sink.write(DATA);
        }
    }

    private TwoOriginFixture fixture;

    @Before
    public void setUp() throws Exception {
        // localhost is an Approov API domain whose certificate the client trusts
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

    private RecordedRequest post(RequestBody body) throws Exception {
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        Request request = new Request.Builder().url(fixture.protectedServer.url("/upload")).post(body).build();
        try (Response response = TestClient.get().newCall(request).execute()) {
            assertEquals(200, response.code());
        }
        return fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
    }

    @Test
    public void theDigestIsHashedWithoutACopyOfTheBody() throws Exception {
        TestSigning.install();
        FirstWriteBody body = new FirstWriteBody(null);
        RecordedRequest recorded = post(body);
        assertNotEquals("the body was copied into a buffer to be hashed", "okio.Buffer", body.firstSink);
        assertEquals("sha-256=:" + ByteString.of(DATA).sha256().base64() + ":",
                recorded.getHeader("Content-Digest"));
        assertEquals("the body is sent unchanged", ByteString.of(DATA), recorded.getBody().readByteString());
    }

    @Test
    public void aBodyThatFailsWhileHashedIsSignedWithoutADigest() throws Exception {
        TestSigning.install();
        for (Exception failure : new Exception[] {new IllegalStateException("stream closed"),
                new IOException("stream closed")}) {
            RecordedRequest recorded = post(new FirstWriteBody(failure));
            assertNotNull(failure + ": the request is still signed", recorded.getHeader("Signature"));
            assertNull(failure + ": no digest", recorded.getHeader("Content-Digest"));
            assertTrue(failure + ": the digest is not a covered component",
                    !recorded.getHeader("Signature-Input").contains("content-digest"));
        }
    }

    // a body that the package must not write for a digest: it fails if it is written more than once
    private static final class WrittenOnceBody extends RequestBody {
        private final boolean oneShot;
        private final long length;
        volatile int writes;

        WrittenOnceBody(boolean oneShot, long length) {
            this.oneShot = oneShot;
            this.length = length;
        }

        @Override
        public MediaType contentType() {
            return MediaType.get("application/json");
        }

        @Override
        public long contentLength() {
            return length;
        }

        @Override
        public boolean isOneShot() {
            return oneShot;
        }

        @Override
        public void writeTo(BufferedSink sink) throws IOException {
            if (++writes > 1)
                throw new IOException("the body was written more than once");
            sink.write(DATA);
        }
    }

    // the request is signed with both signatures, without a digest, and the body is written once only
    private static void assertSignedWithoutADigest(String what, WrittenOnceBody body, RecordedRequest recorded) {
        assertNotNull(what + ": the request reached the server", recorded);
        assertEquals(what + ": the body is written once only, to be sent", 1, body.writes);
        assertNull(what + ": no digest", recorded.getHeader("Content-Digest"));
        String input = recorded.getHeader("Signature-Input");
        assertNotNull(what + ": the request is still signed", input);
        assertTrue(what + ": both signatures: " + input, input.startsWith("install=(") && input.contains("account=("));
        assertFalse(what + ": the digest is not a covered component", input.contains("content-digest"));
        assertEquals(what + ": the body is sent unchanged", ByteString.of(DATA), recorded.getBody().readByteString());
    }

    @Test
    public void aOneShotBodyIsSignedWithoutADigest() throws Exception {
        TestSigning.install();
        WrittenOnceBody body = new WrittenOnceBody(true, DATA.length);
        assertSignedWithoutADigest("one shot", body, post(body));
    }

    // a body of unknown length that can be written more than once, as each write gives the same bytes
    private static final class RepeatableBody extends RequestBody {
        int writes;

        @Override
        public MediaType contentType() {
            return MediaType.get("application/json");
        }

        @Override
        public long contentLength() {
            return -1;
        }

        @Override
        public void writeTo(BufferedSink sink) throws IOException {
            writes++;
            sink.write(DATA);
        }
    }

    @Test
    public void aRepeatableBodyOfUnknownLengthIsSignedWithADigest() throws Exception {
        TestSigning.install();
        RepeatableBody body = new RepeatableBody();
        RecordedRequest recorded = post(body);
        assertNotNull("the request reached the server", recorded);
        assertEquals("the digest of the body", "sha-256=:" + ByteString.of(DATA).sha256().base64() + ":",
                recorded.getHeader("Content-Digest"));
        String input = recorded.getHeader("Signature-Input");
        assertNotNull("the request is signed", input);
        assertTrue("the digest is a covered component: " + input, input.contains("\"content-digest\""));
        assertEquals("the body is written to be hashed and to be sent", 2, body.writes);
        assertEquals("the body is sent unchanged", ByteString.of(DATA), recorded.getBody().readByteString());
        // the framing depends on the protocol that the TLS server negotiates: chunked on HTTP/1.1, and on HTTP/2,
        // whose recorded headers carry the pseudo-header :scheme, data frames with no Content-Length
        if (recorded.getHeader(":scheme") != null) {
            assertNull("HTTP/2 sends no Content-Length for a body of unknown length",
                    recorded.getHeader("Content-Length"));
        } else {
            assertEquals("HTTP/1.1 sends a body of unknown length chunked", "chunked",
                    recorded.getHeader("Transfer-Encoding"));
        }
    }

    @Test
    public void aDuplexBodyGetsNoDigestAndIsNotWrittenToBeHashed() throws Exception {
        int[] writes = {0};
        RequestBody duplex = new RequestBody() {
            @Override
            public MediaType contentType() {
                return MediaType.get("application/json");
            }

            @Override
            public long contentLength() {
                return DATA.length;
            }

            @Override
            public boolean isDuplex() {
                return true;
            }

            @Override
            public void writeTo(BufferedSink sink) {
                writes[0]++;
            }
        };
        Request request = new Request.Builder().url("https://example.com/upload").post(duplex).build();
        assertFalse("no digest", ApproovMessageSigning.generateBodyDigest(
                new ApproovMessageSigning.OkHttpComponentProvider(request),
                new io.approov.util.okhttp.sig.SignatureParameters()));
        assertEquals("the body is not written", 0, writes[0]);
    }
}

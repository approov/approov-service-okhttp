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
import static org.junit.Assert.fail;

import io.approov.sdk.Approov;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.Call;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;

/**
 * A call that the app cancels while the layer fetches is not sent: the layer checks for cancellation after the token
 * fetch, after each secure string fetch and just before the attempt goes on the wire.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class Cancellation400Test {
    private static final String PLACEHOLDER = "api-key-placeholder";
    private static final String SECRET = "real-api-key-value";

    private TwoOriginFixture fixture;
    private final AtomicReference<Call> call = new AtomicReference<>();

    @Before
    public void setUp() throws Exception {
        fixture = new TwoOriginFixture(true, PLACEHOLDER, SECRET);
        ApproovService.reset();
    }

    @After
    public void tearDown() throws Exception {
        fixture.shutdown();
        ApproovService.reset();
        RecordingSdk.uninstall();
    }

    private void assertNotSent() throws Exception {
        fixture.initialize();
        ApproovService.addSubstitutionHeader("Api-Key", null);
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder());
        fixture.protectedServer.enqueue(new MockResponse().setBody("must-not-be-sent"));
        Call started = ApproovService.getOkHttpClient().newCall(new Request.Builder()
                .url(fixture.protectedServer.url("/p")).header("Api-Key", PLACEHOLDER).build());
        call.set(started);
        try (Response response = started.execute()) {
            fail("a canceled call must not be sent, got " + response.code());
        } catch (IOException expected) {
            // as expected
        }
        assertEquals("nothing reached the server", 0, fixture.protectedServer.getRequestCount());
    }

    @Test
    public void aCallCanceledDuringTheTokenFetchIsNotSent() throws Exception {
        RecordingSdk.install(new RecordingSdk() {
            @Override
            public Approov.TokenFetchResult fetchApproovTokenAndWait(String url) {
                Approov.TokenFetchResult result = super.fetchApproovTokenAndWait(url);
                call.get().cancel();
                return result;
            }
        });
        assertNotSent();
    }

    @Test
    public void aCallCanceledDuringASecureStringFetchIsNotSent() throws Exception {
        RecordingSdk.install(new RecordingSdk() {
            @Override
            public Approov.TokenFetchResult fetchSecureStringAndWait(String key, String newDefinition) {
                Approov.TokenFetchResult result = super.fetchSecureStringAndWait(key, newDefinition);
                call.get().cancel();
                return result;
            }
        });
        assertNotSent();
    }
}

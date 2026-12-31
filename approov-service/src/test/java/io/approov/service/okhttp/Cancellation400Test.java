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
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.util.Log;

import io.approov.sdk.Approov;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.Call;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;

/**
 * A call that the app cancels while the package works on it is not sent. The package checks for cancellation after
 * the token fetch, after each secure string fetch and just before the attempt goes on the wire. Each test cancels at
 * one point and asserts that the check for that point fails the call with "Canceled": the debug line of each check
 * names where it was, so a test fails if the check that it covers is removed, even when a later check still stops
 * the call.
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
        TestClient.reset();
    }

    @After
    public void tearDown() throws Exception {
        fixture.shutdown();
        ApproovService.reset();
        TestClient.reset();
        RecordingSdk.uninstall();
    }

    // cancels the call in flight, if there is one yet
    private void cancel() {
        Call current = call.get();
        if (current != null)
            current.cancel();
    }

    private void assertCanceledBy(String during) throws Exception {
        fixture.initialize();
        ApproovService.setLoggingLevel(ApproovLogLevel.DEBUG);
        ApproovService.addSubstitutionHeader("Api-Key", null);
        TestClient.setBuilder(fixture.trustingBuilder());
        fixture.protectedServer.enqueue(new MockResponse().setBody("must-not-be-sent"));
        Call started = TestClient.get().newCall(new Request.Builder()
                .url(fixture.protectedServer.url("/p")).header("Api-Key", PLACEHOLDER).build());
        call.set(started);
        ShadowLog.reset();
        try (Response response = started.execute()) {
            fail("a canceled call must not be sent, got " + response.code());
        } catch (IOException expected) {
            assertEquals("Canceled", expected.getMessage());
        }
        assertEquals("nothing reached the server", 0, fixture.protectedServer.getRequestCount());
        List<String> lines = new ArrayList<>();
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            if ((item.type == Log.DEBUG) && item.msg.startsWith("Call canceled"))
                lines.add(item.msg);
        }
        assertEquals("one check stopped the call: " + lines, 1, lines.size());
        assertTrue("the check " + during + " stopped the call: " + lines, lines.get(0).contains(during));
    }

    @Test
    public void aCallCanceledDuringTheTokenFetchIsNotSent() throws Exception {
        RecordingSdk.install(new RecordingSdk() {
            @Override
            public Approov.TokenFetchResult fetchApproovTokenAndWait(String url) {
                Approov.TokenFetchResult result = super.fetchApproovTokenAndWait(url);
                cancel();
                return result;
            }
        });
        assertCanceledBy("during the token fetch");
    }

    @Test
    public void aCallCanceledDuringASecureStringFetchIsNotSent() throws Exception {
        RecordingSdk.install(new RecordingSdk() {
            @Override
            public Approov.TokenFetchResult fetchSecureStringAndWait(String key, String newDefinition) {
                Approov.TokenFetchResult result = super.fetchSecureStringAndWait(key, newDefinition);
                cancel();
                return result;
            }
        });
        assertCanceledBy("during a secure string fetch");
    }

    @Test
    public void aCallCanceledAfterTheLastFetchIsNotSent() throws Exception {
        // localhost has no pins, so the pin check reads them after the fetches and before the attempt is sent; the
        // pins are also read right after the token fetch, so the call is canceled only at a read after the secure
        // string fetch, which is the read of the pin check
        java.util.concurrent.atomic.AtomicBoolean secureStringFetched = new java.util.concurrent.atomic.AtomicBoolean();
        RecordingSdk.install(new RecordingSdk() {
            @Override
            public Approov.TokenFetchResult fetchSecureStringAndWait(String key, String newDefinition) {
                Approov.TokenFetchResult result = super.fetchSecureStringAndWait(key, newDefinition);
                secureStringFetched.set(true);
                return result;
            }

            @Override
            public Map<String, List<String>> getPins(String pinType) {
                Map<String, List<String>> pins = super.getPins(pinType);
                if (secureStringFetched.get())
                    cancel();
                return pins;
            }
        });
        assertCanceledBy("before the attempt is sent");
    }
}

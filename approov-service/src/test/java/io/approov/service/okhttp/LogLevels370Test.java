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
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.util.Log;

import io.approov.sdk.Approov;
import io.approov.mocksdk.testing.AttesterProxyController;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;

import java.io.IOException;
import java.net.InetAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLPeerUnverifiedException;

import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * The level of the log lines the Approov packages share: an
 * empty account ID ignored once protection is enabled is information, and a pin
 * mismatch and pins that cannot be read are errors. A pin mismatch is logged naming
 * the host, never a pin. A cleartext request to a pinned host is not a pinning
 * matter (there is no handshake to pin): pinning logs nothing for it, and the
 * SDK's BAD_URL decides it in the token interceptor.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class LogLevels370Test {
    private LocalHttpsFixture fixture;

    @Before
    public void setUp() throws Exception {
        // localhost carries a pin that its certificate does not match
        fixture = new LocalHttpsFixture(true);
        ApproovService.reset();
        ShadowLog.reset();
    }

    @After
    public void tearDown() throws Exception {
        fixture.shutdown();
        ApproovService.reset();
        RecordingSdk.uninstall();
        ShadowLog.reset();
    }

    // the level of the one line logged since the last reset containing every part
    private static int levelOf(String... parts) {
        Integer level = null;
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            boolean all = true;
            for (String part : parts)
                all &= item.msg.contains(part);
            if (all) {
                assertEquals("logged twice: " + item.msg, null, level);
                level = item.type;
            }
        }
        if (level == null)
            throw new AssertionError("no line with " + java.util.Arrays.toString(parts));
        return level;
    }

    @Test
    public void anEmptyConfigIgnoredIsInformation() {
        ApproovService.initialize(fixture.context, LocalHttpsFixture.CONFIG);
        ShadowLog.reset();
        ApproovService.initialize(fixture.context, "");
        assertEquals(Log.INFO, levelOf("empty", "ignored"));
    }

    @Test
    public void aCleartextRequestToAPinnedHostIsDecidedByBadUrlNotByPinning() throws Exception {
        MockWebServer cleartext = new MockWebServer();
        cleartext.start(InetAddress.getByName("localhost"), 0);
        try {
            ApproovService.initialize(fixture.context, LocalHttpsFixture.CONFIG);

            // CLOSE_FAILURE fails the request to the Approov API domain on BAD_URL, sending nothing
            ApproovService.setRequestPolicy(ApproovRequestPolicy.CLOSE_FAILURE);
            ShadowLog.reset();
            try (Response response = ApproovService.getOkHttpClient().newCall(
                    new Request.Builder().url(cleartext.url("/p")).build()).execute()) {
                fail("CLOSE_FAILURE must fail a cleartext request to an Approov API domain, got "
                        + response.code());
            } catch (ApproovFetchStatusException expected) {
                assertEquals(Approov.TokenFetchStatus.BAD_URL, expected.getTokenFetchStatus());
            }
            assertEquals(0, cleartext.getRequestCount());
            assertNoPinningLine();

            // ALWAYS_PROCEED sends it as written, with no Approov header and no pinning failure
            ApproovService.setRequestPolicy(ApproovRequestPolicy.ALWAYS_PROCEED);
            cleartext.enqueue(new MockResponse().setBody("ok"));
            ShadowLog.reset();
            try (Response response = ApproovService.getOkHttpClient().newCall(
                    new Request.Builder().url(cleartext.url("/p")).build()).execute()) {
                assertEquals(200, response.code());
            }
            RecordedRequest recorded = cleartext.takeRequest(5, TimeUnit.SECONDS);
            LocalHttpsFixture.assertNoApproovHeaders(recorded);
            assertNoPinningLine();
        } finally {
            cleartext.shutdown();
        }
    }

    // pinning logged nothing about the cleartext request
    private static void assertNoPinningLine() {
        for (ShadowLog.LogItem item : ShadowLog.getLogs())
            assertFalse("pinning logged: " + item.msg, item.msg.contains("Approov pinning"));
    }

    @Test
    public void aPinMismatchIsAnError() throws Exception {
        ApproovService.initialize(fixture.context, LocalHttpsFixture.CONFIG);
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder());
        ShadowLog.reset();
        try (Response response = ApproovService.getOkHttpClient().newCall(
                new Request.Builder().url(fixture.server.url("/p")).build()).execute()) {
            fail("a pin mismatch must fail, got " + response.code());
        } catch (SSLPeerUnverifiedException expected) {
            // the pinning failure
        }
        assertEquals(Log.ERROR, levelOf("Approov pinning: no pin matches for localhost"));
        for (ShadowLog.LogItem item : ShadowLog.getLogs())
            assertFalse("a pin was logged: " + item.msg, item.msg.contains("sha256/"));
    }

    @Test
    public void pinsUnreadableInTheApiDomainCheckGiveOneErrorLinePerRequest() throws Exception {
        ApproovService.initialize(fixture.context, LocalHttpsFixture.CONFIG);
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder());
        RecordingSdk.install(new RecordingSdk() {
            @Override
            public Map<String, List<String>> getPins(String pinType) {
                throw new IllegalStateException("pins unreadable in test");
            }
        });
        // a failure status makes the layer check if the host is an Approov API domain, which reads the pins
        io.approov.mocksdk.testing.AttesterProxyController.setNextAttestationDirectiveJson(
                "{\"operation\": \"fetchApproovToken\", \"response\": {\"status\": \"INTERNAL_ERROR\"}}");
        ShadowLog.reset();
        fixture.server.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(
                new Request.Builder().url(fixture.server.url("/p")).build()).execute()) {
            assertEquals(200, response.code());
        }
        int errors = 0;
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            if ((item.type == Log.ERROR) && item.msg.contains("pins unreadable in test")) {
                errors++;
                assertTrue("the error line names the host: " + item.msg, item.msg.contains("localhost"));
            }
        }
        assertEquals("one error line for the request", 1, errors);
    }

    @Test
    public void pinsUnreadableForAConnectionAreAnErrorAndTheConnectionUsesOsTrust() throws Exception {
        ApproovService.initialize(fixture.context, LocalHttpsFixture.CONFIG);
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder());
        RecordingSdk.install(new RecordingSdk() {
            @Override
            public Map<String, List<String>> getPins(String pinType) {
                throw new IllegalStateException("pins unreadable in test");
            }
        });
        // the pins fail to rebuild, so the connection check reads them again, and uses OS trust
        try {
            ApproovService.rebuildPins();
            fail("the pins must not be readable");
        } catch (ApproovException expected) {
            // every connection check now reads the pins again
        }
        ShadowLog.reset();
        fixture.server.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(
                new Request.Builder().url(fixture.server.url("/p")).build()).execute()) {
            assertEquals(200, response.code());
        }
        int errors = 0;
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            if (item.msg.contains("localhost") && item.msg.contains("pins unreadable in test")
                    && (item.type == Log.ERROR))
                errors++;
        }
        assertEquals("one error naming the host and the cause", 1, errors);
        assertEquals(1, fixture.server.getRequestCount());
    }
}

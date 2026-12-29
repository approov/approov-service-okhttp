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
import static org.junit.Assert.fail;

import android.util.Log;

import io.approov.mocksdk.testing.AttesterProxyController;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLPeerUnverifiedException;

import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * A connection whose pins cannot be read uses OS trust. The layer drops the pins it read earlier, logs one error
 * line for each request that goes out this way, and reads the pins again before the next connection that it
 * checks. The server here is trusted by the OS, and the Approov pins for its host do not match it.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class PinsNotRead400Test {
    private LocalHttpsFixture fixture;

    // the pins the SDK gives: read normally, thrown, null, an empty map, or the hosts with pins that cannot be used
    private volatile String pinsMode = "read";

    @Before
    public void setUp() throws Exception {
        fixture = new LocalHttpsFixture(true);
        ApproovService.reset();
        RecordingSdk.install(new RecordingSdk() {
            @Override
            public Map<String, List<String>> getPins(String pinType) {
                if ("throw".equals(pinsMode))
                    throw new IllegalStateException("pins unreadable in test");
                if ("empty".equals(pinsMode))
                    return Collections.emptyMap();
                if ("null".equals(pinsMode))
                    return null;
                if ("unusable".equals(pinsMode)) {
                    Map<String, List<String>> unusable = new HashMap<>();
                    for (String host : super.getPins(pinType).keySet())
                        unusable.put(host, Collections.singletonList("not*a*pin"));
                    return unusable;
                }
                return super.getPins(pinType);
            }
        });
        ApproovService.initialize(fixture.context, LocalHttpsFixture.CONFIG);
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder());
    }

    @After
    public void tearDown() throws Exception {
        fixture.shutdown();
        ApproovService.reset();
        RecordingSdk.uninstall();
    }

    private Response send() throws Exception {
        return ApproovService.getOkHttpClient().newCall(
                new Request.Builder().url(fixture.server.url("/p")).build()).execute();
    }

    private void assertPinFailure(String what) throws Exception {
        try (Response response = send()) {
            fail(what + ": the pins must refuse the connection, got " + response.code());
        } catch (SSLPeerUnverifiedException expected) {
            // as expected
        }
    }

    private RecordedRequest assertDelivered(String what) throws Exception {
        fixture.server.enqueue(new MockResponse().setBody("ok"));
        try (Response response = send()) {
            assertEquals(what, 200, response.code());
        }
        RecordedRequest recorded = fixture.server.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(what, recorded);
        return recorded;
    }

    private static int pinErrors() {
        int errors = 0;
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            if ((item.type == Log.ERROR) && item.msg.contains("pins not read for localhost")
                    && item.msg.contains("pins unreadable in test"))
                errors++;
        }
        return errors;
    }

    @Test
    public void theEarlierPinsAreDroppedAndTheNextReadAppliesAgain() throws Exception {
        assertPinFailure("control: the pins held do not match");

        // a forced rebuild fails to read the pins: the request is delivered, so the earlier pins are not used
        pinsMode = "throw";
        AttesterProxyController.setNextAttestationDirectiveJson("{\"operation\": \"fetchApproovToken\","
                + " \"response\": {\"status\": \"SUCCESS\", \"forceApplyPins\": true}}");
        ShadowLog.reset();
        RecordedRequest recorded = assertDelivered("pins not read");
        assertNotNull("the token is still sent", recorded.getHeader("Approov-Token"));
        assertEquals("one error line", 1, pinErrors());

        // the next read succeeds, and its pins apply at once
        pinsMode = "read";
        assertPinFailure("the pins read again");
    }

    private void assertRejectedUntouchedUnderCloseFailure(String mode) throws Exception {
        ApproovService.setRequestPolicy(ApproovRequestPolicy.CLOSE_FAILURE);
        pinsMode = mode;
        AttesterProxyController.setNextAttestationDirectiveJson(
                "{\"operation\": \"fetchApproovToken\", \"response\": {\"status\": \"INTERNAL_ERROR\"}}");
        LocalHttpsFixture.assertNoApproovHeaders(assertDelivered("pins that cannot be read list no host: " + mode));
    }

    @Test
    public void closeFailureSendsARejectedRequestUntouchedWhenThePinsCannotBeRead() throws Exception {
        assertRejectedUntouchedUnderCloseFailure("throw");
    }

    @Test
    public void closeFailureSendsARejectedRequestUntouchedWhenThePinsAreNull() throws Exception {
        assertRejectedUntouchedUnderCloseFailure("null");
    }

    @Test
    public void closeFailureSendsARejectedRequestUntouchedWhenThePinsCannotBeUsed() throws Exception {
        assertRejectedUntouchedUnderCloseFailure("unusable");
    }

    @Test
    public void anEmptyPinsMapIsNotAReadFailure() throws Exception {
        pinsMode = "empty";
        ApproovService.rebuildPins();
        ShadowLog.reset();
        assertDelivered("no pins: OS trust");
        for (ShadowLog.LogItem item : ShadowLog.getLogs())
            assertEquals("no error line: " + item.msg, false, item.type == Log.ERROR);
    }
}

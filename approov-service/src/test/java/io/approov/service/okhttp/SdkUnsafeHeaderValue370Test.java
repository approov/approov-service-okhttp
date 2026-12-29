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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.approov.mocksdk.testing.AttesterProxyController;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;

import java.util.concurrent.TimeUnit;

import okhttp3.Request;
import okhttp3.mockwebserver.MockResponse;

/**
 * A token or trace ID the Approov SDK
 * issued that contains a character a header cannot carry is reported as an SDK
 * problem naming the header, never as the app's configuration error, and the
 * value is never quoted. A token prefix that a header cannot carry is
 * never set, so the request is sent with the earlier prefix.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class SdkUnsafeHeaderValue370Test {
    private static final String APP_CONFIG_MESSAGE = "invalid character in value";
    private static final ApproovRequestPolicy[] POLICIES = {
        ApproovRequestPolicy.CLOSE_FAILURE, ApproovRequestPolicy.ALWAYS_PROCEED
    };

    private LocalHttpsFixture fixture;
    private RequestPathProbe probe;

    @Before
    public void setUp() throws Exception {
        fixture = new LocalHttpsFixture(false);
        AttesterProxyController.loadScenarioJson("{\"activeCase\": \"local\", \"cases\": {\"local\": {"
                + "\"protectedDomains\": [\"localhost\"],"
                + "\"pins\": {\"public-key-sha256\": {\"localhost\": []}}}}}");
        ApproovService.reset();
        // the default level: at DEBUG the SDK's loggable token, which carries the
        // trace ID, is logged by design
        ApproovService.initialize(fixture.context, LocalHttpsFixture.CONFIG);
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder());
        probe = new RequestPathProbe(fixture);
    }

    @After
    public void tearDown() throws Exception {
        probe.close();
        fixture.shutdown();
        ApproovService.reset();
    }

    private Request request() {
        return new Request.Builder().url(fixture.server.url("/p")).build();
    }

    private static void assertNotQuoted(String what, Throwable e, String marker) {
        for (Throwable t = e; t != null; t = t.getCause())
            assertFalse(what + ": value quoted: " + t, String.valueOf(t.getMessage()).contains(marker));
        for (ShadowLog.LogItem item : ShadowLog.getLogs())
            assertFalse(what + ": value logged: " + item.msg, String.valueOf(item.msg).contains(marker));
    }

    private void assertSdkProblem(String directive, String what, String header, String marker) throws Exception {
        for (ApproovRequestPolicy policy : POLICIES) {
            ApproovService.setRequestPolicy(policy);
            for (boolean enqueued : new boolean[] {true, false}) {
                String label = policy + (enqueued ? " enqueue" : " execute");
                AttesterProxyController.setNextAttestationDirectiveJson(directive);
                ShadowLog.reset();
                ApproovException e = RequestPathProbe.assertFailure(label, probe.run(request(), enqueued),
                        ApproovException.class);
                assertTrue(label + ": an SDK problem naming the header: " + e.getMessage(),
                        e.getMessage().contains("Approov header " + header + ": invalid character in SDK " + what));
                assertFalse(label + ": reported as the app's configuration: " + e.getMessage(),
                        e.getMessage().contains(APP_CONFIG_MESSAGE));
                assertNotQuoted(label, e, marker);
            }
        }
        assertEquals("nothing sent", 0, fixture.server.getRequestCount());
    }

    @Test
    public void anUnsafeTokenIsAnSdkProblem() throws Exception {
        assertSdkProblem("{\"operation\": \"fetchApproovToken\", \"response\": {\"status\": \"SUCCESS\","
                + " \"token\": \"tok\\u00e9TOKENMARK\"}}", "token", "Approov-Token", "TOKENMARK");
    }

    @Test
    public void anUnsafeTraceIDIsAnSdkProblem() throws Exception {
        assertSdkProblem("{\"operation\": \"fetchApproovToken\", \"response\": {\"status\": \"SUCCESS\","
                + " \"traceID\": \"trace\\u0001TRACEMARK\"}}", "trace ID", "Approov-TraceID", "TRACEMARK");
    }

    @Test
    public void control_anUnsafeTokenPrefixIsNeverSet() throws Exception {
        ApproovService.setTokenHeader("Authorization", "Beareré ");
        assertEquals("Approov-Token", ApproovService.getTokenHeader());
        assertEquals("", ApproovService.getTokenPrefix());
        fixture.server.enqueue(new MockResponse().setBody("ok"));
        RequestPathProbe.assertOk("prefix", probe.run(request(), false));
        okhttp3.mockwebserver.RecordedRequest recorded = fixture.server.takeRequest(1, TimeUnit.SECONDS);
        assertFalse("the token is sent on the earlier header", recorded.getHeader("Approov-Token").isEmpty());
        assertNull("not on the header of the bad setting", recorded.getHeader("Authorization"));
    }

    @Test
    public void control_aSafeTokenAndTraceIDAreSent() throws Exception {
        fixture.server.enqueue(new MockResponse().setBody("ok"));
        RequestPathProbe.assertOk("safe", probe.run(request(), false));
        okhttp3.mockwebserver.RecordedRequest recorded = fixture.server.takeRequest(1, TimeUnit.SECONDS);
        assertFalse(recorded.getHeader("Approov-Token").isEmpty());
        assertFalse(recorded.getHeader("Approov-TraceID").isEmpty());
        assertEquals("SUCCESS", recorded.getHeader("Approov-Status"));
    }
}

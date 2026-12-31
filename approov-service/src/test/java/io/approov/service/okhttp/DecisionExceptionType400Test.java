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
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import io.approov.sdk.Approov;
import io.approov.mocksdk.testing.AttesterProxyController;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import okhttp3.Request;

/**
 * The exceptions with which the request decider of the app stops a request keep their Approov form through OkHttp,
 * whether the call is executed or enqueued: ApproovNetworkException for a network status and
 * ApproovFetchStatusException for every other status, SUCCESS included, each carrying the token fetch status. Without
 * a request decider, a secure string fetch failure never fails a request.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class DecisionExceptionType400Test {
    private LocalHttpsFixture fixture;
    private RequestPathProbe probe;

    @Before
    public void setUp() throws Exception {
        fixture = new LocalHttpsFixture(false);
        AttesterProxyController.loadScenarioJson("{\"activeCase\": \"local\", \"cases\": {\"local\": {"
                + "\"protectedDomains\": [\"localhost\"],"
                + "\"pins\": {\"public-key-sha256\": {\"localhost\": []}},"
                + "\"initialSecureStrings\": {\"the-key\": \"the-secret\"}}}}");
        ApproovService.reset();
        TestClient.reset();
        ApproovService.initialize(fixture.context, LocalHttpsFixture.CONFIG);
        TestClient.setBuilder(fixture.trustingBuilder());
        ApproovService.addSubstitutionHeader("X-Api-Key", null);
        ApproovService.addSubstitutionQueryParam("key");
        probe = new RequestPathProbe(fixture);
    }

    @After
    public void tearDown() throws Exception {
        probe.close();
        fixture.shutdown();
        ApproovService.reset();
        TestClient.reset();
    }

    // a request carrying a header and a query parameter placeholder
    private Request everySubstitution() {
        return new Request.Builder().url(fixture.server.url("/p?key=the-key")).header("X-Api-Key", "the-key")
                .build();
    }

    private void assertFailure(String what, Class<? extends ApproovFetchStatusException> type,
            Approov.TokenFetchStatus status) throws Exception {
        for (boolean enqueued : new boolean[] {true, false}) {
            if (status != Approov.TokenFetchStatus.SUCCESS)
                AttesterProxyController.setNextAttestationDirectiveJson("{\"operation\": \"fetchApproovToken\","
                        + " \"response\": {\"status\": \"" + status.name() + "\"}}");
            String how = what + (enqueued ? " enqueue" : " execute");
            RequestPathProbe.Outcome outcome = probe.run(everySubstitution(), enqueued);
            ApproovFetchStatusException e = RequestPathProbe.assertFailure(how, outcome, type);
            assertSame(how + ": " + e, type, e.getClass());
            assertSame(how, status, e.getTokenFetchStatus());
            assertEquals(how, "Approov request decision of the app stopped the request to localhost: "
                    + status.name(), e.getMessage());
        }
    }

    @Test
    public void decisionFailuresKeepTheirType() throws Exception {
        ApproovService.setRequestDecider(outcome -> ApproovDecision.FAIL);
        assertFailure("token NO_NETWORK", ApproovNetworkException.class, Approov.TokenFetchStatus.NO_NETWORK);
        assertFailure("token INTERNAL_ERROR", ApproovFetchStatusException.class,
                Approov.TokenFetchStatus.INTERNAL_ERROR);
        assertFailure("token SUCCESS", ApproovFetchStatusException.class, Approov.TokenFetchStatus.SUCCESS);
        assertEquals("nothing sent", 0, fixture.server.getRequestCount());
    }

    @Test
    public void aSecureStringFailureNeverFailsTheRequest() throws Exception {
        int sent = 0;
        for (boolean enqueued : new boolean[] {true, false}) {
            for (String status : new String[] {"INTERNAL_ERROR", "NO_NETWORK", "REJECTED"}) {
                AttesterProxyController.setNextAttestationDirectiveJson("{\"operation\": \"fetchSecureString\","
                        + " \"response\": {\"status\": \"" + status + "\"}}");
                fixture.server.enqueue(new okhttp3.mockwebserver.MockResponse().setBody("ok"));
                RequestPathProbe.assertOk("secure string " + status, probe.run(everySubstitution(), enqueued));
                sent++;
            }
        }
        assertEquals("every request sent", sent, fixture.server.getRequestCount());
    }
}

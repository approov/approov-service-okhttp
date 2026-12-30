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

import io.approov.mocksdk.testing.AttesterProxyController;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import okhttp3.Request;
import okhttp3.Response;

/**
 * A request that the request decider of the app stops is not tried again: the call makes one token fetch, and the
 * server receives nothing. This holds for SUCCESS too.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class DecisionNoRetry400Test {
    private LocalHttpsFixture fixture;
    private RecordingSdk sdk;

    @Before
    public void setUp() throws Exception {
        fixture = new LocalHttpsFixture(true);
        ApproovService.reset();
        TestClient.reset();
        sdk = RecordingSdk.install();
        ApproovService.initialize(fixture.context, LocalHttpsFixture.CONFIG);
        TestClient.setBuilder(fixture.trustingBuilder());
        ApproovService.setRequestDecider(outcome -> ApproovDecision.FAIL);
    }

    @After
    public void tearDown() throws Exception {
        fixture.shutdown();
        ApproovService.reset();
        TestClient.reset();
        RecordingSdk.uninstall();
    }

    @Test
    public void aFailedRequestMakesOneTokenFetchAndSendsNothing() throws Exception {
        for (String status : new String[] {"SUCCESS", "NO_NETWORK", "INTERNAL_ERROR", "DISABLED"}) {
            AttesterProxyController.setNextAttestationDirectiveJson("{\"operation\": \"fetchApproovToken\","
                    + " \"response\": {\"status\": \"" + status + "\"}}");
            int fetches = sdk.count("fetchApproovTokenAndWait");
            try (Response response = TestClient.get().newCall(
                    new Request.Builder().url(fixture.server.url("/p")).build()).execute()) {
                fail(status + ": the request must fail, got " + response.code());
            } catch (ApproovFetchStatusException expected) {
                // as expected
            }
            assertEquals(status + ": one token fetch: " + sdk.snapshot(), fetches + 1,
                    sdk.count("fetchApproovTokenAndWait"));
            assertEquals(status + ": nothing is sent", 0, fixture.server.getRequestCount());
        }
    }
}

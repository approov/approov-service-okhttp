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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.Context;

import androidx.test.core.app.ApplicationProvider;

import io.approov.sdk.Approov;
import io.approov.mocksdk.testing.AttesterProxyController;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * The direct methods report a failure by throwing the layer's Approov exception
 * with the SDK status available on it, whatever the request policy: every
 * status other than SUCCESS throws an ApproovFetchStatusException whose
 * getTokenFetchStatus() is that status. The network statuses throw
 * ApproovNetworkException, REJECTED throws ApproovRejectionException with the
 * ARC and reasons, and every other status ApproovFetchStatusException, as in the
 * other Approov Android packages. The message names the operation and the status.
 * A token fetch never returns REJECTED, so only the secure string and custom JWT
 * fetches are checked for it.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class ErrorStatus370Test {
    private static final String CONFIG = "#test-account#mAxOF0ekJUOC36J5XWmVmVipOcUoEdMjhPSp2FVtyTo=";
    private static final String URL = "https://api.example.com/v1";

    private interface DirectCall {
        void call() throws ApproovException;
    }

    @Before
    public void setUp() {
        Context context = ApplicationProvider.getApplicationContext();
        AttesterProxyController.resetSdkForTesting();
        AttesterProxyController.reset();
        AttesterProxyController.loadScenarioJson("{\"activeCase\": \"errors\", \"cases\": {\"errors\": {"
                + "\"protectedDomains\": [\"api.example.com\"],"
                + "\"initialSecureStrings\": {\"the-key\": \"the-secret\"}}}}");
        ApproovService.reset();
        ApproovService.initialize(context, CONFIG);
    }

    @After
    public void tearDown() {
        ApproovService.reset();
        AttesterProxyController.reset();
    }

    private void assertThrowsWithStatus(String operation, String method, DirectCall call, String status,
            Class<?> expected) {
        AttesterProxyController.setNextAttestationDirectiveJson("{\"operation\": \"" + operation
                + "\", \"response\": {\"status\": \"" + status + "\", \"arc\": \"ARC-" + status + "\"}}");
        try {
            call.call();
            fail(method + " " + status + " must throw");
        } catch (ApproovException e) {
            String what = method + " " + status + ": " + e;
            assertEquals(what, expected, e.getClass());
            assertSame(what, Approov.TokenFetchStatus.valueOf(status),
                    ((ApproovFetchStatusException) e).getTokenFetchStatus());
            if (e instanceof ApproovRejectionException) {
                assertEquals(what, "ARC-" + status, ((ApproovRejectionException) e).getARC());
                assertTrue(what, e.getMessage().startsWith(method + ": " + status + ": ARC-" + status));
            } else {
                assertEquals(what, method + ": " + status, e.getMessage());
            }
        }
    }

    private void assertStatuses(String operation, String method, DirectCall call) {
        for (String status : new String[] {"NO_NETWORK", "POOR_NETWORK", "UNTRUSTED_NETWORK", "CAPTIVE_PORTAL"})
            assertThrowsWithStatus(operation, method, call, status, ApproovNetworkException.class);
        // a token fetch never returns REJECTED, which comes only from a secure string or a custom JWT
        if (!"fetchToken".equals(method))
            assertThrowsWithStatus(operation, method, call, "REJECTED", ApproovRejectionException.class);
        for (String status : new String[] {"INTERNAL_ERROR", "DISABLED", "BAD_URL", "NO_APPROOV_SERVICE"})
            assertThrowsWithStatus(operation, method, call, status, ApproovFetchStatusException.class);
    }

    // runs the checks under each request policy, which the direct methods do not consult
    private void assertStatusesUnderEveryPolicy(String operation, String method, DirectCall call) {
        for (ApproovRequestPolicy policy : ApproovRequestPolicy.values()) {
            ApproovService.setRequestPolicy(policy);
            assertStatuses(operation, method, call);
        }
    }

    @Test
    public void fetchTokenCarriesTheStatus() {
        assertStatusesUnderEveryPolicy("fetchApproovToken", "fetchToken", () -> ApproovService.fetchToken(URL));
    }

    @Test
    public void fetchSecureStringCarriesTheStatus() {
        assertStatusesUnderEveryPolicy("fetchSecureString", "fetchSecureString lookup for the-key",
                () -> ApproovService.fetchSecureString("the-key", null));
    }

    @Test
    public void fetchSecureStringDefinitionCarriesTheStatus() {
        assertStatusesUnderEveryPolicy("fetchSecureString", "fetchSecureString definition for the-key",
                () -> ApproovService.fetchSecureString("the-key", "new-secret"));
    }

    @Test
    public void fetchSecureStringReturnsNullOnAnUnknownKey() throws Exception {
        // no secure string is defined for the key, which is not a failure, for a lookup and for a definition
        for (ApproovRequestPolicy policy : ApproovRequestPolicy.values()) {
            ApproovService.setRequestPolicy(policy);
            for (String newDef : new String[] {null, "new-secret"}) {
                AttesterProxyController.setNextAttestationDirectiveJson(
                        "{\"operation\": \"fetchSecureString\", \"response\": {\"status\": \"UNKNOWN_KEY\"}}");
                assertNull(policy + " " + newDef, ApproovService.fetchSecureString("the-key", newDef));
            }
        }
    }

    @Test
    public void fetchCustomJWTCarriesTheStatus() {
        assertStatusesUnderEveryPolicy("fetchCustomJWT", "fetchCustomJWT",
                () -> ApproovService.fetchCustomJWT("{\"role\":\"tester\"}"));
    }
}

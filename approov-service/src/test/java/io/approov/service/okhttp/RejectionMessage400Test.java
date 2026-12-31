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

import io.approov.mocksdk.testing.AttesterProxyController;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * The message of a REJECTED failure adds the ARC and the rejection reasons only when the SDK gives them, so it
 * never says "null". A token fetch never returns REJECTED, so a secure string fetch gives the rejection here.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class RejectionMessage400Test {
    private LocalHttpsFixture fixture;

    @Before
    public void setUp() throws Exception {
        fixture = new LocalHttpsFixture(true);
        ApproovService.reset();
        TestClient.reset();
        ApproovService.initialize(fixture.context, LocalHttpsFixture.CONFIG);
    }

    @After
    public void tearDown() throws Exception {
        fixture.shutdown();
        ApproovService.reset();
        TestClient.reset();
    }

    // a direct secure string fetch that the SDK rejects with the given response fields
    private ApproovRejectionException rejection(String fields) throws Exception {
        AttesterProxyController.setNextAttestationDirectiveJson("{\"operation\": \"fetchSecureString\","
                + " \"response\": {\"status\": \"REJECTED\"" + fields + "}}");
        try {
            ApproovService.fetchSecureString("some-key", null);
            throw new AssertionError("the fetch must be rejected");
        } catch (ApproovRejectionException e) {
            return e;
        }
    }

    // the message adds the ARC and the reasons that the exception carries, leaving out an absent one
    private static void assertMessage(ApproovRejectionException e) {
        String expected = "fetchSecureString lookup for some-key: REJECTED";
        String separator = ": ";
        for (String part : new String[] {e.getARC(), e.getRejectionReasons()}) {
            if ((part != null) && !part.isEmpty()) {
                expected = expected + separator + part;
                separator = " ";
            }
        }
        assertEquals(expected, e.getMessage());
        assertFalse(e.getMessage(), e.getMessage().contains("null"));
    }

    @Test
    public void theArcAndTheReasonsAreAddedOnlyWhenGiven() throws Exception {
        assertEquals("fetchSecureString lookup for some-key: REJECTED: ARC5 root",
                rejection(", \"arc\": \"ARC5\", \"rejectionReasons\": \"root\"").getMessage());
        assertMessage(rejection(", \"arc\": \"ARC6\""));
        assertMessage(rejection(", \"rejectionReasons\": \"root\""));
        assertMessage(rejection(""));
    }
}

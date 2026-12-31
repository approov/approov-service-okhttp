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
import static org.junit.Assert.assertNull;

import android.util.Log;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * An SDK signature call that throws does not log an error on every request. The request goes ahead unsigned, and
 * the once-per-process line of message signing reports it at error level the first time, with the cause, and at
 * debug level after that.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class SigningSdkFailureLog400Test {
    private static final String CAUSE = "signature call failed in test";

    private TwoOriginFixture fixture;

    @Before
    public void setUp() throws Exception {
        fixture = new TwoOriginFixture(true);
        ApproovService.reset();
        TestClient.reset();
        ApproovMessageSigning.resetMissingSignatureLogsForTesting();
        RecordingSdk.install(new RecordingSdk() {
            @Override
            public String getInstallMessageSignature(String message) {
                throw new IllegalStateException(CAUSE);
            }

            @Override
            public String getAccountMessageSignature(String message) {
                throw new IllegalStateException(CAUSE);
            }
        });
        fixture.initialize();
        TestClient.setBuilder(fixture.trustingBuilder());
    }

    @After
    public void tearDown() throws Exception {
        fixture.shutdown();
        ApproovService.reset();
        TestClient.reset();
        RecordingSdk.uninstall();
        ApproovMessageSigning.resetMissingSignatureLogsForTesting();
    }

    @Test
    public void aThrowingSignatureCallLogsOneErrorForTwoRequests() throws Exception {
        ShadowLog.reset();
        for (int i = 0; i < 2; i++) {
            fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
            try (Response response = TestClient.get().newCall(
                    new Request.Builder().url(fixture.protectedServer.url("/p")).build()).execute()) {
                assertEquals(200, response.code());
            }
            RecordedRequest recorded = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull("delivered " + i, recorded);
            assertNotNull("the token is sent " + i, recorded.getHeader("Approov-Token"));
            assertNull("unsigned " + i, recorded.getHeader("Signature"));
        }
        List<String> errors = new ArrayList<>();
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            if ((item.type == Log.ERROR) && item.msg.contains(CAUSE))
                errors.add(item.msg);
        }
        assertEquals("one error line with the cause: " + errors, 1, errors.size());
    }
}

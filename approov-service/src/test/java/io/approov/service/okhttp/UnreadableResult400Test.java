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

import io.approov.sdk.Approov;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import okhttp3.Request;
import okhttp3.Response;

/**
 * A token fetch result that the package cannot read, here one with no status, fails the request with
 * ApproovException, an IOException, with the runtime exception as its cause. No runtime exception leaves the
 * interceptor, and nothing is sent.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class UnreadableResult400Test {
    private LocalHttpsFixture fixture;

    @Before
    public void setUp() throws Exception {
        fixture = new LocalHttpsFixture(true);
        ApproovService.reset();
        TestClient.reset();
        RecordingSdk.install(new RecordingSdk() {
            @Override
            public Approov.TokenFetchResult fetchApproovTokenAndWait(String url) {
                super.fetchApproovTokenAndWait(url);
                return resultWithNoStatus();
            }
        });
        ApproovService.initialize(fixture.context, LocalHttpsFixture.CONFIG);
        TestClient.setBuilder(fixture.trustingBuilder());
    }

    @After
    public void tearDown() throws Exception {
        fixture.shutdown();
        ApproovService.reset();
        TestClient.reset();
        RecordingSdk.uninstall();
    }

    // a token fetch result with no status, built as the SDK builds it (its constructor is package private)
    private static Approov.TokenFetchResult resultWithNoStatus() {
        try {
            java.lang.reflect.Constructor<Approov.TokenFetchResult> constructor =
                    Approov.TokenFetchResult.class.getDeclaredConstructor(Approov.TokenFetchStatus.class,
                            String.class, String.class, String.class, String.class, String.class,
                            boolean.class, boolean.class, byte[].class);
            constructor.setAccessible(true);
            return constructor.newInstance(null, "", null, null, "", "", false, false, null);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("the mini-SDK TokenFetchResult constructor changed", e);
        }
    }

    @Test
    public void aResultWithNoStatusFailsTheRequestWithAnApproovException() throws Exception {
        try (Response response = TestClient.get().newCall(
                new Request.Builder().url(fixture.server.url("/p")).build()).execute()) {
            fail("the request must fail, got " + response.code());
        } catch (ApproovException e) {
            assertNotNull("the runtime exception is the cause", e.getCause());
        }
        assertEquals("nothing is sent", 0, fixture.server.getRequestCount());
    }
}

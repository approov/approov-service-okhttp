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
import static org.junit.Assert.assertTrue;

import io.approov.sdk.Approov;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.concurrent.TimeUnit;

import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;

/**
 * A configuration change that the SDK reports on any fetch makes the package fetch the new configuration and read
 * the pins again: a direct token, secure string or custom JWT fetch, and a secure string fetch on the request
 * path, as well as the token fetch of the request. The pins are read after every token fetch, also without a
 * change, while a secure string or custom JWT fetch without a change reads them not.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class ConfigChangeAnyFetch400Test {
    private LocalHttpsFixture fixture;
    private RecordingSdk sdk;

    // the SDK call whose result reports a configuration change
    private volatile String changeOn = "";

    @Before
    public void setUp() throws Exception {
        fixture = new LocalHttpsFixture(false);
        ApproovService.reset();
        TestClient.reset();
        sdk = RecordingSdk.install(new RecordingSdk() {
            @Override
            public Approov.TokenFetchResult fetchApproovTokenAndWait(String url) {
                Approov.TokenFetchResult result = super.fetchApproovTokenAndWait(url);
                return "token".equals(changeOn) ? changed(Approov.TokenFetchStatus.SUCCESS, "tok") : result;
            }

            @Override
            public Approov.TokenFetchResult fetchSecureStringAndWait(String key, String newDefinition) {
                Approov.TokenFetchResult result = super.fetchSecureStringAndWait(key, newDefinition);
                return "secure string".equals(changeOn) ? changed(Approov.TokenFetchStatus.UNKNOWN_KEY, "") : result;
            }

            @Override
            public Approov.TokenFetchResult fetchCustomJWTAndWait(String payload) {
                Approov.TokenFetchResult result = super.fetchCustomJWTAndWait(payload);
                return "custom JWT".equals(changeOn) ? changed(Approov.TokenFetchStatus.SUCCESS, "jwt") : result;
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

    // a fetch result with the given status and token that reports a configuration change, built as the SDK builds
    // it (its constructor is package private)
    private static Approov.TokenFetchResult changed(Approov.TokenFetchStatus status, String token) {
        try {
            java.lang.reflect.Constructor<Approov.TokenFetchResult> constructor =
                    Approov.TokenFetchResult.class.getDeclaredConstructor(Approov.TokenFetchStatus.class,
                            String.class, String.class, String.class, String.class, String.class,
                            boolean.class, boolean.class, byte[].class);
            constructor.setAccessible(true);
            return constructor.newInstance(status, token, null, null, "", "", true, false, null);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("the mini-SDK TokenFetchResult constructor changed", e);
        }
    }

    // asserts that the action made one configuration fetch and a read of the pins after it
    private void assertConfigFetchedAndPinsRead(String what, ThrowingRunnable action) throws Exception {
        changeOn = what;
        int configFetches = sdk.count("fetchConfig");
        int pinReads = sdk.count("getPins");
        action.run();
        assertEquals(what + ": one configuration fetch: " + sdk.snapshot(), configFetches + 1,
                sdk.count("fetchConfig"));
        assertTrue(what + ": the pins are read again: " + sdk.snapshot(), sdk.count("getPins") > pinReads);
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    @Test
    public void aDirectTokenFetchReadsTheNewPins() throws Exception {
        assertConfigFetchedAndPinsRead("token", () ->
                assertEquals("tok", ApproovService.fetchToken(fixture.server.url("/p").toString())));
    }

    @Test
    public void aDirectSecureStringFetchReadsTheNewPins() throws Exception {
        assertConfigFetchedAndPinsRead("secure string", () ->
                assertNull(ApproovService.fetchSecureString("some-key", null)));
    }

    @Test
    public void aDirectCustomJWTFetchReadsTheNewPins() throws Exception {
        assertConfigFetchedAndPinsRead("custom JWT", () ->
                assertEquals("jwt", ApproovService.fetchCustomJWT("{}")));
    }

    @Test
    public void aTokenFetchWithoutAChangeReadsThePinsAndFetchesNoConfiguration() throws Exception {
        changeOn = "";
        int configFetches = sdk.count("fetchConfig");
        int pinReads = sdk.count("getPins");
        ApproovService.fetchToken(fixture.server.url("/p").toString());
        assertEquals("no configuration fetch: " + sdk.snapshot(), configFetches, sdk.count("fetchConfig"));
        assertEquals("one read of the pins: " + sdk.snapshot(), pinReads + 1, sdk.count("getPins"));
    }

    @Test
    public void aSecureStringOrCustomJWTFetchWithoutAChangeReadsNoPins() throws Exception {
        changeOn = "";
        int configFetches = sdk.count("fetchConfig");
        int pinReads = sdk.count("getPins");
        ApproovService.fetchSecureString("some-key", null);
        try {
            ApproovService.fetchCustomJWT("{}");
        } catch (ApproovException e) {
            // only the reads of the pins matter here, not the status of the fetch
        }
        assertEquals("no read of the pins: " + sdk.snapshot(), pinReads, sdk.count("getPins"));
        assertEquals("no configuration fetch: " + sdk.snapshot(), configFetches, sdk.count("fetchConfig"));
    }

    @Test
    public void aSecureStringFetchOnTheRequestPathReadsTheNewPins() throws Exception {
        ApproovService.addSubstitutionHeader("Api-Key", null);
        assertConfigFetchedAndPinsRead("secure string", () -> {
            fixture.server.enqueue(new MockResponse().setBody("ok"));
            try (Response response = TestClient.get().newCall(new Request.Builder()
                    .url(fixture.server.url("/p")).header("Api-Key", "some-key").build()).execute()) {
                assertEquals(200, response.code());
            }
            fixture.server.takeRequest(5, TimeUnit.SECONDS);
        });
    }
}

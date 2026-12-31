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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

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

import okhttp3.HttpUrl;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * A secure string key has 1 to 64 characters, all from A-Z, a-z, 0-9, '.', '_', '~' and '-'. A substitution value
 * that cannot be a key, such as an app token in Authorization, is never looked up: the request goes ahead with the
 * value as the app wrote it, and one debug line names the header or the query parameter, never the value. The test
 * does not rely on the SDK to refuse such a key: it asserts that the SDK is not asked.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class SecureStringKey400Test {
    private static final String KEY_64 = repeat('k', 64);
    private static final String[] NOT_KEYS = {"", repeat('k', 65), "tok+en/value=", "a%20b"};

    private TwoOriginFixture fixture;
    private RecordingSdk sdk;

    private static String repeat(char c, int n) {
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++)
            sb.append(c);
        return sb.toString();
    }

    @Before
    public void setUp() throws Exception {
        fixture = new TwoOriginFixture(true);
        ApproovService.reset();
        TestClient.reset();
        sdk = RecordingSdk.install();
        fixture.initialize();
        TestClient.setBuilder(fixture.trustingBuilder());
        ApproovService.addSubstitutionHeader("Authorization", "Bearer ");
        ApproovService.addSubstitutionHeader("Api-Key", null);
        ApproovService.addSubstitutionQueryParam("key");
        ApproovService.setLoggingLevel(ApproovLogLevel.DEBUG);
    }

    @After
    public void tearDown() throws Exception {
        fixture.shutdown();
        ApproovService.reset();
        TestClient.reset();
        RecordingSdk.uninstall();
    }

    private RecordedRequest send(Request request) throws Exception {
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = TestClient.get().newCall(request).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest recorded = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(recorded);
        return recorded;
    }

    // the debug lines that report a value that cannot be a key, for the named header or query parameter
    private static List<String> notKeyLines(String name) {
        List<String> lines = new ArrayList<>();
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            if (item.msg.contains("cannot be a secure string key") && item.msg.contains(" " + name + ":")) {
                assertEquals("logged at debug level: " + item.msg, Log.DEBUG, item.type);
                lines.add(item.msg);
            }
        }
        return lines;
    }

    private void assertNotLookedUp(String where, String value, String name, String sent, String received) {
        String what = where + " [" + value + "]";
        assertEquals(what + ": delivered unchanged", sent, received);
        assertEquals(what + ": no lookup: " + sdk.snapshot(), 0, sdk.count("fetchSecureStringAndWait"));
        List<String> lines = notKeyLines(name);
        assertEquals(what + ": one debug line: " + lines, 1, lines.size());
        if (!value.isEmpty())
            assertFalse(what + ": the value is logged: " + lines.get(0), lines.get(0).contains(value));
    }

    @Test
    public void aHeaderValueAfterItsPrefixThatCannotBeAKeyIsNotLookedUp() throws Exception {
        for (String value : NOT_KEYS) {
            sdk.calls.clear();
            ShadowLog.reset();
            Request request = new Request.Builder().url(fixture.protectedServer.url("/p"))
                    .header("Authorization", "Bearer " + value).build();
            RecordedRequest recorded = send(request);
            assertNotLookedUp("Authorization", value, "Authorization", request.header("Authorization"),
                    recorded.getHeader("Authorization"));
        }
    }

    @Test
    public void aHeaderValueWithoutAPrefixThatCannotBeAKeyIsNotLookedUp() throws Exception {
        for (String value : NOT_KEYS) {
            sdk.calls.clear();
            ShadowLog.reset();
            Request request = new Request.Builder().url(fixture.protectedServer.url("/p"))
                    .header("Api-Key", value).build();
            RecordedRequest recorded = send(request);
            assertNotLookedUp("Api-Key", value, "Api-Key", request.header("Api-Key"), recorded.getHeader("Api-Key"));
        }
    }

    @Test
    public void aQueryValueThatCannotBeAKeyIsNotLookedUp() throws Exception {
        for (String value : NOT_KEYS) {
            sdk.calls.clear();
            ShadowLog.reset();
            HttpUrl url = fixture.protectedServer.url("/p").newBuilder().addEncodedQueryParameter("key", value)
                    .build();
            RecordedRequest recorded = send(new Request.Builder().url(url).build());
            assertNotLookedUp("query", value, "key", url.encodedQuery(), recorded.getRequestUrl().encodedQuery());
        }
    }

    @Test
    public void aKeyOf64CharactersIsLookedUp() throws Exception {
        send(new Request.Builder().url(fixture.protectedServer.url("/p").newBuilder()
                .addQueryParameter("key", KEY_64).build()).header("Api-Key", KEY_64)
                .header("Authorization", "Bearer " + KEY_64).build());
        assertEquals("a lookup for each value: " + sdk.snapshot(), 3, sdk.count("fetchSecureStringAndWait:" + KEY_64));
        assertTrue(ApproovInterceptor.isSecureStringKey(KEY_64));
        assertFalse(ApproovInterceptor.isSecureStringKey(KEY_64 + "k"));
    }
}

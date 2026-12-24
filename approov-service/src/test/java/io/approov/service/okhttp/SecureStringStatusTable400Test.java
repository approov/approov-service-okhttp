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

import io.approov.mocksdk.testing.AttesterProxyController;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.concurrent.TimeUnit;

import okhttp3.HttpUrl;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * One table for each secure string status, in a plain header, a header with a prefix and a query parameter, under
 * each request policy. SUCCESS substitutes the secret, UNKNOWN_KEY leaves the placeholder as the app wrote it, and
 * every other status replaces the placeholder with the status name. A secure string outcome never fails a request,
 * and the token fetch, which succeeds here, still gives the token and the status header.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class SecureStringStatusTable400Test {
    private static final String PLACEHOLDER = "api-key-placeholder";
    private static final String SECRET = "real-api-key-value";

    // each status with the value expected in place of the placeholder; null means the placeholder is left
    private static final String[][] TABLE = {
            {"SUCCESS", SECRET},
            {"UNKNOWN_KEY", null},
            {"REJECTED", "REJECTED"},
            {"NO_APPROOV_SERVICE", "NO_APPROOV_SERVICE"},
            {"NO_NETWORK", "NO_NETWORK"},
            {"POOR_NETWORK", "POOR_NETWORK"},
            {"UNTRUSTED_NETWORK", "UNTRUSTED_NETWORK"},
            {"CAPTIVE_PORTAL", "CAPTIVE_PORTAL"},
            {"INTERNAL_ERROR", "INTERNAL_ERROR"},
            {"DISABLED", "DISABLED"},
            {"BAD_URL", "BAD_URL"},
            {"NO_NETWORK_PERMISSION", "NO_NETWORK_PERMISSION"},
            {"MISSING_LIB_DEPENDENCY", "MISSING_LIB_DEPENDENCY"},
    };

    private TwoOriginFixture fixture;

    @Before
    public void setUp() throws Exception {
        fixture = new TwoOriginFixture(true, PLACEHOLDER, SECRET);
        ApproovService.reset();
        fixture.initialize();
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder());
        ApproovService.addSubstitutionHeader("Api-Key", null);
        ApproovService.addSubstitutionHeader("Authorization", "Bearer ");
        ApproovService.addSubstitutionQueryParam("key");
    }

    @After
    public void tearDown() throws Exception {
        fixture.shutdown();
        ApproovService.reset();
    }

    private RecordedRequest send(Request request, String status) throws Exception {
        AttesterProxyController.setNextAttestationDirectiveJson(
                "{\"operation\": \"fetchSecureString\", \"response\": {\"status\": \"" + status + "\"}}");
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            assertEquals(status, 200, response.code());
        }
        RecordedRequest recorded = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(status, recorded);
        assertNotNull(status + ": the token", recorded.getHeader("Approov-Token"));
        assertEquals(status + ": the status of the token fetch", "SUCCESS", recorded.getHeader("Approov-Status"));
        return recorded;
    }

    @Test
    public void aPlainHeaderTable() throws Exception {
        for (ApproovRequestPolicy policy : ApproovRequestPolicy.values()) {
            ApproovService.setRequestPolicy(policy);
            for (String[] row : TABLE) {
                RecordedRequest recorded = send(new Request.Builder().url(fixture.protectedServer.url("/p"))
                        .header("Api-Key", PLACEHOLDER).build(), row[0]);
                String expected = (row[1] == null) ? PLACEHOLDER : row[1];
                assertEquals(policy + " " + row[0], expected, recorded.getHeader("Api-Key"));
            }
        }
    }

    @Test
    public void aHeaderWithAPrefixTable() throws Exception {
        for (ApproovRequestPolicy policy : ApproovRequestPolicy.values()) {
            ApproovService.setRequestPolicy(policy);
            for (String[] row : TABLE) {
                RecordedRequest recorded = send(new Request.Builder().url(fixture.protectedServer.url("/p"))
                        .header("Authorization", "Bearer " + PLACEHOLDER).build(), row[0]);
                String expected = "Bearer " + ((row[1] == null) ? PLACEHOLDER : row[1]);
                assertEquals(policy + " " + row[0], expected, recorded.getHeader("Authorization"));
            }
        }
    }

    @Test
    public void aQueryParameterTable() throws Exception {
        for (ApproovRequestPolicy policy : ApproovRequestPolicy.values()) {
            ApproovService.setRequestPolicy(policy);
            for (String[] row : TABLE) {
                HttpUrl url = fixture.protectedServer.url("/p").newBuilder().addQueryParameter("key", PLACEHOLDER)
                        .build();
                RecordedRequest recorded = send(new Request.Builder().url(url).build(), row[0]);
                String expected = (row[1] == null) ? PLACEHOLDER : row[1];
                assertEquals(policy + " " + row[0], expected, recorded.getRequestUrl().queryParameter("key"));
            }
        }
    }
}

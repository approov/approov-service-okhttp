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

import io.approov.mocksdk.testing.AttesterProxyController;

import org.junit.After;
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
 * One table for each secure string status, in a plain header, a header with a prefix and a query parameter, under
 * each request policy, on a token-protected and on a secrets-only domain. Only SUCCESS changes a placeholder: every
 * other status leaves it as the app wrote it. A secure string outcome never fails a request. One debug line names
 * the header or the query parameter and the status, with any ARC and rejection reasons, and never the value.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class SecureStringStatusTable400Test {
    private static final String PLACEHOLDER = "api-key-placeholder";
    private static final String SECRET = "real-api-key-value";
    private static final String ARC = "ARCSTRING1";
    private static final String REASONS = "rooted-device";

    // every secure string status; only SUCCESS substitutes the secret
    private static final String[] STATUSES = {
            "SUCCESS", "UNKNOWN_KEY", "REJECTED", "NO_APPROOV_SERVICE", "NO_NETWORK", "POOR_NETWORK",
            "UNTRUSTED_NETWORK", "CAPTIVE_PORTAL", "INTERNAL_ERROR", "DISABLED", "BAD_URL", "NO_NETWORK_PERMISSION",
            "MISSING_LIB_DEPENDENCY",
    };

    // the token fetch of a secrets-only domain
    private static final String SECRETS_ONLY =
            "\"fetchApproovToken\": [{\"urlRegex\": \"https://localhost:.*\", \"status\": \"UNPROTECTED_URL\"}]";

    private TwoOriginFixture fixture;
    private boolean secretsOnly;

    private void start(boolean secretsOnly) throws Exception {
        this.secretsOnly = secretsOnly;
        fixture = new TwoOriginFixture(secretsOnly ? SECRETS_ONLY : null, true, PLACEHOLDER, SECRET);
        ApproovService.reset();
        fixture.initialize();
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder());
        ApproovService.addSubstitutionHeader("Api-Key", null);
        ApproovService.addSubstitutionHeader("Authorization", "Bearer ");
        ApproovService.addSubstitutionQueryParam("key");
    }

    @After
    public void tearDown() throws Exception {
        if (fixture != null)
            fixture.shutdown();
        ApproovService.reset();
    }

    private RecordedRequest send(Request request, String status) throws Exception {
        AttesterProxyController.setNextAttestationDirectiveJson("{\"operation\": \"fetchSecureString\", \"response\": "
                + "{\"status\": \"" + status + "\", \"arc\": \"" + ARC + "\", \"rejectionReasons\": \"" + REASONS
                + "\"}}");
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            assertEquals(status, 200, response.code());
        }
        RecordedRequest recorded = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(status, recorded);
        if (secretsOnly) {
            LocalHttpsFixture.assertNoApproovHeaders(recorded);
        } else {
            assertNotNull(status + ": the token", recorded.getHeader("Approov-Token"));
            assertEquals(status + ": the status of the token fetch", "SUCCESS", recorded.getHeader("Approov-Status"));
        }
        return recorded;
    }

    private void headerTable(boolean secretsOnly) throws Exception {
        start(secretsOnly);
        for (ApproovRequestPolicy policy : ApproovRequestPolicy.values()) {
            ApproovService.setRequestPolicy(policy);
            for (String status : STATUSES) {
                RecordedRequest recorded = send(new Request.Builder().url(fixture.protectedServer.url("/p"))
                        .header("Api-Key", PLACEHOLDER).build(), status);
                String expected = status.equals("SUCCESS") ? SECRET : PLACEHOLDER;
                assertEquals(policy + " " + status, expected, recorded.getHeader("Api-Key"));
            }
        }
    }

    private void prefixTable(boolean secretsOnly) throws Exception {
        start(secretsOnly);
        for (ApproovRequestPolicy policy : ApproovRequestPolicy.values()) {
            ApproovService.setRequestPolicy(policy);
            for (String status : STATUSES) {
                RecordedRequest recorded = send(new Request.Builder().url(fixture.protectedServer.url("/p"))
                        .header("Authorization", "Bearer " + PLACEHOLDER).build(), status);
                String expected = "Bearer " + (status.equals("SUCCESS") ? SECRET : PLACEHOLDER);
                assertEquals(policy + " " + status, expected, recorded.getHeader("Authorization"));
            }
        }
    }

    private void queryTable(boolean secretsOnly) throws Exception {
        start(secretsOnly);
        for (ApproovRequestPolicy policy : ApproovRequestPolicy.values()) {
            ApproovService.setRequestPolicy(policy);
            for (String status : STATUSES) {
                HttpUrl url = fixture.protectedServer.url("/p").newBuilder().addQueryParameter("key", PLACEHOLDER)
                        .build();
                RecordedRequest recorded = send(new Request.Builder().url(url).build(), status);
                String expected = status.equals("SUCCESS") ? SECRET : PLACEHOLDER;
                assertEquals(policy + " " + status, expected, recorded.getRequestUrl().queryParameter("key"));
            }
        }
    }

    @Test
    public void aPlainHeaderTable() throws Exception {
        headerTable(false);
    }

    @Test
    public void aHeaderWithAPrefixTable() throws Exception {
        prefixTable(false);
    }

    @Test
    public void aQueryParameterTable() throws Exception {
        queryTable(false);
    }

    @Test
    public void aPlainHeaderTableOnASecretsOnlyDomain() throws Exception {
        headerTable(true);
    }

    @Test
    public void aHeaderWithAPrefixTableOnASecretsOnlyDomain() throws Exception {
        prefixTable(true);
    }

    @Test
    public void aQueryParameterTableOnASecretsOnlyDomain() throws Exception {
        queryTable(true);
    }

    // the debug lines of the interceptor that mention a placeholder left in place
    private static List<ShadowLog.LogItem> placeholderLines() {
        List<ShadowLog.LogItem> lines = new ArrayList<>();
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            if ("ApproovInterceptor".equals(item.tag) && item.msg.contains("placeholder left"))
                lines.add(item);
        }
        return lines;
    }

    @Test
    public void oneDebugLineHasTheStatusAndNotTheValue() throws Exception {
        start(false);
        ApproovService.setLoggingLevel(ApproovLogLevel.DEBUG);
        for (String status : STATUSES) {
            if (status.equals("SUCCESS"))
                continue;
            ShadowLog.reset();
            HttpUrl url = fixture.protectedServer.url("/p").newBuilder().addQueryParameter("key", PLACEHOLDER).build();
            send(new Request.Builder().url(url).header("Api-Key", PLACEHOLDER).build(), status);
            send(new Request.Builder().url(url).build(), status);
            List<ShadowLog.LogItem> lines = placeholderLines();
            assertEquals(status + ": one line for the header and one for the query: " + lines, 2, lines.size());
            String header = null;
            String query = null;
            for (ShadowLog.LogItem item : lines) {
                assertEquals(item.msg, android.util.Log.DEBUG, item.type);
                assertTrue(item.msg, item.msg.contains(status));
                assertTrue(item.msg, item.msg.contains(ARC));
                assertTrue(item.msg, item.msg.contains(REASONS));
                if (item.msg.contains("header Api-Key"))
                    header = item.msg;
                if (item.msg.contains("query parameter key"))
                    query = item.msg;
            }
            assertNotNull(status + ": the header line", header);
            assertNotNull(status + ": the query line", query);
            for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
                assertFalse(item.msg, item.msg.contains(PLACEHOLDER));
                assertFalse(item.msg, item.msg.contains(SECRET));
            }
        }
    }
}

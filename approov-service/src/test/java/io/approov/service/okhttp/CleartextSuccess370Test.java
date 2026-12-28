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
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import io.approov.mocksdk.testing.AttesterProxyController;
import io.approov.sdk.Approov;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.net.InetAddress;
import java.util.concurrent.TimeUnit;

import okhttp3.HttpUrl;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * A request sent over plain http goes out as the app wrote it, with its
 * placeholders and no Approov header, even when its token fetch returns SUCCESS,
 * with message signing on or off. No secure string is fetched. CLOSE_FAILURE
 * fails such a request to a listed host with BAD_URL, whatever status other than
 * NO_APPROOV_SERVICE the SDK returns, and nothing is sent. The mini SDK answers BAD_URL for every http URL, so the SDK hook
 * fetches the token for the https form of the URL, standing in for an SDK that
 * answers SUCCESS for a cleartext URL.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class CleartextSuccess370Test {
    private static final String PLACEHOLDER = "api-key-placeholder";
    private static final String SECRET = "real-api-key-value";

    private TwoOriginFixture fixture;
    private MockWebServer cleartext;
    private RecordingSdk sdk;

    @Before
    public void setUp() throws Exception {
        // localhost is an Approov API domain; the pinning interceptor never blocks a cleartext connection
        fixture = new TwoOriginFixture(true, PLACEHOLDER, SECRET);
        cleartext = new MockWebServer();
        cleartext.start(InetAddress.getByName("localhost"), 0);
        ApproovService.reset();
        fixture.initialize();
        sdk = new RecordingSdk() {
            @Override
            public Approov.TokenFetchResult fetchApproovTokenAndWait(String url) {
                return super.fetchApproovTokenAndWait(url.replaceFirst("^http:", "https:"));
            }
        };
        RecordingSdk.install(sdk);
        ApproovService.addSubstitutionHeader("Api-Key", null);
        ApproovService.addSubstitutionQueryParam("key");
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder());
    }

    @After
    public void tearDown() throws Exception {
        cleartext.shutdown();
        fixture.shutdown();
        ApproovService.reset();
        RecordingSdk.uninstall();
    }

    @Test
    public void aCleartextSuccessKeepsItsPlaceholdersUnlessCloseFailure() throws Exception {
        // null sets the default policy
        ApproovRequestPolicy[] policies = {ApproovRequestPolicy.ALWAYS_PROCEED, null};
        for (ApproovRequestPolicy policy : policies) {
            for (boolean signing : new boolean[] {true, false}) {
                ApproovService.setRequestPolicy(policy);
                ApproovService.setMessageSigningEnabled(signing);
                String what = ((policy != null) ? policy.toString() : "default policy") + ", signing " + signing;
                cleartext.enqueue(new MockResponse().setBody("ok"));
                HttpUrl url = cleartext.url("/data").newBuilder().addQueryParameter("key", PLACEHOLDER).build();
                int secureStringFetches = sdk.count("fetchSecureStringAndWait");
                int tokenFetches = sdk.count("fetchApproovTokenAndWait");
                try (Response response = ApproovService.getOkHttpClient().newCall(
                        new Request.Builder().url(url).header("Api-Key", PLACEHOLDER).build()).execute()) {
                    assertEquals(what, 200, response.code());
                }
                RecordedRequest recorded = cleartext.takeRequest(5, TimeUnit.SECONDS);
                LocalHttpsFixture.assertNoApproovHeaders(recorded);
                assertEquals(what + ": secret sent in cleartext", PLACEHOLDER, recorded.getHeader("Api-Key"));
                assertEquals(what + ": secret sent in cleartext", PLACEHOLDER,
                        recorded.getRequestUrl().queryParameter("key"));
                assertFalse(what + ": secret on the wire", recorded.getRequestLine().contains(SECRET));
                assertEquals(what + ": secure string fetched", secureStringFetches,
                        sdk.count("fetchSecureStringAndWait"));
                assertTrue(what + ": the token was not fetched",
                        sdk.count("fetchApproovTokenAndWait") > tokenFetches);
            }
        }
    }

    @Test
    public void closeFailureFailsACleartextRequestToAListedHostWithBadUrlWhateverTheStatus() throws Exception {
        ApproovService.setRequestPolicy(ApproovRequestPolicy.CLOSE_FAILURE);
        for (String status : new String[] {"SUCCESS", "NO_NETWORK", "REJECTED"}) {
            if (!"SUCCESS".equals(status))
                AttesterProxyController.setNextAttestationDirectiveJson("{\"operation\": \"fetchApproovToken\","
                        + " \"response\": {\"status\": \"" + status + "\"}}");
            int before = cleartext.getRequestCount();
            HttpUrl url = cleartext.url("/data").newBuilder().addQueryParameter("key", PLACEHOLDER).build();
            try (Response response = ApproovService.getOkHttpClient().newCall(
                    new Request.Builder().url(url).header("Api-Key", PLACEHOLDER).build()).execute()) {
                fail(status + ": the request must fail, got " + response.code());
            } catch (ApproovFetchStatusException e) {
                assertSame(status + ": " + e.getClass().getSimpleName(), ApproovFetchStatusException.class,
                        e.getClass());
                assertSame(status, Approov.TokenFetchStatus.BAD_URL, e.getTokenFetchStatus());
                assertFalse(status + ": the message names the host only: " + e.getMessage(),
                        e.getMessage().contains("/data") || e.getMessage().contains(PLACEHOLDER));
            }
            assertEquals(status + ": nothing is sent", before, cleartext.getRequestCount());
            assertEquals(status + ": no secure string is fetched", 0, sdk.count("fetchSecureStringAndWait"));
        }
    }
}

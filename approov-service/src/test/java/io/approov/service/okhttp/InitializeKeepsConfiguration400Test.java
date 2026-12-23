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
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * initialize never resets configuration. Configuration set before the first initialize, or after it, survives a
 * second initialize, an initialize that upgrades from bypass mode to protection, an initialize that the layer ignores
 * and an initialize that the SDK rejects. The getters return the current values before initialize. An upgrade from
 * bypass mode to protection rebuilds the cached clients.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class InitializeKeepsConfiguration400Test {
    private static final String OTHER_CONFIG = "#other-account#mAxOF0ekJUOC36J5XWmVmVipOcUoEdMjhPSp2FVtyTo=";
    private static final String PLACEHOLDER = "api-key-placeholder";
    private static final String SECRET = "real-api-key-value";

    private TwoOriginFixture fixture;

    @Before
    public void setUp() throws Exception {
        fixture = new TwoOriginFixture(true, PLACEHOLDER, SECRET);
        ApproovService.reset();
    }

    @After
    public void tearDown() throws Exception {
        fixture.shutdown();
        ApproovService.reset();
    }

    // sets a value other than the default for every setting
    private void configure() {
        ApproovService.setTokenHeader("Authorization", "Bearer ");
        ApproovService.setTraceIDHeader("X-Trace");
        ApproovService.setStatusHeader("X-Status");
        ApproovService.setBindingHeader("X-Bind");
        ApproovService.addSubstitutionHeader("Api-Key", null);
        ApproovService.addSubstitutionQueryParam("key");
        ApproovService.addExclusionURLRegex("/excluded$");
        ApproovService.setRequestPolicy(ApproovRequestPolicy.CLOSE_FAILURE);
        ApproovService.setRequestPolicy("example.com", ApproovRequestPolicy.ALWAYS_PROCEED);
        ApproovService.setMessageSigningEnabled(false);
        ApproovService.setLoggingLevel(ApproovLogLevel.DEBUG);
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder().connectTimeout(7, TimeUnit.SECONDS));
    }

    // asserts that every setting of configure() is in force
    private void assertConfigured(String when) {
        assertEquals(when, "Authorization", ApproovService.getTokenHeader());
        assertEquals(when, "Bearer ", ApproovService.getTokenPrefix());
        assertEquals(when, "X-Trace", ApproovService.getTraceIDHeader());
        assertEquals(when, "X-Status", ApproovService.getStatusHeader());
        assertEquals(when, "X-Bind", ApproovService.getBindingHeader());
        assertTrue(when, ApproovService.getSubstitutionHeaders().containsKey("Api-Key"));
        assertTrue(when, ApproovService.getSubstitutionQueryParams().containsKey("key"));
        assertTrue(when, ApproovService.getExclusionURLRegexs().containsKey("/excluded$"));
        assertSame(when, ApproovRequestPolicy.CLOSE_FAILURE, ApproovService.getRequestPolicy());
        assertSame(when, ApproovRequestPolicy.ALWAYS_PROCEED, ApproovService.getRequestPolicy("example.com"));
        assertFalse(when, ApproovService.isMessageSigningEnabled());
        assertSame(when, ApproovLogLevel.DEBUG, ApproovLog.getLevel());
        assertEquals(when, 7000, ApproovService.getOkHttpClient().connectTimeoutMillis());
    }

    // sends a protected request and asserts that the configuration shapes it
    private void assertRequestConfigured() throws Exception {
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        Request request = new Request.Builder().url(fixture.protectedServer.url("/p"))
                .header("Api-Key", PLACEHOLDER).build();
        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest recorded = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(recorded);
        assertTrue(recorded.getHeader("Authorization"), recorded.getHeader("Authorization").startsWith("Bearer "));
        assertNull("the default token header is not used", recorded.getHeader("Approov-Token"));
        assertEquals("SUCCESS", recorded.getHeader("X-Status"));
        assertEquals(SECRET, recorded.getHeader("Api-Key"));
        assertNull("signing is off", recorded.getHeader("Signature"));
    }

    @Test
    public void theGettersReturnValuesBeforeInitialize() {
        assertEquals("Approov-Token", ApproovService.getTokenHeader());
        assertEquals("Approov-Status", ApproovService.getStatusHeader());
        assertTrue(ApproovService.getSubstitutionHeaders().isEmpty());
        assertTrue(ApproovService.getSubstitutionQueryParams().isEmpty());
        assertTrue(ApproovService.getExclusionURLRegexs().isEmpty());
        assertSame(ApproovRequestPolicy.ALWAYS_PROCEED, ApproovService.getRequestPolicy());
        assertTrue(ApproovService.isMessageSigningEnabled());
        configure();
        assertConfigured("before initialize");
    }

    @Test
    public void configurationSetBeforeTheFirstInitializeSurvivesIt() throws Exception {
        configure();
        fixture.initialize();
        assertConfigured("after the first initialize");
        assertRequestConfigured();
    }

    @Test
    public void configurationSurvivesASecondInitializeAndAnIgnoredOne() throws Exception {
        fixture.initialize();
        configure();
        fixture.initialize();
        assertConfigured("after a second initialize");
        ApproovService.initialize(fixture.context, "");
        assertConfigured("after an ignored initialize");
        assertRequestConfigured();
    }

    @Test
    public void configurationSurvivesAnInitializeTheSdkRejects() {
        fixture.initialize();
        configure();
        assertThrows(RuntimeException.class, () -> ApproovService.initialize(fixture.context, OTHER_CONFIG));
        assertConfigured("after a rejected initialize");
        assertTrue(ApproovService.isApproovProtectionEnabled());
    }

    @Test
    public void configurationSurvivesAnUpgradeFromBypassModeAndTheClientsAreRebuilt() throws Exception {
        ApproovService.initialize(fixture.context, "");
        configure();
        OkHttpClient bypassClient = ApproovService.getOkHttpClient();
        assertFalse(ApproovService.isApproovProtectionEnabled());
        fixture.initialize();
        assertTrue(ApproovService.isApproovProtectionEnabled());
        assertConfigured("after the upgrade");
        assertNotSame("the cached client is rebuilt", bypassClient, ApproovService.getOkHttpClient());
        assertRequestConfigured();
    }
}

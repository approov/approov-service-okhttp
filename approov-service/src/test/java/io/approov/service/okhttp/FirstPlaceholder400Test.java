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

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import okhttp3.HttpUrl;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * A placeholder stands for one API key, so each substitution header and each substitution query parameter has at
 * most one placeholder in a request: the first occurrence of its name, whatever its value. The package never looks up
 * or changes another occurrence, and keeps their order. If the first occurrence is not substituted, for any reason,
 * no other is tried. Different names each get their own lookup.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class FirstPlaceholder400Test {
    private static final String LOOKUP = "fetchSecureStringAndWait";

    private TwoOriginFixture fixture;
    private RecordingSdk sdk;

    @Before
    public void setUp() throws Exception {
        fixture = new TwoOriginFixture(true, "PH1", "v1", "PH2", "v2", "PH3", "v3", "PH4", "v4");
        ApproovService.reset();
        sdk = RecordingSdk.install();
        fixture.initialize();
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder());
        ApproovService.addSubstitutionHeader("Api-Key", null);
        ApproovService.addSubstitutionHeader("X-Other-Key", null);
        ApproovService.addSubstitutionHeader("Authorization", "Bearer ");
        ApproovService.addSubstitutionQueryParam("key");
        ApproovService.addSubstitutionQueryParam("other_key");
    }

    @After
    public void tearDown() throws Exception {
        fixture.shutdown();
        ApproovService.reset();
        RecordingSdk.uninstall();
    }

    private RecordedRequest send(Request request) throws Exception {
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest recorded = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull("the request reached the server", recorded);
        return recorded;
    }

    private HttpUrl url(String pathAndQuery) {
        return HttpUrl.get(fixture.protectedServer.url("/").toString().replaceFirst("/$", "") + pathAndQuery);
    }

    private static void nextSecureStringStatus(String status) {
        AttesterProxyController.setNextAttestationDirectiveJson(
                "{\"operation\": \"fetchSecureString\", \"response\": {\"status\": \"" + status + "\"}}");
    }

    @Test
    public void differentNamesEachGetTheirOwnValue() throws Exception {
        int lookups = sdk.count(LOOKUP);
        RecordedRequest recorded = send(new Request.Builder().url(url("/p?key=PH3&other_key=PH4"))
                .header("Api-Key", "PH1").header("X-Other-Key", "PH2").build());
        assertEquals("v1", recorded.getHeader("Api-Key"));
        assertEquals("v2", recorded.getHeader("X-Other-Key"));
        assertEquals("/p?key=v3&other_key=v4", recorded.getPath());
        assertEquals("four lookups: " + sdk.snapshot(), lookups + 4, sdk.count(LOOKUP));
    }

    @Test
    public void aRepeatedQueryParameterGetsOnlyTheFirstValue() throws Exception {
        int lookups = sdk.count(LOOKUP);
        RecordedRequest recorded = send(new Request.Builder().url(url("/p?key=PH1&x=1&key=PH2")).build());
        assertEquals("/p?key=v1&x=1&key=PH2", recorded.getPath());
        assertEquals("one lookup", lookups + 1, sdk.count(LOOKUP));
    }

    @Test
    public void aRepeatedHeaderGetsOnlyTheFirstValueAndKeepsTheOrder() throws Exception {
        int lookups = sdk.count(LOOKUP);
        RecordedRequest recorded = send(new Request.Builder().url(url("/p"))
                .addHeader("Api-Key", "PH1").addHeader("Api-Key", "PH2").build());
        assertEquals(Arrays.asList("v1", "PH2"), recorded.getHeaders().values("Api-Key"));
        assertEquals("one lookup", lookups + 1, sdk.count(LOOKUP));
    }

    @Test
    public void aRejectedFirstOccurrenceLeavesBothAsWrittenWithOneLookup() throws Exception {
        int lookups = sdk.count(LOOKUP);
        nextSecureStringStatus("REJECTED");
        RecordedRequest recorded = send(new Request.Builder().url(url("/p"))
                .addHeader("Api-Key", "PH1").addHeader("Api-Key", "PH2").build());
        assertEquals(Arrays.asList("PH1", "PH2"), recorded.getHeaders().values("Api-Key"));
        assertEquals("no lookup for the second header", lookups + 1, sdk.count(LOOKUP));

        lookups = sdk.count(LOOKUP);
        nextSecureStringStatus("REJECTED");
        recorded = send(new Request.Builder().url(url("/p?key=PH1&key=PH2")).build());
        assertEquals("/p?key=PH1&key=PH2", recorded.getPath());
        assertEquals("no lookup for the second query value", lookups + 1, sdk.count(LOOKUP));
    }

    @Test
    public void anEmptyOrUnusableFirstOccurrenceLeavesBothAsWrittenWithoutALookup() throws Exception {
        int lookups = sdk.count(LOOKUP);
        for (String first : new String[] {"", "not a key"}) {
            RecordedRequest recorded = send(new Request.Builder().url(url("/p"))
                    .addHeader("Api-Key", first).addHeader("Api-Key", "PH2").build());
            assertEquals("'" + first + "'", Arrays.asList(first, "PH2"), recorded.getHeaders().values("Api-Key"));
        }
        for (String query : new String[] {"/p?key=&key=PH2", "/p?key&key=PH2", "/p?key=a%20b&key=PH2"}) {
            RecordedRequest recorded = send(new Request.Builder().url(url(query)).build());
            assertEquals(query, query, recorded.getPath());
        }
        assertEquals("no lookup: " + sdk.snapshot(), lookups, sdk.count(LOOKUP));
    }

    @Test
    public void aFirstHeaderValueWithoutThePrefixLeavesBothAsWrittenWithoutALookup() throws Exception {
        int lookups = sdk.count(LOOKUP);
        RecordedRequest recorded = send(new Request.Builder().url(url("/p"))
                .addHeader("Authorization", "Basic dXNlcg==").addHeader("Authorization", "Bearer PH1").build());
        assertEquals(Arrays.asList("Basic dXNlcg==", "Bearer PH1"), recorded.getHeaders().values("Authorization"));
        assertEquals("no lookup", lookups, sdk.count(LOOKUP));
    }

    @Test
    public void aRetryAndASameOriginRedirectGiveTheSameResult() throws Exception {
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder().authenticator((route, response) ->
                (response.request().header("X-Retried") != null) ? null
                        : response.request().newBuilder().header("X-Retried", "1").build()));
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(401));
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(307).setHeader("Location",
                "/p?key=PH1&key=PH2"));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(new Request.Builder()
                .url(url("/p?key=PH1&key=PH2")).addHeader("Api-Key", "PH1").addHeader("Api-Key", "PH2").build())
                .execute()) {
            assertEquals(200, response.code());
        }
        for (String what : new String[] {"first attempt", "retry", "redirect"}) {
            RecordedRequest recorded = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(what, recorded);
            assertEquals(what, Arrays.asList("v1", "PH2"), recorded.getHeaders().values("Api-Key"));
            assertEquals(what, "/p?key=v1&key=PH2", recorded.getPath());
        }
    }

    @Test
    public void aSubstitutionHeaderNamedAsAPackageHeaderCarriesTheSecureString() throws Exception {
        // the secure string is set after the token, trace and status headers, so it replaces the value of the
        // package, the only value of that header
        for (String name : new String[] {"Approov-Token", "Approov-Status", "Approov-TraceID"}) {
            ApproovService.addSubstitutionHeader(name, null);
            RecordedRequest recorded = send(new Request.Builder().url(url("/p")).header(name, "PH1").build());
            assertEquals(name, Arrays.asList("v1"), recorded.getHeaders().values(name));
            ApproovService.removeSubstitutionHeader(name);
        }
    }

    @Test
    public void theRequestDecisionGetsOneEntryForARepeatedName() throws Exception {
        java.util.concurrent.atomic.AtomicReference<ApproovRequestOutcome> seen =
                new java.util.concurrent.atomic.AtomicReference<>();
        ApproovService.setRequestDecision(outcome -> {
            seen.set(outcome);
            return ApproovDecision.PROCEED;
        });
        send(new Request.Builder().url(url("/p?key=PH3&key=PH4"))
                .addHeader("Api-Key", "PH1").addHeader("Api-Key", "PH2").build());
        List<ApproovPlaceholderOutcome> placeholders = seen.get().getPlaceholders();
        assertEquals("one entry for each name: " + placeholders, 2, placeholders.size());
        assertEquals("Api-Key", placeholders.get(0).getName());
        assertEquals("key", placeholders.get(1).getName());
    }
}

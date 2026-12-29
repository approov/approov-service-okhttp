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

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLPeerUnverifiedException;

import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * Exclusions are the only way to make the package skip a request, and an excluded request is not pinned. The package
 * reads new pins only after a token fetch, and an excluded request makes no token fetch, so pinning it could make
 * its host unreachable after a pin change. The server here is trusted by the OS but
 * does not match the Approov pins for its host.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class ExclusionPinning400Test {
    private LocalHttpsFixture fixture;
    private RecordingSdk sdk;

    @Before
    public void setUp() throws Exception {
        fixture = new LocalHttpsFixture(true);
        ApproovService.reset();
        sdk = RecordingSdk.install();
        ApproovService.initialize(fixture.context, LocalHttpsFixture.CONFIG);
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder());
    }

    @After
    public void tearDown() throws Exception {
        fixture.shutdown();
        ApproovService.reset();
        RecordingSdk.uninstall();
    }

    private Request request(String path) {
        return new Request.Builder().url(fixture.server.url(path)).header("Api-Key", "placeholder").build();
    }

    @Test
    public void anExcludedRequestUsesOsTrustAndCarriesNothingTheLayerAdds() throws Exception {
        ApproovService.addSubstitutionHeader("Api-Key", null);
        ApproovService.addExclusionURLRegex("/excluded$");
        fixture.server.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(request("/excluded")).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest recorded = fixture.server.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull("the excluded request reached the server", recorded);
        LocalHttpsFixture.assertNoApproovHeaders(recorded);
        assertEquals("the placeholder is not substituted", "placeholder", recorded.getHeader("Api-Key"));
        assertEquals("no token fetch: " + sdk.snapshot(), 0, sdk.count("fetchApproovTokenAndWait"));
        assertEquals("no secure string fetch: " + sdk.snapshot(), 0, sdk.count("fetchSecureStringAndWait"));
    }

    @Test
    public void theSameRequestWithoutTheExclusionFailsThePinCheck() throws Exception {
        fixture.server.enqueue(new MockResponse().setBody("must-not-be-sent"));
        try (Response response = ApproovService.getOkHttpClient().newCall(request("/excluded")).execute()) {
            fail("the pin check must fail, got " + response.code());
        } catch (SSLPeerUnverifiedException expected) {
            // as expected
        }
        assertEquals("nothing reached the server", 0, fixture.server.getRequestCount());
    }

    @Test
    public void anExclusionAddedWhileACallIsInFlightAppliesToItsNextAttempt() throws Exception {
        // each attempt reads the exclusions; a redirect to a path that is excluded after the first attempt is sent
        // untouched and without the pin check, so the server that fails the Approov pins receives it
        ApproovService.addExclusionURLRegex("/start$");
        fixture.server.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", "/later"));
        fixture.server.enqueue(new MockResponse().setBody("ok"));
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder().addNetworkInterceptor(chain -> {
            Response response = chain.proceed(chain.request());
            ApproovService.addExclusionURLRegex("/later$");
            return response;
        }));
        try (Response response = ApproovService.getOkHttpClient().newCall(request("/start")).execute()) {
            assertEquals("the excluded redirect is sent without the pin check", 200, response.code());
        }
        assertEquals("both attempts were sent", 2, fixture.server.getRequestCount());
        fixture.server.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest later = fixture.server.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(later);
        assertEquals("/later", later.getPath());
        LocalHttpsFixture.assertNoApproovHeaders(later);
        assertEquals("no token fetch for an excluded attempt: " + sdk.snapshot(), 0,
                sdk.count("fetchApproovTokenAndWait"));
    }
}

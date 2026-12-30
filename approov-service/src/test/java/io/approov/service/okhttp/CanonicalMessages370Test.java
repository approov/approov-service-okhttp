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
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.util.Log;

import io.approov.sdk.Approov;
import io.approov.mocksdk.testing.AttesterProxyController;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import javax.net.ssl.SSLPeerUnverifiedException;

import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;

/**
 * The exception and log texts shared by the Approov packages read the same in
 * each, the 3.5.8 texts where 3.5.8 had one. These are the texts no other test
 * asserts exactly.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class CanonicalMessages370Test {
    private TwoOriginFixture fixture;

    @Before
    public void setUp() throws Exception {
        fixture = new TwoOriginFixture(true, "the-key", "the-secret");
        ApproovService.reset();
        TestClient.reset();
        fixture.initialize();
        TestClient.setBuilder(fixture.trustingBuilder());
        ShadowLog.reset();
    }

    @After
    public void tearDown() throws Exception {
        fixture.shutdown();
        ApproovService.reset();
        TestClient.reset();
        RecordingSdk.uninstall();
    }

    private static boolean logged(String text) {
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            if (text.equals(item.msg))
                return true;
        }
        return false;
    }

    @Test
    public void aStoppedRequestNamesTheHostWithoutQueryOrCredentials() throws Exception {
        // the path, query and user info can hold personal data or a substituted secret, so the message names the
        // host only
        ApproovService.setRequestDecider(outcome -> ApproovDecision.FAIL);
        AttesterProxyController.setNextAttestationDirectiveJson("{\"operation\": \"fetchApproovToken\","
                + " \"response\": {\"status\": \"INTERNAL_ERROR\", \"arc\": \"ARC0\","
                + " \"rejectionReasons\": \"root\"}}");
        Request request = new Request.Builder()
                .url(fixture.protectedServer.url("/users/someone?email=someone@example.com").newBuilder()
                        .username("user").password("pass").fragment("part").build()).build();
        try (Response response = TestClient.get().newCall(request).execute()) {
            fail("the request decider must stop the request, got " + response.code());
        } catch (ApproovFetchStatusException e) {
            assertSame(Approov.TokenFetchStatus.INTERNAL_ERROR, e.getTokenFetchStatus());
            assertEquals("Approov request decision of the app stopped the request to localhost: INTERNAL_ERROR",
                    e.getMessage());
            assertFalse(e.getMessage(), e.getMessage().contains("someone"));
            assertFalse(e.getMessage(), e.getMessage().contains("pass"));
        }
    }

    @Test
    public void aRejectionCarriesItsArcAndReasons() {
        AttesterProxyController.setNextAttestationDirectiveJson("{\"operation\": \"fetchCustomJWT\","
                + " \"response\": {\"status\": \"REJECTED\", \"arc\": \"ARC1\", \"rejectionReasons\": \"root\"}}");
        ApproovRejectionException e = assertThrows(ApproovRejectionException.class,
                () -> ApproovService.fetchCustomJWT("{\"role\":\"tester\"}"));
        assertEquals("fetchCustomJWT: REJECTED: ARC1 root", e.getMessage());

        AttesterProxyController.setNextAttestationDirectiveJson("{\"operation\": \"fetchSecureString\","
                + " \"response\": {\"status\": \"REJECTED\", \"arc\": \"ARC3\", \"rejectionReasons\": \"root\"}}");
        e = assertThrows(ApproovRejectionException.class, () -> ApproovService.fetchSecureString("the-key", null));
        assertEquals("fetchSecureString lookup for the-key: REJECTED: ARC3 root", e.getMessage());

        AttesterProxyController.setNextAttestationDirectiveJson("{\"operation\": \"fetchSecureString\","
                + " \"response\": {\"status\": \"REJECTED\", \"arc\": \"ARC4\", \"rejectionReasons\": \"root\"}}");
        e = assertThrows(ApproovRejectionException.class, () -> ApproovService.fetchSecureString("the-key", "new"));
        assertEquals("fetchSecureString definition for the-key: REJECTED: ARC4 root", e.getMessage());
    }

    @Test
    public void anSdkFailureIsWrappedWithItsClassAndMessage() {
        IllegalStateException thrown = new IllegalStateException("sdk failure in test");
        RecordingSdk.install(new RecordingSdk() {
            @Override
            public Approov.TokenFetchResult fetchApproovTokenAndWait(String url) {
                throw thrown;
            }

            @Override
            public Approov.TokenFetchResult fetchCustomJWTAndWait(String payload) {
                return null;
            }

            @Override
            public String getAccountMessageSignature(String message) {
                return null;
            }

            @Override
            public String getInstallMessageSignature(String message) {
                return null;
            }
        });
        ApproovException e = assertThrows(ApproovException.class,
                () -> ApproovService.fetchToken("https://localhost/p"));
        assertEquals("Wrapped java.lang.IllegalStateException: sdk failure in test", e.getMessage());
        assertSame(thrown, e.getCause());
        // the log names the SDK call that failed
        assertTrue(logged("fetchApproovTokenAndWait: Wrapped java.lang.IllegalStateException: sdk failure in test"));
        e = assertThrows(ApproovException.class, () -> ApproovService.fetchCustomJWT("{}"));
        assertEquals("Approov SDK fetchCustomJWTAndWait returned no result", e.getMessage());
        e = assertThrows(ApproovException.class, () -> ApproovService.accountMessageSignature("m"));
        assertEquals("no account signature available", e.getMessage());
        e = assertThrows(ApproovException.class, () -> ApproovService.installMessageSignature("m"));
        assertEquals("no install signature available", e.getMessage());
    }

    @Test
    public void pinsThatCannotBeReadForAConnectionNameTheHostAndUseOsTrust() throws Exception {
        IllegalStateException thrown = new IllegalStateException("pins unreadable in test");
        RecordingSdk.install(new RecordingSdk() {
            @Override
            public Map<String, List<String>> getPins(String pinType) {
                throw thrown;
            }
        });
        assertThrows(ApproovException.class, ApproovService::rebuildPins);
        ShadowLog.reset();
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = TestClient.get().newCall(
                new Request.Builder().url(fixture.protectedServer.url("/p")).build()).execute()) {
            assertEquals("a connection whose pins cannot be read uses OS trust", 200, response.code());
        }

        // the cause is logged once, at error level, naming the host
        List<String> lines = new ArrayList<>();
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            if ((item.msg != null) && item.msg.contains(thrown.toString()))
                lines.add(item.type + " " + item.msg);
        }
        assertEquals(Collections.singletonList(Log.ERROR + " Approov pinning: pins not read for localhost, OS trust "
                + "used: Approov SDK getPins failed: " + thrown), lines);
    }

    @Test
    public void aRedirectToANewOriginIsLoggedWithoutAnyUrl() throws Exception {
        ApproovService.setLoggingLevel(ApproovLogLevel.DEBUG);
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(302)
                .setHeader("Location", fixture.otherUrl("/next-path").toString() + "?srv=server-query-value"));
        fixture.otherServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = TestClient.get().newCall(new Request.Builder()
                .url(fixture.protectedServer.url("/start?user=someone")).build()).execute()) {
            assertEquals(200, response.code());
        }
        assertNoLineHas("someone", "/next-path", "server-query-value");
    }

    @Test
    public void aRedirectToTheSameProtectedOriginIsLoggedByItsHostOnly() throws Exception {
        ApproovService.setLoggingLevel(ApproovLogLevel.DEBUG);
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(302)
                .setHeader("Location", "/second-path?srv=server-query-value"));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        ShadowLog.reset();
        try (Response response = TestClient.get().newCall(new Request.Builder()
                .url(fixture.protectedServer.url("/start")).build()).execute()) {
            assertEquals(200, response.code());
        }
        // the target is processed, and its token line names the host only
        int tokenLines = 0;
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            if (item.msg.startsWith("Token for localhost:"))
                tokenLines++;
        }
        assertEquals("the token line of the redirect target names its host", 1, tokenLines);
        assertNoLineHas("/second-path", "server-query-value");
    }

    // asserts that no log line has any of the given texts, which are the path or query of a redirect target
    private static void assertNoLineHas(String... texts) {
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            for (String text : texts)
                assertFalse("logged: " + item.msg, item.msg.contains(text));
        }
    }

    @Test
    public void nullArgumentsNameTheMethod() {
        assertEquals("initialize: null context", assertThrows(IllegalArgumentException.class,
                () -> ApproovService.initialize(null, TwoOriginFixture.CONFIG)).getMessage());
        assertEquals("Approov config string must not be null; pass \"\" for bypass mode",
                assertThrows(IllegalArgumentException.class,
                        () -> ApproovService.initialize(fixture.context, null)).getMessage());
        // a configuration method changes nothing for a null argument and logs one error naming the method
        ShadowLog.reset();
        ApproovService.setLoggingLevel(null);
        ApproovService.addSubstitutionHeader(null, "Bearer ");
        assertTrue("a null header is never stored", ApproovService.getSubstitutionHeaders().isEmpty());
        List<String> errors = new ArrayList<>();
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            if (item.type == Log.ERROR)
                errors.add(item.msg);
        }
        assertEquals(errors.toString(), 2, errors.size());
        assertTrue(errors.get(0), errors.get(0).startsWith("setLoggingLevel: null level"));
        assertTrue(errors.get(1), errors.get(1).startsWith("addSubstitutionHeader: null header"));
    }

    @Test
    public void aNullTokenHeaderIsIgnoredAndAnError() {
        // a null token header name changes nothing: the header and the prefix stay as they are
        ApproovService.setTokenHeader("X-Token", "Bearer ");
        ShadowLog.reset();
        ApproovService.setTokenHeader(null, "Other ");
        assertEquals("X-Token", ApproovService.getTokenHeader());
        assertEquals("Bearer ", ApproovService.getTokenPrefix());
        int errors = 0;
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            if ((item.type == Log.ERROR) && item.msg.contains("setTokenHeader: null header"))
                errors++;
        }
        assertEquals("one error naming the method", 1, errors);
    }

    @Test
    public void theApproovConfigStringIsNeverLogged() {
        // the package names the Approov config string in its messages, and never quotes its value
        ApproovService.reset();
        TestClient.reset();
        ApproovService.setLoggingLevel(ApproovLogLevel.DEBUG);
        ShadowLog.reset();
        ApproovService.initialize(fixture.context, "");
        ApproovService.initialize(fixture.context, TwoOriginFixture.CONFIG);
        ApproovService.initialize(fixture.context, TwoOriginFixture.CONFIG);
        ApproovService.initialize(fixture.context, "");
        boolean named = false;
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            assertFalse("config logged: " + item.msg, item.msg.contains(TwoOriginFixture.CONFIG));
            named |= item.msg.contains("Approov config string");
        }
        assertTrue("a log line names the Approov config string", named);
    }
}

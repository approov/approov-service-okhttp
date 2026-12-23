package io.approov.service.okhttp;
 
import android.content.Context;
import androidx.test.core.app.ApplicationProvider;
import io.approov.mocksdk.testing.AttesterProxyController;
import okhttp3.CertificatePinner;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.MediaType;
import okhttp3.RequestBody;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemClock;
 
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import io.approov.sdk.Approov;
 
import static org.junit.Assert.*;

/**
 * Integration tests for the ApproovService OkHttp service layer, run against the
 * mini-SDK. Tests are grouped by area: initialization, request processing and
 * token behaviors, the request policy, pinning, message signing, and secure strings.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class ApproovServiceMiniSdkTest {
    private final String validInitialConfig = "#test-account#mAxOF0ekJUOC36J5XWmVmVipOcUoEdMjhPSp2FVtyTo=";
    private Context context;
 
    @Before
    public void setUp() {
        context = ApplicationProvider.getApplicationContext();
        AttesterProxyController.resetSdkForTesting();
        AttesterProxyController.reset();
        // reset also clears what initialize keeps (the logging level, the pinning
        // interceptor), so each test starts from a clean layer state
        ApproovService.reset();
        ApproovService.initialize(context, validInitialConfig);
    }
 
    @After
    public void tearDown() {
        ApproovService.reset();
        RecordingSdk.uninstall();
        AttesterProxyController.reset();
    }

    // ==================================================================================
    // SECTION 1: Initialization
    // ==================================================================================
    /**
     * Same Config Re-initialization / Different Config Re-initialization
     *
     * Re-initialize with the same config string should not fail (platform SDK returns false).
     * Re-initialize with a different config string should fail: the platform SDK throws
     * IllegalStateException which is re-thrown by the service layer.
     * A failure preserves the prior operating state: the service layer remains
     * initialized and Approov-enabled.
     */
    @Test
    public void testInitializeIgnoresSameConfigAndRejectsDifferentConfig() {
        // Re-init with same config: SDK returns false, service layer logs and continues
        ApproovService.initialize(context, validInitialConfig);

        // Re-init with different config: platform SDK throws IllegalStateException
        String differentConfig = "#test-account-other#mAxOF0ekJUOC36J5XWmVmVipOcUoEdMjhPSp2FVtyTo=";
        try {
            ApproovService.initialize(context, differentConfig);
            fail("Expected IllegalStateException");
        } catch (IllegalStateException e) {
            assertNotNull(e.getMessage());
        }
        // a failure preserves the prior operating state
        assertTrue(ApproovService.isApproovServiceEnabled());
        assertTrue(ApproovService.isApproovProtectionEnabled());
    }

    /**
     * Empty Configuration (Valid Comment) / Empty Configuration (Empty Comment)
     *
     * Initializing with an empty config should keep the service layer initialized
     * while making the returned client behave like a plain OkHttp client with no
     * Approov mutations.
     */
    @Test
    public void testInitializeWithEmptyConfigBuildsPlainClient() throws Exception {
        AttesterProxyController.resetSdkForTesting();
        AttesterProxyController.reset();
        AttesterProxyController.loadScenarioJson(scenarioJson(uniqueCaseName("empty-config"),
            "\"protectedDomains\": [\"" + getTargetHost() + "\"]"));
        ApproovService.reset();
        ApproovService.initialize(context, "");

        assertTrue(ApproovService.isApproovServiceEnabled());

        OkHttpClient client = ApproovService.getOkHttpClient();
        Request request = new Request.Builder()
            .url(getTargetURL())
            .build();

        try (Response response = client.newCall(request).execute()) {
            assertTrue(response.isSuccessful());
            JSONObject reply = new JSONObject(response.body().string());
            assertNull(getHeader(reply, "Approov-Token"));
            assertNull(getHeader(reply, "Approov-TraceID"));
        }
    }

    /**
     * Empty Configuration then Valid Configuration
     *
     * Initializing first with an empty config should allow a later valid config to
     * enable Approov protection at runtime.
     */
    @Test
    public void testInitializeWithEmptyConfigCanLaterEnableApproov() throws Exception {
        AttesterProxyController.resetSdkForTesting();
        AttesterProxyController.reset();
        AttesterProxyController.loadScenarioJson(scenarioJson(uniqueCaseName("empty-then-valid"),
            "\"protectedDomains\": [\"" + getTargetHost() + "\"]"));
        ApproovService.reset();
        ApproovService.initialize(context, "");

        OkHttpClient plainClient = ApproovService.getOkHttpClient();
        try (Response response = plainClient.newCall(new Request.Builder().url(getTargetURL()).build()).execute()) {
            assertTrue(response.isSuccessful());
            JSONObject reply = new JSONObject(response.body().string());
            assertNull(getHeader(reply, "Approov-Token"));
            assertNull(getHeader(reply, "Approov-TraceID"));
        }

        assertTrue(ApproovService.isApproovServiceEnabled());
        assertFalse(ApproovService.isApproovProtectionEnabled());

        ApproovService.initialize(context, validInitialConfig);

        assertTrue(ApproovService.isApproovServiceEnabled());
        assertTrue(ApproovService.isApproovProtectionEnabled());

        OkHttpClient protectedClient = ApproovService.getOkHttpClient();
        try (Response response = protectedClient.newCall(new Request.Builder().url(getTargetURL()).build()).execute()) {
            assertTrue(response.isSuccessful());
            JSONObject reply = new JSONObject(response.body().string());
            assertNotNull(getHeader(reply, "Approov-Token"));
        }
    }

    // ==================================================================================
    // SECTION 2: Request Processing & Token Behaviors
    // ==================================================================================

    /**
     * Supporting test
     *
     * Verifies the Mini SDK returns a stable device ID for the test environment.
     */
    @Test
    public void testGetDeviceIDReturnsMiniSDKDeviceID() throws ApproovException {
        assertEquals("daIvmEWBA2gvZny7a/RC/w==", ApproovService.getDeviceID());
    }

    /**
     * Protected Request Processing / Token Binding Hash
     *
     * A protected request is processed and modified by the service layer.
     * The token's `pay` claim should contain the SHA256 hash of the binding header value.
     * Also tests header and query parameter substitution.
     */
    @Test
    public void testUpdateRequestAddsTokenTraceBindingHashAndSubstitutions() throws Exception {
        String targetHost = getTargetHost();
        reinitializeService(scenarioJson(uniqueCaseName("substitutions"),
            "\"protectedDomains\": [\"" + targetHost + "\"]," +
            "\"initialSecureStrings\": {" +
            "  \"header-key\": \"header-secret\"," +
            "  \"query-key\": \"query-secret\"," +
            "  \"multiple-1\": \"secret-1\"," +
            "  \"multiple-2\": \"secret-2\"" +
            "}"
        ));

        ApproovService.setBindingHeader("Authorization");
        ApproovService.addSubstitutionHeader("Api-Key", null);
        ApproovService.addSubstitutionHeader("X-Multi-1", "pref-");
        ApproovService.addSubstitutionHeader("X-Multi-2", null);
        ApproovService.addSubstitutionQueryParam("api_key");
        ApproovService.addSubstitutionQueryParam("p2");

        OkHttpClient client = ApproovService.getOkHttpClient();
        Request request = new Request.Builder()
            .url(getTargetURL() + "?api_key=query-key&p2=multiple-2")
            .header("Authorization", "Bearer oauth-token")
            .header("Api-Key", "header-key")
            .header("X-Multi-1", "pref-multiple-1")
            .header("X-Multi-2", "multiple-2")
            .build();

        try (Response response = client.newCall(request).execute()) {
            JSONObject reply = new JSONObject(response.body().string());
            
            String token = getHeader(reply, "Approov-Token");
            assertNotNull(token);
            assertNotNull(getHeader(reply, "Approov-TraceID"));
            assertEquals("header-secret", getHeader(reply, "Api-Key"));
            assertEquals("pref-secret-1", getHeader(reply, "X-Multi-1"));
            assertEquals("secret-2", getHeader(reply, "X-Multi-2"));
            
            String urlFromReply = reply.getString("url");
            assertTrue(urlFromReply.contains("api_key=query-secret"));
            assertTrue(urlFromReply.contains("p2=secret-2"));

            JSONObject payload = decodeJWTBody(token);
            assertEquals(sha256Base64("Bearer oauth-token"), payload.getString("pay"));
        }
    }

    /**
     * HTTP header names are case-insensitive, so adding a substitution header with
     * different casing replaces the existing logical entry and removal works with
     * any casing.
     */
    @Test
    public void testSubstitutionHeaderConfigurationIsCaseInsensitive() {
        ApproovService.addSubstitutionHeader("Authorization", "first-");
        ApproovService.addSubstitutionHeader("authorization", "latest-");

        Map<String, String> headers = ApproovService.getSubstitutionHeaders();
        assertEquals(1, headers.size());
        assertFalse(headers.containsKey("Authorization"));
        assertEquals("latest-", headers.get("authorization"));

        ApproovService.removeSubstitutionHeader("AUTHORIZATION");
        assertTrue(ApproovService.getSubstitutionHeaders().isEmpty());
    }

    /**
     * A header cannot be used for both token binding and secure-string
     * substitution because the token would bind the pre-substitution placeholder
     * while the backend receives the substituted value.
     */
    @Test
    public void testBindingHeaderThenSubstitutionHeaderConflictIsRejected() {
        ApproovService.setBindingHeader("Authorization");

        try {
            ApproovService.addSubstitutionHeader("authorization", "Bearer ");
            fail("Expected conflicting substitution header to be rejected");
        } catch (IllegalArgumentException e) {
            assertEquals("Header authorization cannot be used for both token binding and secure string substitution",
                e.getMessage());
        }
        assertTrue(ApproovService.getSubstitutionHeaders().isEmpty());
    }

    /**
     * Conflict validation is independent of configuration call order and header
     * casing.
     */
    @Test
    public void testSubstitutionHeaderThenBindingHeaderConflictIsRejected() {
        ApproovService.addSubstitutionHeader("Authorization", "Bearer ");

        try {
            ApproovService.setBindingHeader("authorization");
            fail("Expected conflicting binding header to be rejected");
        } catch (IllegalArgumentException e) {
            assertEquals("Header authorization cannot be used for both token binding and secure string substitution",
                e.getMessage());
        }
        assertNull(ApproovService.getBindingHeader());
        assertEquals("Bearer ", ApproovService.getSubstitutionHeaders().get("Authorization"));
    }

    /**
     * Protected Request Processing
     *
     * Verifies that a protected request receives a signed token with expected
     * standard claims (ip, did, mskid, arc, exp).
     */
    @Test
    public void testFetchTokenReturnsSignedTokenWithExpectedClaims() throws Exception {
        reinitializeServiceWithTargetHost("");
        String token = ApproovService.fetchToken(getTargetURL());
        JSONObject payload = decodeJWTBody(token);
 
        assertEquals("81.149.55.236", payload.getString("ip"));
        assertEquals("daIvmEWBA2gvZny7a/RC/w==", payload.getString("did"));
        assertEquals("j3AWy6", payload.getString("mskid"));
        assertEquals("IXPSB7TRK26LXE3M", payload.getString("arc"));
        assertTrue(payload.has("exp"));
    }

    /**
     * Missing Artifacts Fallback
     *
     * When the Approov service is unavailable (NO_APPROOV_SERVICE), the request
     * proceeds with the token header carrying an empty token, with the trace ID
     * the SDK supplies with the failure, and with the status header carrying the
     * status name. With the status header turned off, only the status header is
     * not sent.
     */
    @Test
    public void testUpdateRequestNoApproovServiceProceedsWithEmptyTokenHeader() throws Exception {
        reinitializeServiceWithTargetHost("");
        setDirective("{" +
            "  \"operation\": \"fetchApproovToken\"," +
            "  \"response\": {" +
            "    \"status\": \"NO_APPROOV_SERVICE\"," +
            "    \"traceID\": \"trace-no-service\"" +
            "  }" +
            "}");

        OkHttpClient client = ApproovService.getOkHttpClient();
        Request request = new Request.Builder().url(getTargetURL()).build();
        try (Response response = client.newCall(request).execute()) {
            JSONObject reply = new JSONObject(response.body().string());
            // NO_APPROOV_SERVICE proceeds with an empty token header, the trace ID and the status of the failure
            assertEquals("", getHeader(reply, "Approov-Token"));
            assertEquals("trace-no-service", getHeader(reply, "Approov-TraceID"));
            assertEquals("NO_APPROOV_SERVICE", getHeader(reply, "Approov-Status"));
        }

        ApproovService.setStatusHeader(null);
        setDirective("{\"operation\": \"fetchApproovToken\", \"response\": {\"status\": \"NO_APPROOV_SERVICE\"}}");
        try (Response response = client.newCall(request).execute()) {
            JSONObject reply = new JSONObject(response.body().string());
            assertEquals("", getHeader(reply, "Approov-Token"));
            assertNotNull(getHeader(reply, "Approov-TraceID"));
            assertNull("the status header is off", getHeader(reply, "Approov-Status"));
        }
    }

    // ==================================================================================
    // ALWAYS_PROCEED and the token header on a failure
    // ==================================================================================

    /**
     * Under ALWAYS_PROCEED every token fetch failure status proceeds with the token
     * header carrying an empty token, with the trace ID the SDK supplies, and with
     * the status header carrying the SDK status name. The status never goes in the
     * token header. BAD_URL, UNKNOWN_URL and UNPROTECTED_URL proceed with no Approov
     * header at all.
     */
    @Test
    public void testEveryTokenFetchFailureProceedsWithEmptyTokenAndStatusHeader() throws Exception {
        String[] statuses = {"NO_NETWORK", "POOR_NETWORK", "UNTRUSTED_NETWORK", "CAPTIVE_PORTAL", "NO_APPROOV_SERVICE",
            "INTERNAL_ERROR", "REJECTED", "NO_NETWORK_PERMISSION", "MISSING_LIB_DEPENDENCY", "DISABLED"};
        for (String status : statuses) {
            reinitializeServiceWithTargetHost("");
            setDirective("{" +
                "  \"operation\": \"fetchApproovToken\"," +
                "  \"response\": {" +
                "    \"status\": \"" + status + "\"" +
                "  }" +
                "}");
            // under ALWAYS_PROCEED every status proceeds
            ApproovService.setRequestPolicy(ApproovRequestPolicy.ALWAYS_PROCEED);

            OkHttpClient client = ApproovService.getOkHttpClient();
            Request request = new Request.Builder().url(getTargetURL()).get().build();
            try (Response response = client.newCall(request).execute()) {
                assertEquals(status, 200, response.code());
                JSONObject reply = new JSONObject(response.body().string());
                assertEquals(status, "", getHeader(reply, "Approov-Token"));
                assertNotNull(status, getHeader(reply, "Approov-TraceID"));
                assertEquals(status, status, getHeader(reply, "Approov-Status"));
            }
        }
        // ...while BAD_URL, UNKNOWN_URL and UNPROTECTED_URL send no Approov headers at all
        for (String status : new String[] {"BAD_URL", "UNKNOWN_URL", "UNPROTECTED_URL"}) {
            JSONObject reply = sendWithTokenStatus(status);
            assertNull(status, getHeader(reply, "Approov-Token"));
            assertNull(status, getHeader(reply, "Approov-TraceID"));
            assertNull(status, getHeader(reply, "Approov-Status"));
        }
    }

    /**
     * A successful request carries the token, with any prefix, the trace ID and
     * the status header "SUCCESS", replacing any token header value the app set
     * itself.
     */
    @Test
    public void testSuccessfulRequestCarriesTokenAndTraceID() throws Exception {
        reinitializeServiceWithTargetHost("");
        OkHttpClient client = ApproovService.getOkHttpClient();
        Request request = new Request.Builder().url(getTargetURL())
            .header("Approov-Token", "forged").get().build();
        try (Response response = client.newCall(request).execute()) {
            JSONObject reply = new JSONObject(response.body().string());
            assertSuccessToken(reply);
            assertNotEquals("forged", getHeader(reply, "Approov-Token"));
            assertNotNull(getHeader(reply, "Approov-TraceID"));
            assertEquals("SUCCESS", getHeader(reply, "Approov-Status"));
        }

        // no Approov headers at all for a host not added to Approov (UNKNOWN_URL)
        Request unprotected = new Request.Builder().url(getNotInApproovURL()).get().build();
        try (Response response = client.newCall(unprotected).execute()) {
            JSONObject reply = new JSONObject(response.body().string());
            assertNull(getHeader(reply, "Approov-Token"));
            assertNull(getHeader(reply, "Approov-TraceID"));
            assertNull(getHeader(reply, "Approov-Status"));
        }
    }

    /**
     * The status header is "Approov-Status" by default. A failed fetch puts the
     * status in the status header and only the configured prefix (an empty token)
     * in the configured token header. The status header can be renamed, and set to
     * null to turn it off.
     */
    @Test
    public void testStatusHeaderOnAndOff() throws Exception {
        reinitializeServiceWithTargetHost("");
        ApproovService.setRequestPolicy(ApproovRequestPolicy.ALWAYS_PROCEED);
        assertEquals("Approov-Status", ApproovService.getStatusHeader());
        ApproovService.setTokenHeader("X-Approov", "Bearer ");
        OkHttpClient client = ApproovService.getOkHttpClient();
        Request request = new Request.Builder().url(getTargetURL()).get().build();

        // the default status header; the token header has the prefix and an empty token (the trailing space of
        // the prefix is not kept on the wire)
        setDirective("{\"operation\": \"fetchApproovToken\", \"response\": {\"status\": \"NO_NETWORK\"}}");
        try (Response response = client.newCall(request).execute()) {
            assertEquals(200, response.code());
            JSONObject reply = new JSONObject(response.body().string());
            assertNull(getHeader(reply, "Approov-Token"));
            assertEquals("Bearer", getHeader(reply, "X-Approov"));
            assertEquals("NO_NETWORK", getHeader(reply, "Approov-Status"));
            assertNotNull(getHeader(reply, "Approov-TraceID"));
        }

        // a renamed status header
        ApproovService.setStatusHeader("X-Approov-Status");
        assertEquals("X-Approov-Status", ApproovService.getStatusHeader());
        setDirective("{\"operation\": \"fetchApproovToken\", \"response\": {\"status\": \"NO_NETWORK\"}}");
        try (Response response = client.newCall(request).execute()) {
            JSONObject reply = new JSONObject(response.body().string());
            assertEquals("Bearer", getHeader(reply, "X-Approov"));
            assertEquals("NO_NETWORK", getHeader(reply, "X-Approov-Status"));
            assertNull(getHeader(reply, "Approov-Status"));
        }

        // off
        ApproovService.setStatusHeader(null);
        assertNull(ApproovService.getStatusHeader());
        setDirective("{\"operation\": \"fetchApproovToken\", \"response\": {\"status\": \"NO_NETWORK\"}}");
        try (Response response = client.newCall(request).execute()) {
            assertEquals(200, response.code());
            JSONObject reply = new JSONObject(response.body().string());
            assertEquals("Bearer", getHeader(reply, "X-Approov"));
            assertNull(getHeader(reply, "Approov-Status"));
            assertNull(getHeader(reply, "X-Approov-Status"));
            assertNotNull(getHeader(reply, "Approov-TraceID"));
        }
    }

    /**
     * A secure string failure after a successful token fetch
     * proceeds instead of throwing. The header carries the secure string fetch
     * status in place of its placeholder, the token is still
     * sent: the token header reports the token fetch, never the secure string status.
     */
    @Test
    public void testSecureStringHeaderRejectionProceedsWithStatus() throws Exception {
        String targetHost = getTargetHost();
        reinitializeService(scenarioJson(uniqueCaseName("subst-rejected"),
            "\"protectedDomains\": [\"" + targetHost + "\"]," +
            "\"initialSecureStrings\": {\"header-key\": \"header-secret\"}"
        ));
        ApproovService.setRequestPolicy(ApproovRequestPolicy.ALWAYS_PROCEED);
        ApproovService.addSubstitutionHeader("Api-Key", null);
        setDirective("{\"operation\": \"fetchSecureString\", \"response\": {\"status\": \"REJECTED\"}}");

        OkHttpClient client = ApproovService.getOkHttpClient();
        Request request = new Request.Builder().url(getTargetURL())
            .header("Api-Key", "header-key").get().build();
        try (Response response = client.newCall(request).execute()) {
            assertEquals(200, response.code());
            JSONObject reply = new JSONObject(response.body().string());
            String token = getHeader(reply, "Approov-Token");
            assertNotNull(token);
            assertFalse(token.isEmpty());
            assertEquals("REJECTED", getHeader(reply, "Api-Key"));
            assertSuccessToken(reply);
        }
    }

    /**
     * A secure string query parameter failure proceeds with the fetch
     * status in place of the placeholder, and an unknown key
     * is treated the same way.
     */
    @Test
    public void testSecureStringQueryFailureProceedsWithStatus() throws Exception {
        String targetHost = getTargetHost();
        reinitializeService(scenarioJson(uniqueCaseName("query-failed"),
            "\"protectedDomains\": [\"" + targetHost + "\"]," +
            "\"initialSecureStrings\": {\"query-key\": \"query-secret\"}"
        ));
        ApproovService.setRequestPolicy(ApproovRequestPolicy.ALWAYS_PROCEED);
        ApproovService.addSubstitutionQueryParam("api_key");
        OkHttpClient client = ApproovService.getOkHttpClient();

        setDirective("{\"operation\": \"fetchSecureString\", \"response\": {\"status\": \"NO_APPROOV_SERVICE\"}}");
        Request request = new Request.Builder().url(getTargetURL() + "?api_key=query-key").get().build();
        try (Response response = client.newCall(request).execute()) {
            assertEquals(200, response.code());
            JSONObject reply = new JSONObject(response.body().string());
            assertTrue(reply.getString("url"), reply.getString("url").contains("api_key=NO_APPROOV_SERVICE"));
            assertSuccessToken(reply);
            String token = getHeader(reply, "Approov-Token");
            assertNotNull(token);
            assertFalse(token.isEmpty());
        }

        Request unknown = new Request.Builder().url(getTargetURL() + "?api_key=not-a-secure-string").get().build();
        try (Response response = client.newCall(unknown).execute()) {
            assertEquals(200, response.code());
            JSONObject reply = new JSONObject(response.body().string());
            assertTrue(reply.getString("url"), reply.getString("url").contains("api_key=not-a-secure-string"));
            assertSuccessToken(reply);
        }
    }

    /**
     * A non-SUCCESS secure string result carries no secure string. The header
     * carries the fetch status after the prefix (never the literal "null"), the
     * request proceeds with the token, and the secure string is fetched once.
     */
    @Test
    public void testHeaderSecureStringFailureCarriesStatusAfterPrefix() throws Exception {
        String targetHost = getTargetHost();
        reinitializeService(scenarioJson(uniqueCaseName("subst-header-no-value"),
            "\"protectedDomains\": [\"" + targetHost + "\"]," +
            "\"initialSecureStrings\": {\"header-key\": \"header-secret\"}"
        ));
        RecordingSdk sdk = RecordingSdk.install();
        ApproovService.addSubstitutionHeader("Api-Key", "Key ");
        setDirective("{\"operation\": \"fetchSecureString\", \"response\": {\"status\": \"REJECTED\"}}");

        OkHttpClient client = ApproovService.getOkHttpClient();
        Request request = new Request.Builder().url(getTargetURL())
            .header("Api-Key", "Key header-key").get().build();
        try (Response response = client.newCall(request).execute()) {
            assertEquals(200, response.code());
            JSONObject reply = new JSONObject(response.body().string());
            assertEquals("Key REJECTED", getHeader(reply, "Api-Key"));
            String token = getHeader(reply, "Approov-Token");
            assertNotNull(token);
            assertFalse(token.isEmpty());
        }
        assertEquals(1, sdk.count("fetchSecureStringAndWait"));
    }

    /**
     * A query parameter whose secure string fetch fails carries the fetch status
     * in the URL and the request proceeds, rather than throwing a
     * NullPointerException out of the interceptor.
     */
    @Test
    public void testQuerySecureStringFailureCarriesStatusInTheURL() throws Exception {
        String targetHost = getTargetHost();
        reinitializeService(scenarioJson(uniqueCaseName("subst-query-no-value"),
            "\"protectedDomains\": [\"" + targetHost + "\"]," +
            "\"initialSecureStrings\": {\"query-key\": \"query-secret\"}"
        ));
        RecordingSdk sdk = RecordingSdk.install();
        ApproovService.addSubstitutionQueryParam("api_key");
        setDirective("{\"operation\": \"fetchSecureString\", \"response\": {\"status\": \"REJECTED\"}}");

        OkHttpClient client = ApproovService.getOkHttpClient();
        Request request = new Request.Builder().url(getTargetURL() + "?api_key=query-key").get().build();
        try (Response response = client.newCall(request).execute()) {
            assertEquals(200, response.code());
            JSONObject reply = new JSONObject(response.body().string());
            assertTrue(reply.getString("url"), reply.getString("url").contains("api_key=REJECTED"));
            assertFalse(reply.getString("url").contains("api_key=null"));
            String token = getHeader(reply, "Approov-Token");
            assertNotNull(token);
            assertFalse(token.isEmpty());
        }
        assertEquals(1, sdk.count("fetchSecureStringAndWait"));
    }

    /**
     * A request proceeding on a failed token fetch carries the token header with
     * an empty token, the trace ID and the status header, and while message
     * signing is on it gets both signatures, which cover the empty token header
     * and the status header. NO_APPROOV_SERVICE proceeds like this under
     * CLOSE_FAILURE too.
     */
    @Test
    public void testFailedTokenFetchCarriesEmptyTokenHeaderAndIsSigned() throws Exception {
        reinitializeServiceWithTargetHost("");
        TestSigning.install();
        OkHttpClient client = ApproovService.getOkHttpClient();
        Request request = new Request.Builder().url(getTargetURL()).get().build();
        for (ApproovRequestPolicy policy : ApproovRequestPolicy.values()) {
            ApproovService.setRequestPolicy(policy);
            setDirective("{\"operation\": \"fetchApproovToken\", \"response\": {\"status\": \"NO_APPROOV_SERVICE\"}}");
            try (Response response = client.newCall(request).execute()) {
                assertEquals(policy.toString(), 200, response.code());
                JSONObject reply = new JSONObject(response.body().string());
                assertEquals(policy.toString(), "", getHeader(reply, "Approov-Token"));
                assertNotNull(policy.toString(), getHeader(reply, "Approov-TraceID"));
                assertEquals(policy.toString(), "NO_APPROOV_SERVICE", getHeader(reply, "Approov-Status"));
                assertSignedOnAFailure(reply);
                String signatureInput = getHeader(reply, "Signature-Input");
                assertTrue("the empty token header is covered: " + signatureInput,
                    signatureInput.contains("\"approov-token\""));
                assertTrue("the status header is covered: " + signatureInput,
                    signatureInput.contains("\"approov-status\""));
            }
        }
    }

    /**
     * getLastARC reports the ARC of the most recent fetch this layer made and
     * performs no fetch of its own. After a rejected interceptor request it returns
     * that rejection's ARC; a following successful request replaces it.
     */
    @Test
    public void testGetLastARCReportsMostRecentFetchWithoutFetching() throws Exception {
        reinitializeServiceWithTargetHost("");
        ApproovService.setRequestPolicy(ApproovRequestPolicy.ALWAYS_PROCEED);
        assertEquals("", ApproovService.getLastARC());
        setDirective("{\"operation\": \"fetchApproovToken\", \"response\": {\"status\": \"REJECTED\", \"arc\": \"REJECTARC1\"}}");
        OkHttpClient client = ApproovService.getOkHttpClient();
        Request request = new Request.Builder().url(getTargetURL()).get().build();
        try (Response response = client.newCall(request).execute()) {
            JSONObject reply = new JSONObject(response.body().string());
            assertEquals("the rejection proceeds with an empty token", "", getHeader(reply, "Approov-Token"));
        }
        // no directive is queued now: a fetch inside getLastARC would return the
        // scenario's default ARC instead of the rejection's
        assertEquals("REJECTARC1", ApproovService.getLastARC());
        assertEquals("REJECTARC1", ApproovService.getLastARC());
        try (Response response = client.newCall(request).execute()) {
            assertEquals(200, response.code());
        }
        assertNotEquals("REJECTARC1", ApproovService.getLastARC());
    }

    /**
     * Common service layer interface names: setTokenHeader / setTraceIDHeader
     * and their getters.
     */
    @Test
    public void testHeaderSetterNames() throws Exception {
        reinitializeServiceWithTargetHost("");
        assertEquals("Approov-Token", ApproovService.getTokenHeader());
        assertEquals("", ApproovService.getTokenPrefix());
        assertEquals("Approov-TraceID", ApproovService.getTraceIDHeader());

        ApproovService.setTokenHeader("Authorization", "Bearer ");
        ApproovService.setTraceIDHeader("X-Trace");
        assertEquals("Authorization", ApproovService.getTokenHeader());
        assertEquals("Bearer ", ApproovService.getTokenPrefix());
        assertEquals("X-Trace", ApproovService.getTraceIDHeader());

        ApproovService.setTokenHeader("X-Token", null);
        ApproovService.setTraceIDHeader(null);
        assertEquals("X-Token", ApproovService.getTokenHeader());
        assertEquals("", ApproovService.getTokenPrefix());
        assertNull(ApproovService.getTraceIDHeader());
    }

    /**
     * Exclusion URL Matching
     *
     * An excluded URL (using regular expression checks) should not be processed
     * by the service layer.
     */
    @Test
    public void testUpdateRequestCanIgnoreExcludedURL() throws Exception {
        reinitializeServiceWithTargetHost("");
        ApproovService.addExclusionURLRegex("^.*excluded.*$");
 
        OkHttpClient client = ApproovService.getOkHttpClient();
        Request request = new Request.Builder().url(getTargetURL() + "/excluded").build();
        try (Response response = client.newCall(request).execute()) {
            JSONObject reply = new JSONObject(response.body().string());
            String token = getHeader(reply, "Approov-Token");
            assertNull("Expected null Approov-Token for excluded URL, but got: " + token, token);
        }
    }

    /**
     * Token Fallback Status (error status mapping)
     *
     * Each SDK fetch status is correctly mapped to the expected exception type.
     * NO_NETWORK → ApproovNetworkException
     */
    @Test
    public void testFetchTokenThrowsNetworkingErrorForNoNetwork() throws Exception {
        reinitializeServiceWithTargetHost("");
        setDirective("{" +
            "  \"operation\": \"fetchApproovToken\"," +
            "  \"response\": {" +
            "    \"status\": \"NO_NETWORK\"" +
            "  }" +
            "}");
 
        try {
            String token = ApproovService.fetchToken(getTargetURL());
            fail("Expected ApproovNetworkException, but got token: " + token);
        } catch (ApproovNetworkException e) {
            assertTrue(e.getMessage().contains("fetchToken: NO_NETWORK"));
        } catch (ApproovException e) {
            fail("Expected ApproovNetworkException, but got " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /**
     * Token Fallback Status (error status mapping)
     *
     * REJECTED → ApproovFetchStatusException
     */
    @Test
    public void testFetchTokenThrowsFetchStatusExceptionForRejected() throws Exception {
        reinitializeServiceWithTargetHost("");
        setDirective("{" +
            "  \"operation\": \"fetchApproovToken\"," +
            "  \"response\": {" +
            "    \"status\": \"REJECTED\"" +
            "  }" +
            "}");

        try {
            ApproovService.fetchToken(getTargetURL());
            fail("Expected ApproovFetchStatusException");
        } catch (ApproovFetchStatusException e) {
            String msg = e.getMessage();
            assertTrue("Message did not contain REJECTED: " + msg, msg.contains("REJECTED"));
            // REJECTED is reported as the rejection exception, which carries the ARC and the reasons
            assertTrue(e.getClass().getName(), e instanceof ApproovRejectionException);
        }
    }

    /**
     * Token Fallback Status (error status mapping)
     *
     * BAD_URL → ApproovFetchStatusException
     */
    @Test
    public void testFetchTokenThrowsFetchStatusExceptionForBadURL() throws Exception {
        reinitializeServiceWithTargetHost("");
        setDirective("{" +
            "  \"operation\": \"fetchApproovToken\"," +
            "  \"response\": {" +
            "    \"status\": \"BAD_URL\"" +
            "  }" +
            "}");

        try {
            ApproovService.fetchToken(getTargetURL());
            fail("Expected ApproovFetchStatusException");
        } catch (ApproovFetchStatusException e) {
            assertTrue(e.getMessage().contains("fetchToken: BAD_URL"));
        }
    }

    /**
     * Token Fallback Status (error status mapping)
     *
     * POOR_NETWORK → ApproovNetworkException
     */
    @Test
    public void testFetchTokenThrowsNetworkExceptionForPoorNetwork() throws Exception {
        reinitializeServiceWithTargetHost("");
        setDirective("{" +
            "  \"operation\": \"fetchApproovToken\"," +
            "  \"response\": {" +
            "    \"status\": \"POOR_NETWORK\"" +
            "  }" +
            "}");

        try {
            ApproovService.fetchToken(getTargetURL());
            fail("Expected ApproovNetworkException");
        } catch (ApproovNetworkException e) {
            assertTrue(e.getMessage().contains("fetchToken: POOR_NETWORK"));
        }
    }

    /**
     * The SDK 4.0 network statuses UNTRUSTED_NETWORK and CAPTIVE_PORTAL are
     * network failures for the direct methods: fetchToken, fetchSecureString and
     * fetchCustomJWT throw ApproovNetworkException with the status.
     */
    @Test
    public void testDirectMethodsClassifyTheSdk4NetworkStatusesAsNetworkFailures() throws Exception {
        reinitializeServiceWithTargetHost("");
        String[][] ops = {
            {"fetchApproovToken", "fetchToken"},
            {"fetchSecureString", "fetchSecureString"},
            {"fetchCustomJWT", "fetchCustomJWT"}};
        for (String status : new String[] {"UNTRUSTED_NETWORK", "CAPTIVE_PORTAL"}) {
            for (String[] op : ops) {
                setDirective("{\"operation\": \"" + op[0] + "\", \"response\": {\"status\": \"" + status + "\"}}");
                try {
                    switch (op[1]) {
                        case "fetchToken": ApproovService.fetchToken(getTargetURL()); break;
                        case "fetchSecureString": ApproovService.fetchSecureString("header-key", null); break;
                        default: ApproovService.fetchCustomJWT("{\"role\":\"tester\"}");
                    }
                    fail(op[1] + ": expected ApproovNetworkException for " + status);
                } catch (ApproovNetworkException e) {
                    assertTrue(op[1] + ": " + e.getMessage(), e.getMessage().contains(status));
                    assertEquals(Approov.TokenFetchStatus.valueOf(status), e.getTokenFetchStatus());
                }
            }
        }
    }

    /**
     * On the request path UNTRUSTED_NETWORK and CAPTIVE_PORTAL proceed like
     * NO_NETWORK under ALWAYS_PROCEED, with an empty token header and the status in
     * the status header, and while message signing is on the request is signed
     * over both headers.
     */
    @Test
    public void testTheSdk4NetworkStatusesProceedOnTheWire() throws Exception {
        reinitializeServiceWithTargetHost("");
        TestSigning.installAlwaysProceed();
        OkHttpClient client = ApproovService.getOkHttpClient();
        for (String status : new String[] {"UNTRUSTED_NETWORK", "CAPTIVE_PORTAL"}) {
            setDirective("{\"operation\": \"fetchApproovToken\", \"response\": {\"status\": \"" + status + "\"}}");
            try (Response response = client.newCall(new Request.Builder().url(getTargetURL()).get().build()).execute()) {
                assertEquals(status, 200, response.code());
                JSONObject reply = new JSONObject(response.body().string());
                assertEquals(status, "", getHeader(reply, "Approov-Token"));
                assertEquals(status, status, getHeader(reply, "Approov-Status"));
                assertSignedOnAFailure(reply);
                String signatureInput = getHeader(reply, "Signature-Input");
                assertTrue(status, signatureInput.contains("\"approov-token\""));
                assertTrue(status, signatureInput.contains("\"approov-status\""));
            }
        }
    }

    /**
     * Token Fallback Status (error status mapping)
     *
     * INTERNAL_ERROR → ApproovFetchStatusException
     */
    @Test
    public void testFetchTokenThrowsFetchStatusExceptionForInternalError() throws Exception {
        reinitializeServiceWithTargetHost("");
        setDirective("{" +
            "  \"operation\": \"fetchApproovToken\"," +
            "  \"response\": {" +
            "    \"status\": \"INTERNAL_ERROR\"" +
            "  }" +
            "}");

        try {
            ApproovService.fetchToken(getTargetURL());
            fail("Expected ApproovFetchStatusException");
        } catch (ApproovFetchStatusException e) {
            assertTrue(e.getMessage().contains("fetchToken: INTERNAL_ERROR"));
        }
    }

    /**
     * Token Fallback Status (error status mapping)
     *
     * UNKNOWN_URL → ApproovFetchStatusException
     */
    @Test
    public void testFetchTokenThrowsFetchStatusExceptionForUnknownURL() throws Exception {
        reinitializeServiceWithTargetHost("");
        setDirective("{" +
            "  \"operation\": \"fetchApproovToken\"," +
            "  \"response\": {" +
            "    \"status\": \"UNKNOWN_URL\"" +
            "  }" +
            "}");

        try {
            ApproovService.fetchToken(getTargetURL());
            fail("Expected ApproovFetchStatusException");
        } catch (ApproovFetchStatusException e) {
            assertTrue(e.getMessage().contains("fetchToken: UNKNOWN_URL"));
        }
    }

    // ==================================================================================
    // SECTION 3: Request Policy
    // ==================================================================================

    /**
     * Under CLOSE_FAILURE a REJECTED token fetch fails the request with
     * ApproovRejectionException, an ApproovException that carries the status and
     * the ARC, and nothing reaches the server. getLastARC still reports the ARC of
     * the rejection.
     */
    @Test
    public void testCloseFailureRejectionFailsWithTheArcAndSendsNothing() throws Exception {
        reinitializeServiceWithTargetHost("");
        ApproovService.setRequestPolicy(ApproovRequestPolicy.CLOSE_FAILURE);
        AtomicInteger sent = countSentRequests();
        setDirective("{\"operation\": \"fetchApproovToken\", \"response\": {\"status\": \"REJECTED\", \"arc\": \"REJECTARC1\"}}");
        OkHttpClient client = ApproovService.getOkHttpClient();
        Request request = new Request.Builder().url(getTargetURL()).get().build();
        try (Response response = client.newCall(request).execute()) {
            fail("Expected ApproovRejectionException, got " + response.code());
        } catch (ApproovException e) {
            assertSame(e.toString(), ApproovRejectionException.class, e.getClass());
            ApproovRejectionException rejection = (ApproovRejectionException) e;
            assertEquals(Approov.TokenFetchStatus.REJECTED, rejection.getTokenFetchStatus());
            assertEquals("REJECTARC1", rejection.getARC());
            assertTrue(e.getMessage(), e.getMessage().startsWith(
                "Approov token fetch for " + getTargetURLHost() + ": REJECTED: REJECTARC1"));
        }
        assertEquals("nothing reaches the server", 0, sent.get());
        assertEquals("REJECTARC1", ApproovService.getLastARC());
    }

    /**
     * The default request policy, and the one setRequestPolicy(null) sets, is
     * ALWAYS_PROCEED: a REJECTED or a network token fetch status proceeds with an
     * empty token header and the status in the status header. A host without a
     * policy of its own gets the policy for every host.
     */
    @Test
    public void testDefaultRequestPolicyIsAlwaysProceed() throws Exception {
        reinitializeServiceWithTargetHost("");
        assertSame(ApproovRequestPolicy.ALWAYS_PROCEED, ApproovService.getRequestPolicy());
        assertSame(ApproovRequestPolicy.ALWAYS_PROCEED, ApproovService.getRequestPolicy(getTargetURLHost()));
        AtomicInteger sent = countSentRequests();

        String[] statuses = {"REJECTED", "NO_NETWORK", "CAPTIVE_PORTAL", "NO_APPROOV_SERVICE"};
        for (String status : statuses) {
            JSONObject reply = sendWithTokenStatus(status);
            assertEquals(status, "", getHeader(reply, "Approov-Token"));
            assertEquals(status, status, getHeader(reply, "Approov-Status"));
        }
        assertEquals(statuses.length, sent.get());

        ApproovService.setRequestPolicy(ApproovRequestPolicy.CLOSE_FAILURE);
        assertSame(ApproovRequestPolicy.CLOSE_FAILURE, ApproovService.getRequestPolicy(getTargetURLHost()));
        assertTokenFetchAborts("REJECTED", ApproovRejectionException.class, sent);

        ApproovService.setRequestPolicy(null);
        assertSame(ApproovRequestPolicy.ALWAYS_PROCEED, ApproovService.getRequestPolicy());
        JSONObject reply = sendWithTokenStatus("REJECTED");
        assertEquals("", getHeader(reply, "Approov-Token"));
        assertEquals("REJECTED", getHeader(reply, "Approov-Status"));
    }

    /**
     * Every CLOSE_FAILURE token fetch decision. SUCCESS adds the token,
     * NO_APPROOV_SERVICE an empty token header, UNKNOWN_URL and UNPROTECTED_URL send
     * no Approov headers. The network statuses fail the request with
     * ApproovNetworkException, REJECTED with ApproovRejectionException and every
     * other status with ApproovFetchStatusException, with nothing reaching the
     * server. BAD_URL fails too, as the policy applies before a BAD_URL request is
     * sent untouched.
     */
    @Test
    public void testCloseFailureRequestPolicyDecisions() throws Exception {
        reinitializeServiceWithTargetHost("");
        ApproovService.setRequestPolicy(ApproovRequestPolicy.CLOSE_FAILURE);
        AtomicInteger sent = countSentRequests();

        JSONObject reply = sendWithTokenStatus(null);
        assertSuccessToken(reply);
        assertEquals("SUCCESS", getHeader(reply, "Approov-Status"));
        reply = sendWithTokenStatus("NO_APPROOV_SERVICE");
        assertEquals("", getHeader(reply, "Approov-Token"));
        assertEquals("NO_APPROOV_SERVICE", getHeader(reply, "Approov-Status"));
        for (String status : new String[] {"UNKNOWN_URL", "UNPROTECTED_URL"}) {
            reply = sendWithTokenStatus(status);
            assertNull(status, getHeader(reply, "Approov-Token"));
            assertNull(status, getHeader(reply, "Approov-TraceID"));
            assertNull(status, getHeader(reply, "Approov-Status"));
        }
        assertEquals(4, sent.get());

        String[] network = {"NO_NETWORK", "POOR_NETWORK", "UNTRUSTED_NETWORK", "CAPTIVE_PORTAL"};
        for (String status : network)
            assertTokenFetchAborts(status, ApproovNetworkException.class, sent);
        assertTokenFetchAborts("REJECTED", ApproovRejectionException.class, sent);
        String[] others = {"INTERNAL_ERROR", "BAD_URL", "NO_NETWORK_PERMISSION", "MISSING_LIB_DEPENDENCY", "DISABLED"};
        for (String status : others)
            assertTokenFetchAborts(status, ApproovFetchStatusException.class, sent);
        assertEquals(4, sent.get());
    }

    /**
     * Under CLOSE_FAILURE the network statuses fail the request with
     * ApproovNetworkException, and nothing reaches the server. A request policy for
     * the host wins over the policy for every host: ALWAYS_PROCEED for the host,
     * set without regard to case, lets the network statuses proceed with an empty
     * token header and the status in the status header. Removing the host policy
     * restores CLOSE_FAILURE for the host.
     */
    @Test
    public void testCloseFailureNetworkStatusesFailUnlessTheHostPolicyProceeds() throws Exception {
        reinitializeServiceWithTargetHost("");
        ApproovService.setRequestPolicy(ApproovRequestPolicy.CLOSE_FAILURE);
        AtomicInteger sent = countSentRequests();
        String[] network = {"NO_NETWORK", "POOR_NETWORK", "UNTRUSTED_NETWORK", "CAPTIVE_PORTAL"};
        for (String status : network)
            assertTokenFetchAborts(status, ApproovNetworkException.class, sent);
        assertEquals(0, sent.get());

        String host = getTargetURLHost();
        ApproovService.setRequestPolicy(host.toUpperCase(Locale.ROOT), ApproovRequestPolicy.ALWAYS_PROCEED);
        assertSame(ApproovRequestPolicy.ALWAYS_PROCEED, ApproovService.getRequestPolicy(host));
        assertSame(ApproovRequestPolicy.CLOSE_FAILURE, ApproovService.getRequestPolicy());
        for (String status : network) {
            JSONObject reply = sendWithTokenStatus(status);
            assertEquals(status, "", getHeader(reply, "Approov-Token"));
            assertNotNull(status, getHeader(reply, "Approov-TraceID"));
            assertEquals(status, status, getHeader(reply, "Approov-Status"));
        }
        assertEquals(network.length, sent.get());

        ApproovService.setRequestPolicy(host, null);
        assertSame(ApproovRequestPolicy.CLOSE_FAILURE, ApproovService.getRequestPolicy(host));
        assertTokenFetchAborts("NO_NETWORK", ApproovNetworkException.class, sent);
    }

    /**
     * Every substitution decision, for headers and query parameters, under
     * CLOSE_FAILURE and under the default ALWAYS_PROCEED. SUCCESS substitutes;
     * every other secure string status except UNKNOWN_KEY is written in place of
     * the placeholder and the request proceeds with the token (no request policy
     * fails a request because of a secure string).
     */
    @Test
    public void testCloseFailureSubstitutionDecisions() throws Exception {
        String targetHost = getTargetHost();
        reinitializeService(scenarioJson(uniqueCaseName("close-failure-subst"),
            "\"protectedDomains\": [\"" + targetHost + "\"]," +
            "\"initialSecureStrings\": {\"the-key\": \"the-secret\"}"
        ));
        ApproovService.addSubstitutionHeader("Api-Key", null);
        ApproovService.addSubstitutionQueryParam("api_key");
        AtomicInteger sent = countSentRequests();
        OkHttpClient client = ApproovService.getOkHttpClient();
        Request header = new Request.Builder().url(getTargetURL()).header("Api-Key", "the-key").build();
        Request query = new Request.Builder().url(getTargetURL() + "?api_key=the-key").build();

        for (ApproovRequestPolicy policy : new ApproovRequestPolicy[] {ApproovRequestPolicy.CLOSE_FAILURE, null}) {
            ApproovService.setRequestPolicy(policy);
            assertSame((policy != null) ? policy : ApproovRequestPolicy.ALWAYS_PROCEED,
                ApproovService.getRequestPolicy());

            JSONObject reply = send(client, header);
            assertEquals("the-secret", getHeader(reply, "Api-Key"));
            reply = send(client, query);
            assertTrue(reply.getString("url"), reply.getString("url").contains("api_key=the-secret"));

            // a value that is not a secure string key is left as the app wrote it
            reply = send(client, new Request.Builder().url(getTargetURL()).header("Api-Key", "not-a-key").build());
            assertEquals("not-a-key", getHeader(reply, "Api-Key"));
            assertFalse(getHeader(reply, "Approov-Token").isEmpty());
            reply = send(client, new Request.Builder().url(getTargetURL() + "?api_key=not-a-key").build());
            assertTrue(reply.getString("url"), reply.getString("url").contains("api_key=not-a-key"));

            for (String status : new String[] {"UNKNOWN_KEY", "REJECTED", "NO_APPROOV_SERVICE"}) {
                String expected = "UNKNOWN_KEY".equals(status) ? "the-key" : status;
                setDirective("{\"operation\": \"fetchSecureString\", \"response\": {\"status\": \"" + status + "\"}}");
                reply = send(client, header);
                assertEquals(status + " in place of the placeholder", expected, getHeader(reply, "Api-Key"));
                assertFalse(status + " still carries the token", getHeader(reply, "Approov-Token").isEmpty());
                assertSuccessToken(status, reply);
                setDirective("{\"operation\": \"fetchSecureString\", \"response\": {\"status\": \"" + status + "\"}}");
                reply = send(client, query);
                assertTrue(status + ": " + reply.getString("url"), reply.getString("url").contains("api_key=" + expected));
                assertFalse(status + " still carries the token", getHeader(reply, "Approov-Token").isEmpty());
                assertSuccessToken(status, reply);
            }

            for (String status : new String[] {"NO_NETWORK", "POOR_NETWORK", "UNTRUSTED_NETWORK", "CAPTIVE_PORTAL",
                    "INTERNAL_ERROR", "BAD_URL", "DISABLED"}) {
                int before = sent.get();
                String expected = status;
                setDirective("{\"operation\": \"fetchSecureString\", \"response\": {\"status\": \"" + status + "\"}}");
                reply = send(client, header);
                assertEquals(status + " in place of the placeholder", expected, getHeader(reply, "Api-Key"));
                assertSuccessToken(status, reply);
                setDirective("{\"operation\": \"fetchSecureString\", \"response\": {\"status\": \"" + status + "\"}}");
                reply = send(client, query);
                assertTrue(status + ": " + reply.getString("url"), reply.getString("url").contains("api_key=" + expected));
                assertEquals(status + " proceeds", before + 2, sent.get());
            }
        }
    }

    /**
     * ALWAYS_PROCEED aborts for no status. A failed secure
     * string substitution puts its status in place of the placeholder, the request
     * goes out with the token, and the token header reports the token fetch.
     */
    @Test
    public void testAlwaysProceedNeverAbortsASubstitution() throws Exception {
        String targetHost = getTargetHost();
        reinitializeService(scenarioJson(uniqueCaseName("always-proceed-subst"),
            "\"protectedDomains\": [\"" + targetHost + "\"]," +
            "\"initialSecureStrings\": {\"the-key\": \"the-secret\"}"
        ));
        ApproovService.setRequestPolicy(ApproovRequestPolicy.ALWAYS_PROCEED);
        ApproovService.addSubstitutionHeader("Api-Key", null);
        ApproovService.addSubstitutionQueryParam("api_key");
        OkHttpClient client = ApproovService.getOkHttpClient();
        for (String status : new String[] {"REJECTED", "NO_NETWORK", "POOR_NETWORK", "UNTRUSTED_NETWORK", "CAPTIVE_PORTAL",
                "NO_APPROOV_SERVICE", "INTERNAL_ERROR", "UNKNOWN_KEY"}) {
            setDirective("{\"operation\": \"fetchSecureString\", \"response\": {\"status\": \"" + status + "\"}}");
            String expected = "UNKNOWN_KEY".equals(status) ? "the-key" : status;
            JSONObject reply = send(client, new Request.Builder().url(getTargetURL()).header("Api-Key", "the-key").build());
            assertEquals(status, expected, getHeader(reply, "Api-Key"));
            assertFalse(status, getHeader(reply, "Approov-Token").isEmpty());
            assertSuccessToken(status, reply);
            setDirective("{\"operation\": \"fetchSecureString\", \"response\": {\"status\": \"" + status + "\"}}");
            reply = send(client, new Request.Builder().url(getTargetURL() + "?api_key=the-key").build());
            assertTrue(status, reply.getString("url").contains("api_key=" + expected));
        }
    }

    // ==================================================================================
    // SECTION 4: Pinning Configuration & Scenarios
    // ==================================================================================

    /**
     * Generate Valid Pins / Generate Invalid Pins
     *
     * Verifies that when the SDK provides invalid (dummy) pins, the CertificatePinner
     * rejects the connection. This also implicitly validates that valid pins (default)
     * allow connections to succeed.
     */
    @Test
    public void testPinningIsAppliedCorrectly() throws Exception {
        reinitializeServiceWithTargetHost("");
        String targetHost = getTargetHost();
        
        // Set pinning failure directive BEFORE rebuilding pins
        AttesterProxyController.setNextPinningDirectiveJson("{\"operation\": \"getPins\", \"shouldFail\": true}");
        
        ApproovService.rebuildPins();
        
        // Verify that the CertificatePinner has the dummy pins by checking against an empty cert list
        CertificatePinner pinner = ApproovService.getCertificatePinner();
        try {
            pinner.check(targetHost, new java.util.ArrayList<java.security.cert.Certificate>());
            fail("Expected SSLPeerUnverifiedException due to pinning dummy pins");
        } catch (javax.net.ssl.SSLPeerUnverifiedException e) {
            assertTrue("Exception message should contain dummy pin: " + e.getMessage(),
                e.getMessage().contains("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="));
        }
    }

    /**
     * Accept Any Pins
     *
     * The SDK provides no specific pins for the API and suppresses the wildcard
     * fallback pins, allowing the connection to succeed without pinning validation.
     */
    @Test
    public void testPinningAcceptAny() throws Exception {
        reinitializeServiceWithTargetHost("");
        
        AttesterProxyController.setNextPinningDirectiveJson("{\"operation\": \"getPins\", \"acceptAny\": true}");
        
        OkHttpClient client = ApproovService.getOkHttpClient();
        Request request = new Request.Builder().url(getTargetURL()).get().build();
        
        try (Response response = client.newCall(request).execute()) {
            assertEquals(200, response.code());
        }
    }

    /**
     * Dynamic Pinning Updates
     *
     * When pins are updated dynamically to an invalid state via rebuildPins(),
     * subsequent requests on the same client should fail with a pinning error.
     */
    @Test
    public void testDynamicPinningUpdate() throws Exception {
        reinitializeServiceWithTargetHost("");
        OkHttpClient client = ApproovService.getOkHttpClient();
        Request request = new Request.Builder().url(getTargetURL()).build();
        
        // 1. Success case (default pins are valid)
        try (Response response = client.newCall(request).execute()) {
            assertEquals(200, response.code());
        }
        
        // 2. Update pins to invalid state
        AttesterProxyController.setNextPinningDirectiveJson("{\"operation\": \"getPins\", \"shouldFail\": true}");
        ApproovService.rebuildPins();
        
        // 3. Failure case (same client, same host, now should fail)
        try {
            client.newCall(request).execute();
            fail("Expected pinning failure after dynamic update");
        } catch (IOException e) {
            // Expected
        }
    }

    /**
     * Dynamic Pinning Updates (isForceApplyPins): the SDK can ask for the
     * current pins to be applied without a
     * configuration change. The pins are rebuilt even though the pinner already
     * holds pins (so the empty-pinner rebuild in the pinning interceptor does not
     * apply), the request is checked against the rebuilt pins, and there is no new
     * configuration to acknowledge with fetchConfig.
     */
    @Test
    public void testForceApplyPinsRebuildsPinsWithoutConfigChange() throws Exception {
        // the default case pins the target host with the managed trust roots, so the
        // pinner is not empty
        assertFalse(ApproovService.getCertificatePinner().getPins().isEmpty());
        RecordingSdk sdk = RecordingSdk.install();
        OkHttpClient client = ApproovService.getOkHttpClient();
        Request request = new Request.Builder().url(getTargetURL()).get().build();

        // the next pins the SDK provides are dummy pins that the target host fails
        AttesterProxyController.setNextPinningDirectiveJson("{\"operation\": \"getPins\", \"shouldFail\": true}");
        setDirective("{\"operation\": \"fetchApproovToken\", \"response\": {\"status\": \"SUCCESS\"," +
            " \"configChanged\": false, \"forceApplyPins\": true}}");
        try (Response response = client.newCall(request).execute()) {
            fail("Expected a pinning failure against the force-applied pins, got " + response.code());
        } catch (javax.net.ssl.SSLPeerUnverifiedException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="));
        }
        assertEquals(1, sdk.count("getPins"));
        assertEquals(0, sdk.count("fetchConfig"));
    }

    /**
     * Dynamic Pinning Updates: a configuration change that also sets
     * isForceApplyPins acknowledges the configuration with fetchConfig and rebuilds
     * the pins once.
     */
    @Test
    public void testConfigChangeWithForceApplyPinsRebuildsPinsOnce() throws Exception {
        RecordingSdk sdk = RecordingSdk.install();
        OkHttpClient client = ApproovService.getOkHttpClient();
        Request request = new Request.Builder().url(getTargetURL()).get().build();

        setDirective("{\"operation\": \"fetchApproovToken\", \"response\": {\"status\": \"SUCCESS\"," +
            " \"configChanged\": true, \"forceApplyPins\": true}}");
        try (Response response = client.newCall(request).execute()) {
            assertEquals(200, response.code());
        }
        assertEquals(1, sdk.count("getPins"));
        assertEquals(1, sdk.count("fetchConfig"));
    }

    /**
     * Dynamic Pinning Updates: with neither isConfigChanged nor isForceApplyPins
     * set, the pins already held are kept: the SDK is not asked for pins and the
     * pending dummy pins are never applied.
     */
    @Test
    public void testNoConfigChangeOrForceApplyPinsKeepsPins() throws Exception {
        assertFalse(ApproovService.getCertificatePinner().getPins().isEmpty());
        RecordingSdk sdk = RecordingSdk.install();
        OkHttpClient client = ApproovService.getOkHttpClient();
        Request request = new Request.Builder().url(getTargetURL()).get().build();

        AttesterProxyController.setNextPinningDirectiveJson("{\"operation\": \"getPins\", \"shouldFail\": true}");
        setDirective("{\"operation\": \"fetchApproovToken\", \"response\": {\"status\": \"SUCCESS\"," +
            " \"configChanged\": false, \"forceApplyPins\": false}}");
        try (Response response = client.newCall(request).execute()) {
            assertEquals(200, response.code());
        }
        assertEquals(0, sdk.count("getPins"));
        assertEquals(0, sdk.count("fetchConfig"));
    }

    // ==================================================================================
    // SECTION 5: Message Signing
    // ==================================================================================

    /**
     * Guard the out-of-the-box signing state so that a change of default cannot
     * ship unreviewed. Message signing is on by default: every protected request
     * carries the install (ecdsa-p256-sha256) and the account (hmac-sha256)
     * signatures as two members of one Signature and one Signature-Input header.
     * setMessageSigningEnabled(false) sends the request unsigned, with its token.
     */
    @Test
    public void testMessageSigningIsOnByDefaultAndTheSwitchTurnsItOff() throws Exception {
        reinitializeServiceWithTargetHost("");
        assertTrue(ApproovService.isMessageSigningEnabled());

        OkHttpClient client = ApproovService.getOkHttpClient();
        Request request = new Request.Builder().url(getTargetURL()).get().build();
        JSONObject reply = send(client, request);
        assertSuccessToken(reply);
        assertBothSignatures(reply);

        ApproovService.setMessageSigningEnabled(false);
        assertFalse(ApproovService.isMessageSigningEnabled());
        reply = send(client, request);
        assertSuccessToken(reply);
        assertNull(getHeader(reply, "Signature"));
        assertNull(getHeader(reply, "Signature-Input"));

        ApproovService.setMessageSigningEnabled(true);
        assertBothSignatures(send(client, request));
    }

    /**
     * Message signing does not depend on the request policy. Under both policies a
     * successful request is signed, and under ALWAYS_PROCEED a request that
     * proceeds after a failed fetch is signed over its empty token header. A header
     * that an app network interceptor adds is covered by the signature, as that
     * interceptor runs before the Approov interceptor.
     */
    @Test
    public void testMessageSigningIsIndependentOfTheRequestPolicy() throws Exception {
        reinitializeServiceWithTargetHost("");
        OkHttpClient client = ApproovService.getOkHttpClient();
        Request request = new Request.Builder().url(getTargetURL()).get().build();

        for (ApproovRequestPolicy policy : ApproovRequestPolicy.values()) {
            ApproovService.setRequestPolicy(policy);
            JSONObject reply = send(client, request);
            assertSuccessToken(policy.toString(), reply);
            assertBothSignatures(reply);
        }

        // signing with the ALWAYS_PROCEED request policy
        TestSigning.installAlwaysProceed();
        setDirective("{\"operation\": \"fetchApproovToken\", \"response\": {\"status\": \"NO_NETWORK\"}}");
        JSONObject failed = send(client, request);
        assertEquals("", getHeader(failed, "Approov-Token"));
        assertSignedOnAFailure(failed);
        assertTrue(getHeader(failed, "Signature-Input").contains("\"approov-token\""));

        // an app network interceptor adds a covered header before the Approov interceptor signs
        ApproovService.setOkHttpClientBuilder(new OkHttpClient.Builder().addNetworkInterceptor(chain ->
            chain.proceed(chain.request().newBuilder().header("Authorization", "Bearer from-app").build())));
        JSONObject reply = send(ApproovService.getOkHttpClient(), request);
        assertBothSignatures(reply);
        assertEquals("Bearer from-app", getHeader(reply, "Authorization"));
        String signatureInput = getHeader(reply, "Signature-Input");
        assertTrue("the app's header is signed: " + signatureInput, signatureInput.contains("\"authorization\""));
    }

    /**
     * initialize() keeps the message signing switch, so that a protected request
     * stays unsigned after it until the app turns signing on again.
     */
    @Test
    public void testInitializeKeepsTheMessageSigningSwitch() throws Exception {
        reinitializeServiceWithTargetHost("");
        Request request = new Request.Builder().url(getTargetURL()).get().build();
        ApproovService.setMessageSigningEnabled(false);
        JSONObject reply = send(ApproovService.getOkHttpClient(), request);
        assertSuccessToken(reply);
        assertNull(getHeader(reply, "Signature"));
        assertNull(getHeader(reply, "Signature-Input"));

        ApproovService.initialize(context, validInitialConfig);
        assertFalse(ApproovService.isMessageSigningEnabled());
        reply = send(ApproovService.getOkHttpClient(), request);
        assertSuccessToken(reply);
        assertNull(getHeader(reply, "Signature"));
        ApproovService.setMessageSigningEnabled(true);
        reply = send(ApproovService.getOkHttpClient(), request);
        assertBothSignatures(reply);
    }

    /**
     * When one of the two signatures cannot be produced the request proceeds with
     * the other, rather than unsigned or failed.
     */
    @Test
    public void testBothSigningFallsBackToAccountWhenInstallKeyUnavailable() throws Exception {
        String targetHost = getTargetHost();
        reinitializeService(scenarioJson(uniqueCaseName("no-install-key-default"),
            "\"protectedDomains\": [\"" + targetHost + "\"]," +
            "\"simulateInstallKeyFailure\": true"));
        TestSigning.install();

        OkHttpClient client = ApproovService.getOkHttpClient();
        Request request = new Request.Builder().url(getTargetURL()).get().build();
        try (Response response = client.newCall(request).execute()) {
            assertEquals(200, response.code());
            JSONObject reply = new JSONObject(response.body().string());
            String signature = getHeader(reply, "Signature");
            assertNotNull(signature);
            assertTrue(signature, signature.startsWith("account=:"));
            assertFalse(signature, signature.contains("install="));
            String signatureInput = getHeader(reply, "Signature-Input");
            assertTrue(signatureInput, signatureInput.startsWith("account=("));
            assertFalse(signatureInput, signatureInput.contains("install="));
        }
    }

    /**
     * Install Signature Success / Single Signature Application
     * Unprotected Request Processing
     *
     * Message signing adds the install signature (install=...) as the first member
     * of the signature headers, only once per request. Unprotected requests receive
     * no signature headers.
     */
    @Test
    public void testUpdateRequestInstallMessageSigningAddsSignatureHeaders() throws Exception {
        reinitializeServiceWithTargetHost("");
        TestSigning.install();
 
        OkHttpClient client = ApproovService.getOkHttpClient();
        Request request = new Request.Builder().url(getTargetURL()).get().build();
        try (Response response = client.newCall(request).execute()) {
            JSONObject reply = new JSONObject(response.body().string());
            
            assertNotNull(getHeader(reply, "Approov-Token"));
            String signatureInput = getHeader(reply, "Signature-Input");
            assertNotNull(signatureInput);
            assertTrue(signatureInput, signatureInput.startsWith("install=("));
            assertTrue(signatureInput, signatureInput.contains("alg=\"ecdsa-p256-sha256\""));
            assertEquals(signatureInput, signatureInput.indexOf("install="), signatureInput.lastIndexOf("install="));
            
            String signature = getHeader(reply, "Signature");
            assertNotNull(signature);
            assertTrue(signature, signature.startsWith("install=:"));
            assertTrue(signature, signature.endsWith(":"));
            assertFalse(signature, signature.contains("\""));
            assertEquals(signature, signature.indexOf("install="), signature.lastIndexOf("install="));
        }
        
        Request unprotectedRequest = new Request.Builder().url(getNotInApproovURL()).get().build();
        try (Response response = client.newCall(unprotectedRequest).execute()) {
            JSONObject reply = new JSONObject(response.body().string());
            assertNull(getHeader(reply, "Approov-Token"));
            assertNull(getHeader(reply, "Signature"));
            assertNull(getHeader(reply, "Signature-Input"));
        }
    }

    /**
     * Account Message Signing
     *
     * Message signing adds the account signature (account=...) as the second
     * member of the signature headers, over the same covered components as the
     * install signature.
     */
    @Test
    public void testUpdateRequestAccountMessageSigningAddsSignatureHeaders() throws Exception {
        reinitializeServiceWithTargetHost("");
        TestSigning.install();
 
        OkHttpClient client = ApproovService.getOkHttpClient();
        Request request = new Request.Builder().url(getTargetURL()).get().build();
        try (Response response = client.newCall(request).execute()) {
            JSONObject reply = new JSONObject(response.body().string());
            
            assertNotNull(getHeader(reply, "Approov-Token"));
            String signatureInput = getHeader(reply, "Signature-Input");
            assertNotNull(signatureInput);
            int account = signatureInput.indexOf(", account=(");
            assertTrue(signatureInput, account > 0);
            assertTrue(signatureInput, signatureInput.substring(account).contains("alg=\"hmac-sha256\""));
            // both members cover the same components
            String installComponents = signatureInput.substring(signatureInput.indexOf('(') + 1,
                signatureInput.indexOf(')'));
            String accountComponents = signatureInput.substring(signatureInput.indexOf('(', account) + 1,
                signatureInput.indexOf(')', account));
            assertEquals(installComponents, accountComponents);
            
            String signature = getHeader(reply, "Signature");
            assertNotNull(signature);
            assertTrue(signature, signature.contains(", account=:"));
            assertTrue(signature, signature.endsWith(":"));
            assertFalse(signature, signature.contains("\""));
            assertEquals(signature, signature.indexOf("account="), signature.lastIndexOf("account="));
        }
    }

    /**
     * Install Key Generation Failure / Signing Failure Fallback
     *
     * The install message signature fails if key pair generation fails, and the
     * request goes with the account signature only. If the account signature is
     * not available either, no signature headers are added, but the request
     * proceeds with a token: signing never fails a request.
     */
    @Test
    public void testInstallMessageSigningFailsGracefullyIfKeyGenerationFails() throws Exception {
        String targetHost = getTargetHost();
        String body = "\"protectedDomains\": [\"" + targetHost + "\"]," +
                       "\"simulateInstallKeyFailure\": true";
        reinitializeService(scenarioJson(uniqueCaseName("no-install-key"), body));
        TestSigning.install();

        OkHttpClient client = ApproovService.getOkHttpClient();
        Request request = new Request.Builder().url(getTargetURL()).get().build();
        try (Response response = client.newCall(request).execute()) {
            assertEquals(200, response.code());
            JSONObject reply = new JSONObject(response.body().string());
            assertNotNull(getHeader(reply, "Approov-Token"));
            assertTrue(getHeader(reply, "Signature"), getHeader(reply, "Signature").startsWith("account=:"));
            assertFalse(getHeader(reply, "Signature-Input"), getHeader(reply, "Signature-Input").contains("install="));
        }

        // the account signature is not available either
        RecordingSdk.install(new RecordingSdk() {
            @Override
            public String getAccountMessageSignature(String message) {
                calls.add("getAccountMessageSignature");
                return null;
            }
        });
        try (Response response = client.newCall(request).execute()) {
            assertEquals(200, response.code());
            JSONObject reply = new JSONObject(response.body().string());
            assertNotNull(getHeader(reply, "Approov-Token"));
            assertNull(getHeader(reply, "Signature"));
            assertNull(getHeader(reply, "Signature-Input"));
        }
    }

    /**
     * Digest Body Application
     *
     * The body digest (Content-Digest) is added and covered by the signatures for
     * POST, PUT, and PATCH requests whose body is repeatable with a known length.
     */
    @Test
    public void testDigestBodyAppendedForPOSTPUTPATCHRequests() throws Exception {
        reinitializeServiceWithTargetHost("");
        TestSigning.install();

        String[] methods = {"POST", "PUT", "PATCH"};
        for (String method : methods) {
            OkHttpClient client = ApproovService.getOkHttpClient();
            RequestBody reqBody = RequestBody.create(MediaType.parse("application/json"), "{\"test\": 1}");
            Request request = new Request.Builder()
                .url(getTargetURL())
                .method(method, reqBody)
                .build();
            
            try (Response response = client.newCall(request).execute()) {
                assertEquals(200, response.code());
                JSONObject reply = new JSONObject(response.body().string());
                
                assertNotNull(getHeader(reply, "Approov-Token"));
                String sigInput = getHeader(reply, "Signature-Input");
                assertNotNull("Missing Signature-Input for " + method, sigInput);
                assertTrue(sigInput, sigInput.contains("content-digest"));
                String digest = getHeader(reply, "Content-Digest");
                assertNotNull("Missing Content-Digest for " + method, digest);
                assertTrue(digest, digest.startsWith("sha-256=:"));
            }
        }
    }

    // ==================================================================================
    // SECTION 6: Secure Strings & Custom JWT
    // ==================================================================================

    /**
     * Valid Secure String Key
     *
     * Fetch a secure string using a valid key returns the expected value.
     */
    @Test
    public void testFetchSecureStringReturnsConfiguredValue() throws ApproovException {
        setDirective("{" +
            "  \"operation\": \"fetchSecureString\"," +
            "  \"response\": {" +
            "    \"status\": \"SUCCESS\"," +
            "    \"secureString\": \"mini-secret\"" +
            "  }" +
            "}");
 
        String secureString = ApproovService.fetchSecureString("api-key", null);
        assertEquals("mini-secret", secureString);
    }

    /**
     * Non-existent Secure String Key
     *
     * Fetch a secure string using a non-existent key throws
     * ApproovFetchStatusException with the UNKNOWN_KEY status.
     */
    @Test
    public void testFetchSecureStringThrowsForUnknownKey() throws ApproovException {
        setDirective("{" +
            "  \"operation\": \"fetchSecureString\"," +
            "  \"response\": {" +
            "    \"status\": \"UNKNOWN_KEY\"" +
            "  }" +
            "}");
 
        try {
            String secureString = ApproovService.fetchSecureString("missing-key", null);
            fail("Expected ApproovFetchStatusException, got " + secureString);
        } catch (ApproovFetchStatusException e) {
            assertSame(e.toString(), ApproovFetchStatusException.class, e.getClass());
            assertEquals(Approov.TokenFetchStatus.UNKNOWN_KEY, e.getTokenFetchStatus());
            assertEquals("fetchSecureString lookup for missing-key: UNKNOWN_KEY", e.getMessage());
        }
    }

    /**
     * Empty Secure String Key
     *
     * Fetch a secure string using an empty key throws an exception.
     */
    @Test
    public void testFetchSecureStringEmptyKeyThrowsException() {
        try {
            ApproovService.fetchSecureString("", null);
            fail("Expected ApproovException");
        } catch (ApproovException e) {
            // SDK validates key length: "Approov secure string key must be between 1 and 64 characters"
            assertTrue("Expected key validation message: " + e.getMessage(),
                e.getMessage().contains("1 and 64") || e.getMessage().toUpperCase().contains("BAD_KEY"));
        }
    }

    /**
     * Nil Secure String Key
     *
     * Fetch a secure string using a null key throws an exception.
     */
    @Test
    public void testFetchSecureStringNilKeyThrowsException() {
        try {
            ApproovService.fetchSecureString(null, null);
            fail("Expected ApproovException or IllegalArgumentException");
        } catch (ApproovException e) {
            // SDK wraps IllegalArgumentException("Approov key cannot be null")
            assertTrue("Expected null-related message: " + e.getMessage(),
                e.getMessage().toLowerCase().contains("null"));
        } catch (IllegalArgumentException e) {
            // SDK may throw directly before service layer catches it
            assertTrue("Expected null-related message: " + e.getMessage(),
                e.getMessage().toLowerCase().contains("null"));
        }
    }

    /**
     * Custom JWT Fetch
     *
     * Fetching a Custom JWT should accurately return the marshaled payload as a token.
     */
    @Test
    public void testFetchCustomJWTReturnsSignedJWT() throws Exception {
        String jwt = ApproovService.fetchCustomJWT("{\"role\":\"tester\"}");
        assertNotNull(jwt);
        JSONObject payload = decodeJWTBody(jwt);
 
        assertEquals("tester", payload.getString("role"));
        assertFalse(payload.has("exp"));
        assertFalse(payload.has("did"));
    }

    /**
     * Custom JWT Fetch (18KB payload)
     *
     * Fetching a Custom JWT with an 18KB JSON payload should work correctly.
     */
    @Test
    public void testFetchCustomJWT18KBPayload() throws Exception {
        StringBuilder sb = new StringBuilder(18 * 1024);
        for (int i = 0; i < 18 * 1024; i++) {
            sb.append("A");
        }
        String largePayload = sb.toString();
        
        JSONObject payloadStruct = new JSONObject();
        payloadStruct.put("data", largePayload);
        
        String jwt = ApproovService.fetchCustomJWT(payloadStruct.toString());
        assertNotNull(jwt);
        JSONObject payloadMap = decodeJWTBody(jwt);
        assertEquals(largePayload, payloadMap.getString("data"));
    }

    /**
     * Custom JWT Fetch (disabled)
     *
     * Fetching a Custom JWT when the feature is disabled throws an exception.
     */
    @Test
    public void testFetchCustomJWTDisabledThrowsFetchStatusException() throws Exception {
        reinitializeService(scenarioJson(uniqueCaseName("custom-jwt-disabled"),
            "\"customJWTEnabled\": false"
        ));

        try {
            ApproovService.fetchCustomJWT("{\"role\":\"tester\"}");
            fail("Expected ApproovFetchStatusException");
        } catch (ApproovFetchStatusException e) {
            assertTrue(e.getMessage().contains("fetchCustomJWT: DISABLED"));
        }
    }

    /**
     * Custom JWT Fetch (malformed JSON)
     *
     * Fetching a Custom JWT with a malformed JSON string throws an exception.
     */
    @Test
    public void testFetchCustomJWTBadPayloadThrowsApproovException() throws Exception {
        try {
            ApproovService.fetchCustomJWT("not-json");
            fail("Expected ApproovException");
        } catch (ApproovException e) {
            // Should throw due to IllegalArgumentException from SDK
        }
    }

    // ==================================================================================
    // Request held before transmission
    // ==================================================================================

    // counts how many times protection was applied, and the request signed, for a
    // request: each signed attempt asks the SDK once for each signature
    private static int installSignatures(RecordingSdk sdk) {
        return sdk.count("getInstallMessageSignature");
    }

    /**
     * A request that is held before transmission (simulated by advancing the
     * elapsed realtime clock in a network interceptor that runs before the Approov
     * interceptor) is processed once, at send time: it is signed once and the
     * transmitted request carries exactly one token and one set of signature
     * headers.
     */
    @Test
    public void testHeldRequestIsProcessedOnceAtSendTime() throws Exception {
        reinitializeServiceWithTargetHost("");
        TestSigning.install();
        RecordingSdk sdk = RecordingSdk.install();

        // simulate a device suspend between protection and transmission on the
        // first network attempt only
        AtomicInteger attempts = new AtomicInteger();
        okhttp3.Interceptor hold = chain -> {
                if (attempts.getAndIncrement() == 0)
                    ShadowSystemClock.advanceBy(Duration.ofSeconds(10));
                return chain.proceed(chain.request());
            };

        OkHttpClient client = clientHeldBy(hold);
        Request request = new Request.Builder().url(getTargetURL()).get().build();
        try (Response response = client.newCall(request).execute()) {
            JSONObject reply = new JSONObject(response.body().string());

            // protection was applied once, after the hold
            assertEquals(1, installSignatures(sdk));
            assertEquals(1, sdk.count("getAccountMessageSignature"));

            // the transmitted request carries a token and exactly one set of signatures
            assertNotNull(getHeader(reply, "Approov-Token"));
            assertBothSignatures(reply);
            String signature = getHeader(reply, "Signature");
            assertEquals(signature.indexOf("install="), signature.lastIndexOf("install="));
            String signatureInput = getHeader(reply, "Signature-Input");
            assertEquals(signatureInput.indexOf("install="), signatureInput.lastIndexOf("install="));
        }
    }

    /**
     * A request that is transmitted promptly is processed once, and so is a held
     * request: the hold adds no second processing.
     */
    @Test
    public void testPromptAndHeldRequestsAreEachProcessedOnce() throws Exception {
        reinitializeServiceWithTargetHost("");
        TestSigning.install();
        RecordingSdk sdk = RecordingSdk.install();

        // a request that is transmitted promptly is not reprocessed
        OkHttpClient client = ApproovService.getOkHttpClient();
        Request request = new Request.Builder().url(getTargetURL()).get().build();
        try (Response response = client.newCall(request).execute()) {
            assertEquals(200, response.code());
            assertEquals(1, installSignatures(sdk));
        }

        // a held request is processed once more, not twice
        AtomicInteger attempts = new AtomicInteger();
        OkHttpClient.Builder builder = new OkHttpClient.Builder()
            .addNetworkInterceptor(chain -> {
                if (attempts.getAndIncrement() == 0)
                    ShadowSystemClock.advanceBy(Duration.ofSeconds(10));
                return chain.proceed(chain.request());
            });
        ApproovService.setOkHttpClientBuilder(builder);
        client = ApproovService.getOkHttpClient();
        try (Response response = client.newCall(request).execute()) {
            assertEquals(200, response.code());
            assertEquals(2, installSignatures(sdk));
        }
    }

    // ==================================================================================
    // Regression tests: held request, redirect, retry and pin rebuild behaviour
    // ==================================================================================

    /**
     * Control: a held request whose fetch fails is sent under ALWAYS_PROCEED with
     * an empty token header and one set of signatures over that empty token header.
     */
    @Test
    public void testHeldRequestFetchFailureIsOnWire() throws Exception {
        reinitializeServiceWithTargetHost("");
        TestSigning.installAlwaysProceed();
        okhttp3.Interceptor hold = chain -> {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(10));
            setDirective("{\"operation\":\"fetchApproovToken\",\"response\":{\"status\":\"NO_NETWORK\"}}");
            return chain.proceed(chain.request());
        };
        try (Response response = clientHeldBy(hold).newCall(new Request.Builder().url(getTargetURL()).build()).execute()) {
            JSONObject reply = new JSONObject(response.body().string());
            assertEquals("", getHeader(reply, "Approov-Token"));
            assertEquals("NO_NETWORK", getHeader(reply, "Approov-Status"));
            assertSignedOnAFailure(reply);
            String signatureInput = getHeader(reply, "Signature-Input");
            assertTrue(signatureInput, signatureInput.contains("\"approov-token\""));
            assertEquals("one signature", signatureInput.indexOf("install="),
                signatureInput.lastIndexOf("install="));
        }
    }

    /**
     * A held request whose fetch says the URL is a secrets-only API
     * (UNPROTECTED_URL) is sent with no token, trace header or signature.
     */
    @Test
    public void testHeldUnprotectedRequestHasNoApproovHeadersOnWire() throws Exception {
        reinitializeServiceWithTargetHost("");
        TestSigning.install();
        okhttp3.Interceptor hold = chain -> {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(10));
            setDirective("{\"operation\":\"fetchApproovToken\",\"response\":{\"status\":\"UNPROTECTED_URL\"}}");
            return chain.proceed(chain.request());
        };
        try (Response response = clientHeldBy(hold).newCall(new Request.Builder().url(getTargetURL()).build()).execute()) {
            JSONObject reply = new JSONObject(response.body().string());
            assertNull("No token for UNPROTECTED_URL", getHeader(reply, "Approov-Token"));
            assertNull(getHeader(reply, "Approov-TraceID"));
            assertNull(getHeader(reply, "Signature"));
        }
    }

    /**
     * A redirect from a protected host to one not added to Approov must not carry
     * the protected host's token, trace ID or signatures.
     */
    @Test
    public void testRedirectToHostNotInApproovRemovesProtectionOnWire() throws Exception {
        reinitializeServiceWithTargetHost("");
        TestSigning.install();
        AtomicInteger attempts = new AtomicInteger();
        ApproovService.setOkHttpClientBuilder(new OkHttpClient.Builder().addNetworkInterceptor(chain -> {
            Response response = chain.proceed(chain.request());
            if (attempts.getAndIncrement() == 0) {
                return response.newBuilder().code(302).message("Found")
                    .header("Location", getNotInApproovURL()).build();
            }
            return response;
        }));
        try (Response response = ApproovService.getOkHttpClient().newCall(new Request.Builder().url(getTargetURL()).build()).execute()) {
            assertEquals(2, attempts.get());
            JSONObject reply = new JSONObject(response.body().string());
            assertNull("Unprotected redirect received protected origin token", getHeader(reply, "Approov-Token"));
            assertNull(getHeader(reply, "Approov-TraceID"));
            assertNull(getHeader(reply, "Signature"));
        }
    }

    /**
     * A redirect to another path on the protected host is
     * re-protected for the new URL, with signatures regenerated over the new target.
     */
    @Test
    public void testRedirectWithinProtectedHostReprotectsForNewURL() throws Exception {
        reinitializeServiceWithTargetHost("");
        TestSigning.install();
        AtomicInteger attempts = new AtomicInteger();
        ApproovService.setOkHttpClientBuilder(new OkHttpClient.Builder().addNetworkInterceptor(chain -> {
            Response response = chain.proceed(chain.request());
            if (attempts.getAndIncrement() == 0) {
                return response.newBuilder().code(302).message("Found")
                    .header("Location", getTargetURL() + "/redirected").build();
            }
            return response;
        }));
        try (Response response = ApproovService.getOkHttpClient().newCall(new Request.Builder().url(getTargetURL()).build()).execute()) {
            assertEquals(2, attempts.get());
            JSONObject reply = new JSONObject(response.body().string());
            assertTrue(reply.getString("url").endsWith("/redirected"));
            String token = getHeader(reply, "Approov-Token");
            assertNotNull(token);
            assertFalse(token.isEmpty());
            assertSuccessToken(reply);
            assertNotNull(getHeader(reply, "Signature"));
            // one set of signature members, not the original plus a new one
            String signature = getHeader(reply, "Signature");
            assertEquals(signature.indexOf("install="), signature.lastIndexOf("install="));
        }
    }

    /**
     * A retry that reuses the original request object is processed again, with a
     * new fetch, and does not carry the headers of the first attempt: its status
     * header carries the status of its own fetch.
     */
    @Test
    public void testRetryOfOriginalRequestIsProcessedAgain() throws Exception {
        reinitializeServiceWithTargetHost("");
        // under ALWAYS_PROCEED the failure is visible as the status in the status header
        ApproovService.setRequestPolicy(ApproovRequestPolicy.ALWAYS_PROCEED);
        AtomicInteger attempts = new AtomicInteger();
        okhttp3.Interceptor hold = chain -> {
            if (attempts.getAndIncrement() == 0) {
                ShadowSystemClock.advanceBy(Duration.ofSeconds(10));
                setDirective("{\"operation\":\"fetchApproovToken\",\"response\":{\"status\":\"NO_NETWORK\"}}");
            } else {
                setDirective("{\"operation\":\"fetchApproovToken\",\"response\":{\"status\":\"POOR_NETWORK\"}}");
            }
            return chain.proceed(chain.request());
        };
        // RetryAndFollowUpInterceptor reuses its original Request after a recoverable
        // IOException; this application interceptor, appended after token processing,
        // repeats the same request object to exercise the same ownership problem
        OkHttpClient client = clientHeldBy(hold).newBuilder().addInterceptor(chain -> {
            try (Response first = chain.proceed(chain.request())) {
                try {
                    JSONObject reply = new JSONObject(first.body().string());
                    assertEquals("", getHeader(reply, "Approov-Token"));
                    assertEquals("NO_NETWORK", getHeader(reply, "Approov-Status"));
                } catch (Exception e) {
                    throw new IOException(e);
                }
            }
            return chain.proceed(chain.request());
        }).build();
        try (Response response = client.newCall(new Request.Builder().url(getTargetURL()).build()).execute()) {
            assertEquals(2, attempts.get());
            JSONObject reply = new JSONObject(response.body().string());
            assertEquals("", getHeader(reply, "Approov-Token"));
            assertEquals("Retry must use its own fetch status", "POOR_NETWORK", getHeader(reply, "Approov-Status"));
        }
    }

    /**
     * A pin rebuild that lands while a request is being checked against
     * the old pins applies to the next request.
     */
    @Test
    public void testPinUpdateDuringCheckAppliesToNextRequest() throws Exception {
        reinitializeServiceWithTargetHost("");
        java.security.cert.Certificate peer;
        try (Response response = new OkHttpClient().newCall(new Request.Builder().url(getTargetURL()).build()).execute()) {
            peer = response.handshake().peerCertificates().get(0);
        }
        CertificatePinner valid = new CertificatePinner.Builder().add(getTargetHost(), CertificatePinner.pin(peer)).build();
        AtomicInteger reads = new AtomicInteger();
        ApproovPinningInterceptor interceptor = new ApproovPinningInterceptor() {
            @Override synchronized CertificatePinner getCertificatePinner() {
                CertificatePinner snapshot = super.getCertificatePinner();
                if (reads.incrementAndGet() == 2) {
                    // inject the interleaving: another dispatcher finishes a config change
                    // rebuild after this request obtains its old pinner, before this request
                    // completes its check
                    AttesterProxyController.setNextPinningDirectiveJson("{\"operation\":\"getPins\",\"shouldFail\":true}");
                    try {
                        buildPins();
                    } catch (ApproovException e) {
                        throw new AssertionError(e);
                    }
                }
                return snapshot;
            }
        };
        java.lang.reflect.Field pinnerField = ApproovPinningInterceptor.class.getDeclaredField("certificatePinner");
        pinnerField.setAccessible(true);
        pinnerField.set(interceptor, valid);
        OkHttpClient client = new OkHttpClient.Builder().addNetworkInterceptor(interceptor).build();
        Request request = new Request.Builder().url(getTargetURL()).build();
        try (Response response = client.newCall(request).execute()) {
            assertEquals(200, response.code());
        }
        assertTrue(interceptor.getCertificatePinner().getPins().toString().contains("AAAAAAAA"));
        try (Response response = client.newCall(request).execute()) {
            fail("Request succeeded after pins rotated to a nonmatching pin");
        } catch (javax.net.ssl.SSLPeerUnverifiedException expected) {
            // the new pin generation is enforced on the next request
        }
    }

    /**
     * A 303 to the same URL turns a POST into a GET. The followup
     * is reprotected so that its signature covers the new method rather than POST.
     */
    @Test
    public void testSameURL303ReprotectsForTheNewMethod() throws Exception {
        reinitializeServiceWithTargetHost("");
        TestSigning.install();
        AtomicInteger attempts = new AtomicInteger();
        ApproovService.setOkHttpClientBuilder(new OkHttpClient.Builder().addNetworkInterceptor(chain -> {
            Response response = chain.proceed(chain.request());
            if (attempts.getAndIncrement() == 0)
                return response.newBuilder().code(303).message("See Other").header("Location", getTargetURL()).build();
            return response;
        }));
        RequestBody body = RequestBody.create("{\"a\":1}", MediaType.parse("application/json"));
        Request request = new Request.Builder().url(getTargetURL()).post(body).build();
        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            assertEquals(2, attempts.get());
            JSONObject reply = new JSONObject(response.body().string());
            assertEquals("GET", reply.getString("method"));
            assertSuccessToken(reply);
            // the POST attempt carried a Content-Digest; a signature regenerated for the GET
            // does not cover one and the header is gone with the body
            assertNull(getHeader(reply, "Content-Digest"));
            String signatureInput = getHeader(reply, "Signature-Input");
            assertNotNull(signatureInput);
            assertFalse(signatureInput, signatureInput.contains("content-digest"));
            assertEquals(signatureInput.indexOf("install="), signatureInput.lastIndexOf("install="));
        }
    }

    /**
     * A secure string with surrounding whitespace is stored
     * trimmed by OkHttp; stripping must still recognise the header as one this layer
     * installed and restore the placeholder before a redirect to a host not added to Approov.
     */
    @Test
    public void testWhitespaceSecretIsRestoredBeforeRedirectToHostNotInApproov() throws Exception {
        String targetHost = getTargetHost();
        reinitializeService(scenarioJson(uniqueCaseName("padded-secret"),
            "\"protectedDomains\": [\"" + targetHost + "\"]," +
            "\"initialSecureStrings\": {\"header-key\": \"  padded-secret  \"}"
        ));
        TestSigning.install();
        ApproovService.addSubstitutionHeader("Api-Key", null);
        AtomicInteger attempts = new AtomicInteger();
        ApproovService.setOkHttpClientBuilder(new OkHttpClient.Builder().addNetworkInterceptor(chain -> {
            Response response = chain.proceed(chain.request());
            if (attempts.getAndIncrement() == 0)
                return response.newBuilder().code(302).message("Found").header("Location", getNotInApproovURL()).build();
            return response;
        }));
        Request request = new Request.Builder().url(getTargetURL()).header("Api-Key", "header-key").build();
        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            assertEquals(2, attempts.get());
            JSONObject reply = new JSONObject(response.body().string());
            assertEquals("header-key", getHeader(reply, "Api-Key"));
            assertNull(getHeader(reply, "Approov-Token"));
            assertNull(getHeader(reply, "Signature"));
        }
    }

    /**
     * An OkHttp Authenticator retrying a 401 immediately with a
     * new Authorization header changes a covered component; the retry is reprotected
     * and signed over the new value rather than sent with the previous signature.
     */
    @Test
    public void testAuthenticatorRetryIsResignedOverNewAuthorization() throws Exception {
        reinitializeServiceWithTargetHost("");
        TestSigning.install();
        List<String> signatures = new ArrayList<>();
        List<String> authorizations = new ArrayList<>();
        AtomicInteger attempts = new AtomicInteger();
        ApproovService.setOkHttpClientBuilder(new OkHttpClient.Builder()
            .addNetworkInterceptor(chain -> {
                authorizations.add(chain.request().header("Authorization"));
                Response response = chain.proceed(chain.request());
                // this interceptor runs before Approov's, so the signature shows on the sent request
                signatures.add(response.request().header("Signature"));
                if (attempts.getAndIncrement() == 0)
                    return response.newBuilder().code(401).message("Unauthorized").build();
                return response;
            })
            .authenticator((route, response) -> {
                if ("Bearer second".equals(response.request().header("Authorization")))
                    return null;
                return response.request().newBuilder().header("Authorization", "Bearer second").build();
            }));
        Request request = new Request.Builder().url(getTargetURL()).header("Authorization", "Bearer first").build();
        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            assertEquals(200, response.code());
            assertEquals(2, attempts.get());
            assertEquals(java.util.Arrays.asList("Bearer first", "Bearer second"), authorizations);
            assertNotNull(signatures.get(0));
            JSONObject reply = new JSONObject(response.body().string());
            // the reply carries what left the device: a different signature for the retry
            assertNotEquals("the retry must be signed over the new Authorization",
                signatures.get(0), getHeader(reply, "Signature"));
            assertEquals("Bearer second", getHeader(reply, "Authorization"));
            String signatureInput = getHeader(reply, "Signature-Input");
            assertTrue(signatureInput, signatureInput.contains("\"authorization\""));
            assertSuccessToken(reply);
        }
    }

    /**
     * A header-only rebuild (an Authenticator retry) must restore a
     * substituted query parameter to its placeholder so that the reapply fetches the
     * secure string afresh; a rotated value reaches the wire, not the one from the
     * first attempt.
     */
    @Test
    public void testAuthenticatorRetryRefreshesSubstitutedQueryParameter() throws Exception {
        String targetHost = getTargetHost();
        reinitializeService(scenarioJson(uniqueCaseName("query-rotates"),
            "\"protectedDomains\": [\"" + targetHost + "\"]," +
            "\"initialSecureStrings\": {\"query-key\": \"old-secret\"}"
        ));
        ApproovService.addSubstitutionQueryParam("api_key");
        AtomicInteger attempts = new AtomicInteger();
        ApproovService.setOkHttpClientBuilder(new OkHttpClient.Builder()
            .addNetworkInterceptor(chain -> {
                Response response = chain.proceed(chain.request());
                if (attempts.getAndIncrement() == 0) {
                    // the secure string is rotated before the authenticator retries
                    setDirective("{\"operation\":\"fetchSecureString\",\"response\":{\"secureString\":\"new-secret\"}}");
                    return response.newBuilder().code(401).message("Unauthorized").build();
                }
                return response;
            })
            .authenticator((route, response) -> {
                if ("Bearer second".equals(response.request().header("Authorization")))
                    return null;
                return response.request().newBuilder().header("Authorization", "Bearer second").build();
            }));
        Request request = new Request.Builder().url(getTargetURL() + "?api_key=query-key")
            .header("Authorization", "Bearer first").build();
        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            assertEquals(200, response.code());
            assertEquals(2, attempts.get());
            JSONObject reply = new JSONObject(response.body().string());
            String url = reply.getString("url");
            assertTrue(url, url.contains("api_key=new-secret"));
            assertFalse(url, url.contains("old-secret"));
            assertEquals("Bearer second", getHeader(reply, "Authorization"));
        }
    }

    /**
     * A header-only rebuild (an
     * authenticator retry) whose refreshed fetch reports the URL as a secrets-only
     * API (UNPROTECTED_URL, added with -noApproovToken) substitutes the query
     * parameter afresh from the restored placeholder and adds no token or trace
     * header. Leaving the placeholder in place would break secrets-only APIs.
     */
    @Test
    public void testAuthenticatorRetryToUnprotectedSubstitutesQueryAfresh() throws Exception {
        JSONObject reply = authenticatorRetryWithRefreshedStatus("UNPROTECTED_URL");
        String url = reply.getString("url");
        assertTrue(url, url.contains("api_key=query-secret"));
        assertFalse(url, url.contains("api_key=query-key"));
        assertNull(getHeader(reply, "Approov-Token"));
        assertNull(getHeader(reply, "Approov-TraceID"));
    }

    /**
     * The same rebuild whose refreshed fetch reports a host not added to Approov
     * (UNKNOWN_URL) leaves the query placeholder, not the previously substituted
     * secret, on the wire.
     */
    @Test
    public void testAuthenticatorRetryToUnknownUrlRestoresQueryPlaceholder() throws Exception {
        JSONObject reply = authenticatorRetryWithRefreshedStatus("UNKNOWN_URL");
        String url = reply.getString("url");
        assertTrue(url, url.contains("api_key=query-key"));
        assertFalse(url, url.contains("query-secret"));
        assertNull(getHeader(reply, "Approov-Token"));
        assertNull(getHeader(reply, "Approov-TraceID"));
    }

    // sends a request with a substituted query parameter that is retried by an
    // authenticator after a 401, the retry's token fetch reporting the status, and
    // returns the echo of the retry
    private JSONObject authenticatorRetryWithRefreshedStatus(String status) throws Exception {
        String targetHost = getTargetHost();
        reinitializeService(scenarioJson(uniqueCaseName("query-refresh"),
            "\"protectedDomains\": [\"" + targetHost + "\"]," +
            "\"initialSecureStrings\": {\"query-key\": \"query-secret\"}"
        ));
        ApproovService.addSubstitutionQueryParam("api_key");
        AtomicInteger attempts = new AtomicInteger();
        ApproovService.setOkHttpClientBuilder(new OkHttpClient.Builder()
            .addNetworkInterceptor(chain -> {
                Response response = chain.proceed(chain.request());
                if (attempts.getAndIncrement() == 0) {
                    setDirective("{\"operation\":\"fetchApproovToken\",\"response\":{\"status\":\"" + status + "\"}}");
                    return response.newBuilder().code(401).message("Unauthorized").build();
                }
                return response;
            })
            .authenticator((route, response) -> {
                if ("Bearer second".equals(response.request().header("Authorization")))
                    return null;
                return response.request().newBuilder().header("Authorization", "Bearer second").build();
            }));
        Request request = new Request.Builder().url(getTargetURL() + "?api_key=query-key")
            .header("Authorization", "Bearer first").build();
        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            assertEquals(2, attempts.get());
            return new JSONObject(response.body().string());
        }
    }

    /**
     * A retry must keep a header change the app made after the substitution. An
     * OkHttp authenticator replaces the placeholder with a second key; the retry
     * substitutes that key, not the first one.
     */
    @Test
    public void testSubstitutionHonoursAuthenticatorHeaderReplacement() throws Exception {
        String targetHost = getTargetHost();
        reinitializeService(scenarioJson(uniqueCaseName("auth-rotates-key"),
            "\"protectedDomains\": [\"" + targetHost + "\"]," +
            "\"initialSecureStrings\": {\"first-key\": \"first-secret\", \"second-key\": \"second-secret\"}"
        ));
        ApproovService.addSubstitutionHeader("Api-Key", null);
        AtomicInteger attempts = new AtomicInteger();
        ApproovService.setOkHttpClientBuilder(new OkHttpClient.Builder()
            .addNetworkInterceptor(chain -> {
                Response response = chain.proceed(chain.request());
                if (attempts.getAndIncrement() == 0) {
                    // the app's authenticator will retry after this, after a hold
                    ShadowSystemClock.advanceBy(Duration.ofSeconds(10));
                    return response.newBuilder().code(401).message("Unauthorized").build();
                }
                return response;
            })
            .authenticator((route, response) -> {
                if ("second-key".equals(response.request().header("Api-Key")) ||
                        "second-secret".equals(response.request().header("Api-Key")))
                    return null;
                return response.request().newBuilder().header("Api-Key", "second-key").build();
            }));
        Request request = new Request.Builder().url(getTargetURL()).header("Api-Key", "first-key").build();
        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            assertEquals(200, response.code());
            assertEquals(2, attempts.get());
            JSONObject reply = new JSONObject(response.body().string());
            assertEquals("second-secret", getHeader(reply, "Api-Key"));
            assertSuccessToken(reply);
        }
    }

    /**
     * A host not added to Approov leaves every original field of a repeated
     * header, in order.
     */
    @Test
    public void testUnknownUrlLeavesAllOriginalHeaderValues() throws Exception {
        String targetHost = getTargetHost();
        reinitializeService(scenarioJson(uniqueCaseName("repeated-header"),
            "\"protectedDomains\": [\"" + targetHost + "\"]," +
            "\"initialSecureStrings\": {\"second-key\": \"second-secret\"}"
        ));
        ApproovService.addSubstitutionHeader("X-List", null);
        okhttp3.Interceptor hold = chain -> {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(10));
            // a host not added to Approov keeps the placeholders (an UNPROTECTED_URL
            // status would substitute them)
            setDirective("{\"operation\":\"fetchApproovToken\",\"response\":{\"status\":\"UNKNOWN_URL\"}}");
            return chain.proceed(chain.request());
        };
        Request request = new Request.Builder().url(getTargetURL())
            .addHeader("X-List", "first-key").addHeader("X-List", "second-key").build();
        try (Response response = clientHeldBy(hold).newCall(request).execute()) {
            JSONObject reply = new JSONObject(response.body().string());
            assertNull(getHeader(reply, "Approov-Token"));
            assertEquals(java.util.Arrays.asList("first-key", "second-key"), getHeaderValues(reply, "X-List"));
        }
    }

    /**
     * With signing on, a renamed token header is covered by the signatures under
     * its new name, together with the status header, which carries "SUCCESS".
     */
    @Test
    public void testRenamedTokenHeaderIsCoveredBySignature() throws Exception {
        reinitializeServiceWithTargetHost("");
        TestSigning.install();
        ApproovService.setTokenHeader("X-Approov-Fetch-Token", "");
        try (Response response = ApproovService.getOkHttpClient().newCall(new Request.Builder().url(getTargetURL()).build()).execute()) {
            JSONObject reply = new JSONObject(response.body().string());
            assertNull(getHeader(reply, "Approov-Token"));
            assertEquals("SUCCESS", getHeader(reply, "Approov-Status"));
            String token = getHeader(reply, "X-Approov-Fetch-Token");
            assertNotNull(token);
            assertEquals(token, 3, token.split("\\.").length);
            assertBothSignatures(reply);
            String signatureInput = getHeader(reply, "Signature-Input");
            assertTrue(signatureInput, signatureInput.contains("\"x-approov-fetch-token\""));
            assertFalse(signatureInput, signatureInput.contains("\"approov-token\""));
            assertTrue(signatureInput, signatureInput.contains("\"approov-status\""));
        }
    }

    /**
     * No failure cache. A request after a failed fetch is
     * given a token as soon as the SDK provides one again; nothing in the layer
     * replays the failure.
     */
    @Test
    public void testNoFailureCacheBetweenRequests() throws Exception {
        reinitializeServiceWithTargetHost("");
        ApproovService.setRequestPolicy(ApproovRequestPolicy.ALWAYS_PROCEED);
        OkHttpClient client = ApproovService.getOkHttpClient();
        setDirective("{\"operation\": \"fetchApproovToken\", \"response\": {\"status\": \"NO_NETWORK\"}}");
        try (Response response = client.newCall(new Request.Builder().url(getTargetURL()).build()).execute()) {
            JSONObject reply = new JSONObject(response.body().string());
            assertEquals("", getHeader(reply, "Approov-Token"));
        }
        try (Response response = client.newCall(new Request.Builder().url(getTargetURL()).build()).execute()) {
            JSONObject reply = new JSONObject(response.body().string());
            assertSuccessToken(reply);
            String token = getHeader(reply, "Approov-Token");
            assertNotNull(token);
            assertFalse(token.isEmpty());
        }
    }

    /**
     * The removed APIs are absent from the public surface
     * and the ones that must stay are present.
     */
    @Test
    public void testRemovedApisAreAbsentAndRetainedOnesPresent() throws Exception {
        java.util.Set<String> names = new java.util.HashSet<>();
        for (java.lang.reflect.Method m : ApproovService.class.getMethods())
            names.add(m.getName());
        for (String removed : new String[] {
                "setApproovInterceptorExtensions", "getApproovInterceptorExtensions",
                "setProceedOnNetworkFail", "getProceedOnNetworkFail", "prefetch",
                "getMessageSignature", "setApproovHeader", "setApproovTraceIDHeader",
                "getApproovTokenHeader", "getApproovTokenPrefix", "getApproovTraceIDHeader",
                "setServiceMutator", "getServiceMutator", "precheck",
                "setUseApproovStatusIfNoToken", "getUseApproovStatusIfNoToken",
                "getAccountMessageSignature", "getInstallMessageSignature",
                "createDefaultServiceMutator", "enableMessageSigning", "disableMessageSigning",
                "putMessageSigningHostFactory"})
            assertFalse(removed + " must be removed", names.contains(removed));
        for (String retained : new String[] {"setTokenHeader", "setTraceIDHeader",
                "setStatusHeader", "getStatusHeader", "setRequestPolicy", "getRequestPolicy",
                "setMessageSigningEnabled", "isMessageSigningEnabled",
                "getLastARC", "isInitialized", "isApproovEnabled", "setInstallAttrsInToken"})
            assertTrue(retained + " must be present", names.contains(retained));
        for (String removedClass : new String[] {"ApproovInterceptorExtensions", "ApproovDefaultMessageSigning",
                "ApproovServiceMutator"}) {
            try {
                Class.forName("io.approov.service.okhttp." + removedClass);
                fail(removedClass + " must be removed");
            } catch (ClassNotFoundException expected) {
                // removed
            }
        }
        // the request policy has exactly two values, ALWAYS_PROCEED first as the default
        assertEquals(java.util.Arrays.asList(ApproovRequestPolicy.ALWAYS_PROCEED, ApproovRequestPolicy.CLOSE_FAILURE),
            java.util.Arrays.asList(ApproovRequestPolicy.values()));
    }

    /**
     * A held request carries exactly one Signature header with both members, made
     * once, and its token.
     */
    @Test
    public void testHeldRequestIsSignedOnceWithBothSignatures() throws Exception {
        reinitializeServiceWithTargetHost("");
        TestSigning.install();
        RecordingSdk sdk = RecordingSdk.install();
        AtomicInteger attempts = new AtomicInteger();
        okhttp3.Interceptor hold = chain -> {
            if (attempts.getAndIncrement() == 0)
                ShadowSystemClock.advanceBy(Duration.ofSeconds(10));
            return chain.proceed(chain.request());
        };
        try (Response response = clientHeldBy(hold).newCall(new Request.Builder().url(getTargetURL()).build()).execute()) {
            JSONObject reply = new JSONObject(response.body().string());
            assertEquals(1, installSignatures(sdk));
            assertEquals(1, sdk.count("getAccountMessageSignature"));
            String signature = getHeader(reply, "Signature");
            assertTrue(signature, signature.startsWith("install=:"));
            assertTrue(signature, signature.contains(", account=:"));
            assertEquals(signature.indexOf("install="), signature.lastIndexOf("install="));
            assertEquals(signature.indexOf("account="), signature.lastIndexOf("account="));
            assertSuccessToken(reply);
            // the reply reports headers as arrays where repeated; a single value proves one header
            assertEquals(1, reply.getJSONObject("headers").optJSONArray("signature") == null ? 1
                    : reply.getJSONObject("headers").getJSONArray("signature").length());
        }
    }

    /**
     * A cleartext connection (no TLS handshake) is never blocked by the pinning
     * interceptor, to a host with pins or without: there is no handshake to pin,
     * and the SDK reports a cleartext URL as BAD_URL to the Approov interceptor,
     * whose request policy decides the request.
     */
    @Test
    public void testCleartextConnectionIsNeverBlockedByPinning() throws Exception {
        reinitializeServiceWithTargetHost("");
        ApproovPinningInterceptor interceptor = new ApproovPinningInterceptor();
        CertificatePinner pinned = new CertificatePinner.Builder()
            .add("pinned.example.com", "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=").build();
        java.lang.reflect.Field pinnerField = ApproovPinningInterceptor.class.getDeclaredField("certificatePinner");
        pinnerField.setAccessible(true);
        pinnerField.set(interceptor, pinned);

        Request toPinned = new Request.Builder().url("http://pinned.example.com/").build();
        NoHandshakeChain pinnedChain = new NoHandshakeChain(toPinned);
        // the chain's response has no body, so it is not closed (OkHttp 4 refuses to close it)
        assertEquals(200, interceptor.intercept(pinnedChain).code());
        assertSame(toPinned, pinnedChain.proceededWith);

        Request toUnpinned = new Request.Builder().url("http://unpinned.example.com/").build();
        NoHandshakeChain chain = new NoHandshakeChain(toUnpinned);
        interceptor.intercept(chain);
        assertSame(toUnpinned, chain.proceededWith);
    }

    /**
     * Pins are rebuilt lazily until they exist and not afterwards.
     */
    @Test
    public void testPinsNotRebuiltOnEveryRequestOncePresent() throws Exception {
        reinitializeServiceWithTargetHost("");
        AtomicInteger rebuilds = new AtomicInteger();
        ApproovPinningInterceptor interceptor = new ApproovPinningInterceptor() {
            @Override public synchronized void buildPins() throws ApproovException {
                rebuilds.incrementAndGet();
                super.buildPins();
            }
        };
        // the test scenario provides no pins for the host, so install a pinner holding the
        // real peer pin: once pins are present no request may rebuild them
        java.security.cert.Certificate peer;
        try (Response response = new OkHttpClient().newCall(new Request.Builder().url(getTargetURL()).build()).execute()) {
            peer = response.handshake().peerCertificates().get(0);
        }
        java.lang.reflect.Field pinnerField = ApproovPinningInterceptor.class.getDeclaredField("certificatePinner");
        pinnerField.setAccessible(true);
        pinnerField.set(interceptor, new CertificatePinner.Builder().add(getTargetHost(), CertificatePinner.pin(peer)).build());
        int afterConstruction = rebuilds.get();
        OkHttpClient client = new OkHttpClient.Builder().addNetworkInterceptor(interceptor).build();
        for (int i = 0; i < 3; i++) {
            try (Response response = client.newCall(new Request.Builder().url(getTargetURL()).build()).execute()) {
                assertEquals(200, response.code());
            }
        }
        assertEquals(afterConstruction, rebuilds.get());
    }

    // ==================================================================================
    // Every connection check evaluates the current pins for the request's host
    // ==================================================================================

    // one certificate valid for two hosts, as behind a wildcard certificate or a CDN
    private static final String GOOD_HOST = "good.pinned.example.com";
    private static final String BAD_HOST = "bad.pinned.example.com";
    private static final String NON_MATCHING_PIN = "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";

    private static okhttp3.tls.HeldCertificate sharedCertificate() {
        return new okhttp3.tls.HeldCertificate.Builder()
            .addSubjectAlternativeName(GOOD_HOST)
            .addSubjectAlternativeName(BAD_HOST)
            .build();
    }

    // GOOD_HOST pinned to the shared certificate, BAD_HOST to a pin it does not match
    private static CertificatePinner sharedCertificatePinner(okhttp3.tls.HeldCertificate cert) {
        return new CertificatePinner.Builder()
            .add(GOOD_HOST, CertificatePinner.pin(cert.certificate()))
            .add(BAD_HOST, NON_MATCHING_PIN)
            .build();
    }

    private static okhttp3.Handshake handshakeFor(okhttp3.tls.HeldCertificate cert) {
        return okhttp3.Handshake.get(okhttp3.TlsVersion.TLS_1_3, okhttp3.CipherSuite.TLS_AES_128_GCM_SHA256,
            java.util.Collections.<java.security.cert.Certificate>singletonList(cert.certificate()),
            java.util.Collections.<java.security.cert.Certificate>emptyList());
    }

    private static ApproovPinningInterceptor interceptorWith(ApproovPinningInterceptor interceptor,
            CertificatePinner pinner) throws Exception {
        java.lang.reflect.Field pinnerField = ApproovPinningInterceptor.class.getDeclaredField("certificatePinner");
        pinnerField.setAccessible(true);
        pinnerField.set(interceptor, pinner);
        return interceptor;
    }

    // runs one connection check for the host over the given handshake
    private static HandshakeChain check(ApproovPinningInterceptor interceptor, String host,
            okhttp3.Handshake handshake) throws IOException {
        HandshakeChain chain = new HandshakeChain(new Request.Builder().url("https://" + host + "/").build(), handshake);
        interceptor.intercept(chain);
        return chain;
    }

    private static void assertRejected(ApproovPinningInterceptor interceptor, String host,
            okhttp3.Handshake handshake) throws IOException {
        try {
            check(interceptor, host, handshake);
            fail(host + " must be rejected: its pin does not match the certificate");
        } catch (javax.net.ssl.SSLPeerUnverifiedException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains(host));
        }
    }

    /**
     * The mispinned host requested first, on a fresh interceptor,
     * is rejected.
     */
    @Test
    public void testMispinnedHostRequestedFirstIsRejected() throws Exception {
        reinitializeServiceWithTargetHost("");
        okhttp3.tls.HeldCertificate cert = sharedCertificate();
        ApproovPinningInterceptor interceptor = interceptorWith(new ApproovPinningInterceptor(), sharedCertificatePinner(cert));
        assertRejected(interceptor, BAD_HOST, handshakeFor(cert));
    }

    /**
     * On its own fresh interceptor, a correctly pinned host that shares the
     * certificate passes first, then the mispinned host over the same handshake
     * is still rejected.
     */
    @Test
    public void testMispinnedHostAfterSharedCertificateHostIsRejected() throws Exception {
        reinitializeServiceWithTargetHost("");
        okhttp3.tls.HeldCertificate cert = sharedCertificate();
        okhttp3.Handshake handshake = handshakeFor(cert);
        ApproovPinningInterceptor interceptor = interceptorWith(new ApproovPinningInterceptor(), sharedCertificatePinner(cert));
        assertNotNull(check(interceptor, GOOD_HOST, handshake).proceededWith);
        assertRejected(interceptor, BAD_HOST, handshake);
        // and over an equal but distinct handshake object, as a new connection carries
        assertRejected(interceptor, BAD_HOST, okhttp3.Handshake.get(handshake.tlsVersion(), handshake.cipherSuite(),
            handshake.peerCertificates(), handshake.localCertificates()));
    }

    /**
     * After a pin rebuild the next request to a host is checked
     * against the new pins, even over a handshake that passed against the old ones.
     */
    @Test
    public void testPinRebuildAppliesToTheNextCheckOnTheSameHandshake() throws Exception {
        reinitializeServiceWithTargetHost("");
        okhttp3.tls.HeldCertificate cert = sharedCertificate();
        okhttp3.Handshake handshake = handshakeFor(cert);
        ApproovPinningInterceptor interceptor = interceptorWith(new ApproovPinningInterceptor(), sharedCertificatePinner(cert));
        assertNotNull(check(interceptor, GOOD_HOST, handshake).proceededWith);
        // the pins rotate: the good host's pin no longer matches
        interceptor.buildPins();
        interceptorWith(interceptor, new CertificatePinner.Builder().add(GOOD_HOST, NON_MATCHING_PIN).build());
        assertRejected(interceptor, GOOD_HOST, handshake);
    }

    /**
     * Every connection check consults the current pins: a second request over the
     * same handshake to the same host is evaluated exactly like the first.
     */
    @Test
    public void testPinsAreEvaluatedOnEveryCheck() throws Exception {
        reinitializeServiceWithTargetHost("");
        okhttp3.tls.HeldCertificate cert = sharedCertificate();
        okhttp3.Handshake handshake = handshakeFor(cert);
        AtomicInteger reads = new AtomicInteger();
        ApproovPinningInterceptor interceptor = interceptorWith(new ApproovPinningInterceptor() {
            @Override synchronized CertificatePinner getCertificatePinner() {
                reads.incrementAndGet();
                return super.getCertificatePinner();
            }
        }, sharedCertificatePinner(cert));
        check(interceptor, GOOD_HOST, handshake);
        int first = reads.getAndSet(0);
        check(interceptor, GOOD_HOST, handshake);
        assertEquals("the second check must evaluate the pins like the first", first, reads.get());
        assertTrue(first >= 2);
    }

    // connection carrying a fixed TLS handshake
    private static class HandshakeConnection implements okhttp3.Connection {
        private final okhttp3.Handshake handshake;
        HandshakeConnection(okhttp3.Handshake handshake) { this.handshake = handshake; }
        @Override public okhttp3.Route route() { throw new UnsupportedOperationException(); }
        @Override public java.net.Socket socket() { return new java.net.Socket(); }
        @Override public okhttp3.Handshake handshake() { return handshake; }
        @Override public okhttp3.Protocol protocol() { return okhttp3.Protocol.HTTP_2; }
    }

    // chain whose connection carries a fixed TLS handshake
    private static class HandshakeChain extends NoHandshakeChain {
        private final okhttp3.Connection connection;
        HandshakeChain(Request request, okhttp3.Handshake handshake) {
            super(request);
            this.connection = new HandshakeConnection(handshake);
        }
        @Override public okhttp3.Connection connection() { return connection; }
    }

    // chain with no connection, standing for a cleartext attempt
    private static class NoHandshakeChain implements okhttp3.Interceptor.Chain {
        private final Request request;
        Request proceededWith;
        NoHandshakeChain(Request request) { this.request = request; }
        @Override public Request request() { return request; }
        @Override public Response proceed(Request request) {
            proceededWith = request;
            return new Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK").build();
        }
        @Override public okhttp3.Connection connection() { return null; }
        @Override public okhttp3.Call call() { throw new UnsupportedOperationException(); }
        @Override public int connectTimeoutMillis() { return 0; }
        @Override public okhttp3.Interceptor.Chain withConnectTimeout(int t, java.util.concurrent.TimeUnit u) { return this; }
        @Override public int readTimeoutMillis() { return 0; }
        @Override public okhttp3.Interceptor.Chain withReadTimeout(int t, java.util.concurrent.TimeUnit u) { return this; }
        @Override public int writeTimeoutMillis() { return 0; }
        @Override public okhttp3.Interceptor.Chain withWriteTimeout(int t, java.util.concurrent.TimeUnit u) { return this; }
    }

    // ==================================================================================
    // Test Helpers
    // ==================================================================================

    // A client on which the given interceptor runs at the network layer before
    // Approov's own network interceptors, which come last: it stands for a
    // hold between protection and transmission (a doze period, an app queue), which
    // happens before the request reaches the network interceptors.
    private static OkHttpClient clientHeldBy(okhttp3.Interceptor hold) {
        OkHttpClient.Builder builder = ApproovService.getOkHttpClient().newBuilder();
        builder.networkInterceptors().add(0, hold);
        return builder.build();
    }

    // sends a request and returns the echoed reply
    private JSONObject send(OkHttpClient client, Request request) throws Exception {
        try (Response response = client.newCall(request).execute()) {
            assertEquals(200, response.code());
            return new JSONObject(response.body().string());
        }
    }

    // installs a client builder that counts the requests that reach the server. An app network interceptor runs
    // before the Approov interceptor, so it counts a request only when chain.proceed returns a response: an
    // attempt that the Approov interceptor fails, before anything is sent, is not counted
    private AtomicInteger countSentRequests() {
        AtomicInteger sent = new AtomicInteger();
        ApproovService.setOkHttpClientBuilder(new OkHttpClient.Builder().addNetworkInterceptor(chain -> {
            Response response = chain.proceed(chain.request());
            sent.incrementAndGet();
            return response;
        }));
        return sent;
    }

    // sends a request to the protected target with the given token fetch status
    // directive (none if null) and returns the echoed reply
    private JSONObject sendWithTokenStatus(String status) throws Exception {
        if (status != null)
            setDirective("{\"operation\": \"fetchApproovToken\", \"response\": {\"status\": \"" + status + "\"}}");
        return send(ApproovService.getOkHttpClient(), new Request.Builder().url(getTargetURL()).get().build());
    }

    // asserts that a token fetch status fails the request with exactly the given
    // exception type, carrying the status, and that nothing reaches the server
    private void assertTokenFetchAborts(String status, Class<?> expected, AtomicInteger sent) throws Exception {
        int before = sent.get();
        setDirective("{\"operation\": \"fetchApproovToken\", \"response\": {\"status\": \"" + status + "\"}}");
        try (Response response = ApproovService.getOkHttpClient().newCall(
                new Request.Builder().url(getTargetURL()).get().build()).execute()) {
            fail(status + " must abort the request, got " + response.code());
        } catch (IOException e) {
            assertEquals(status + ": " + e, expected, e.getClass());
            assertEquals(status, Approov.TokenFetchStatus.valueOf(status),
                ((ApproovFetchStatusException) e).getTokenFetchStatus());
            // the host of the request, never its path or query; REJECTED adds the ARC and the reasons
            String message = "Approov token fetch for " + getTargetURLHost() + ": " + status;
            if ("REJECTED".equals(status))
                assertTrue(e.getMessage(), e.getMessage().startsWith(message + ": "));
            else
                assertEquals(message, e.getMessage());
        }
        assertEquals(status + " must send nothing", before, sent.get());
    }

    // asserts that the token header carries a token from a successful fetch (a JWT), not
    // an empty token or a status name
    private void assertSuccessToken(String what, JSONObject reply) throws Exception {
        String token = getHeader(reply, "Approov-Token");
        assertNotNull(what + ": token header missing", token);
        assertEquals(what + ": not a token: " + token, 3, token.split("\\.").length);
    }

    private void assertSuccessToken(JSONObject reply) throws Exception {
        assertSuccessToken("success", reply);
    }

    // asserts the signatures of a request that proceeds on a failure status: the install signature, and the
    // account signature when the SDK has the account key, which it only gets from a successful attestation
    private void assertSignedOnAFailure(JSONObject reply) throws Exception {
        String signatureInput = getHeader(reply, "Signature-Input");
        assertNotNull("Signature-Input missing", signatureInput);
        assertTrue(signatureInput, signatureInput.startsWith("install=("));
        assertTrue(signatureInput, signatureInput.contains("alg=\"ecdsa-p256-sha256\""));
        String signature = getHeader(reply, "Signature");
        assertNotNull("Signature missing", signature);
        assertTrue(signature, signature.startsWith("install=:"));
        assertEquals("the same members in both headers", signatureInput.contains(", account=("),
            signature.contains(", account=:"));
    }

    // asserts both signatures as members of the same dictionaries
    private void assertBothSignatures(JSONObject reply) throws Exception {
        String signatureInput = getHeader(reply, "Signature-Input");
        assertNotNull("Signature-Input missing", signatureInput);
        assertTrue(signatureInput, signatureInput.startsWith("install=("));
        assertTrue(signatureInput, signatureInput.contains(", account=("));
        assertTrue(signatureInput, signatureInput.contains("alg=\"ecdsa-p256-sha256\""));
        assertTrue(signatureInput, signatureInput.contains("alg=\"hmac-sha256\""));
        String signature = getHeader(reply, "Signature");
        assertNotNull("Signature missing", signature);
        assertTrue(signature, signature.startsWith("install=:"));
        assertTrue(signature, signature.contains(", account=:"));
        assertTrue(signature, signature.endsWith(":"));
    }

    private String getTargetURL() {
        return requiredEnvironmentURL("TESTING_REPLY_URL");
    }
 
    // a host not added to Approov: the mini-SDK reports UNKNOWN_URL for it (the
    // environment variable name is historical: UNPROTECTED_URL is the status of a
    // secrets-only API)
    private String getNotInApproovURL() {
        return requiredEnvironmentURL("TESTING_REPLY_URL_UNPROTECTED");
    }

    // the echo worker URLs come from the environment, as CI sets them; a local run must set them too
    private static String requiredEnvironmentURL(String name) {
        String url = System.getenv(name);
        if ((url == null) || url.isEmpty())
            throw new IllegalStateException(name + " is not set: export the echo worker URL before running the tests");
        return url;
    }
 
    // the host of the protected target as OkHttp reports it, without any port
    private String getTargetURLHost() {
        return okhttp3.HttpUrl.get(getTargetURL()).host();
    }

    private String getTargetHost() {
        String url = getTargetURL();
        return url.replace("https://", "").split("/")[0];
    }
 
    private void reinitializeServiceWithTargetHost(String scenarioBody) throws Exception {
        String targetHost = getTargetHost();
        String domainsJson = "\"protectedDomains\": [\"" + targetHost + "\"]," +
                             "\"pins\": {\"public-key-sha256\": {\"" + targetHost + "\": []}}";
        String fullBody = scenarioBody.isEmpty() ? domainsJson : domainsJson + ", " + scenarioBody;
 
        reinitializeService(scenarioJson(uniqueCaseName("target-host"), fullBody));
    }
 
    private void reinitializeService(String scenarioJson) {
        AttesterProxyController.resetSdkForTesting();
        AttesterProxyController.reset();
        if (scenarioJson != null) {
            AttesterProxyController.loadScenarioJson(scenarioJson);
        }
        ApproovService.initialize(context, validInitialConfig);
    }
 
    private void setDirective(String json) {
        AttesterProxyController.setNextAttestationDirectiveJson(json);
    }

    private String uniqueCaseName(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().toLowerCase();
    }
 
    private String scenarioJson(String caseName, String body) {
        return "{" +
            "  \"activeCase\": \"" + caseName + "\"," +
            "  \"cases\": {" +
            "    \"" + caseName + "\": {" +
            "      " + body + "" +
            "    }" +
            "  }" +
            "}";
    }
 
    private String getHeader(JSONObject reply, String key) throws Exception {
        if (!reply.has("headers")) return null;
        JSONObject headers = reply.getJSONObject("headers");
        String lowerKey = key.toLowerCase();
        if (headers.has(lowerKey)) {
            Object val = headers.get(lowerKey);
            if (val instanceof String) return (String) val;
            if (val instanceof org.json.JSONArray) {
                org.json.JSONArray arr = (org.json.JSONArray) val;
                if (arr.length() > 0) return arr.getString(0);
            }
        }
        if (headers.has(key)) {
            Object val = headers.get(key);
            if (val instanceof String) return (String) val;
            if (val instanceof org.json.JSONArray) {
                org.json.JSONArray arr = (org.json.JSONArray) val;
                if (arr.length() > 0) return arr.getString(0);
            }
        }
        return null;
    }
 
    // all values of a header from the echo reply, whether reported as an array or as a
    // single comma joined field
    private List<String> getHeaderValues(JSONObject reply, String key) throws Exception {
        JSONObject headers = reply.getJSONObject("headers");
        Object val = headers.has(key.toLowerCase()) ? headers.get(key.toLowerCase()) : headers.opt(key);
        List<String> values = new ArrayList<>();
        if (val instanceof org.json.JSONArray) {
            org.json.JSONArray arr = (org.json.JSONArray) val;
            for (int i = 0; i < arr.length(); i++) values.add(arr.getString(i));
        } else if (val instanceof String) {
            for (String part : ((String) val).split(",")) values.add(part.trim());
        }
        return values;
    }

    private JSONObject decodeJWTBody(String jwt) throws Exception {
        String[] parts = jwt.split("\\.");
        if (parts.length != 3) return null;
        byte[] bytes = Base64.getUrlDecoder().decode(parts[1]);
        return new JSONObject(new String(bytes, StandardCharsets.UTF_8));
    }
 
    private String sha256Base64(String data) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] hash = digest.digest(data.getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(hash);
    }
}

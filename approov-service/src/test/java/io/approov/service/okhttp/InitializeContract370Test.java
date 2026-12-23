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
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import androidx.test.core.app.ApplicationProvider;

import io.approov.sdk.Approov;
import io.approov.mocksdk.testing.AttesterProxyController;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;

/**
 * The initialize contract. The layer stores and compares no account ID: it
 * forwards every non-empty initialize to the SDK with the comment verbatim and
 * lets the SDK judge repeats, and rethrows any SDK exception unchanged with its
 * own state untouched. initialize never resets the configuration: settings made
 * before or after it are kept by a repeat, a bypass initialize, an upgrade from
 * bypass mode to protection, an ignored initialize and a rejected one. When
 * protection is first enabled the cached clients are rebuilt from the kept
 * builders. The SDK is the mini SDK, already initialized by
 * setUp as it would be by the first caller in the process; RecordingSdk
 * records what reaches it.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class InitializeContract370Test {
    private static final String CONFIG = "#test-account#mAxOF0ekJUOC36J5XWmVmVipOcUoEdMjhPSp2FVtyTo=";
    private static final String OTHER_CONFIG = "#test-account-other#mAxOF0ekJUOC36J5XWmVmVipOcUoEdMjhPSp2FVtyTo=";
    private static final String SDK_REJECTION =
            "Approov SDK has already been initialized with a different configuration";

    private Context context;
    private RecordingSdk sdk;
    // the host that configureEverything gives a request policy of its own
    private static final String POLICY_HOST = "policy.example.com";
    private final OkHttpClient.Builder builder = new OkHttpClient.Builder().callTimeout(4321, TimeUnit.MILLISECONDS);

    @Before
    public void setUp() {
        context = ApplicationProvider.getApplicationContext();
        // the SDK holds CONFIG, as after the first initialize in the process
        AttesterProxyController.resetSdkForTesting();
        AttesterProxyController.reset();
        Approov.initialize(context, CONFIG, "auto", null);
        ApproovService.reset();
        sdk = RecordingSdk.install();
    }

    @After
    public void tearDown() {
        ApproovService.reset();
        RecordingSdk.uninstall();
        AttesterProxyController.reset();
    }

    // ---- (a) forwarding ----

    @Test
    public void initializeForwardsConfigAndCommentAndEnablesBothFlags() {
        // a fresh process: the SDK set up with another comment refuses the same configuration with this one
        AttesterProxyController.resetSdkForTesting();
        ApproovService.initialize(context, CONFIG, "options:test");

        assertEquals(1, sdk.count("initialize"));
        assertEquals(CONFIG, sdk.lastInitializeConfig);
        assertEquals("options:test", sdk.lastInitializeComment);
        assertTrue(ApproovService.isApproovServiceEnabled());
        assertTrue(ApproovService.isApproovProtectionEnabled());
        assertNoFetch();
    }

    @Test
    public void nullCommentIsForwardedAsNull() {
        ApproovService.initialize(context, CONFIG, null);

        assertTrue(sdk.initializeCalled);
        assertNull(sdk.lastInitializeComment);
    }

    @Test
    public void emptyCommentIsForwardedAsEmpty() {
        // a fresh process: the SDK set up with another comment refuses the same configuration with this one
        AttesterProxyController.resetSdkForTesting();
        ApproovService.initialize(context, CONFIG, "");

        assertEquals("", sdk.lastInitializeComment);
    }

    @Test
    public void initializeWithoutCommentForwardsNullComment() {
        ApproovService.initialize(context, CONFIG);

        assertEquals(1, sdk.count("initialize"));
        assertNull(sdk.lastInitializeComment);
    }

    @Test
    public void sameConfigAndCommentRepeatIsForwardedAndKeepsTheConfiguration() {
        // a fresh process: the SDK set up with another comment refuses the same configuration with this one
        AttesterProxyController.resetSdkForTesting();
        ApproovService.initialize(context, CONFIG, "comment");
        configureEverything();
        sdk.calls.clear();

        // the SDK reports "already initialized" (false), which is success
        ApproovService.initialize(context, CONFIG, "comment");

        assertEquals("the repeat is forwarded, the SDK is the judge, and nothing else is called",
                Collections.singletonList("initialize"), sdk.snapshot());
        assertEquals("comment", sdk.lastInitializeComment);
        assertTrue(ApproovService.isApproovServiceEnabled());
        assertTrue(ApproovService.isApproovProtectionEnabled());
        assertConfiguredEverything();
    }

    @Test
    public void aRepeatTheSdkPerformsAgainKeepsTheConfiguration() {
        AttesterProxyController.resetSdkForTesting();
        ApproovService.initialize(context, CONFIG, "options:test");
        configureEverything();

        // a fresh SDK performs the repeat as a new initialization (true)
        AttesterProxyController.resetSdkForTesting();
        ApproovService.initialize(context, CONFIG, "options:test");

        assertEquals("options:test", sdk.lastInitializeComment);
        assertTrue(ApproovService.isApproovProtectionEnabled());
        assertConfiguredEverything();
    }

    // ---- (b) initialize never resets the configuration ----

    @Test
    public void configurationSetBeforeFirstInitializeIsKept() {
        configureEverything();

        ApproovService.initialize(context, CONFIG, null);

        assertTrue(ApproovService.isApproovProtectionEnabled());
        assertConfiguredWithRebuiltClients();
    }

    @Test
    public void configurationSetBeforeFirstBypassInitializeIsKept() {
        configureEverything();

        ApproovService.initialize(context, "", null);

        assertTrue(ApproovService.isApproovServiceEnabled());
        assertFalse(ApproovService.isApproovProtectionEnabled());
        assertConfiguredEverything();
    }

    @Test
    public void configurationIsKeptOnUpgradeFromBypassToProtectedAndTheClientsAreRebuilt() {
        ApproovService.initialize(context, "");
        configureEverything();

        ApproovService.initialize(context, CONFIG);

        assertTrue(ApproovService.isApproovProtectionEnabled());
        assertConfiguredWithRebuiltClients();
    }

    @Test
    public void configurationSetAfterInitializeIsKept() {
        ApproovService.initialize(context, CONFIG);
        configureEverything();

        assertConfiguredEverything();
    }

    @Test
    public void theSubstitutionAndExclusionGettersWorkBeforeAnyInitialize() {
        assertTrue(ApproovService.getSubstitutionHeaders().isEmpty());
        assertTrue(ApproovService.getSubstitutionQueryParams().isEmpty());
        assertTrue(ApproovService.getExclusionURLRegexs().isEmpty());
        configureEverything();
        assertConfiguredEverything();
        assertFalse(ApproovService.isApproovServiceEnabled());
    }

    // ---- SDK rejections propagate unchanged and change nothing ----

    @Test
    public void differentConfigPropagatesTheSdkExceptionAndChangesNothing() {
        ApproovService.initialize(context, CONFIG, null);
        configureEverything();

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> ApproovService.initialize(context, OTHER_CONFIG, null));

        assertEquals("the SDK's own exception, not one of the layer's", SDK_REJECTION, thrown.getMessage());
        assertEquals(OTHER_CONFIG, sdk.lastInitializeConfig);
        assertTrue(ApproovService.isApproovServiceEnabled());
        assertTrue(ApproovService.isApproovProtectionEnabled());
        assertConfiguredEverything();
        assertNoFetch();
    }

    @Test
    public void firstInitializeRejectedBySdkPropagatesAndServiceIsNotEnabled() {
        // another caller initialized the SDK with a different account
        configureEverything();

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> ApproovService.initialize(context, OTHER_CONFIG));

        assertEquals(SDK_REJECTION, thrown.getMessage());
        assertFalse(ApproovService.isApproovServiceEnabled());
        assertFalse(ApproovService.isApproovProtectionEnabled());
        assertConfiguredEverything();
        assertEquals(Collections.singletonList("initialize"), sdk.snapshot());
    }

    @Test
    public void badConfigPropagatesIllegalArgumentAndServiceIsNotEnabled() {
        configureEverything();

        IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> ApproovService.initialize(context, "corrupted-config"));

        assertEquals("Approov initial configuration is malformed", thrown.getMessage());
        assertFalse(ApproovService.isApproovServiceEnabled());
        assertFalse(ApproovService.isApproovProtectionEnabled());
        assertConfiguredEverything();
        assertEquals(Collections.singletonList("initialize"), sdk.snapshot());
    }

    @Test
    public void validConfigAfterEmptyRejectedBySdkStaysInBypassAndPropagates() {
        ApproovService.initialize(context, "");
        configureEverything();

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> ApproovService.initialize(context, OTHER_CONFIG));

        assertEquals(SDK_REJECTION, thrown.getMessage());
        assertTrue(ApproovService.isApproovServiceEnabled());
        assertFalse(ApproovService.isApproovProtectionEnabled());
        assertConfiguredEverything();
        assertEquals(Collections.singletonList("initialize"), sdk.snapshot());
    }

    @Test
    public void aRejectedRepeatLeavesProtectionWorking() {
        ApproovService.initialize(context, CONFIG);
        assertThrows(IllegalStateException.class, () -> ApproovService.initialize(context, OTHER_CONFIG));

        // the rejection is not sticky: the original account is accepted again
        ApproovService.initialize(context, CONFIG);
        assertTrue(ApproovService.isApproovProtectionEnabled());
        assertEquals(3, sdk.count("initialize"));
    }

    // ---- (c) empty config and the two flags ----

    @Test
    public void flagsAreFalseBeforeAnyInitialize() {
        assertFalse(ApproovService.isApproovServiceEnabled());
        assertFalse(ApproovService.isApproovProtectionEnabled());
    }

    @Test
    public void emptyConfigFirstEnablesServiceOnlyAndNeverTouchesTheSdk() {
        ApproovService.initialize(context, "", "comment");

        assertTrue(ApproovService.isApproovServiceEnabled());
        assertFalse(ApproovService.isApproovProtectionEnabled());
        assertEquals(Collections.<String>emptyList(), sdk.snapshot());
    }

    @Test
    public void emptyThenValidConfigUpgradesToProtected() {
        ApproovService.initialize(context, "");

        // a fresh process: the SDK set up with another comment refuses the same configuration with this one
        AttesterProxyController.resetSdkForTesting();
        ApproovService.initialize(context, CONFIG, "options:test");

        assertTrue(ApproovService.isApproovServiceEnabled());
        assertTrue(ApproovService.isApproovProtectionEnabled());
        assertEquals(CONFIG, sdk.lastInitializeConfig);
        assertEquals("options:test", sdk.lastInitializeComment);
        assertNoFetch();
    }

    @Test
    public void emptyConfigAfterValidIsIgnoredAndNotForwarded() {
        ApproovService.initialize(context, CONFIG);
        configureEverything();
        sdk.calls.clear();

        ApproovService.initialize(context, "", "anything");

        assertEquals("no SDK call at all", Collections.<String>emptyList(), sdk.snapshot());
        assertTrue(ApproovService.isApproovServiceEnabled());
        assertTrue(ApproovService.isApproovProtectionEnabled());
        assertConfiguredEverything();
    }

    @Test
    public void nullConfigIsRejectedWithNoStateChange() {
        IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> ApproovService.initialize(context, null));
        assertEquals("Approov config string must not be null; pass \"\" for bypass mode", thrown.getMessage());
        assertFalse(ApproovService.isApproovServiceEnabled());
        assertEquals(Collections.<String>emptyList(), sdk.snapshot());
    }

    // ---- helpers ----

    // the client in place after configureEverything
    private OkHttpClient configuredClient;

    private void configureEverything() {
        ApproovService.setTokenHeader("X-Approov", "Bearer ");
        ApproovService.setTraceIDHeader(null);
        ApproovService.setStatusHeader("X-Approov-Status");
        ApproovService.setBindingHeader("Authorization");
        ApproovService.addSubstitutionHeader("Api-Key", "Key ");
        ApproovService.addSubstitutionQueryParam("api_key");
        ApproovService.addExclusionURLRegex("^https://excluded\\.example\\.com/");
        ApproovService.setRequestPolicy(ApproovRequestPolicy.CLOSE_FAILURE);
        ApproovService.setRequestPolicy(POLICY_HOST, ApproovRequestPolicy.ALWAYS_PROCEED);
        ApproovService.setMessageSigningEnabled(false);
        ApproovService.setOkHttpClientBuilder(builder);
        ApproovService.recordLastARC(resultWithArc("CONFIGUREDARC"));
        ApproovService.setLoggingLevel(ApproovLogLevel.ERROR);
        configuredClient = ApproovService.getOkHttpClient();
    }

    // the configuration outside the substitution and exclusion maps, which every assertion shares
    private void assertConfiguredScalars() {
        assertEquals("X-Approov", ApproovService.getTokenHeader());
        assertEquals("Bearer ", ApproovService.getTokenPrefix());
        assertNull(ApproovService.getTraceIDHeader());
        assertEquals("X-Approov-Status", ApproovService.getStatusHeader());
        assertEquals("Authorization", ApproovService.getBindingHeader());
        assertSame("the request policy is kept", ApproovRequestPolicy.CLOSE_FAILURE, ApproovService.getRequestPolicy());
        assertSame("the policy of the host is kept", ApproovRequestPolicy.ALWAYS_PROCEED,
                ApproovService.getRequestPolicy(POLICY_HOST));
        assertFalse("message signing stays off", ApproovService.isMessageSigningEnabled());
        assertSame("the cached client is kept", configuredClient, ApproovService.getOkHttpClient());
        assertEquals("the builder set before is the one used", 4321, ApproovService.getOkHttpClient().callTimeoutMillis());
        assertEquals("CONFIGUREDARC", ApproovService.getLastARC());
        assertEquals(ApproovLogLevel.ERROR, ApproovLog.getLevel());
    }

    private void assertConfiguredEverything() {
        assertConfiguredScalars();
        assertEquals(Collections.singletonMap("Api-Key", "Key "), ApproovService.getSubstitutionHeaders());
        assertEquals(Collections.singleton("api_key"), ApproovService.getSubstitutionQueryParams().keySet());
        assertEquals(Collections.singleton("^https://excluded\\.example\\.com/"),
                ApproovService.getExclusionURLRegexs().keySet());
    }

    // every setting configureEverything made is kept, and the cached client is rebuilt from the kept builder, as
    // when protection is first enabled
    private void assertConfiguredWithRebuiltClients() {
        OkHttpClient client = ApproovService.getOkHttpClient();
        assertNotSame("the cached client is rebuilt", configuredClient, client);
        configuredClient = client;
        assertConfiguredEverything();
    }

    // a fetch result carrying an ARC, built as the SDK builds it
    private static Approov.TokenFetchResult resultWithArc(String arc) {
        try {
            java.lang.reflect.Constructor<Approov.TokenFetchResult> constructor =
                    Approov.TokenFetchResult.class.getDeclaredConstructor(Approov.TokenFetchStatus.class,
                            String.class, String.class, String.class, String.class, String.class,
                            boolean.class, boolean.class, byte[].class);
            constructor.setAccessible(true);
            return constructor.newInstance(Approov.TokenFetchStatus.SUCCESS, "", null, null, arc, "", false, false,
                    null);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("the mini-SDK TokenFetchResult constructor changed", e);
        }
    }

    private void assertNoFetch() {
        List<String> calls = sdk.snapshot();
        for (String call : calls)
            assertFalse("the layer starts no fetch: " + calls, call.startsWith("fetch"));
    }
}

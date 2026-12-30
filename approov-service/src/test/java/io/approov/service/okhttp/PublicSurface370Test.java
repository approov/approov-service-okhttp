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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import androidx.test.core.app.ApplicationProvider;

import io.approov.mocksdk.testing.AttesterProxyController;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.File;
import java.net.JarURLConnection;
import java.net.URL;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * The 4.0.0 public surface. The public types of the package are ApproovService, ApproovRequestDecider,
 * ApproovDecision, ApproovRequestOutcome, ApproovPlaceholderOutcome, ApproovException, ApproovFetchStatusException,
 * ApproovNetworkException, ApproovRejectionException and ApproovLogLevel. Only ApproovPlaceholderOutcome has a public
 * nested type, its Kind. ApproovService has a fixed set of public methods, which include the request decider, the
 * status header and the message signing switch. It has no service mutator and no request policy, and the
 * message signatures of the SDK are not public. The 3.5.8 names isInitialized, isApproovEnabled and setInstallAttrsInToken
 * are kept beside the newer names and behave the same.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class PublicSurface370Test {
    private static final String CONFIG = "#test-account#mAxOF0ekJUOC36J5XWmVmVipOcUoEdMjhPSp2FVtyTo=";

    private static final String PACKAGE = "io.approov.service.okhttp";

    // the public types of the package
    private static final String[] PUBLIC_TYPES = {
        "ApproovException", "ApproovFetchStatusException", "ApproovLogLevel", "ApproovNetworkException",
        "ApproovRejectionException", "ApproovService", "ApproovRequestDecider", "ApproovDecision",
        "ApproovRequestOutcome", "ApproovPlaceholderOutcome",
    };

    // the types of the package that are not public, and the removed types, which must not be public
    private static final String[] NON_PUBLIC_TYPES = {
        "ApproovLog", "ApproovMessageSigning", "ApproovRequestMutations", "ApproovInterceptor",
        "ApproovPins", "ApproovServiceMutator", "ApproovDefaultMessageSigning", "ApproovRequestPolicy",
    };

    // the public methods of ApproovService, by name
    private static final String[] SERVICE_METHODS = {
        "addExclusionURLRegex", "addSubstitutionHeader", "addSubstitutionQueryParam", "fetchCustomJWT",
        "fetchSecureString", "fetchToken", "getDeviceID", "getExclusionURLRegexs", "getLastARC", "getOkHttpClient",
        "getServerAdjustedCurrentTimeMS", "getStatusHeader", "getSubstitutionHeaders",
        "getSubstitutionQueryParams", "getTokenHeader", "getTokenPrefix", "getTraceIDHeader", "initialize",
        "isApproovEnabled", "isApproovProtectionEnabled", "isApproovServiceEnabled", "isInitialized",
        "isMessageSigningEnabled", "networkInterceptor", "removeExclusionURLRegex", "removeSubstitutionHeader",
        "removeSubstitutionQueryParam", "setBindingHeader", "setDataHashInToken", "setDevKey",
        "setInstallAttributes", "setInstallAttrsInToken", "setLoggingLevel", "setMessageSigningEnabled",
        "setOkHttpClientBuilder", "setRequestDecider", "setStatusHeader", "setTokenHeader", "setTraceIDHeader",
    };

    // public methods of earlier versions that ApproovService no longer has
    private static final String[] REMOVED_METHODS = {
        "setServiceMutator", "getServiceMutator", "precheck", "setUseApproovStatusIfNoToken",
        "getUseApproovStatusIfNoToken", "getAccountMessageSignature", "getInstallMessageSignature",
        "setProceedOnNetworkFail", "getProceedOnNetworkFail", "setStaleProtectionRefreshPeriod",
        "enableMessageSigning", "disableMessageSigning", "putMessageSigningHostFactory", "setRequestPolicy",
        "getRequestPolicy",
    };

    @After
    public void tearDown() {
        ApproovService.reset();
        TestClient.reset();
        RecordingSdk.uninstall();
        AttesterProxyController.reset();
    }

    static boolean hasPublicMethod(Class<?> type, String name) {
        for (Method method : type.getMethods()) {
            if (method.getName().equals(name))
                return true;
        }
        return false;
    }

    // the 3.5.8 names report exactly what the 3.7.0 names report
    private static void assertEnabledFlags(String what, boolean serviceEnabled, boolean protectionEnabled) {
        assertEquals(what + ": isApproovServiceEnabled", serviceEnabled, ApproovService.isApproovServiceEnabled());
        assertEquals(what + ": isInitialized", serviceEnabled, ApproovService.isInitialized());
        assertEquals(what + ": isApproovProtectionEnabled", protectionEnabled,
                ApproovService.isApproovProtectionEnabled());
        assertEquals(what + ": isApproovEnabled", protectionEnabled, ApproovService.isApproovEnabled());
    }

    @Test
    public void restoredEnabledFlagsMatchThe370Names() throws Exception {
        for (String name : new String[] {"isInitialized", "isApproovEnabled", "isApproovServiceEnabled",
                "isApproovProtectionEnabled"}) {
            Method method = ApproovService.class.getMethod(name);
            assertTrue(name + " is static", Modifier.isStatic(method.getModifiers()));
            assertEquals(name, boolean.class, method.getReturnType());
        }

        ApproovService.reset();

        TestClient.reset();
        AttesterProxyController.resetSdkForTesting();
        AttesterProxyController.reset();
        assertEnabledFlags("before initialize", false, false);
        ApproovService.initialize(ApplicationProvider.getApplicationContext(), "");
        assertEnabledFlags("bypass mode", true, false);
        ApproovService.initialize(ApplicationProvider.getApplicationContext(), CONFIG);
        assertEnabledFlags("protection enabled", true, true);
    }

    @Test
    public void proceedOnNetworkFailIsRemoved() {
        // a decision on the network statuses belongs to the request decider of the app
        assertFalse(hasPublicMethod(ApproovService.class, "setProceedOnNetworkFail"));
        assertFalse(hasPublicMethod(ApproovService.class, "getProceedOnNetworkFail"));
    }

    @Test
    public void setInstallAttrsInTokenIsRestoredBesideSetInstallAttributes() throws Exception {
        // both names, each throwing the checked ApproovException and calling the SDK's
        // Approov.setInstallAttrsInToken
        for (String name : new String[] {"setInstallAttributes", "setInstallAttrsInToken"}) {
            Method method = ApproovService.class.getMethod(name, String.class);
            assertTrue(name + " is static", Modifier.isStatic(method.getModifiers()));
            assertEquals(name, void.class, method.getReturnType());
            assertArrayEquals(name, new Class<?>[] {ApproovException.class}, method.getExceptionTypes());
        }

        // before initialize, and in bypass mode, each fails naming itself with no SDK call
        ApproovService.reset();
        TestClient.reset();
        AttesterProxyController.resetSdkForTesting();
        AttesterProxyController.reset();
        RecordingSdk sdk = RecordingSdk.install();
        for (boolean bypass : new boolean[] {false, true}) {
            if (bypass)
                ApproovService.initialize(ApplicationProvider.getApplicationContext(), "");
            ApproovException e = assertThrows(ApproovException.class,
                    () -> ApproovService.setInstallAttrsInToken("signed-jwt"));
            assertEquals("setInstallAttrsInToken: SDK not initialized", e.getMessage());
            e = assertThrows(ApproovException.class, () -> ApproovService.setInstallAttributes("signed-jwt"));
            assertEquals("setInstallAttributes: SDK not initialized", e.getMessage());
            assertEquals("no SDK call", Collections.<String>emptyList(), sdk.snapshot());
        }

        ApproovService.initialize(ApplicationProvider.getApplicationContext(), CONFIG);
        sdk.calls.clear();
        ApproovService.setInstallAttrsInToken("signed-jwt-1");
        ApproovService.setInstallAttributes("signed-jwt-2");
        assertEquals(java.util.Arrays.asList("setInstallAttrsInToken:signed-jwt-1",
                "setInstallAttrsInToken:signed-jwt-2"), sdk.snapshot());
    }

    @Test
    public void setInstallAttrsInTokenReportsAnSdkFailureAsSetInstallAttributesDoes() throws Exception {
        ApproovService.reset();
        TestClient.reset();
        AttesterProxyController.resetSdkForTesting();
        AttesterProxyController.reset();
        IllegalArgumentException thrown = new IllegalArgumentException("bad attrs");
        RecordingSdk.install(new RecordingSdk() {
            @Override
            public void setInstallAttrsInToken(String attributes) {
                throw thrown;
            }
        });
        ApproovService.initialize(ApplicationProvider.getApplicationContext(), CONFIG);
        ApproovException restored = assertThrows(ApproovException.class,
                () -> ApproovService.setInstallAttrsInToken("signed-jwt"));
        ApproovException current = assertThrows(ApproovException.class,
                () -> ApproovService.setInstallAttributes("signed-jwt"));
        assertSame("the SDK's exception is the cause", thrown, restored.getCause());
        assertSame("the SDK's exception is the cause", thrown, current.getCause());
        assertEquals(current.getMessage(), restored.getMessage());
    }

    @Test
    public void theStaleProtectionRefreshIsRemoved() {
        assertFalse(hasPublicMethod(ApproovService.class, "setStaleProtectionRefreshPeriod"));
    }

    // true if the type exists and is public
    private static boolean isPublicType(String name) {
        try {
            return Modifier.isPublic(Class.forName(PACKAGE + "." + name).getModifiers());
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    // the names of the top-level types compiled from the main code of the package, read from the directory or the
    // jar that holds ApproovService, or an empty set if they cannot be listed; the generated BuildConfig is left out
    private static TreeSet<String> compiledTopLevelTypes() throws Exception {
        String path = PACKAGE.replace('.', '/') + "/";
        TreeSet<String> names = new TreeSet<>();
        URL url = ApproovService.class.getClassLoader().getResource(path + "ApproovService.class");
        if (url == null)
            return names;
        if ("file".equals(url.getProtocol())) {
            File[] files = new File(url.toURI()).getParentFile().listFiles();
            if (files != null) {
                for (File file : files)
                    addTopLevelType(names, file.getName());
            }
        } else if ("jar".equals(url.getProtocol())) {
            JarURLConnection connection = (JarURLConnection) url.openConnection();
            connection.setUseCaches(false);
            try (JarFile jar = connection.getJarFile()) {
                Enumeration<JarEntry> entries = jar.entries();
                while (entries.hasMoreElements()) {
                    String entry = entries.nextElement().getName();
                    if (entry.startsWith(path) && (entry.indexOf('/', path.length()) < 0))
                        addTopLevelType(names, entry.substring(path.length()));
                }
            }
        }
        return names;
    }

    private static void addTopLevelType(TreeSet<String> names, String fileName) {
        if (fileName.endsWith(".class") && (fileName.indexOf('$') < 0) && !fileName.equals("BuildConfig.class"))
            names.add(fileName.substring(0, fileName.length() - ".class".length()));
    }

    @Test
    public void thePublicTypesAreExactlyThe400Ones() throws Exception {
        for (String name : PUBLIC_TYPES) {
            assertTrue(name + " is public", isPublicType(name));
            // getClasses() also lists inherited member classes, such as Enum.EnumDesc since JDK 12, so only the
            // classes the type declares itself are counted
            int nested = 0;
            for (Class<?> declared : Class.forName(PACKAGE + "." + name).getDeclaredClasses()) {
                if (Modifier.isPublic(declared.getModifiers()))
                    nested++;
            }
            // the kind of a placeholder is the one public nested type
            int expected = name.equals("ApproovPlaceholderOutcome") ? 1 : 0;
            assertEquals(name + " public nested types", expected, nested);
        }
        for (String name : NON_PUBLIC_TYPES)
            assertFalse(name + " is not public API", isPublicType(name));

        // every other type compiled from the main code is not public
        TreeSet<String> compiled = compiledTopLevelTypes();
        if (!compiled.isEmpty()) {
            TreeSet<String> publicTypes = new TreeSet<>();
            for (String name : compiled) {
                if (isPublicType(name))
                    publicTypes.add(name);
            }
            assertEquals("the public types of " + PACKAGE, new TreeSet<>(Arrays.asList(PUBLIC_TYPES)), publicTypes);
        }
    }

    @Test
    public void theApproovServicePublicMethodsAreExactlyThe400Ones() {
        TreeSet<String> names = new TreeSet<>();
        for (Method method : ApproovService.class.getDeclaredMethods()) {
            // a synthetic method or one a test tool adds, such as a coverage probe, is not API
            if (Modifier.isPublic(method.getModifiers()) && !method.isSynthetic()
                    && !method.getName().startsWith("$") && !method.getName().startsWith("__"))
                names.add(method.getName());
        }
        assertEquals(new TreeSet<>(Arrays.asList(SERVICE_METHODS)), names);
        for (String removed : REMOVED_METHODS)
            assertFalse(removed + " is removed", hasPublicMethod(ApproovService.class, removed));
    }

    @Test
    public void messageSigningHasOneSwitch() throws Exception {
        Method set = ApproovService.class.getMethod("setMessageSigningEnabled", boolean.class);
        assertTrue(Modifier.isStatic(set.getModifiers()));
        assertEquals(0, set.getExceptionTypes().length);
        Method get = ApproovService.class.getMethod("isMessageSigningEnabled");
        assertEquals(boolean.class, get.getReturnType());
        assertTrue("on by default", ApproovService.isMessageSigningEnabled());

        // the signer is not public and cannot be subclassed
        assertFalse(Modifier.isPublic(ApproovMessageSigning.class.getModifiers()));
        assertTrue(Modifier.isFinal(ApproovMessageSigning.class.getModifiers()));
        assertFalse(Modifier.isPublic(ApproovMessageSigning.OkHttpComponentProvider.class.getModifiers()));
    }

    @Test
    public void accountMessageSignatureReturnsTheSignatureOfTheSdk() throws Exception {
        ApproovService.reset();
        TestClient.reset();
        RecordingSdk.install(new RecordingSdk() {
            @Override
            public String getAccountMessageSignature(String message) {
                return "ACCOUNT-SIGNATURE of " + message;
            }
        });
        AttesterProxyController.resetSdkForTesting();
        AttesterProxyController.reset();

        // before initialize it fails naming itself
        ApproovException e = assertThrows(ApproovException.class,
                () -> ApproovService.accountMessageSignature("message"));
        assertEquals("accountMessageSignature: SDK not initialized", e.getMessage());

        ApproovService.initialize(ApplicationProvider.getApplicationContext(), CONFIG);
        assertEquals("ACCOUNT-SIGNATURE of message", ApproovService.accountMessageSignature("message"));
        assertFalse("not public", hasPublicMethod(ApproovService.class, "getAccountMessageSignature"));
    }
}

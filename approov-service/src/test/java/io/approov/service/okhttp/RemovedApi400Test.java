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

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.Set;

/**
 * The 4.0.0 public API has no service mutator, no precheck, no setUseApproovStatusIfNoToken and no message signing
 * types or methods other than the one switch, and it has the request policy, the status header and the switch.
 */
public class RemovedApi400Test {
    private static final String PACKAGE = "io.approov.service.okhttp.";

    private static Set<String> publicMethods(Class<?> type) {
        Set<String> names = new HashSet<>();
        for (Method method : type.getMethods())
            names.add(method.getName());
        return names;
    }

    private static boolean isPublicType(String name) {
        try {
            return Modifier.isPublic(Class.forName(PACKAGE + name).getModifiers());
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    @Test
    public void theMutatorAndTheSigningTypesAreGone() {
        for (String type : new String[] {"ApproovServiceMutator", "ApproovDefaultMessageSigning",
                "ApproovDefaultMessageSigning$SignatureParametersFactory",
                "ApproovDefaultMessageSigning$RequiredBodyDigestException", "ApproovRequestMutations"})
            assertFalse(type + " must not be public API", isPublicType(type));
    }

    @Test
    public void theRemovedMethodsAreGone() {
        Set<String> names = publicMethods(ApproovService.class);
        for (String removed : new String[] {"setServiceMutator", "getServiceMutator", "precheck",
                "setUseApproovStatusIfNoToken", "getUseApproovStatusIfNoToken", "getAccountMessageSignature",
                "getInstallMessageSignature", "setUseInstallMessageSigning", "setUseAccountMessageSigning",
                "setUseInstallAndAccountMessageSigning", "setDefaultFactory", "putHostFactory",
                "buildSignatureParameters", "combined"})
            assertFalse(removed + " must be removed", names.contains(removed));
    }

    @Test
    public void theReplacementsArePresent() throws Exception {
        Set<String> names = publicMethods(ApproovService.class);
        for (String present : new String[] {"setRequestPolicy", "getRequestPolicy", "setStatusHeader",
                "getStatusHeader", "setMessageSigningEnabled", "isMessageSigningEnabled", "networkInterceptor"})
            assertTrue(present + " must be present", names.contains(present));
        ApproovService.class.getMethod("setRequestPolicy", ApproovRequestPolicy.class);
        ApproovService.class.getMethod("setRequestPolicy", String.class, ApproovRequestPolicy.class);
        ApproovService.class.getMethod("getRequestPolicy");
        ApproovService.class.getMethod("getRequestPolicy", String.class);
        assertTrue(isPublicType("ApproovRequestPolicy"));
        if (ApproovRequestPolicy.values().length != 2)
            fail("two policy values");
        // ApproovNetworkException is the documented type for a network status, no longer deprecated
        assertFalse(ApproovNetworkException.class.isAnnotationPresent(Deprecated.class));
    }
}

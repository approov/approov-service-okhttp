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
import static org.junit.Assert.fail;

import io.approov.sdk.Approov;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import okhttp3.HttpUrl;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * Checks the message signatures of a request as a backend does: it rebuilds the RFC 9421 signature base from the
 * request that the server received and the URL that the app sent, and verifies the install signature with the install
 * public key of the SDK and the account signature with the test account key of the mini SDK.
 */
final class SignatureCheck {
    // the mini-SDK's default test account message signing key (MiniAttesterConfig); a test key only, never a real
    // account key
    private static final String MINI_SDK_ACCOUNT_KEY_BASE64 =
            "ajNBV3k2b0ZHSGczOG5ZVG05X0tCaFpVeUR2TFh5S2ZlZHQ4YkpHUXh6b3MzQzVfUVhwZ3B5M0o3eWtyVFM2Rw==";

    private static final Pattern COMPONENT = Pattern.compile("\"([^\"]*)\"");

    private SignatureCheck() {
    }

    /**
     * Asserts that the request has one install and one account signature, and that each verifies.
     *
     * @param what names the request in a failure
     * @param recorded is the request that the server received
     * @param url is the URL of the request as the app sent it, which is the signed target URI
     */
    static void assertBothSignaturesVerify(String what, RecordedRequest recorded, HttpUrl url) throws Exception {
        assertEquals(what + ": one Signature header", 1, recorded.getHeaders().values("Signature").size());
        assertEquals(what + ": one Signature-Input header", 1, recorded.getHeaders().values("Signature-Input").size());
        Map<String, String> inputs = members(recorded.getHeader("Signature-Input"));
        Map<String, String> signatures = members(recorded.getHeader("Signature"));
        assertEquals(what + ": both signatures: " + inputs,
                Arrays.asList(ApproovMessageSigning.SIG_ID_INSTALL, ApproovMessageSigning.SIG_ID_ACCOUNT),
                new ArrayList<>(inputs.keySet()));
        assertEquals(what, inputs.keySet(), signatures.keySet());
        for (Map.Entry<String, String> input : inputs.entrySet()) {
            String member = input.getKey();
            List<String> components = components(input.getValue());
            assertTrue(what + ": " + member + " covers @target-uri", components.contains("@target-uri"));
            String value = signatures.get(member);
            assertTrue(what + ": " + value, value.startsWith(":") && value.endsWith(":"));
            byte[] signature = Base64.getDecoder().decode(value.substring(1, value.length() - 1));
            String base = signatureBase(recorded, url, components, input.getValue());
            assertTrue(what + ": the " + member + " signature verifies over\n" + base,
                    verify(member, input.getValue(), base, signature));
        }
    }

    // verifies one signature over the signature base
    private static boolean verify(String member, String input, String base, byte[] signature) throws Exception {
        byte[] message = base.getBytes(StandardCharsets.UTF_8);
        if (input.contains("alg=\"hmac-sha256\"")) {
            assertEquals(ApproovMessageSigning.SIG_ID_ACCOUNT, member);
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(Base64.getDecoder().decode(MINI_SDK_ACCOUNT_KEY_BASE64), "HmacSHA256"));
            return Arrays.equals(mac.doFinal(message), signature);
        } else if (input.contains("alg=\"ecdsa-p256-sha256\"")) {
            assertEquals(ApproovMessageSigning.SIG_ID_INSTALL, member);
            assertEquals("RFC 9421 ecdsa-p256-sha256 is the raw r||s", 64, signature.length);
            PublicKey key = KeyFactory.getInstance("EC").generatePublic(
                    new X509EncodedKeySpec(Base64.getDecoder().decode(Approov.getInstallPublicKey())));
            Signature verifier = Signature.getInstance("SHA256withECDSA");
            verifier.initVerify(key);
            verifier.update(message);
            return verifier.verify(rawToDer(signature));
        }
        fail("unexpected algorithm: " + input);
        return false;
    }

    // rebuilds the RFC 9421 signature base
    private static String signatureBase(RecordedRequest recorded, HttpUrl url, List<String> components,
                                        String signatureParams) {
        StringBuilder base = new StringBuilder();
        for (String component : components) {
            base.append('"').append(component).append("\": ")
                    .append(componentValue(recorded, url, component)).append('\n');
        }
        return base.append("\"@signature-params\": ").append(signatureParams).toString();
    }

    private static String componentValue(RecordedRequest recorded, HttpUrl url, String component) {
        String query = url.encodedQuery();
        switch (component) {
            case "@method":
                return recorded.getMethod();
            case "@target-uri":
                return url.toString();
            case "@authority":
                return url.host() + ":" + url.port();
            case "@scheme":
                return url.scheme();
            case "@path":
                return url.encodedPath();
            case "@query":
                return (query == null) ? "?" : "?" + query;
            case "@request-target":
                return url.encodedPath() + ((query == null) ? "" : "?" + query);
            default:
                assertFalse("unexpected derived component " + component, component.startsWith("@"));
                List<String> values = recorded.getHeaders().values(component);
                assertFalse("covered header " + component + " was not received", values.isEmpty());
                StringBuilder joined = new StringBuilder();
                for (String value : values) {
                    if (joined.length() > 0)
                        joined.append(", ");
                    joined.append(value.trim());
                }
                return joined.toString();
        }
    }

    // the component names of an inner list such as ("@method" "@target-uri");alg=...
    private static List<String> components(String innerList) {
        assertTrue(innerList, innerList.startsWith("("));
        String inside = innerList.substring(1, innerList.indexOf(')'));
        List<String> components = new ArrayList<>();
        Matcher matcher = COMPONENT.matcher(inside);
        while (matcher.find())
            components.add(matcher.group(1));
        return components;
    }

    // splits a structured field dictionary into its members, keeping each value as sent
    private static Map<String, String> members(String dictionary) {
        assertNotNull("the header is missing", dictionary);
        Map<String, String> members = new LinkedHashMap<>();
        int depth = 0;
        boolean quoted = false;
        int start = 0;
        for (int i = 0; i <= dictionary.length(); i++) {
            char c = (i < dictionary.length()) ? dictionary.charAt(i) : ',';
            if (quoted) {
                if (c == '\\')
                    i++;
                else if (c == '"')
                    quoted = false;
            } else if (c == '"') {
                quoted = true;
            } else if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            } else if ((c == ',') && (depth == 0)) {
                String member = dictionary.substring(start, i).trim();
                int eq = member.indexOf('=');
                members.put(member.substring(0, eq), member.substring(eq + 1));
                start = i + 1;
            }
        }
        return members;
    }

    // converts a raw r||s ECDSA signature to DER for java.security
    private static byte[] rawToDer(byte[] raw) {
        byte[] r = new BigInteger(1, Arrays.copyOfRange(raw, 0, 32)).toByteArray();
        byte[] s = new BigInteger(1, Arrays.copyOfRange(raw, 32, 64)).toByteArray();
        byte[] der = new byte[6 + r.length + s.length];
        der[0] = 0x30;
        der[1] = (byte) (4 + r.length + s.length);
        der[2] = 0x02;
        der[3] = (byte) r.length;
        System.arraycopy(r, 0, der, 4, r.length);
        der[4 + r.length] = 0x02;
        der[5 + r.length] = (byte) s.length;
        System.arraycopy(s, 0, der, 6 + r.length, s.length);
        return der;
    }
}

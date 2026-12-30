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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.approov.sdk.Approov;
import io.approov.mocksdk.testing.AttesterProxyController;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.math.BigInteger;
import java.net.InetAddress;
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
import java.util.concurrent.TimeUnit;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import okhttp3.Headers;
import okhttp3.HttpUrl;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.tls.HandshakeCertificates;
import okhttp3.tls.HeldCertificate;

/**
 * Message signing covers the same fixed components on every host and every path: @method, @target-uri and the
 * token, trace and status headers that the package added. Both signatures are checked against a signature base
 * rebuilt from the request the server received, with the mini-SDK install public key and test account key. A
 * signature that the SDK fails to produce leaves the request unsigned, and it is still sent.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class FactoryDelegation370Test {
    // the mini-SDK's default test account message signing key, a test key only
    private static final String MINI_SDK_ACCOUNT_KEY_BASE64 =
            "ajNBV3k2b0ZHSGczOG5ZVG05X0tCaFpVeUR2TFh5S2ZlZHQ4YkpHUXh6b3MzQzVfUVhwZ3B5M0o3eWtyVFM2Rw==";

    private final MockWebServer server = new MockWebServer();
    private RequestPathProbe probe;
    private HandshakeCertificates clientHandshake;

    // a mini-sdk whose message signature calls throw while signaturesFail is set
    private static final class FailingSignaturesSdk extends RecordingSdk {
        volatile boolean signaturesFail;

        @Override
        public String getInstallMessageSignature(String message) {
            if (signaturesFail)
                throw new IllegalStateException("install signature failure");
            return super.getInstallMessageSignature(message);
        }

        @Override
        public String getAccountMessageSignature(String message) {
            if (signaturesFail)
                throw new IllegalStateException("account signature failure");
            return super.getAccountMessageSignature(message);
        }
    }

    private FailingSignaturesSdk sdk;

    @Before
    public void setUp() throws Exception {
        // one server reached as localhost and as 127.0.0.1, both protected by Approov
        HeldCertificate certificate = new HeldCertificate.Builder()
                .addSubjectAlternativeName("localhost")
                .addSubjectAlternativeName("127.0.0.1")
                .build();
        server.useHttps(new HandshakeCertificates.Builder().heldCertificate(certificate).build()
                .sslSocketFactory(), false);
        server.start(InetAddress.getByName("localhost"), 0);
        clientHandshake = new HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate())
                .build();
        AttesterProxyController.resetSdkForTesting();
        AttesterProxyController.reset();
        AttesterProxyController.loadScenarioJson("{\"activeCase\": \"delegation\", \"cases\": {\"delegation\": {"
                + "\"protectedDomains\": [\"localhost\", \"127.0.0.1\"],"
                + "\"pins\": {\"public-key-sha256\": {\"localhost\": [], \"127.0.0.1\": []}}}}}");
        sdk = RecordingSdk.install(new FailingSignaturesSdk());
        ApproovService.reset();
        TestClient.reset();
        ApproovService.initialize(androidx.test.core.app.ApplicationProvider.getApplicationContext(),
                LocalHttpsFixture.CONFIG);
        TestClient.setBuilder(new okhttp3.OkHttpClient.Builder()
                .sslSocketFactory(clientHandshake.sslSocketFactory(), clientHandshake.trustManager())
                .protocols(java.util.Collections.singletonList(Protocol.HTTP_1_1)));
        TestSigning.install();
        probe = new RequestPathProbe(null);
    }

    @After
    public void tearDown() throws Exception {
        probe.close();
        server.shutdown();
        RecordingSdk.uninstall();
        AttesterProxyController.reset();
        ApproovService.reset();
        TestClient.reset();
    }

    private Request get(String host, String path) {
        HttpUrl url = server.url(path).newBuilder().host(host).build();
        return new Request.Builder().url(url).get().build();
    }

    private RecordedRequest send(Request request) throws Exception {
        server.enqueue(new MockResponse().setBody("ok"));
        RequestPathProbe.assertOk(request.url().encodedPath(), probe.execute(request));
        return server.takeRequest(5, TimeUnit.SECONDS);
    }

    // the components that the package covers on a request with no body
    private static final List<String> FIXED_COMPONENTS =
            Arrays.asList("@method", "@target-uri", "approov-token", "approov-traceid", "approov-status");

    @Test
    public void theFixedComponentsAreSignedAndVerify() throws Exception {
        for (String path : new String[] {"/download/x?a=b", "/other"}) {
            Map<String, List<String>> covered = verifyBothSignatures(send(get("localhost", path)));
            for (Map.Entry<String, List<String>> member : covered.entrySet())
                assertEquals(path + ": " + member.getKey(), FIXED_COMPONENTS, member.getValue());
        }
    }

    @Test
    public void everyHostIsSignedWithTheSameComponents() throws Exception {
        Map<String, List<String>> second = verifyBothSignatures(send(get("127.0.0.1", "/download/x")));
        Map<String, List<String>> first = verifyBothSignatures(send(get("localhost", "/download/x")));
        assertEquals(first, second);
        for (Map.Entry<String, List<String>> member : second.entrySet())
            assertEquals(member.getKey(), FIXED_COMPONENTS, member.getValue());
    }

    @Test
    public void aSignatureTheSdkFailsToProduceLeavesTheRequestUnsigned() throws Exception {
        sdk.signaturesFail = true;
        RecordedRequest request = send(get("localhost", "/other"));
        assertNull(request.getHeader("Signature"));
        assertNull(request.getHeader("Signature-Input"));
        assertNotNull("the token header is still sent", request.getHeader("Approov-Token"));

        // control: the next request is signed when the SDK produces the signatures
        sdk.signaturesFail = false;
        verifyBothSignatures(send(get("localhost", "/other")));
    }

    // ==================================================================================
    // the independent verifier
    // ==================================================================================

    // verifies both signatures against a base rebuilt from the received request, returning the covered
    // components of each member
    private Map<String, List<String>> verifyBothSignatures(RecordedRequest request) throws Exception {
        Map<String, List<String>> covered = verifySignatures(request);
        assertEquals(Arrays.asList("install", "account"), new ArrayList<>(covered.keySet()));
        return covered;
    }

    private Map<String, List<String>> verifySignatures(RecordedRequest request) throws Exception {
        Map<String, String> inputs = members(request.getHeader("Signature-Input"));
        Map<String, String> signatures = members(request.getHeader("Signature"));
        assertEquals(inputs.keySet(), signatures.keySet());
        Map<String, List<String>> covered = new LinkedHashMap<>();
        for (Map.Entry<String, String> input : inputs.entrySet()) {
            String inner = input.getValue();
            List<String> components = new ArrayList<>();
            for (String name : inner.substring(1, inner.indexOf(')')).split(" ")) {
                if (!name.isEmpty())
                    components.add(name.substring(1, name.length() - 1));
            }
            StringBuilder base = new StringBuilder();
            for (String component : components)
                base.append('"').append(component).append("\": ").append(value(request, component)).append('\n');
            base.append("\"@signature-params\": ").append(inner);
            String sig = signatures.get(input.getKey());
            byte[] signature = Base64.getDecoder().decode(sig.substring(1, sig.length() - 1));
            assertTrue(input.getKey() + " must verify", verify(input.getKey(), base.toString(), signature));
            covered.put(input.getKey(), components);
        }
        return covered;
    }

    private static String value(RecordedRequest request, String component) {
        switch (component) {
            case "@method":
                return request.getMethod();
            case "@target-uri":
                return "https://" + request.getHeader("Host").toLowerCase() + request.getPath();
            case "@authority":
                return request.getHeader("Host").toLowerCase();
            case "@path":
                return request.getPath().split("\\?")[0];
            default:
                assertFalse("unexpected derived component " + component, component.startsWith("@"));
                Headers headers = request.getHeaders();
                assertFalse(component + " was not received", headers.values(component).isEmpty());
                return String.join(", ", headers.values(component));
        }
    }

    private static boolean verify(String member, String base, byte[] signature) throws Exception {
        byte[] message = base.getBytes(StandardCharsets.UTF_8);
        if (member.equals("account")) {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(Base64.getDecoder().decode(MINI_SDK_ACCOUNT_KEY_BASE64), "HmacSHA256"));
            return Arrays.equals(mac.doFinal(message), signature);
        }
        assertEquals(64, signature.length);
        PublicKey key = KeyFactory.getInstance("EC").generatePublic(
                new X509EncodedKeySpec(Base64.getDecoder().decode(Approov.getInstallPublicKey())));
        Signature verifier = Signature.getInstance("SHA256withECDSA");
        verifier.initVerify(key);
        verifier.update(message);
        return verifier.verify(rawToDer(signature));
    }

    // splits a Signature or Signature-Input header into its members, keeping each value as sent
    private static Map<String, String> members(String header) {
        Map<String, String> members = new LinkedHashMap<>();
        if (header == null)
            return members;
        for (String member : header.split(",\\s*(?=[a-z]+=[(:])")) {
            int eq = member.indexOf('=');
            members.put(member.substring(0, eq), member.substring(eq + 1));
        }
        return members;
    }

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

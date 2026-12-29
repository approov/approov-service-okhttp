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

import android.util.Base64;

import io.approov.util.okhttp.tink.subtle.EllipticCurves;

import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import io.approov.util.okhttp.http.sfv.ByteSequenceItem;
import io.approov.util.okhttp.http.sfv.Dictionary;
import io.approov.util.okhttp.http.sfv.ListElement;
import io.approov.util.okhttp.sig.ComponentProvider;
import io.approov.util.okhttp.sig.SignatureBaseBuilder;
import io.approov.util.okhttp.sig.SignatureParameters;
import okhttp3.HttpUrl;
import okhttp3.Request;
import okhttp3.RequestBody;
import okio.Buffer;
import okio.BufferedSink;
import okio.ByteString;
import okio.HashingSink;
import okio.Okio;

/**
 * ApproovMessageSigning adds the HTTP message signatures (RFC 9421) to a request that the Approov interceptor
 * protects, as the last change the interceptor makes to the attempt. It is internal to the package: the app only turns
 * signing on or off with ApproovService.setMessageSigningEnabled.
 * <p>
 * A request that carries the Approov token header gets two signatures, as the members of one Signature and one
 * Signature-Input header: "install" (ecdsa-p256-sha256 with the per installation key held in the device secure
 * hardware) and "account" (hmac-sha256 with the account key). Both cover the same components: @method, @target-uri,
 * the token, trace and status headers that the package added, Authorization, Content-Length and Content-Type when the
 * request carries them, and Content-Digest when a digest of the body can be computed. Each signature has created and
 * an expires 15 seconds later. A signature that cannot be produced is left out and the request goes ahead with the
 * other one, or unsigned, since your backend API is the enforcement point. Signing never fails a request. The SDK
 * gives no account signature if the account has no message signing secret, and the token then has no mskid claim,
 * so that case is logged at debug level only.
 */
final class ApproovMessageSigning {
    // logging tag
    private static final String TAG = "ApproovMsgSign";

    // the SHA-256 digest algorithm, used for body digests
    static final String DIGEST_SHA256 = "sha-256";

    // the ECDSA P-256 with SHA-256 algorithm, used when signing with the install private key
    static final String ALG_ES256 = "ecdsa-p256-sha256";

    // the HMAC with SHA-256 algorithm, used when signing with the account signing key
    static final String ALG_HS256 = "hmac-sha256";

    // the Signature dictionary member name for the install message signature
    static final String SIG_ID_INSTALL = "install";

    // the Signature dictionary member name for the account message signature
    static final String SIG_ID_ACCOUNT = "account";

    // the lifetime of a signature in seconds, from created to expires, which must encompass the worst case request
    // retry time and clock skew
    static final long EXPIRES_LIFETIME = 15;

    // the headers covered when the request carries them, in this order
    private static final String[] OPTIONAL_HEADERS = {"Authorization", "Content-Length", "Content-Type"};

    // the algorithms in the order the signatures are emitted
    private static final List<String> ALGS = Collections.unmodifiableList(Arrays.asList(ALG_ES256, ALG_HS256));

    // true once a missing install signature, a missing account signature, and a request left unsigned have
    // been logged at a visible level, after which they are logged at debug level
    private static final AtomicBoolean installMissingLogged = new AtomicBoolean();
    private static final AtomicBoolean accountMissingLogged = new AtomicBoolean();
    private static final AtomicBoolean unsignedLogged = new AtomicBoolean();

    /**
     * Construction is disallowed as this is a static only class.
     */
    private ApproovMessageSigning() {
    }

    // clears the once per process flags of the missing signature logs
    static void resetMissingSignatureLogsForTesting() {
        installMissingLogged.set(false);
        accountMissingLogged.set(false);
        unsignedLogged.set(false);
    }

    // logs that a request proceeds unsigned, as an error the first time in the process and at debug level after;
    // the first time is only used up when the error is written, so that a level set later still shows it once
    private static void logUnsigned(String line) {
        if (ApproovLog.isEnabled(ApproovLogLevel.ERROR) && unsignedLogged.compareAndSet(false, true))
            ApproovLog.e(TAG, line);
        else
            ApproovLog.d(TAG, line);
    }

    /**
     * Signs a request that the Approov interceptor has protected, if it carries the Approov token header. Any
     * failure leaves the request unsigned, and it is logged.
     *
     * @param request is the request as the Approov interceptor left it
     * @param changes is the protection the Approov interceptor applied to it
     * @return the request with the signature headers added, or the request unchanged if it is not signed
     */
    static Request sign(Request request, ApproovRequestMutations changes) {
        // any failure, including a RuntimeException from the SDK or from building the headers, leaves the request
        // unsigned so that nothing but an IOException leaves the request path
        try {
            return signOrThrow(request, changes);
        } catch (RuntimeException e) {
            logUnsigned("Message signing: failed to add the signatures, proceeding unsigned: " + e);
            return request;
        }
    }

    /**
     * Builds the signature parameters for a request: the covered components and the created and expires times.
     * A body digest is added to the request held by the provider when one can be computed.
     *
     * @param provider is the component provider for the request
     * @param changes is the protection the Approov interceptor applied to it
     * @return the signature parameters, with no algorithm set
     */
    static SignatureParameters buildSignatureParameters(OkHttpComponentProvider provider,
            ApproovRequestMutations changes) {
        SignatureParameters params = new SignatureParameters()
                .addComponentIdentifier(ComponentProvider.DC_METHOD)
                .addComponentIdentifier(ComponentProvider.DC_TARGET_URI);
        long currentTime = ApproovService.signatureTimeMillis() / 1000;
        params.setCreated(currentTime);
        params.setExpires(currentTime + EXPIRES_LIFETIME);
        params.addComponentIdentifier(changes.getTokenHeaderKey());
        if (changes.getTraceIDHeaderKey() != null)
            params.addComponentIdentifier(changes.getTraceIDHeaderKey());
        if (changes.getStatusHeaderKey() != null)
            params.addComponentIdentifier(changes.getStatusHeaderKey());
        for (String headerName : OPTIONAL_HEADERS) {
            if (provider.hasField(headerName))
                params.addComponentIdentifier(headerName);
        }
        generateBodyDigest(provider, params);
        return params;
    }

    /**
     * Signs a request, throwing any RuntimeException for sign to handle.
     *
     * @param request is the request as the Approov interceptor left it
     * @param changes is the protection the Approov interceptor applied to it
     * @return the request with the signature headers added, or the request unchanged if it is not signed
     */
    private static Request signOrThrow(Request request, ApproovRequestMutations changes) {
        if ((changes == null) || (changes.getTokenHeaderKey() == null)) {
            // the request doesn't have an Approov token header, so we don't need to sign it
            return request;
        }
        OkHttpComponentProvider provider = new OkHttpComponentProvider(request);
        SignatureParameters params = buildSignatureParameters(provider, changes);

        // generate a signature per algorithm over the same covered components, each with its own signature
        // base since the base includes the algorithm
        Map<String, ListElement<?>> signatures = new LinkedHashMap<>();
        Map<String, ListElement<?>> signatureInputs = new LinkedHashMap<>();
        // the reason each signature that could not be produced is missing, by signature identifier
        Map<String, String> missing = new LinkedHashMap<>();
        for (String alg : ALGS) {
            SignatureParameters algParams = new SignatureParameters(params).setAlg(alg);
            // WARNING never log the message as it contains an Approov token which provides access to your API
            String message;
            try {
                message = new SignatureBaseBuilder(algParams, provider).createSignatureBase();
            } catch (Exception e) {
                logUnsigned("Message signing: failed to build the signature base, proceeding unsigned: " + e);
                return request;
            }
            String sigId = ALG_ES256.equals(alg) ? SIG_ID_INSTALL : SIG_ID_ACCOUNT;
            byte[] signature = ALG_ES256.equals(alg) ? installSignature(message, missing)
                    : accountSignature(message, missing);
            if (signature == null) {
                // this signature could not be produced so we proceed with any other
                continue;
            }
            signatures.put(sigId, ByteSequenceItem.valueOf(signature));
            signatureInputs.put(sigId, algParams.toComponentValue());
        }
        if (signatures.isEmpty()) {
            StringBuilder line = new StringBuilder("Message signing: no signature produced, proceeding unsigned");
            for (Map.Entry<String, String> entry : missing.entrySet())
                line.append(": ").append(entry.getKey()).append(" signature ").append(entry.getValue());
            logUnsigned(line.toString());
            return request;
        }
        for (Map.Entry<String, String> entry : missing.entrySet()) {
            String line = "Message signing: " + entry.getKey() + " signature " + entry.getValue()
                    + ", signed without it";
            boolean install = SIG_ID_INSTALL.equals(entry.getKey());
            if (!install && (hasMskidClaim(request, changes) == Boolean.FALSE)) {
                // an account without a message signing secret gets no account signature, and its token has no
                // mskid claim, so this is not a problem
                ApproovLog.d(TAG, line + ", the token has no mskid claim");
                continue;
            }
            AtomicBoolean logged = install ? installMissingLogged : accountMissingLogged;
            if (ApproovLog.isEnabled(ApproovLogLevel.WARNING) && logged.compareAndSet(false, true))
                ApproovLog.w(TAG, line);
            else
                ApproovLog.d(TAG, line);
        }

        // each signature is a Byte Sequence member of the same Signature and Signature-Input dictionaries,
        // serialized as colon delimited base64 (for example install=:<base64>:), on the request held by the
        // component provider as it may carry the body digest
        return provider.getRequest().newBuilder()
                .header("Signature", Dictionary.valueOf(signatures).serialize())
                .header("Signature-Input", Dictionary.valueOf(signatureInputs).serialize())
                .build();
    }

    /**
     * Determines if the Approov token of a request has an mskid claim, which the token has only if the account has a
     * message signing secret. The token is never logged.
     *
     * @param request is the request that carries the token header
     * @param changes is the protection the Approov interceptor applied to it
     * @return TRUE if the claims have mskid, FALSE if they do not, or null if the claims cannot be read, as for an
     * encrypted token
     */
    static Boolean hasMskidClaim(Request request, ApproovRequestMutations changes) {
        try {
            String value = request.header(changes.getTokenHeaderKey());
            if (value == null)
                return null;
            String prefix = changes.getTokenHeaderPrefix();
            String token = ((prefix != null) && value.startsWith(prefix)) ? value.substring(prefix.length()) : value;
            String[] parts = token.split("\\.", -1);
            if (parts.length != 3)
                return null;
            byte[] payload = Base64.decode(parts[1], Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
            JSONObject claims = new JSONObject(new String(payload, StandardCharsets.UTF_8));
            return claims.has("mskid");
        } catch (Exception e) {
            // claims that cannot be read are reported as unknown, and the exception is not kept as it can quote the
            // token
            return null;
        }
    }

    /**
     * Produces the install message signature over the given message as the raw 64 byte r||s value that
     * ecdsa-p256-sha256 requires.
     *
     * @param message is the signature base
     * @param missing receives the reason if the signature is not available
     * @return the signature bytes, or null if not available
     */
    private static byte[] installSignature(String message, Map<String, String> missing) {
        String base64;
        try {
            base64 = ApproovService.installMessageSignature(message);
        } catch (ApproovException e) {
            missing.put(SIG_ID_INSTALL, "unavailable: " + e);
            return null;
        }
        if (base64.isEmpty()) {
            missing.put(SIG_ID_INSTALL, "unavailable");
            return null;
        }
        byte[] signature;
        try {
            signature = Base64.decode(base64, Base64.NO_WRAP);
        } catch (Exception e) {
            missing.put(SIG_ID_INSTALL, "not base64: " + e);
            return null;
        }
        // decode the signature from ASN.1 DER format
        try {
            return es256DerToRaw(signature);
        } catch (Exception e) {
            missing.put(SIG_ID_INSTALL, "not ASN.1 DER ES256: " + e);
            return null;
        }
    }

    /**
     * Converts an ASN.1 DER encoded ECDSA P-256 signature, as the SDK returns the install message signature,
     * to the raw 64 byte r||s form that ecdsa-p256-sha256 requires. Only the canonical DER encoding of the
     * result is accepted, since the Tink conversion does not check that r and s fit in 32 bytes.
     *
     * @param der is the DER encoded signature
     * @return the raw r||s signature
     * @throws IllegalArgumentException if der is not a canonical DER ES256 signature
     */
    static byte[] es256DerToRaw(byte[] der) {
        byte[] raw;
        byte[] canonical;
        try {
            raw = EllipticCurves.ecdsaDer2Ieee(der, 64);
            canonical = EllipticCurves.ecdsaIeee2Der(raw);
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new IllegalArgumentException("Not an ASN.1 DER ES256 signature: " + e, e);
        }
        if (!Arrays.equals(canonical, der))
            throw new IllegalArgumentException("Not an ASN.1 DER ES256 signature: integer exceeds 32 bytes");
        return raw;
    }

    /**
     * Produces the account message signature over the given message, which may not be available as the
     * account key is only delivered on a successful attestation.
     *
     * @param message is the signature base
     * @param missing receives the reason if the signature is not available
     * @return the signature bytes, or null if not available
     */
    private static byte[] accountSignature(String message, Map<String, String> missing) {
        String base64;
        try {
            base64 = ApproovService.accountMessageSignature(message);
        } catch (ApproovException e) {
            missing.put(SIG_ID_ACCOUNT, "unavailable: " + e);
            return null;
        }
        if (base64.isEmpty()) {
            missing.put(SIG_ID_ACCOUNT, "unavailable");
            return null;
        }
        try {
            return Base64.decode(base64, Base64.NO_WRAP);
        } catch (Exception e) {
            missing.put(SIG_ID_ACCOUNT, "not base64: " + e);
            return null;
        }
    }

    /**
     * Generates a SHA-256 digest of the request body as a Content-Digest header, if the body can be read without
     * consuming it, and adds the header to the covered components. A request with no body, a one shot body or a
     * duplex body gets no digest. A body of unknown length that can be read again has a digest, and so has an
     * empty body.
     *
     * @param provider is the component provider for the request, which receives the request with the header
     * @param params is the signature parameters to be updated
     * @return true if the body digest was generated, false otherwise
     */
    static boolean generateBodyDigest(OkHttpComponentProvider provider, SignatureParameters params) {
        RequestBody body = provider.getRequest().body();
        if ((body == null) || body.isOneShot() || body.isDuplex())
            return false;

        // hash the body as it is written, into a sink that discards the bytes, so that the body is never held in
        // memory
        HashingSink hashingSink = HashingSink.sha256(Okio.blackhole());
        ByteString digest;
        try (BufferedSink sink = Okio.buffer(hashingSink)) {
            body.writeTo(sink);
            sink.flush();
            digest = hashingSink.hash();
        } catch (IOException | RuntimeException e) {
            // a body that fails while it is written gets no digest; the exception is not logged as it may quote
            // the body
            ApproovLog.w(TAG, "Message signing: body digest not generated: the body failed while it was "
                    + "written: " + e.getClass().getName());
            return false;
        }

        // add the digest to the request and to the covered components
        Dictionary digestHeader = Dictionary.valueOf(Collections.singletonMap(
                DIGEST_SHA256, ByteSequenceItem.valueOf(digest.toByteArray())));
        provider.setRequest(provider.getRequest().newBuilder()
                .header("Content-Digest", digestHeader.serialize())
                .build());
        params.addComponentIdentifier("Content-Digest");
        return true;
    }

    // OkHttpComponentProvider implements the ComponentProvider interface for OkHttp requests, deriving every
    // component from the request URL exactly as OkHttp sends it so that the backend reconstructs the same
    // values, and never parsing it again with java.net.URI, which encodes some characters differently
    static final class OkHttpComponentProvider implements ComponentProvider {
        // the request being signed
        private Request request;

        // the URL of the request
        private HttpUrl okURL;

        /**
         * Constructs a component provider for a request.
         *
         * @param request is the OkHttp request to be wrapped
         */
        OkHttpComponentProvider(Request request) {
            this.request = request;
            this.okURL = request.url();
        }

        /**
         * Gets the request being signed.
         *
         * @return the request
         */
        public Request getRequest() {
            return request;
        }

        /**
         * Sets the request being signed, such as when a body digest header is added.
         *
         * @param request is the new request
         */
        public void setRequest(Request request) {
            this.request = request;
            this.okURL = request.url();
        }

        /**
         * Gets the host of the request without any port, as OkHttp holds it (in lowercase, and an IPv6
         * address without brackets).
         *
         * @return the host of the request
         */
        String getHost() {
            return okURL.host();
        }

        @Override
        public String getMethod() {
            return request.method();
        }

        /**
         * Gets the @authority derived component, which is the lowercase host, in brackets for an IPv6
         * address, followed by the port only if it is not the default port of the scheme.
         *
         * @return the authority of the request
         */
        @Override
        public String getAuthority() {
            String host = okURL.host();
            String authority = (host.indexOf(':') >= 0) ? "[" + host + "]" : host;
            if (okURL.port() != HttpUrl.defaultPort(okURL.scheme()))
                authority += ":" + okURL.port();
            return authority;
        }

        @Override
        public String getScheme() {
            return okURL.scheme();
        }

        /**
         * Gets the @target-uri derived component, which is the URL as OkHttp sends it: without any user info
         * (user:password@) and without any fragment, as OkHttp sends neither. The rest of the string is exactly as
         * HttpUrl.toString() gives it, never encoded, decoded or normalized again.
         *
         * @return the target URI of the request
         */
        @Override
        public String getTargetUri() {
            String url = okURL.toString();
            String fragment = okURL.encodedFragment();
            if (fragment != null)
                url = url.substring(0, url.length() - fragment.length() - 1);
            if (!okURL.encodedUsername().isEmpty() || !okURL.encodedPassword().isEmpty()) {
                // the user info is encoded, so the first '@' after the scheme ends it
                int start = url.indexOf("://") + 3;
                int at = url.indexOf('@', start);
                if (at >= 0)
                    url = url.substring(0, start) + url.substring(at + 1);
            }
            return url;
        }

        /**
         * Gets the @request-target derived component, which is the path and query as they appear in the
         * request line.
         *
         * @return the request target of the request
         */
        @Override
        public String getRequestTarget() {
            String query = okURL.encodedQuery();
            return (query == null) ? okURL.encodedPath() : okURL.encodedPath() + "?" + query;
        }

        @Override
        public String getPath() {
            return okURL.encodedPath();
        }

        /**
         * Gets the @query derived component, which is the query as sent with its leading "?", or "?" alone
         * if there is none.
         *
         * @return the query of the request
         */
        @Override
        public String getQuery() {
            String query = okURL.encodedQuery();
            return (query == null) ? "?" : "?" + query;
        }

        /**
         * Gets the @query-param derived component for a name, which is the encoded name from the component
         * identifier. The value is the decoded value of the parameter encoded again with the
         * application/x-www-form-urlencoded percent-encode set, with a space as %20.
         *
         * @param name is the encoded name of the query parameter
         * @return the value of the query parameter, or null if it occurs more than once
         */
        @Override
        public String getQueryParam(String name) {
            List<String> values = okURL.queryParameterValues(formDecode(name));
            if (values.isEmpty()) {
                throw new IllegalArgumentException("Could not find query parameter named " + name);
            } else if (values.size() > 1) {
                // a query parameter that occurs more than once must not be included in the signature, which we
                // indicate by returning null, and the whole @query should be signed instead
                return null;
            }
            String value = values.get(0);
            return (value == null) ? "" : formEncode(value);
        }

        // decodes application/x-www-form-urlencoded text where + is a space and %XX a byte of UTF-8, keeping
        // a malformed escape as it is
        private static String formDecode(String text) {
            if ((text.indexOf('%') < 0) && (text.indexOf('+') < 0))
                return text;
            Buffer out = new Buffer();
            for (int i = 0; i < text.length(); ) {
                int c = text.codePointAt(i);
                if (c == '+') {
                    out.writeByte(' ');
                } else if ((c == '%') && (i + 2 < text.length())
                        && (Character.digit(text.charAt(i + 1), 16) >= 0)
                        && (Character.digit(text.charAt(i + 2), 16) >= 0)) {
                    out.writeByte((Character.digit(text.charAt(i + 1), 16) << 4)
                            | Character.digit(text.charAt(i + 2), 16));
                    i += 3;
                    continue;
                } else {
                    out.writeUtf8CodePoint(c);
                }
                i += Character.charCount(c);
            }
            return out.readUtf8();
        }

        // percent-encodes UTF-8 text with the application/x-www-form-urlencoded percent-encode set, which
        // leaves only ASCII letters, digits and *-._
        private static String formEncode(String text) {
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            StringBuilder out = new StringBuilder(bytes.length);
            for (byte b : bytes) {
                int c = b & 0xff;
                if (((c >= 'a') && (c <= 'z')) || ((c >= 'A') && (c <= 'Z')) || ((c >= '0') && (c <= '9'))
                        || (c == '*') || (c == '-') || (c == '.') || (c == '_')) {
                    out.append((char) c);
                } else {
                    out.append('%').append(HEX_DIGITS[c >> 4]).append(HEX_DIGITS[c & 0xf]);
                }
            }
            return out.toString();
        }

        // the hexadecimal digits used for percent-encoding
        private static final char[] HEX_DIGITS = "0123456789ABCDEF".toCharArray();

        @Override
        public String getStatus() {
            throw new IllegalStateException("Only requests are supported");
        }

        @Override
        public boolean hasField(String name) {
            return !fieldValues(name).isEmpty();
        }

        @Override
        public String getField(String name) {
            return ComponentProvider.combineFieldValues(fieldValues(name));
        }

        /**
         * Gets the values of a header field as OkHttp will send them. The request is signed by the last network
         * interceptor, after the OkHttp BridgeInterceptor and the app's own network interceptors, so its headers,
         * Content-Type and Content-Length included, are the headers on the wire.
         *
         * @param name is the field name
         * @return the values of the field, or an empty list if it is not sent
         */
        private List<String> fieldValues(String name) {
            return request.headers(name);
        }

        @Override
        public boolean hasBody() {
            return request.body() != null;
        }
    }
}

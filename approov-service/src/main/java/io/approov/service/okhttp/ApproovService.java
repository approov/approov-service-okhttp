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

import android.content.Context;
import androidx.annotation.VisibleForTesting;

import io.approov.sdk.Approov;

import java.io.IOException;
import java.security.cert.Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import javax.net.ssl.SSLPeerUnverifiedException;

import okhttp3.Call;
import okhttp3.CertificatePinner;
import okhttp3.Connection;
import okhttp3.Handshake;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * ApproovService provides a mediation layer to the Approov SDK, enabling secure token-based
 * authentication and dynamic pinning for network requests. It offers methods to initialize
 * the SDK, configure token headers, handle secure strings, and manage OkHttp clients.
 */
public class ApproovService {
    // logging tag
    private static final String TAG = "ApproovService";

    // default header that will be added to Approov enabled requests
    private static final String APPROOV_TOKEN_HEADER = "Approov-Token";

    // default header that will carry any optional Approov TraceID debug value from the SDK
    private static final String APPROOV_TRACE_ID_HEADER = "Approov-TraceID";

    // default header that will carry the Approov token fetch status
    private static final String APPROOV_STATUS_HEADER = "Approov-Status";

    // default prefix to be added before the Approov token by default
    private static final String APPROOV_TOKEN_PREFIX = "";

    // name for the default builder
    private static final String DEFAULT_BUILDER_NAME = "_default";

    // true once any initialize has succeeded, including bypass mode with an empty Approov config string
    private static boolean approovServiceEnabled = false;

    // true once the Approov SDK is initialized and Approov protection is active
    private static boolean approovProtectionEnabled = false;

    // the Attestation Response Code (ARC) from the most recent fetch result, or empty if none
    private static String lastARC = "";

    // the Approov pinning interceptor shared by every client, created on first use
    private static ApproovPinningInterceptor pinningInterceptor = null;

    // builders to be used for new OkHttp clients where each can be named
    private static Map<String, OkHttpClient.Builder> okHttpBuilders = new HashMap<>();

    // cached OkHttpClients to use for each of the named builders
    private static Map<String, OkHttpClient> okHttpClients = new HashMap<>();

    // header to be used to send Approov tokens
    private static String approovTokenHeader = APPROOV_TOKEN_HEADER;

    // header used to send any optional Approov TraceID debug value provided by the SDK
    private static String approovTraceIDHeader = APPROOV_TRACE_ID_HEADER;

    // header used to report the Approov token fetch status to the backend, or null if disabled
    private static String approovStatusHeader = APPROOV_STATUS_HEADER;

    // any prefix String to be added before the transmitted Approov token
    private static String approovTokenPrefix = APPROOV_TOKEN_PREFIX;

    // any header to be used for binding in Approov tokens or null if not set
    private static String bindingHeader = null;

    // the request policy for every host without a policy of its own
    private static ApproovRequestPolicy requestPolicy = ApproovRequestPolicy.ALWAYS_PROCEED;

    // the request policies for individual hosts, keyed by the normalized host
    private static Map<String, ApproovRequestPolicy> hostRequestPolicies = new HashMap<>();

    // true if message signing is enabled
    private static boolean messageSigningEnabled = true;

    // map of headers that should have their values substituted for secure strings, mapped to their
    // required prefixes
    private static Map<String, String> substitutionHeaders = new HashMap<>();

    // set of query parameters that may be substituted, specified by the key name and mapped to the
    // compiled Pattern
    private static Map<String, Pattern> substitutionQueryParams = new HashMap<>();

    // set of URL regexs that should be excluded from any Approov protection, mapped to the compiled Pattern
    private static Map<String, Pattern> exclusionURLRegexs = new HashMap<>();

    /**
     * Construction is disallowed as this is a static only class.
     */
    private ApproovService() {
    }

    /**
     * Converts a RuntimeException thrown by an Approov SDK call into an ApproovException with it as the
     * cause, logged at error level. No SDK exception may escape on the request path, since OkHttp rethrows
     * anything other than an IOException on its dispatcher thread for an enqueued call, which terminates
     * the app.
     *
     * @param call is the name of the SDK method that threw, for the log
     * @param e is the exception thrown by the SDK
     * @return the exception to throw
     */
    static ApproovException sdkFailure(String call, RuntimeException e) {
        ApproovException wrapped = new ApproovException(e);
        ApproovLog.e(TAG, call + ": " + wrapped.getMessage());
        return wrapped;
    }

    /**
     * Converts a RuntimeException thrown by an Approov SDK signature call into an ApproovException with it as the
     * cause, without a log line: message signing reports a missing signature once per process at its own level,
     * and at debug level after that, with the cause.
     *
     * @param e is the exception thrown by the SDK
     * @return the exception to throw
     */
    static ApproovException signingSdkFailure(RuntimeException e) {
        return new ApproovException(e);
    }

    /**
     * Reports an Approov SDK fetch that returned no result, logged at error level.
     *
     * @param call is the name of the SDK method, for the log and the exception message
     * @return the exception to throw
     */
    static ApproovException sdkNoResult(String call) {
        String message = "Approov SDK " + call + " returned no result";
        ApproovLog.e(TAG, message);
        return new ApproovException(message);
    }

    /**
     * Determines if a header value can be carried by OkHttp, which allows horizontal tab and printable
     * ASCII only. A secure string may break this rule, while a token or trace ID that does is reported
     * as an SDK problem.
     *
     * @param value is the header value
     * @return true if the value can be set, false otherwise
     */
    static boolean isSafeHeaderValue(String value) {
        if (value == null)
            return true;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c != '\t') && ((c < 0x20) || (c > 0x7e)))
                return false;
        }
        return true;
    }

    /**
     * Determines if a secure string substituted into an occurrence of a query parameter reaches the
     * backend unchanged. The URL is parsed as OkHttp will send it and the occurrence is read back from the
     * query, which must be printable ASCII and either the secure string itself or its percent-encoded form.
     * Note that OkHttp silently drops tab, LF, FF and CR from a URL, and an & or a # in the value changes
     * the structure of the URL.
     *
     * @param url is the URL with the secure string substituted
     * @param pattern is the query parameter pattern, whose group 1 is its value
     * @param occurrence is the occurrence of the parameter in the query, counting from 0
     * @param secureString is the secure string substituted
     * @return true if the backend receives the secure string unchanged, false otherwise
     */
    static boolean isCarriedInQuery(String url, Pattern pattern, int occurrence, String secureString) {
        HttpUrl parsed = HttpUrl.parse(url);
        if ((parsed == null) || (parsed.encodedQuery() == null))
            return false;
        Matcher stored = pattern.matcher("?" + parsed.encodedQuery());
        String value = null;
        for (int i = 0; i <= occurrence; i++) {
            if (!stored.find())
                return false;
            value = stored.group(1);
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c < 0x20) || (c > 0x7e))
                return false;
        }
        return value.equals(secureString) || secureString.equals(percentDecode(value));
    }

    /**
     * Decodes %XX escapes as UTF-8, leaving every other character as it is.
     *
     * @param value is the encoded value
     * @return the decoded value, or null if an escape is malformed
     */
    private static String percentDecode(String value) {
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '%') {
                if (i + 2 >= value.length())
                    return null;
                int high = Character.digit(value.charAt(i + 1), 16);
                int low = Character.digit(value.charAt(i + 2), 16);
                if ((high < 0) || (low < 0))
                    return null;
                bytes.write((high << 4) | low);
                i += 2;
            } else {
                byte[] encoded = String.valueOf(c).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                bytes.write(encoded, 0, encoded.length);
            }
        }
        return new String(bytes.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
    }

    /**
     * Reports a header value, set from a value the app supplied, that a header cannot carry. It is logged
     * at error level and returned as an ApproovException naming the header, never quoting the value.
     *
     * @param header is the header name
     * @return the exception to throw
     */
    static ApproovException unsafeHeaderValue(String header) {
        String message = "Approov header " + header + ": invalid character in value";
        ApproovLog.e(TAG, message);
        return new ApproovException(message);
    }

    /**
     * Reports a value issued by the Approov SDK (a token or a trace ID) that a header cannot carry, which
     * is an SDK problem rather than an app configuration error. It is logged at error level and returned
     * as an ApproovException naming the header, never quoting the value.
     *
     * @param what is what the SDK issued, such as "token"
     * @param header is the header name
     * @return the exception to throw
     */
    static ApproovException unsafeSdkValue(String what, String header) {
        String message = "Approov header " + header + ": invalid character in SDK " + what;
        ApproovLog.e(TAG, message);
        return new ApproovException(message);
    }

    /**
     * Initializes the ApproovService with an Approov config string and comment. Any caller in the process may
     * call this and all of them share the same service state. A non-empty Approov config string is always passed
     * to the Approov SDK with the comment unchanged and the SDK decides: a repeat with the same Approov config
     * string and comment returns at once, while anything else the SDK rejects is thrown unchanged with the service
     * state untouched. An empty Approov config string enables the service in bypass mode, without Approov
     * protection, and is ignored once protection is enabled. initialize never resets the configuration: the
     * headers, substitutions, exclusions, the request policy, message signing, the logging level and the OkHttp
     * client builders set before or after it are kept. When protection is first enabled, the pins and the cached
     * clients are rebuilt.
     *
     * @param context is the Application context
     * @param config is your Approov config string, or an empty string for bypass mode with no SDK initialization
     * @param comment is the comment passed to the SDK unchanged, or null for no comment
     * @throws IllegalArgumentException if the context or the Approov config string is null, or the SDK rejects the
     * Approov config string
     * @throws IllegalStateException if the SDK is already initialized with a different Approov config string or comment
     */
    public static void initialize(Context context, String config, String comment) {
        // the pins are rebuilt once the lock is released, keeping the lock order ApproovService then
        // pinning interceptor, and no prefetch is started as the SDK manages prefetching
        if (initializeLocked(context, config, comment)) {
            try {
                rebuildPins();
            } catch (ApproovException e) {
                // the pinning interceptor reads the pins again before its next connection check, and a
                // connection whose pins cannot be read uses OS trust
                ApproovLog.e(TAG, "Approov pins not read: " + e.getMessage());
            }
        }
    }

    /**
     * Performs the state changes of initialize while holding the lock. Any exception from the SDK is
     * thrown before any state is changed.
     *
     * @param context is the Application context
     * @param config is your Approov config string, or an empty string for bypass mode
     * @param comment is the comment passed to the SDK unchanged, or null for no comment
     * @return true if the pins must be rebuilt, false otherwise
     */
    private static synchronized boolean initializeLocked(Context context, String config, String comment) {
        if (context == null)
            throw new IllegalArgumentException("initialize: null context");
        if (config == null)
            throw new IllegalArgumentException("Approov config string must not be null; pass \"\" for bypass mode");

        if (config.isEmpty()) {
            if (approovProtectionEnabled) {
                // an empty Approov config string never downgrades active Approov protection and is not passed to
                // the SDK
                ApproovLog.i(TAG,
                        "initialize: empty Approov config string ignored, Approov protection already enabled");
            } else {
                ApproovLog.i(TAG, "initialize: bypass mode, Approov protection not active");
                approovServiceEnabled = true;
            }
            return false;
        }

        // pass every non-empty Approov config string to the SDK with the comment exactly as given, as the SDK is the
        // only judge of a repeat call and any exception it throws reaches the caller with the state untouched
        boolean newlyInitialized;
        try {
            newlyInitialized = Approov.initialize(context.getApplicationContext(), config, "auto", comment);
        } catch (RuntimeException e) {
            // the message of the exception may quote the Approov config string, so only its class is logged
            ApproovLog.e(TAG, "initialize: Approov SDK failed: " + e.getClass().getName());
            throw e;
        }
        boolean protectionWasEnabled = approovProtectionEnabled;
        approovServiceEnabled = true;
        approovProtectionEnabled = true;
        if (newlyInitialized)
            ApproovLog.i(TAG, "initialize: Approov protection enabled");
        else
            ApproovLog.d(TAG,
                    "initialize: Approov SDK already initialized with the same Approov config string and comment");
        if (!protectionWasEnabled) {
            // the cached clients are rebuilt when protection is first enabled, from the builders that are kept
            okHttpClients = new HashMap<>();
            try {
                Approov.setUserProperty("approov-service-okhttp/" + BuildConfig.APPROOV_SERVICE_VERSION);
            } catch (RuntimeException e) {
                // the property is diagnostic only and must not fail a successful initialization
                ApproovLog.e(TAG, "initialize: Approov user property not set: " + e);
            }
        }

        // the pins are rebuilt when this layer first enables protection (a pinner built before holds no
        // pins) and whenever the SDK reports a new initialization, which may carry new options
        return newlyInitialized || !protectionWasEnabled;
    }

    /**
     * Initializes the ApproovService with an Approov config string and no comment.
     *
     * @param context is the Application context
     * @param config is your Approov config string, or an empty string for bypass mode with no SDK initialization
     * @throws IllegalArgumentException if the context or the Approov config string is null, or the SDK rejects the
     * Approov config string
     * @throws IllegalStateException if the SDK is already initialized with a different Approov config string or comment
     */
    public static void initialize(Context context, String config) {
        // default uses null comment
        initialize(context, config, null);
    }

    /**
     * Determines if the ApproovService is enabled, which is true once any initialize has succeeded,
     * including bypass mode with an empty Approov config string. Before that, requests made through the OkHttpClient
     * are sent without Approov processing.
     *
     * @return true if the service has been enabled by a successful initialize, false otherwise
     */
    public static synchronized boolean isApproovServiceEnabled() {
        return approovServiceEnabled;
    }

    /**
     * Determines if Approov protection is enabled, which is true once the Approov SDK has been initialized
     * by a successful initialize with a non-empty Approov config string. It is false before initialization and in
     * bypass mode, where requests are sent without Approov processing.
     *
     * @return true if the Approov SDK is initialized and requests are protected, false otherwise
     */
    public static synchronized boolean isApproovProtectionEnabled() {
        return approovProtectionEnabled;
    }

    /**
     * Indicates whether the service layer has been initialized, bypass mode included. This is the same as
     * isApproovServiceEnabled().
     *
     * @return true if the service layer has been initialized, false otherwise
     */
    public static synchronized boolean isInitialized() {
        return approovServiceEnabled;
    }

    /**
     * Indicates whether Approov protection is enabled for this service layer instance. If initialization
     * used an empty Approov config string then the layer is initialized but Approov protection is bypassed. This is
     * the same as isApproovProtectionEnabled().
     *
     * @return true if Approov protection is enabled, false otherwise
     */
    public static synchronized boolean isApproovEnabled() {
        return approovProtectionEnabled;
    }

    /**
     * Resets the ApproovService state. This should only be used for testing purposes.
     */
    @VisibleForTesting
    static synchronized void reset() {
        approovServiceEnabled = false;
        approovProtectionEnabled = false;
        lastARC = "";
        pinningInterceptor = null;
        okHttpBuilders = new HashMap<>();
        okHttpClients = new HashMap<>();
        approovTokenHeader = APPROOV_TOKEN_HEADER;
        approovTraceIDHeader = APPROOV_TRACE_ID_HEADER;
        approovStatusHeader = APPROOV_STATUS_HEADER;
        approovTokenPrefix = APPROOV_TOKEN_PREFIX;
        bindingHeader = null;
        requestPolicy = ApproovRequestPolicy.ALWAYS_PROCEED;
        hostRequestPolicies = new HashMap<>();
        messageSigningEnabled = true;
        substitutionHeaders = new HashMap<>();
        substitutionQueryParams = new HashMap<>();
        exclusionURLRegexs = new HashMap<>();
        ApproovLog.setLevel(ApproovLogLevel.INFO);
    }

    /**
     * Sets the logging level of the service layer. ERROR writes errors only, WARNING adds warnings, INFO
     * (the default) adds information and DEBUG adds the debug lines, including the loggable token of each
     * request whose claims include the device ID. OFF writes nothing. The level may be set at any time and
     * is not reset by initialize. Debug logging enabled for the ApproovService tag, with
     * "adb shell setprop log.tag.ApproovService DEBUG", raises any level but OFF to DEBUG without a rebuild.
     * Note that the logging of the Approov SDK itself is not affected.
     *
     * @param level is the logging level to be used
     * @throws IllegalArgumentException if the level is null
     */
    public static void setLoggingLevel(ApproovLogLevel level) {
        if (level == null)
            throw new IllegalArgumentException("setLoggingLevel: null level");
        ApproovLog.setLevel(level);
        ApproovLog.d(TAG, "setLoggingLevel " + level);
    }

    /**
     * Sets a development key indicating that the app is a development version and it should
     * pass attestation even if the app is not registered or it is running on an emulator. The
     * development key value can be rotated at any point in the account if a version of the app
     * containing the development key is accidentally released. This is primarily
     * used for situations where the app package must be modified or resigned in
     * some way as part of the testing process.
     *
     * @param devKey is the development key to be used
     * @throws ApproovException if there was a problem, or if Approov protection is not enabled
     */
    public static synchronized void setDevKey(String devKey) throws ApproovException {
        requireProtection("setDevKey");
        try {
            Approov.setDevKey(devKey);
            ApproovLog.d(TAG, "setDevKey");
        } catch (RuntimeException e) {
            throw sdkFailure("setDevKey", e);
        }
    }

    /**
     * Checks that Approov protection is enabled before a public method uses the Approov SDK, so that the
     * SDK is not called before initialization or in bypass mode, even if another caller initialized it.
     *
     * @param method is the name of the public method, for the exception message
     * @throws ApproovException if Approov protection is not enabled
     */
    private static void requireProtection(String method) throws ApproovException {
        if (!isApproovProtectionEnabled()) {
            ApproovLog.e(TAG, method + ": SDK not initialized");
            throw new ApproovException(method + ": SDK not initialized");
        }
    }

    /**
     * Sets the header that the Approov token is added on, as well as an optional prefix String (such as
     * "Bearer "). By default the token is provided on "Approov-Token" with no prefix. The header is only
     * added with a token if the token fetch succeeded. If no token could be obtained and the request policy lets
     * the request proceed, then the header is sent with an empty token after the prefix, and the status header
     * carries the reason. The layer sets this header itself on every request it protects, replacing any value
     * the app put on it.
     *
     * @param header is the header to place the Approov token on; null is ignored, so that every protected request
     * carries the token header, and is logged as an error
     * @param prefix is any prefix String for the Approov token header, or null for none
     */
    public static synchronized void setTokenHeader(String header, String prefix) {
        if (header == null) {
            // a request without the token header would also go unsigned, so a null name changes nothing
            ApproovLog.e(TAG, "setTokenHeader: null header ignored, the token header and prefix are unchanged");
            return;
        }
        ApproovLog.d(TAG, "setTokenHeader " + header + ", " + prefix);
        approovTokenHeader = header;
        approovTokenPrefix = (prefix != null) ? prefix : APPROOV_TOKEN_PREFIX;
    }

    /**
     * Gets the header that is used to add the Approov token.
     *
     * @return String of the header used for the Approov token, never null
     */
    public static synchronized String getTokenHeader() {
        return approovTokenHeader;
    }

    /**
     * Gets the prefix that is added before the Approov token in the header.
     *
     * @return String of the prefix added before the Approov token
     */
    public static synchronized String getTokenPrefix() {
        return approovTokenPrefix;
    }

    /**
     * Sets the header that any optional Approov TraceID debug value is added on. By default the TraceID is
     * provided on "Approov-TraceID" if one is available.
     *
     * @param header is the header to place the Approov TraceID on, or null to disable the header
     */
    public static synchronized void setTraceIDHeader(String header) {
        ApproovLog.d(TAG, "setTraceIDHeader " + header);
        approovTraceIDHeader = header;
    }

    /**
     * Gets the header that is used to add the optional Approov TraceID.
     *
     * @return String of the header used for the Approov TraceID, or null if disabled
     */
    public static synchronized String getTraceIDHeader() {
        return approovTraceIDHeader;
    }

    /**
     * Sets the header that carries the Approov token fetch status, such as "SUCCESS", "NO_NETWORK" or "REJECTED".
     * By default the status is provided on "Approov-Status". The layer sets it on every request that it protects
     * for an Approov API domain, a successful one included, so that your backend API can see why a request carries
     * no valid token. It is not sent for UNKNOWN_URL or UNPROTECTED_URL, for a failure on a host that is not an
     * Approov API domain, for an excluded request, or for a request that is not https.
     *
     * @param header is the header to place the Approov token fetch status on, or null to disable the header
     */
    public static synchronized void setStatusHeader(String header) {
        ApproovLog.d(TAG, "setStatusHeader " + header);
        approovStatusHeader = header;
    }

    /**
     * Gets the header that is used to add the Approov token fetch status.
     *
     * @return String of the header used for the Approov token fetch status, or null if disabled
     */
    public static synchronized String getStatusHeader() {
        return approovStatusHeader;
    }

    /**
     * Gets the name of a token fetch status as the SDK reports it, which is also the value written in place
     * of a secure string placeholder that could not be fetched.
     *
     * @param approovResults is the token fetch result
     * @return the status name
     */
    static String statusName(Approov.TokenFetchResult approovResults) {
        return approovResults.getStatus().name();
    }

    /**
     * Describes a fetch result for a log line or an exception message as the status name and any ARC and
     * rejection reasons, such as "REJECTED, ARC 1A2B, rejection reasons rooted". It never includes a token,
     * a secure string or a placeholder.
     *
     * @param approovResults is the fetch result
     * @return the description of the fetch result
     */
    static String describeStatus(Approov.TokenFetchResult approovResults) {
        StringBuilder sb = new StringBuilder(approovResults.getStatus().name());
        String arc = approovResults.getARC();
        if ((arc != null) && !arc.isEmpty())
            sb.append(", ARC ").append(arc);
        String reasons = approovResults.getRejectionReasons();
        if ((reasons != null) && !reasons.isEmpty())
            sb.append(", rejection reasons ").append(reasons);
        return sb.toString();
    }

    /**
     * Gets the host of a URL for a log line or an exception message, which never carries its path or query
     * as they may hold personal data or a secret.
     *
     * @param url is the URL
     * @return the host, or "a URL without a host" if there is none
     */
    static String loggableHost(String url) {
        HttpUrl parsed = (url != null) ? HttpUrl.parse(url) : null;
        return (parsed != null) ? parsed.host() : "a URL without a host";
    }

    /**
     * Determines if a host is an Approov API domain, that is a key of the SDK public-key-sha256 pin set
     * other than the "*" managed trust roots key, compared without regard to case and ignoring one
     * trailing dot. An empty pin set, one the SDK fails to provide, or one with content that cannot be used lists no
     * host. A pin set that cannot be read in this way also makes the pin check drop the pins it read earlier and
     * read them again. This only decides
     * what happens to a request whose token fetch failed, as one to a host that is not listed is sent
     * untouched whatever the request policy.
     *
     * @param host is the request host
     * @return true if the host is a key of the pin set, false otherwise
     */
    static boolean isApproovApiHost(String host) {
        Map<String, List<String>> pins;
        try {
            pins = Approov.getPins("public-key-sha256");
        } catch (RuntimeException e) {
            // a pin set that cannot be read lists no host, and the pins read earlier are never used again; the pin
            // check of the request reads them again and logs the error line with the host and the cause
            ApproovLog.d(TAG, "Approov SDK getPins failed: " + e);
            getPinningInterceptor().dropPinsAfterFailedRead();
            return false;
        }
        if (pins == null) {
            ApproovLog.d(TAG, "Approov SDK getPins returned no pins");
            getPinningInterceptor().dropPinsAfterFailedRead();
            return false;
        }
        try {
            ApproovPinningInterceptor.buildPinner(pins, new HashSet<>(), new HashSet<>());
        } catch (RuntimeException e) {
            // a pin set with content that cannot be used lists no host either; the message of the exception may
            // quote a pin, so only its class is logged
            ApproovLog.d(TAG, "Approov SDK getPins gave pins that cannot be used: " + e.getClass().getName());
            getPinningInterceptor().dropPinsAfterFailedRead();
            return false;
        }
        String wanted = ApproovPinningInterceptor.normalizeHost(host);
        for (String domain : pins.keySet()) {
            if ((domain != null) && !domain.equals("*")
                    && ApproovPinningInterceptor.normalizeHost(domain).equals(wanted))
                return true;
        }
        return false;
    }

    /**
     * Builds the value of the Approov token header from a token fetch result, which is the prefix followed by the
     * token, or by nothing if no token is available.
     *
     * @param prefix is the prefix to be placed before the token
     * @param approovResults is the token fetch result
     * @return the value to set on the Approov token header
     */
    static String buildTokenHeaderValue(String prefix, Approov.TokenFetchResult approovResults) {
        String token = approovResults.getToken();
        return prefix + ((token != null) ? token : "");
    }

    /**
     * Determines if a token fetch status is a network status, meaning that the attestation could not be performed
     * because of the network rather than because of the app or device: NO_NETWORK, POOR_NETWORK, UNTRUSTED_NETWORK
     * and CAPTIVE_PORTAL. A status that the layer does not know is not a network status.
     *
     * @param status is the token fetch status to classify
     * @return true if the status is a network status, false otherwise
     */
    static boolean isNetworkStatus(Approov.TokenFetchStatus status) {
        if (status == null)
            return false;
        switch (status) {
            case NO_NETWORK:
            case POOR_NETWORK:
            case UNTRUSTED_NETWORK:
            case CAPTIVE_PORTAL:
                return true;
            default:
                return false;
        }
    }

    /**
     * Builds the exception that reports a fetch that did not succeed: ApproovNetworkException
     * for a network status, which an app can retry, ApproovRejectionException with the ARC and the rejection
     * reasons for REJECTED, and ApproovFetchStatusException for every other status. Each one carries the status.
     *
     * @param what is the operation that fetched, for the message, such as "fetchToken"
     * @param approovResults is the fetch result
     * @return the exception to throw
     */
    static ApproovFetchStatusException statusFailure(String what, Approov.TokenFetchResult approovResults) {
        Approov.TokenFetchStatus status = approovResults.getStatus();
        ApproovFetchStatusException failure;
        if (isNetworkStatus(status)) {
            failure = new ApproovNetworkException(status, what + ": " + status);
        } else if (status == Approov.TokenFetchStatus.REJECTED) {
            String arc = approovResults.getARC();
            String reasons = approovResults.getRejectionReasons();
            // the ARC and the rejection reasons are added only when the SDK gives them
            StringBuilder message = new StringBuilder(what + ": " + status);
            String separator = ": ";
            for (String part : new String[] {arc, reasons}) {
                if ((part != null) && !part.isEmpty()) {
                    message.append(separator).append(part);
                    separator = " ";
                }
            }
            failure = new ApproovRejectionException(message.toString(), arc, reasons);
        } else {
            failure = new ApproovFetchStatusException(status, what + ": " + status);
        }
        return failure;
    }

    /**
     * Gets the token header name and prefix together, so that a request never combines the header of one
     * configuration with the prefix of another if the app changes them while requests are in flight.
     *
     * @return a two element array of the header name and prefix
     */
    static synchronized String[] snapshotTokenHeader() {
        return new String[] { approovTokenHeader, approovTokenPrefix };
    }

    /**
     * Rebuilds the pins if a token fetch result indicates a dynamic configuration update, or that the SDK
     * requires the current pins to be applied without a configuration change.
     *
     * @param approovResults is the token fetch result
     * @throws ApproovException if the SDK fails to provide the configuration
     */
    static void updatePinsIfConfigChanged(Approov.TokenFetchResult approovResults) throws ApproovException {
        // fetch any updated dynamic configuration
        boolean configChanged = approovResults.isConfigChanged();
        if (configChanged) {
            try {
                Approov.fetchConfig();
            } catch (RuntimeException e) {
                throw sdkFailure("fetchConfig", e);
            }
            ApproovLog.d(TAG, "Dynamic configuration updated");
        }

        // rebuild the pins once if either is indicated; pins that cannot be read never fail the request, as the
        // pin check reads them again and the connection uses OS trust while they cannot be read
        if (configChanged || approovResults.isForceApplyPins()) {
            try {
                rebuildPins();
                ApproovLog.d(TAG, "Pins rebuild requested");
            } catch (ApproovException e) {
                ApproovLog.d(TAG, "Pins rebuild requested, pins not read: " + e.getMessage());
            }
        }
    }

    /**
     * Sets a binding header that must be present on all requests using the Approov service. A
     * header should be chosen whose value is unchanging for most requests (such as an
     * Authorization header). A hash of the header value is included in the issued Approov tokens
     * to bind them to the value. This may then be verified by the backend API integration. This
     * method should typically only be called once.
     *
     * @param header is the header to use for Approov token binding
     * @throws IllegalArgumentException if the header is already used for secure string substitution
     */
    public static synchronized void setBindingHeader(String header) {
        ApproovLog.d(TAG, "setBindingHeader " + header);
        if ((header != null) && (substitutionHeaders != null) &&
                (findSubstitutionHeaderKey(header) != null)) {
            throw new IllegalArgumentException("Header " + header +
                    " cannot be used for both token binding and secure string substitution");
        }
        bindingHeader = header;
    }

    /**
     * Gets any current binding header.
     *
     * @return binding header or null if not set
     */
    static synchronized String getBindingHeader() {
        return bindingHeader;
    }

    /**
     * Sets the request policy for every host without a policy of its own. ALWAYS_PROCEED, the default, never fails
     * a request because of a token fetch status. CLOSE_FAILURE fails a request to an Approov API domain whose token
     * fetch returns a failure status other than NO_APPROOV_SERVICE. A call reads the policy once, at its first
     * network attempt, so a change applies only to calls that start after it.
     *
     * @param policy is the request policy, or null for ALWAYS_PROCEED
     */
    public static synchronized void setRequestPolicy(ApproovRequestPolicy policy) {
        requestPolicy = (policy != null) ? policy : ApproovRequestPolicy.ALWAYS_PROCEED;
        ApproovLog.d(TAG, "setRequestPolicy " + requestPolicy);
    }

    /**
     * Sets the request policy for one host, which wins over the policy for every host. The host matches a request
     * host exactly, without regard to case and ignoring one trailing dot, as the pins are looked up. It is never a
     * pattern.
     *
     * @param host is the host the policy applies to
     * @param policy is the request policy for the host, or null to remove the policy of the host
     * @throws IllegalArgumentException if the host is null
     */
    public static synchronized void setRequestPolicy(String host, ApproovRequestPolicy policy) {
        if (host == null)
            throw new IllegalArgumentException("setRequestPolicy: null host");
        String key = ApproovPinningInterceptor.normalizeHost(host);
        if (policy == null)
            hostRequestPolicies.remove(key);
        else
            hostRequestPolicies.put(key, policy);
        ApproovLog.d(TAG, "setRequestPolicy " + key + ", " + ((policy != null) ? policy : "override removed"));
    }

    /**
     * Gets the request policy for every host without a policy of its own.
     *
     * @return the request policy, never null
     */
    public static synchronized ApproovRequestPolicy getRequestPolicy() {
        return requestPolicy;
    }

    /**
     * Gets the request policy that applies to a request to a host: the policy of the host if it has one, or
     * otherwise the policy for every host.
     *
     * @param host is the request host
     * @return the request policy, never null
     * @throws IllegalArgumentException if the host is null
     */
    public static synchronized ApproovRequestPolicy getRequestPolicy(String host) {
        if (host == null)
            throw new IllegalArgumentException("getRequestPolicy: null host");
        ApproovRequestPolicy policy = hostRequestPolicies.get(ApproovPinningInterceptor.normalizeHost(host));
        return (policy != null) ? policy : requestPolicy;
    }

    /**
     * Turns message signing on or off. It is on by default. While it is on, every request that carries the
     * Approov token header gets the install and the account message signatures, as two members of one Signature
     * and one Signature-Input header. While it is off, the layer adds no Signature, Signature-Input or
     * Content-Digest header.
     *
     * @param enabled is true to sign requests, false to send them unsigned
     */
    public static synchronized void setMessageSigningEnabled(boolean enabled) {
        ApproovLog.d(TAG, "setMessageSigningEnabled " + enabled);
        messageSigningEnabled = enabled;
    }

    /**
     * Determines if message signing is on.
     *
     * @return true if requests are signed, false otherwise
     */
    public static synchronized boolean isMessageSigningEnabled() {
        return messageSigningEnabled;
    }

    /**
     * Reads the configuration that governs every network attempt of one call: the request policy, the request
     * policies of individual hosts and the exclusions. A call reads it once, at its first network attempt.
     *
     * @return the configuration as it is now, which later changes do not affect
     */
    static synchronized RequestConfig snapshotRequestConfig() {
        return new RequestConfig(requestPolicy, new HashMap<>(hostRequestPolicies),
                new ArrayList<>(exclusionURLRegexs.values()));
    }

    // the configuration that governs every network attempt of one call, read once at its first attempt
    static final class RequestConfig {
        private final ApproovRequestPolicy policy;
        private final Map<String, ApproovRequestPolicy> hostPolicies;
        private final List<Pattern> exclusions;

        RequestConfig(ApproovRequestPolicy policy, Map<String, ApproovRequestPolicy> hostPolicies,
                List<Pattern> exclusions) {
            this.policy = policy;
            this.hostPolicies = hostPolicies;
            this.exclusions = exclusions;
        }

        /**
         * Gets the request policy for a host, as getRequestPolicy(host) gives it at the time of the reading.
         *
         * @param host is the request host
         * @return the request policy
         */
        ApproovRequestPolicy policyFor(String host) {
            ApproovRequestPolicy hostPolicy = hostPolicies.get(ApproovPinningInterceptor.normalizeHost(host));
            return (hostPolicy != null) ? hostPolicy : policy;
        }

        /**
         * Determines if a URL matches one of the exclusions.
         *
         * @param url is the request URL
         * @return true if the request is excluded from Approov processing
         */
        boolean isExcluded(HttpUrl url) {
            String text = url.toString();
            for (Pattern pattern : exclusions) {
                if (pattern.matcher(text).find())
                    return true;
            }
            return false;
        }
    }

    /**
     * Adds the name of a header which should be subject to secure strings substitution. This
     * means that if the header is present then the value will be used as a key to look up a
     * secure string value which will be substituted into the header value instead. This allows
     * easy migration to the use of secure strings. It applies to every request processed after the
     * call, through any client already obtained. A required prefix may be specified to deal with cases
     * such as the use of "Bearer " prefixed before values in an authorization header. Note that a secure
     * string is only substituted into a request sent over TLS. If the secure string fetch fails and the
     * request proceeds, the fetch status name (such as "REJECTED" or "UNKNOWN_KEY") is placed after
     * the prefix instead.
     *
     * @param header is the header to be marked for substitution
     * @param requiredPrefix is any required prefix to the value being substituted or null if not required
     * @throws IllegalArgumentException if the header is null or is already used for token binding
     */
    public static synchronized void addSubstitutionHeader(String header, String requiredPrefix) {
        ApproovLog.d(TAG, "addSubstitutionHeader " + header + ", " + requiredPrefix);
        // a null header would fail every protected request, so it is refused here
        if (header == null)
            throw new IllegalArgumentException("addSubstitutionHeader: null header");
        if ((bindingHeader != null) && header.equalsIgnoreCase(bindingHeader)) {
            throw new IllegalArgumentException("Header " + header +
                    " cannot be used for both token binding and secure string substitution");
        }

        // header names are case-insensitive so remove any equivalent entry first, keeping the casing of the
        // latest call
        String existingKey = findSubstitutionHeaderKey(header);
        if (existingKey != null)
            substitutionHeaders.remove(existingKey);
        if (requiredPrefix == null)
            substitutionHeaders.put(header, "");
        else
            substitutionHeaders.put(header, requiredPrefix);
    }

    /**
     * Removes a header previously added using addSubstitutionHeader.
     *
     * @param header is the header to be removed for substitution
     */
    public static synchronized void removeSubstitutionHeader(String header) {
        ApproovLog.d(TAG, "removeSubstitutionHeader " + header);
        String existingKey = findSubstitutionHeaderKey(header);
        if (existingKey != null)
            substitutionHeaders.remove(existingKey);
    }

    /**
     * Finds the stored substitution header key matching a header name without regard to case.
     *
     * @param header is the header name to find
     * @return the stored key, or null if there is none
     */
    private static String findSubstitutionHeaderKey(String header) {
        if ((header == null) || (substitutionHeaders == null))
            return null;
        for (String key : substitutionHeaders.keySet()) {
            if (header.equalsIgnoreCase(key))
                return key;
        }
        return null;
    }

    /**
     * Gets the map of headers that are subject to substitution.
     *
     * @return a map of headers that are subject to substitution, mapped to the required prefix
     */
    public static synchronized Map<String, String> getSubstitutionHeaders() {
        return new HashMap<>(substitutionHeaders);
    }

    /**
     * Adds a key name for a query parameter that should be subject to secure strings substitution.
     * This means that if the query parameter is present in a URL then the value will be used as a
     * key to look up a secure string value which will be substituted as the query parameter value
     * instead. This allows easy migration to the use of secure strings. It applies to every request
     * processed after the call, through any client already obtained. The key is matched as a literal
     * string and every occurrence of it in the query is substituted. Note that a secure string is only
     * substituted into a request sent over TLS. If the secure string fetch fails and the request proceeds,
     * the fetch status name (such as "REJECTED" or "UNKNOWN_KEY") becomes the value instead.
     *
     * @param key is the query parameter key name to be added for substitution
     */
    public static synchronized void addSubstitutionQueryParam(String key) {
        if (key == null) {
            ApproovLog.e(TAG, "addSubstitutionQueryParam: null key ignored");
            return;
        }
        ApproovLog.d(TAG, "addSubstitutionQueryParam " + key);
        try {
            // the key is quoted so that a key such as "a.b" never matches another parameter
            // an empty value matches too, so that it is reported as a value that cannot be a secure string key
            Pattern pattern = Pattern.compile("[\\?&]" + Pattern.quote(key) + "=([^&;]*)");
            substitutionQueryParams.put(key, pattern);
        } catch (PatternSyntaxException e) {
            ApproovLog.e(TAG, "addSubstitutionQueryParam " + key + " error: " + e.getMessage());
        }
    }

    /**
     * Removes a query parameter key name previously added using addSubstitutionQueryParam.
     *
     * @param key is the query parameter key name to be removed for substitution
     */
    public static synchronized void removeSubstitutionQueryParam(String key) {
        ApproovLog.d(TAG, "removeSubstitutionQueryParam " + key);
        substitutionQueryParams.remove(key);
    }

    /**
     * Gets the map of substitution query parameters.
     *
     * @return a map of query parameters to be substituted, mapped to the compiled Pattern
     */
    public static synchronized Map<String, Pattern> getSubstitutionQueryParams() {
        return new HashMap<>(substitutionQueryParams);
    }

    /**
     * Adds an exclusion URL regular expression. A request whose URL contains a match for it is sent untouched: the
     * layer fetches no token, adds no header, substitutes no secure string, adds no signature and does not check
     * the connection against the Approov pins, so it uses OS trust only. The pins are only updated by a token
     * fetch, which an excluded request does not make, so an excluded request that was pinned could become unable
     * to connect after a pin change. Excluding a URL on an Approov API domain therefore also removes its pinning.
     * A call reads the exclusions once, at its first network attempt.
     *
     * @param urlRegex is the regular expression that will be compared against URLs to exclude them; an
     * invalid regular expression is logged as an error and nothing is added
     */
    public static synchronized void addExclusionURLRegex(String urlRegex) {
        if (urlRegex == null) {
            ApproovLog.e(TAG, "addExclusionURLRegex: null expression ignored");
            return;
        }
        try {
            Pattern pattern = Pattern.compile(urlRegex);
            exclusionURLRegexs.put(urlRegex, pattern);
            ApproovLog.d(TAG, "addExclusionURLRegex " + urlRegex);
        } catch (PatternSyntaxException e) {
            ApproovLog.e(TAG, "addExclusionURLRegex " + urlRegex + " error: " + e.getMessage());
        }
    }

    /**
     * Removes an exclusion URL regular expression previously added using addExclusionURLRegex.
     *
     * @param urlRegex is the regular expression that will be compared against URLs to exclude them
     */
    public static synchronized void removeExclusionURLRegex(String urlRegex) {
        ApproovLog.d(TAG, "removeExclusionURLRegex " + urlRegex);
        exclusionURLRegexs.remove(urlRegex);
    }

    /**
     * Gets a copy of the current exclusion URL regexs.
     *
     * @return Map<String, Pattern> of the exclusion regexs to their respective Patterns
     */
    public static synchronized Map<String, Pattern> getExclusionURLRegexs() {
        return new HashMap<>(exclusionURLRegexs);
    }

    /**
     * Gets the device ID used by Approov to identify the particular device that the SDK is running on. Note
     * that different Approov apps on the same device will return a different ID. Moreover, the ID may be
     * changed by an uninstall and reinstall of the app.
     *
     * @return String of the device ID
     * @throws ApproovException if there was a problem, or if Approov protection is not enabled
     */
    public static String getDeviceID() throws ApproovException {
        requireProtection("getDeviceID");
        try {
            String deviceID = Approov.getDeviceID();
            ApproovLog.d(TAG, "getDeviceID: " + deviceID);
            return deviceID;
        } catch (RuntimeException e) {
            throw sdkFailure("getDeviceID", e);
        }
    }

    /**
     * Gets the current time in milliseconds since the epoch, adjusted by the offset between the device clock
     * and the clock of the Approov servers that the SDK learns at each attestation. Before the installation's
     * first attestation it is the device clock. Message signatures take their created and expires times from
     * it, so that a device whose clock is wrong still signs within the window your backend accepts. Use it for
     * timestamps of your own that your backend compares with its clock. If the server time is not available,
     * it is the device clock.
     *
     * @return the current time in milliseconds since the epoch, adjusted to the Approov servers' clock
     * @throws ApproovException if Approov protection is not enabled or the SDK call fails
     */
    public static long getServerAdjustedCurrentTimeMS() throws ApproovException {
        requireProtection("getServerAdjustedCurrentTimeMS");
        try {
            return sdkServerAdjustedTimeMS();
        } catch (RuntimeException e) {
            throw sdkFailure("getServerAdjustedCurrentTimeMS", e);
        }
    }

    /**
     * Gets the time message signatures are stamped with, in milliseconds since the epoch: the server adjusted
     * time while protection is enabled, so that a wrong device clock does not put created and expires outside
     * the backend's window, and the device clock otherwise. A signature is never left out for want of it, so
     * an SDK failure falls back to the device clock and is logged.
     *
     * @return the time for the created and expires signature parameters, in milliseconds since the epoch
     */
    static long signatureTimeMillis() {
        if (isApproovProtectionEnabled()) {
            try {
                return sdkServerAdjustedTimeMS();
            } catch (RuntimeException e) {
                ApproovLog.w(TAG, "Message signing: server adjusted time unavailable, using the device clock: " + e);
            }
        }
        return System.currentTimeMillis();
    }

    /**
     * Gets the server adjusted time from the Approov SDK.
     *
     * @return the current time in milliseconds since the epoch, adjusted to the Approov servers' clock
     * @throws RuntimeException as the SDK call throws it, such as an IllegalStateException before
     *         initialization, or an IllegalStateException if the Approov SDK the app runs with is older than
     *         the one the package is built against and does not have the method
     */
    private static long sdkServerAdjustedTimeMS() {
        try {
            return Approov.getServerAdjustedCurrentTimeMS();
        } catch (LinkageError e) {
            throw new IllegalStateException("Approov SDK has no getServerAdjustedCurrentTimeMS", e);
        }
    }

    /**
     * Directly sets the data hash to be included in subsequently fetched Approov tokens. If the hash is
     * different from any previously set value then this will cause the next token fetch operation to
     * fetch a new token with the correct payload data hash. The hash appears in the
     * 'pay' claim of the Approov token as a base64 encoded string of the SHA256 hash of the
     * data. Note that the data is hashed locally and never sent to the Approov cloud service.
     *
     * @param data is the data to be hashed and set in the token
     * @throws ApproovException if there was a problem, or if Approov protection is not enabled
     */
    public static void setDataHashInToken(String data) throws ApproovException {
        requireProtection("setDataHashInToken");
        try {
            Approov.setDataHashInToken(data);
            ApproovLog.d(TAG, "setDataHashInToken");
        } catch (RuntimeException e) {
            throw sdkFailure("setDataHashInToken", e);
        }
    }

    /**
     * Performs an Approov token fetch for the given URL. This should be used in situations where it
     * is not possible to use the networking interception to add the token. This will
     * likely require network access so may take some time to complete. The request policy does not apply:
     * every status other than SUCCESS throws an ApproovFetchStatusException with the status, as
     * ApproovNetworkException for a network status, where a user initiated retry of the operation should be
     * allowed, or as ApproovRejectionException for REJECTED. Note that the returned token should NEVER be
     * cached by your app, you should call this function when it is needed.
     *
     * @param url is the full URL (including path) for the token fetch
     * @return String of the fetched token
     * @throws ApproovException if there was a problem, or if Approov protection is not enabled
     */
    public static String fetchToken(String url) throws ApproovException {
        requireProtection("fetchToken");
        // fetch the Approov token
        Approov.TokenFetchResult approovResults = directFetch("fetchApproovTokenAndWait",
                () -> Approov.fetchApproovTokenAndWait(url));
        ApproovLog.d(TAG, "fetchToken: " + approovResults.getStatus());
        if (approovResults.getStatus() != Approov.TokenFetchStatus.SUCCESS)
            throw statusFailure("fetchToken", approovResults);
        return approovResults.getToken();
    }

    /**
     * Gets the account message signature of a message from the SDK, for message signing. It uses the account
     * signing key that the SDK receives after a successful fetch if the facility is enabled for the account.
     *
     * @param message is the message whose content is to be signed
     * @return String of the base64 encoded message signature
     * @throws ApproovException if no signature is available, the SDK fails, or Approov protection is not enabled
     */
    static String accountMessageSignature(String message) throws ApproovException {
        requireProtection("accountMessageSignature");
        try {
            String signature = Approov.getAccountMessageSignature(message);
            if (signature == null)
                throw new ApproovException("no account signature available");
            return signature;
        } catch (RuntimeException e) {
            throw signingSdkFailure(e);
        }
    }

    /**
     * Gets the install message signature of a message from the SDK, for message signing. It uses the app install
     * signing key, an ECC key pair whose private key is held by the secure element or trusted execution environment
     * of the device.
     *
     * @param message is the message whose content is to be signed
     * @return String of the base64 encoded message signature in ASN.1 DER format
     * @throws ApproovException if no signature is available, the SDK fails, or Approov protection is not enabled
     */
    static String installMessageSignature(String message) throws ApproovException {
        requireProtection("installMessageSignature");
        try {
            String signature = Approov.getInstallMessageSignature(message);
            if (signature == null)
                throw new ApproovException("no install signature available");
            return signature;
        } catch (RuntimeException e) {
            throw signingSdkFailure(e);
        }
    }

    /**
     * Fetches a secure string with the given key. If newDef is not null then a
     * secure string for the particular app instance may be defined. In this case the
     * new value is returned as the secure string. Use of an empty string for newDef removes
     * the string entry. Note that this call may require network transaction and thus may block
     * for some time, so should not be called from the UI thread. The request policy does not apply: UNKNOWN_KEY
     * returns null, and every other status than SUCCESS throws an ApproovFetchStatusException with the status, as
     * ApproovNetworkException for a network status, where a user initiated retry of the operation should be
     * allowed, or as ApproovRejectionException for REJECTED. Note that the returned string should NEVER be cached
     * by your app, you should call this function when it is needed.
     *
     * @param key is the secure string key to be looked up
     * @param newDef is any new definition for the secure string, or null for lookup only
     * @return secure string (should not be cached by your app) or null if it was not defined
     * @throws ApproovException if there was a problem, or if Approov protection is not enabled
     */
    public static String fetchSecureString(String key, String newDef) throws ApproovException {
        requireProtection("fetchSecureString");
        // determine the type of operation as the values themselves cannot be logged
        String type = "lookup";
        if (newDef != null)
            type = "definition";

        // fetch any secure string keyed by the value, catching any exceptions the SDK might throw
        Approov.TokenFetchResult approovResults = directFetch("fetchSecureStringAndWait",
                () -> Approov.fetchSecureStringAndWait(key, newDef));
        ApproovLog.d(TAG, "fetchSecureString " + type + " for " + key + ": " + approovResults.getStatus());
        // UNKNOWN_KEY means that no secure string is defined for the key, which is not a failure
        if (approovResults.getStatus() == Approov.TokenFetchStatus.UNKNOWN_KEY)
            return null;
        if (approovResults.getStatus() != Approov.TokenFetchStatus.SUCCESS)
            throw statusFailure("fetchSecureString " + type + " for " + key, approovResults);
        return approovResults.getSecureString();
    }

    /**
     * Fetches a custom JWT with the given payload. Note that this call will require network
     * transaction and thus will block for some time, so should not be called from the UI thread.
     * The request policy does not apply: every status other than SUCCESS throws an ApproovFetchStatusException with
     * the status, as ApproovNetworkException for a network status, where a user initiated retry of the operation
     * should be allowed, or as ApproovRejectionException for REJECTED.
     *
     * @param payload is the marshaled JSON object for the claims to be included
     * @return custom JWT string
     * @throws ApproovException if there was a problem, or if Approov protection is not enabled
     */
    public static String fetchCustomJWT(String payload) throws ApproovException {
        requireProtection("fetchCustomJWT");
        // fetch the custom JWT catching any exceptions the SDK might throw
        Approov.TokenFetchResult approovResults = directFetch("fetchCustomJWTAndWait",
                () -> Approov.fetchCustomJWTAndWait(payload));
        ApproovLog.d(TAG, "fetchCustomJWT: " + approovResults.getStatus());
        if (approovResults.getStatus() != Approov.TokenFetchStatus.SUCCESS)
            throw statusFailure("fetchCustomJWT", approovResults);
        return approovResults.getToken();
    }

    /**
     * Gets the Attestation Response Code (ARC) from the most recent token, secure string or custom JWT
     * fetch made by this layer, either by the interceptor or by a direct method. It performs no fetch of its
     * own, so it can be read after a rejected request to correlate with your backend API. An empty string
     * is returned if no fetch has been made, if the last fetch carried no ARC or failed without a result,
     * or if ARC is not enabled for the account. Note that it is preferable to obtain the ARC on the server
     * side where possible.
     *
     * @return the ARC of the most recent fetch, or an empty string
     */
    public static synchronized String getLastARC() {
        return lastARC;
    }

    /**
     * Records the ARC of a fetch result as the most recent one. An empty or null ARC clears the previous
     * value, as the ARC belongs to the last fetch.
     *
     * @param approovResults is the fetch result, or null if the fetch failed without a result
     */
    static synchronized void recordLastARC(Approov.TokenFetchResult approovResults) {
        String arc = (approovResults != null) ? approovResults.getARC() : null;
        lastARC = (arc != null) ? arc : "";
    }

    // a fetch made by the SDK for a direct method
    private interface DirectFetch {
        Approov.TokenFetchResult fetch();
    }

    /**
     * Performs a fetch for a direct method and records its ARC. A RuntimeException from the SDK, or a fetch
     * that returns no result, is thrown as an ApproovException and leaves no ARC.
     *
     * @param call is the name of the SDK method, for the exception message
     * @param fetch is the SDK call
     * @return the fetch result, never null
     * @throws ApproovException if the SDK throws or returns no result
     */
    private static Approov.TokenFetchResult directFetch(String call, DirectFetch fetch) throws ApproovException {
        Approov.TokenFetchResult approovResults;
        try {
            approovResults = fetch.fetch();
        } catch (RuntimeException e) {
            recordLastARC(null);
            throw sdkFailure(call, e);
        }
        if (approovResults == null) {
            recordLastARC(null);
            throw sdkNoResult(call);
        }
        recordLastARC(approovResults);

        // a configuration change reported on any fetch updates the pins that the clients apply
        updatePinsIfConfigChanged(approovResults);
        return approovResults;
    }

    /**
     * Sets an install attributes token to be sent to the server and associated with this particular app
     * installation for future Approov token fetches. The token must be signed, within its expiry time and
     * bound to the correct device ID for it to be accepted by the server. Calling this method ensures that
     * the next call to fetch an Approov token will not use a cached version, so that this information can
     * be transmitted to the server.
     *
     * @param attrs is the signed JWT holding the new install attributes
     * @throws ApproovException if the attrs parameter is invalid, or if Approov protection is not enabled
     */
    public static void setInstallAttributes(String attrs) throws ApproovException {
        requireProtection("setInstallAttributes");
        try {
            Approov.setInstallAttrsInToken(attrs);
            ApproovLog.d(TAG, "setInstallAttributes");
        } catch (RuntimeException e) {
            throw sdkFailure("setInstallAttrsInToken", e);
        }
    }

    /**
     * Sets an install attributes token to be sent to the server, as setInstallAttributes does.
     *
     * @param attrs is the signed JWT holding the new install attributes
     * @throws ApproovException if the attrs parameter is invalid or the SDK is not initialized
     */
    public static void setInstallAttrsInToken(String attrs) throws ApproovException {
        requireProtection("setInstallAttrsInToken");
        try {
            Approov.setInstallAttrsInToken(attrs);
            ApproovLog.d(TAG, "setInstallAttrsInToken");
        } catch (RuntimeException e) {
            throw sdkFailure("setInstallAttrsInToken", e);
        }
    }

    /**
     * Rebuilds the pins in the pinning interceptor after a dynamic configuration change or when Approov
     * protection is enabled. The pins are built without holding the ApproovService lock, so that the lock
     * order is always ApproovService then pinning interceptor.
     *
     * @throws ApproovException if the SDK fails to provide pins that the layer can use, in which case the pins
     * read earlier are dropped and every connection check reads them again, using OS trust while they cannot be
     * read; it is not logged here, so the caller logs it
     */
    static void rebuildPins() throws ApproovException {
        ApproovPinningInterceptor interceptor;
        synchronized (ApproovService.class) {
            if (pinningInterceptor == null) {
                // a new interceptor builds the current pins as it is constructed
                getPinningInterceptor();
                return;
            }
            interceptor = pinningInterceptor;
        }
        interceptor.buildPins();
    }

    /**
     * Checks the connection of a network attempt against the current pins, using the pinning interceptor shared
     * by every client.
     *
     * @param chain is the network chain of the attempt
     * @param request is the attempt as it is to be sent
     * @throws IOException if the pin check fails
     */
    static void checkPins(Interceptor.Chain chain, Request request) throws IOException {
        getPinningInterceptor().check(chain, request);
    }

    /**
     * Gets the pinning interceptor shared by every client, creating it on first use.
     *
     * @return the shared pinning interceptor
     */
    private static synchronized ApproovPinningInterceptor getPinningInterceptor() {
        if (pinningInterceptor == null)
            pinningInterceptor = new ApproovPinningInterceptor();
        return pinningInterceptor;
    }

    /**
     * Gets the current CertificatePinner.
     *
     * @return the current CertificatePinner
     */
    @VisibleForTesting
    static synchronized CertificatePinner getCertificatePinner() {
        return getPinningInterceptor().getCertificatePinner();
    }

    /**
     * Sets the OkHttpClient.Builder to be used for constructing the Approov OkHttpClient for a
     * named builder. This allows custom configurations to be set, with additional interceptors and
     * properties. This clears the appropriate cached OkHttp client so should only be called when an
     * actual builder change is required.
     *
     * @param builderName is the name of the builder to set
     * @param builder is the OkHttpClient.Builder to be used as a basis for the Approov OkHttpClient
     */
    public static synchronized void setOkHttpClientBuilder(String builderName, OkHttpClient.Builder builder) {
        ApproovLog.d(TAG, "OkHttp client builder set for " + builderName);
        OkHttpClient.Builder oldBuilder = okHttpBuilders.put(builderName, builder);
        if (oldBuilder != builder)
            // force a rebuild of the client if the builder has changed
            okHttpClients.remove(builderName);
    }

    /**
     * Sets the OkHttpClient.Builder to be used for constructing the default Approov OkHttpClient.
     * This allows a default custom configuration to be set, with additional interceptors and properties.
     *
     * @param builder is the OkHttpClient.Builder to be used as a basis for the Approov OkHttpClient
     */
    public static synchronized void setOkHttpClientBuilder(OkHttpClient.Builder builder) {
        setOkHttpClientBuilder(DEFAULT_BUILDER_NAME, builder);
    }

    /**
     * Gets the OkHttpClient that enables the Approov service for the named builder. This adds
     * the Approov token in a header to requests, and also pins the connections. The OkHttpClient
     * is constructed lazily on demand but is cached if there are no changes. Use "setOkHttpClientBuilder"
     * to provide any special properties.
     *
     * @param builderName is the name for the builder
     * @return OkHttpClient to be used with Approov
     */
    public static synchronized OkHttpClient getOkHttpClient(String builderName) {
        OkHttpClient okHttpClient = okHttpClients.get(builderName);
        if (okHttpClient == null) {
            // get the builder and warn if none was available
            OkHttpClient.Builder okHttpBuilder = okHttpBuilders.get(builderName);
            if (okHttpBuilder == null) {
                ApproovLog.d(TAG, "No builder available for " + builderName);
                okHttpBuilder = new OkHttpClient.Builder();
            }

            // the client is built from a copy, so that the app's own builder never holds the Approov interceptor
            OkHttpClient.Builder builder = okHttpBuilder.build().newBuilder();

            // remove any ApproovInterceptor that the app added to its builder, so that only the one added below
            // processes the requests
            for (List<Interceptor> interceptors : Arrays.asList(builder.interceptors(),
                    builder.networkInterceptors())) {
                Iterator<Interceptor> iter = interceptors.iterator();
                while (iter.hasNext()) {
                    if (iter.next() instanceof ApproovInterceptor)
                        iter.remove();
                }
            }

            // the Approov interceptor is always added, even before initialization and in bypass mode, as it
            // decides per request whether Approov protection is enabled, so that a client obtained early
            // is never cached unprotected
            if (!isApproovServiceEnabled())
                ApproovLog.w(TAG, "Building Approov OkHttpClient for " + builderName
                        + ": not protected until initialized");
            else
                ApproovLog.d(TAG, "Building new Approov OkHttpClient for " + builderName);

            // the Approov interceptor is the last network interceptor, so it runs after the app's own network
            // interceptors, on each attempt immediately before the request is sent
            builder.addNetworkInterceptor(new ApproovInterceptor());
            okHttpClient = builder.build();

            // cache the client for future usages
            okHttpClients.put(builderName, okHttpClient);
        }
        return okHttpClient;
    }

    /**
     * Gets the default OkHttpClient that enables the Approov service. This adds the Approov token
     * in a header to requests, and also pins the connections. The OkHttpClient is constructed
     * lazily on demand but is cached if there are no changes. Use "setOkHttpClientBuilder" to
     * provide any special properties.
     *
     * @return OkHttpClient to be used with Approov
     */
    public static synchronized OkHttpClient getOkHttpClient() {
        return getOkHttpClient(DEFAULT_BUILDER_NAME);
    }

    /**
     * Gets a new Approov interceptor for an OkHttpClient that the app builds itself. Add it once, with
     * addNetworkInterceptor, as the last network interceptor of the builder, so that it processes each network
     * attempt immediately before it is sent. It adds the Approov token and any secure strings and message
     * signature, and checks the pins. A request fails with an ApproovException if the interceptor is added with
     * addInterceptor. OkHttp does not run network interceptors for a WebSocket upgrade or for a response served
     * fully from its cache, so those get no Approov processing. A client from getOkHttpClient already has the
     * interceptor.
     *
     * @return the Approov network interceptor
     */
    public static Interceptor networkInterceptor() {
        return new ApproovInterceptor();
    }
}

// network interceptor that adds Approov tokens, substitutes headers and query parameters, signs and pins; it is
// the last network interceptor, so it processes each attempt (a retry, a redirect, an Authenticator retry)
// immediately before it is sent, and each attempt reaches it without any change that it made to an earlier one
class ApproovInterceptor implements Interceptor {
    // logging tag
    private final static String TAG = "ApproovInterceptor";

    /**
     * The state that the attempts of one call share: the request configuration read at the first attempt, so that a
     * change while the call is in flight never applies to its later attempts, and what decides who owns the query of
     * each attempt. The query of every redirect target is the server's, also when the redirect is to the same URL,
     * and so is the query of a follow-up to the same resource, such as an Authenticator retry or a 408 retry. A
     * redirect target is matched by its origin, and a follow-up by its scheme, host, port and path, as an app network
     * interceptor can change the rest. Every other attempt has the app's query: the first attempt, a request that an
     * app interceptor sends, also with a changed URL, and a follow-up to the same resource as one of those. The attempts of one call are sequential, and the state is only read and changed under its own lock.
     */
    private static final class CallState {
        final ApproovService.RequestConfig config;

        // the URL of the latest attempt, before any substitution, or null before the first attempt
        private HttpUrl lastURL;

        // true if the query of the latest attempt is the app's own
        private boolean lastAppQuery = true;

        // the resolved Location of a redirect response to the latest attempt, or null if it was not a redirect
        private HttpUrl redirectTarget;

        CallState(ApproovService.RequestConfig config) {
            this.config = config;
        }

        /**
         * Starts an attempt and determines if its query is the app's own.
         *
         * @param url is the URL of the attempt, before any substitution
         * @return true if the query is the app's own, false if it is the server's
         */
        synchronized boolean startAttempt(HttpUrl url) {
            boolean appQuery;
            if ((redirectTarget != null) && isSameOrigin(url, redirectTarget)) {
                // the target of the redirect that the call just received, also when its URL is the same as the last
                // attempt's; neither the path nor the query is compared, as an app network interceptor can change
                // them
                appQuery = false;
            } else if ((lastURL != null) && isSameResource(url, lastURL)) {
                // a follow-up to the same resource without a redirect, such as an Authenticator retry, keeps the
                // owner of the query; the query is not compared, as an app network interceptor can change it
                appQuery = lastAppQuery;
            } else {
                // the first attempt, or a request that an app interceptor sends
                appQuery = true;
            }
            lastURL = url;
            lastAppQuery = appQuery;
            redirectTarget = null;
            return appQuery;
        }

        /**
         * Determines if two URLs have the same scheme, host and port, whatever their paths and queries.
         *
         * @param a is the first URL
         * @param b is the second URL
         * @return true if only the paths, the queries or the fragments can differ
         */
        private static boolean isSameOrigin(HttpUrl a, HttpUrl b) {
            return a.scheme().equals(b.scheme()) && a.host().equals(b.host()) && (a.port() == b.port());
        }

        /**
         * Determines if two URLs have the same scheme, host, port and path, whatever their queries.
         *
         * @param a is the first URL
         * @param b is the second URL
         * @return true if only the queries or the fragments can differ
         */
        private static boolean isSameResource(HttpUrl a, HttpUrl b) {
            return a.scheme().equals(b.scheme()) && a.host().equals(b.host()) && (a.port() == b.port())
                    && a.encodedPath().equals(b.encodedPath());
        }

        /**
         * Records the response to an attempt, so that the next attempt is known to be a redirect target if it goes
         * to the scheme, host and port of the resolved Location.
         *
         * @param url is the URL of the attempt, before any substitution
         * @param response is the response to the attempt
         */
        synchronized void endAttempt(HttpUrl url, Response response) {
            String location = response.isRedirect() ? response.header("Location") : null;
            redirectTarget = (location != null) ? url.resolve(location) : null;
        }
    }

    // the state of each call in flight, released when the call is no longer referenced
    private final Map<Call, CallState> callStates = new WeakHashMap<>();

    /**
     * Constructs a new interceptor that adds Approov tokens, substitutes headers or query parameters, signs and
     * pins.
     */
    public ApproovInterceptor() {
    }

    /**
     * Gets the state of a call, creating it at the first attempt with the current request configuration.
     *
     * @param call is the call of the attempt, or null if there is none
     * @return the state of the call
     */
    private CallState callState(Call call) {
        if (call == null)
            return new CallState(ApproovService.snapshotRequestConfig());
        synchronized (callStates) {
            CallState state = callStates.get(call);
            if (state == null) {
                state = new CallState(ApproovService.snapshotRequestConfig());
                callStates.put(call, state);
            }
            return state;
        }
    }

    /**
     * Sends an attempt and records its response in the state of the call.
     *
     * @param chain is the network chain of the attempt
     * @param attempt is the attempt as it is to be sent
     * @param state is the state of the call
     * @param url is the URL of the attempt, before any substitution
     * @return the response
     * @throws IOException if the attempt fails
     */
    private static Response proceed(Chain chain, Request attempt, CallState state, HttpUrl url) throws IOException {
        Response response = chain.proceed(attempt);
        state.endAttempt(url, response);
        return response;
    }

    /**
     * Fails an attempt whose call the app has canceled, so that it is not sent, as on HTTP/2 it could otherwise still
     * send its headers, with the token, before the stream is reset.
     *
     * @param call is the call of the attempt, or null if there is none
     * @param during is what the layer was doing, for the log
     * @param url is the URL of the attempt
     * @throws IOException if the call is canceled
     */
    static void checkCanceled(Call call, String during, HttpUrl url) throws IOException {
        if ((call != null) && call.isCanceled()) {
            ApproovLog.d(TAG, "Call canceled " + during + " for " + url.host() + ": not sent");
            throw new IOException("Canceled");
        }
    }

    @Override
    public Response intercept(Chain chain) throws IOException {
        // a network interceptor always runs on a connection, so an interceptor added with addInterceptor is a
        // configuration error, as it would add the token without the pin check
        if (chain.connection() == null) {
            ApproovLog.e(TAG, "Approov interceptor added as an application interceptor: use addNetworkInterceptor");
            throw new ApproovException("Approov interceptor added as an application interceptor: use addNetworkInterceptor");
        }

        // before initialization and in bypass mode the request is sent without any Approov processing
        Request request = chain.request();
        if (!ApproovService.isApproovProtectionEnabled())
            return chain.proceed(request);

        // the query placeholders are only those of the app, so the values of a query that the server sent, in a
        // redirect, are never looked up as secure string keys. The URL is compared before any substitution, as each
        // attempt arrives without one. A redirect that OkHttp follows from its cache never reaches this interceptor,
        // so the next attempt counts as the app's
        Call call = chain.call();
        HttpUrl url = request.url();
        CallState state = callState(call);
        boolean appQuery = state.startAttempt(url);

        // an excluded request is sent untouched and is not pinned: the pins are only updated by a token fetch,
        // which an excluded request does not make, so pinning it could make its host unreachable after a pin change
        if (state.config.isExcluded(url)) {
            ApproovLog.d(TAG, "Request to " + url.host() + " excluded from Approov processing and pinning");
            return proceed(chain, request, state, url);
        }

        // OkHttp does not pass a WebSocket upgrade through the network interceptors, so a request that carries
        // the upgrade header is not a WebSocket call; it is forwarded without Approov changes, as before, but
        // it is pinned
        Request attempt = request;
        if ("websocket".equalsIgnoreCase(request.header("Upgrade")))
            ApproovLog.d(TAG, "Upgrade request to " + url.host() + " forwarded without Approov processing");
        else {
            try {
                attempt = applyProtection(request, state.config, appQuery, call);
            } catch (RuntimeException e) {
                // only an IOException leaves the request path, also for a result of the SDK that cannot be read
                throw ApproovService.sdkFailure("Approov processing for " + url.host(), e);
            }
        }

        // the pins are checked after the token fetch of this attempt, so that the pins it brings are used
        ApproovService.checkPins(chain, attempt);
        checkCanceled(call, "before the attempt is sent", url);
        return proceed(chain, attempt, state, url);
    }

    /**
     * Applies Approov protection to a network attempt. A token is fetched for the attempt URL and the protection
     * its status allows is applied: on a token-protected API (SUCCESS) the token, trace and status headers, the
     * secure strings and the message signatures; on a secrets-only API (UNPROTECTED_URL) the secure strings only;
     * and on a failure status for an Approov API domain that the request policy lets proceed the token header with
     * an empty token, the trace and status headers and the message signatures, but no secure string. A request
     * that is not https, or whose token fetch returned UNKNOWN_URL or BAD_URL, or a failure for a host that is not
     * an Approov API domain, is returned unchanged. A secure string that cannot be fetched has its status written in
     * place of its placeholder. The query of a redirect target is the server's, so its values are never looked up
     * as secure string keys, even under a substitution query parameter.
     *
     * @param request is the attempt to protect, carrying no Approov protection
     * @param config is the request configuration of the call
     * @param appQuery is true if the query of the request URL is the app's own, false if it is the server's, as
     * for a redirect target, in which case the URL is logged by its host only
     * @param call is the call of the attempt, checked for cancellation after each fetch, or null
     * @return the protected request
     * @throws IOException if the request policy fails the request, or the call was canceled during a fetch
     */
    static Request applyProtection(Request request, ApproovService.RequestConfig config, boolean appQuery, Call call)
            throws IOException {
        HttpUrl url = request.url();

        // request an Approov token for the request URL, bound to the value of any token binding header
        // (presence is optional)
        Approov.TokenFetchResult approovResults = bindAndFetchToken(request, url);

        // provide information about the obtained token or error (note "approov token -check" can be used to
        // check the validity of the token and if you use token annotations they will appear here to determine
        // why a request is being rejected), only at debug level as the loggable token carries the device ID
        // the URL of a redirect target is the server's, so only its host is logged
        if (ApproovLog.isDebugEnabled())
            ApproovLog.d(TAG, "Token for " + (appQuery ? ApproovLog.loggableURL(url) : url.host()) + ": "
                    + approovResults.getLoggableToken());

        // force a pinning rebuild if there is any dynamic config update
        ApproovService.updatePinsIfConfigChanged(approovResults);

        // a call canceled during the fetch is not sent
        checkCanceled(call, "during the token fetch", url);

        // the token fetch status decides the channel: SUCCESS is a token-protected API, UNPROTECTED_URL a
        // secrets-only API (added with -noApproovToken), UNKNOWN_URL a host not added to Approov and every
        // other status a failure
        Approov.TokenFetchStatus tokenStatus = approovResults.getStatus();
        Approov.TokenFetchResult tokenResults = approovResults;
        boolean tokenProtected = (tokenStatus == Approov.TokenFetchStatus.SUCCESS);
        boolean secretsOnly = (tokenStatus == Approov.TokenFetchStatus.UNPROTECTED_URL);
        boolean failure = !tokenProtected && !secretsOnly && (tokenStatus != Approov.TokenFetchStatus.UNKNOWN_URL);
        String undelivered = undeliveredReason(url, approovResults);
        if (!url.isHttps() && (tokenStatus != Approov.TokenFetchStatus.NO_APPROOV_SERVICE)
                && (config.policyFor(url.host()) == ApproovRequestPolicy.CLOSE_FAILURE)
                && ApproovService.isApproovApiHost(url.host())) {
            // a cleartext request is never protected, so the request policy fails one to an Approov API domain
            // with BAD_URL, whatever other status the SDK returns, as NO_APPROOV_SERVICE never fails a request
            ApproovLog.d(TAG, "Approov token fetch for " + url.host() + ": "
                    + ApproovService.describeStatus(approovResults) + ", cleartext request failed by CLOSE_FAILURE");
            throw new ApproovFetchStatusException(Approov.TokenFetchStatus.BAD_URL,
                    "Approov token fetch for " + url.host() + ": " + Approov.TokenFetchStatus.BAD_URL);
        }
        if (failure && !ApproovService.isApproovApiHost(url.host())) {
            // a failure status says nothing about the host, so a host that is not an Approov API domain is
            // treated like UNKNOWN_URL and the request is sent untouched, whatever the request policy
            ApproovLog.d(TAG, "Approov token fetch for " + url.host() + ": "
                    + ApproovService.describeStatus(approovResults) + ", not an Approov API domain, proceeding untouched");
            logUndeliveredPlaceholders(request, undelivered, isConfigurationReason(url, tokenStatus), appQuery);
            return request;
        }
        if (tokenStatus == Approov.TokenFetchStatus.UNKNOWN_URL) {
            // a host not added to Approov has nothing added or substituted
            logUndeliveredPlaceholders(request, undelivered, isConfigurationReason(url, tokenStatus), appQuery);
            return request;
        }
        if (failure && (tokenStatus != Approov.TokenFetchStatus.NO_APPROOV_SERVICE)
                && (config.policyFor(url.host()) == ApproovRequestPolicy.CLOSE_FAILURE)) {
            // the request policy fails the request, which is never sent
            ApproovLog.d(TAG, "Approov token fetch for " + url.host() + ": "
                    + ApproovService.describeStatus(approovResults) + ", request failed by CLOSE_FAILURE");
            throw ApproovService.statusFailure("Approov token fetch for " + url.host(), approovResults);
        }
        if ((tokenStatus == Approov.TokenFetchStatus.BAD_URL) || !url.isHttps()) {
            // a request that is not https, or whose URL the SDK reports as BAD_URL, is sent exactly as the app
            // wrote it: no token, trace or status header, secure string or signature
            ApproovLog.d(TAG, "Approov token fetch for " + url.host() + ": "
                    + ApproovService.describeStatus(approovResults) + ", proceeding untouched");
            logUndeliveredPlaceholders(request, undelivered, isConfigurationReason(url, tokenStatus), appQuery);
            return request;
        }
        if (failure)
            ApproovLog.d(TAG, "Approov token fetch for " + url.host() + ": "
                    + ApproovService.describeStatus(approovResults) + ", proceeding with an empty token header");

        // determine the headers to be added: the token, trace and status headers on any request that proceeds
        // with them, where after a failed fetch the token header holds an empty token, and none on a secrets-only
        // request
        String setTokenHeaderKey = null;
        String setTokenHeaderPrefix = null;
        String setTokenHeaderValue = null;
        String setTraceIDHeaderKey = null;
        String setTraceIDHeaderValue = null;
        String setStatusHeaderKey = null;
        if (!secretsOnly) {
            // the token header name and prefix are read together
            String[] tokenHeader = ApproovService.snapshotTokenHeader();
            setTokenHeaderKey = tokenHeader[0];
            setTokenHeaderPrefix = tokenHeader[1];
            // after a failed fetch the token header holds an empty token, whatever token the SDK gives
            setTokenHeaderValue = failure ? setTokenHeaderPrefix
                    : ApproovService.buildTokenHeaderValue(setTokenHeaderPrefix, approovResults);

            // the trace header is sent when the SDK gives a trace ID; an empty trace ID counts as none
            String traceIDHeader = ApproovService.getTraceIDHeader();
            String traceID = approovResults.getTraceID();
            if ((traceIDHeader != null) && (traceID != null) && !traceID.isEmpty()) {
                setTraceIDHeaderKey = traceIDHeader;
                setTraceIDHeaderValue = traceID;
            }

            // the status header carries the token fetch status name, unchanged
            setStatusHeaderKey = ApproovService.getStatusHeader();
        }

        // we now deal with any header substitutions, which may require further fetches but these should be
        // using cached results. A secure string is only substituted on a token-protected or secrets-only
        // API over TLS, so that a redirect to another URL carrying the placeholder never receives the secret.
        // A failed fetch puts its status in place of the placeholder, as evidence for the backend, and every
        // placeholder not given a secure string is logged by name, never by value
        String noSecureStrings = undelivered;
        boolean noSecureStringsWarns = isConfigurationReason(url, tokenStatus);
        Map<String, String> substitutionHeaders = ApproovService.getSubstitutionHeaders();
        Map<String, String> setSubstitutionHeaders = new LinkedHashMap<>(substitutionHeaders.size());
        List<String> secureStringHeaders = new ArrayList<>(substitutionHeaders.size());
        for (Map.Entry<String, String> entry : substitutionHeaders.entrySet()) {
            String header = entry.getKey();
            String prefix = entry.getValue();
            String value = request.header(header);
            // OkHttp trims a header value, so a header that holds only its prefix has an empty key
            if ((value != null) && (value.startsWith(prefix) || value.equals(prefix.trim()))) {
                // the placeholder is left if the request may not receive secure strings
                if (noSecureStrings != null) {
                    logPlaceholderLeft(noSecureStringsWarns, "Secure string not substituted in header " + header
                            + ": " + noSecureStrings + ", placeholder left");
                    continue;
                }
                String key = (value.length() > prefix.length()) ? value.substring(prefix.length()) : "";
                // a value that cannot be a secure string key, such as an app token, is left as the app wrote it
                if (!isSecureStringKey(key)) {
                    ApproovLog.d(TAG, "Secure string not substituted in header " + header
                            + ": value cannot be a secure string key, left as written");
                    continue;
                }
                approovResults = fetchForRequest("fetchSecureStringAndWait", () ->
                        Approov.fetchSecureStringAndWait(key, null));
                ApproovService.updatePinsIfConfigChanged(approovResults);
                ApproovLog.d(TAG, "Substituting header: " + header + ", " + approovResults.getStatus().toString());
                checkCanceled(call, "during a secure string fetch", url);
                String secureString = approovResults.getSecureString();
                String failureStatus = failureStatusValue(approovResults);
                if ((approovResults.getStatus() == Approov.TokenFetchStatus.SUCCESS) && (secureString != null)) {
                    if (!ApproovService.isSafeHeaderValue(secureString)) {
                        // a value a header cannot carry leaves the placeholder and is never logged
                        ApproovLog.w(TAG, "Secure string not substituted in header " + header
                                + ": invalid character in value, placeholder left");
                    } else {
                        setSubstitutionHeaders.put(header, prefix + secureString);
                        secureStringHeaders.add(header);
                    }
                } else if (failureStatus != null) {
                    // the failure status replaces the placeholder, after any required prefix
                    ApproovLog.d(TAG, "Secure string not substituted in header " + header
                            + ": secure string fetch status " + ApproovService.describeStatus(approovResults)
                            + ", status sent in its place");
                    setSubstitutionHeaders.put(header, prefix + failureStatus);
                } else {
                    ApproovLog.d(TAG, "Secure string not substituted in header " + header + ": "
                            + placeholderLeftReason(approovResults) + ", placeholder left");
                }
            }
        }

        // we now deal with any query parameter substitutions, which may require further fetches but these
        // should be using cached results; the query of a redirect target is the server's, so none of its
        // values is looked up or replaced, whatever its parameter names
        String originalURL = request.url().toString();
        String replacementURL = originalURL;
        Map<String, Pattern> substitutionQueryParams = appQuery ? ApproovService.getSubstitutionQueryParams()
                : Collections.<String, Pattern>emptyMap();
        List<String> queryKeys = new ArrayList<>(substitutionQueryParams.size());
        for (Map.Entry<String, Pattern> entry : substitutionQueryParams.entrySet()) {
            String queryKey = entry.getKey();
            Pattern pattern = entry.getValue();
            // every occurrence of the parameter in the query is substituted, each value looked up as its own
            // key, and the search is confined to the query after the first '?' and before any '#'
            int occurrence = 0;
            int from = queryStart(replacementURL);
            while (from >= 0) {
                int hash = replacementURL.indexOf('#', from);
                Matcher matcher = pattern.matcher(replacementURL);
                matcher.region(from, (hash < 0) ? replacementURL.length() : hash);
                if (!matcher.find())
                    break;
                if (noSecureStrings != null) {
                    logPlaceholderLeft(noSecureStringsWarns, "Secure string not substituted in query parameter "
                            + queryKey + ": " + noSecureStrings + ", placeholder left");
                    break;
                }
                int start = matcher.start(1);
                from = matcher.end(1);
                // we have found an occurrence of the query parameter to be replaced so we look up the existing
                // value as a key for a secure string
                String queryValue = matcher.group(1);
                // a value that cannot be a secure string key, as it is in the encoded URL, is left as written
                if (!isSecureStringKey(queryValue)) {
                    ApproovLog.d(TAG, "Secure string not substituted in query parameter " + queryKey
                            + ": value cannot be a secure string key, left as written");
                    occurrence++;
                    continue;
                }
                approovResults = fetchForRequest("fetchSecureStringAndWait", () ->
                        Approov.fetchSecureStringAndWait(queryValue, null));
                ApproovService.updatePinsIfConfigChanged(approovResults);
                ApproovLog.d(TAG, "Substituting query parameter: " + queryKey + ", " + approovResults.getStatus().toString());
                checkCanceled(call, "during a secure string fetch", url);
                String secureString = approovResults.getSecureString();
                String failureStatus = failureStatusValue(approovResults);
                if ((approovResults.getStatus() == Approov.TokenFetchStatus.SUCCESS) && (secureString != null)) {
                    // substitute this occurrence and read it back from the URL as OkHttp stores it, leaving
                    // the placeholder if OkHttp would not carry the value unchanged; the value is never logged
                    String candidateURL = new StringBuilder(replacementURL).replace(start, from,
                            secureString).toString();
                    if (ApproovService.isCarriedInQuery(candidateURL, pattern, occurrence, secureString)) {
                        if (!queryKeys.contains(queryKey))
                            queryKeys.add(queryKey);
                        replacementURL = candidateURL;
                        from = start + secureString.length();
                    } else {
                        ApproovLog.w(TAG, "Secure string not substituted in query parameter " + queryKey
                                + ": value cannot be carried in the URL, placeholder left");
                    }
                } else if (failureStatus != null) {
                    // the failure status replaces this occurrence of the placeholder
                    ApproovLog.d(TAG, "Secure string not substituted in query parameter " + queryKey
                            + ": secure string fetch status " + ApproovService.describeStatus(approovResults)
                            + ", status sent in its place");
                    replacementURL = new StringBuilder(replacementURL).replace(start, from,
                            failureStatus).toString();
                    from = start + failureStatus.length();
                } else {
                    ApproovLog.d(TAG, "Secure string not substituted in query parameter " + queryKey + ": "
                            + placeholderLeftReason(approovResults) + ", placeholder left");
                }
                occurrence++;
            }
        }

        // gather the changes applied to the request and apply them
        ApproovRequestMutations changes = new ApproovRequestMutations();
        Request.Builder builder = request.newBuilder();
        if (setTokenHeaderKey != null) {
            // a prefix a header cannot carry is an app configuration error, while such a token is an SDK problem
            if (!ApproovService.isSafeHeaderValue(setTokenHeaderPrefix))
                throw ApproovService.unsafeHeaderValue(setTokenHeaderKey);
            if (!ApproovService.isSafeHeaderValue(tokenResults.getToken()))
                throw ApproovService.unsafeSdkValue("token", setTokenHeaderKey);
            setHeader(builder, setTokenHeaderKey, setTokenHeaderValue);
            changes.setTokenHeaderKey(setTokenHeaderKey);
            changes.setTokenHeaderPrefix(setTokenHeaderPrefix);
        }
        if (setTraceIDHeaderKey != null) {
            if (!ApproovService.isSafeHeaderValue(setTraceIDHeaderValue))
                throw ApproovService.unsafeSdkValue("trace ID", setTraceIDHeaderKey);
            setHeader(builder, setTraceIDHeaderKey, setTraceIDHeaderValue);
            changes.setTraceIDHeaderKey(setTraceIDHeaderKey);
        }
        if (setStatusHeaderKey != null) {
            setHeader(builder, setStatusHeaderKey, ApproovService.statusName(tokenResults));
            changes.setStatusHeaderKey(setStatusHeaderKey);
        }
        // the mutations list only the headers and query parameters given a secure string, not a failure
        // status written in place of a placeholder
        for (Map.Entry<String, String> entry : setSubstitutionHeaders.entrySet()) {
            // substitute the header
            setHeader(builder, entry.getKey(), entry.getValue());
        }
        if (!secureStringHeaders.isEmpty())
            changes.setSubstitutionHeaderKeys(secureStringHeaders);
        if (!originalURL.equals(replacementURL)) {
            try {
                builder.url(replacementURL);
            } catch (IllegalArgumentException e) {
                // the OkHttp message quotes the URL, which now holds secure strings, so neither it nor the
                // cause is kept
                throw new ApproovException("Query parameter substitution: invalid URL");
            }
            if (!queryKeys.isEmpty())
                changes.setSubstitutionQueryParamResults(originalURL, queryKeys);
        }
        request = builder.build();

        // the message signatures are the last change, so that they cover what is sent
        if (ApproovService.isMessageSigningEnabled())
            request = ApproovMessageSigning.sign(request, changes);
        return request;
    }

    /**
     * Finds where the query of a URL starts, after its '?'. A '?' in the fragment does not start a query.
     *
     * @param url is the URL as text
     * @return the index of the '?' that starts the query, or -1 if the URL has no query
     */
    static int queryStart(String url) {
        int question = url.indexOf('?');
        int hash = url.indexOf('#');
        return ((hash >= 0) && (question > hash)) ? -1 : question;
    }

    // the characters and length of a value that can be a secure string key; any other value is never looked up
    private static final Pattern SECURE_STRING_KEY = Pattern.compile("[A-Za-z0-9._~-]{1,64}");

    /**
     * Determines if a value can be a secure string key: 1 to 64 characters, all from A-Z, a-z, 0-9, '.', '_', '~'
     * and '-'. Any other value is never looked up.
     *
     * @param value is the value to check
     * @return true if the value can be a secure string key
     */
    static boolean isSecureStringKey(String value) {
        return (value != null) && SECURE_STRING_KEY.matcher(value).matches();
    }

    /**
     * Gets the value written in place of a placeholder whose secure string fetch failed while the request
     * continues, which is the status name, such as "REJECTED". SUCCESS has none, as it substitutes the
     * secure string. UNKNOWN_KEY has none either: the value is not a secure string key, so it is left as
     * the app wrote it.
     *
     * @param approovResults is the secure string fetch result
     * @return the status to write in place of the placeholder, or null for SUCCESS and UNKNOWN_KEY
     */
    private static String failureStatusValue(Approov.TokenFetchResult approovResults) {
        Approov.TokenFetchStatus status = approovResults.getStatus();
        if ((status == Approov.TokenFetchStatus.SUCCESS) || (status == Approov.TokenFetchStatus.UNKNOWN_KEY))
            return null;
        return ApproovService.statusName(approovResults);
    }

    /**
     * Describes why a secure string fetch leaves the placeholder: the value is not a secure string key
     * (UNKNOWN_KEY), or the SDK gave no secure string for SUCCESS.
     *
     * @param approovResults is the secure string fetch result
     * @return the reason for the log line
     */
    private static String placeholderLeftReason(Approov.TokenFetchResult approovResults) {
        if (approovResults.getStatus() == Approov.TokenFetchStatus.UNKNOWN_KEY)
            return "value is not a secure string key";
        return "no secure string for " + approovResults.getStatus();
    }

    /**
     * Determines why a request whose token fetch returned the given result receives no secure strings,
     * since they are only sent to a token-protected (SUCCESS) or secrets-only (UNPROTECTED_URL) API over
     * TLS.
     *
     * @param url is the request URL
     * @param approovResults is the token fetch result
     * @return the reason including the fetch outcome, or null if secure strings may be substituted
     */
    private static String undeliveredReason(HttpUrl url, Approov.TokenFetchResult approovResults) {
        Approov.TokenFetchStatus status = approovResults.getStatus();
        if (!url.isHttps())
            return "request is not https";
        if ((status == Approov.TokenFetchStatus.SUCCESS) || (status == Approov.TokenFetchStatus.UNPROTECTED_URL))
            return null;
        return "token fetch status " + ApproovService.describeStatus(approovResults);
    }

    /**
     * Determines if a placeholder left for a request is due to a configuration problem that is worth a
     * warning, as the request is not https or the SDK reports its URL as BAD_URL. Any other undelivered
     * secure string is logged at debug level only.
     *
     * @param url is the request URL
     * @param status is the token fetch status
     * @return true if the reason is a configuration problem, false otherwise
     */
    private static boolean isConfigurationReason(HttpUrl url, Approov.TokenFetchStatus status) {
        return !url.isHttps() || (status == Approov.TokenFetchStatus.BAD_URL);
    }

    // logs a placeholder left in place, as a warning or at debug level
    private static void logPlaceholderLeft(boolean warn, String message) {
        if (warn)
            ApproovLog.w(TAG, message);
        else
            ApproovLog.d(TAG, message);
    }

    /**
     * Logs by name each substitution header and query parameter a request carries that is left unchanged
     * because the request may not receive secure strings, as a warning for a configuration problem or at
     * debug level otherwise. A value is never logged.
     *
     * @param request is the request carrying any placeholders
     * @param reason is why no secure string is delivered, or null if they are
     * @param warn is true if the reason is a configuration problem
     * @param appQuery is true if the query of the request URL is the app's own, false if it is a redirect
     * target the server sent, whose query parameters are not placeholders
     */
    private static void logUndeliveredPlaceholders(Request request, String reason, boolean warn, boolean appQuery) {
        if ((reason == null) || !ApproovLog.isEnabled(warn ? ApproovLogLevel.WARNING : ApproovLogLevel.DEBUG))
            return;

        // log the substitution headers carrying a placeholder
        for (Map.Entry<String, String> entry : ApproovService.getSubstitutionHeaders().entrySet()) {
            String value = request.header(entry.getKey());
            if ((value != null) && value.startsWith(entry.getValue()) && (value.length() > entry.getValue().length()))
                logPlaceholderLeft(warn, "Secure string not substituted in header " + entry.getKey() + ": " + reason
                        + ", placeholder left");
        }

        // log the substitution query parameters found in the app's query, after the first '?' and before any '#'
        String url = request.url().toString();
        int from = queryStart(url);
        if (!appQuery || (from < 0))
            return;
        int hash = url.indexOf('#', from);
        for (Map.Entry<String, Pattern> entry : ApproovService.getSubstitutionQueryParams().entrySet()) {
            Matcher matcher = entry.getValue().matcher(url);
            matcher.region(from, (hash < 0) ? url.length() : hash);
            if (matcher.find())
                logPlaceholderLeft(warn, "Secure string not substituted in query parameter " + entry.getKey() + ": "
                        + reason + ", placeholder left");
        }
    }

    // the lock held while a request sets its token binding value and fetches its token
    private static final Object BINDING_LOCK = new Object();

    /**
     * Fetches the token for a request, bound to the value of the token binding header if the request
     * carries it. The SDK holds one binding value for the process, so setting the value and fetching the
     * token are done under a lock, as otherwise two requests binding different values could each get a
     * token bound to the value of the other. Requests without a binding value fetch concurrently.
     *
     * @param request is the request that may carry the binding header
     * @param url is the URL to fetch the token for
     * @return the fetch result, never null
     * @throws ApproovException if the SDK fails or returns no result
     */
    private static Approov.TokenFetchResult bindAndFetchToken(Request request, HttpUrl url)
            throws ApproovException {
        String call = "fetchApproovTokenAndWait";
        String bindingHeader = ApproovService.getBindingHeader();
        // header names are case-insensitive; a null value means the header is absent, while a present but
        // empty value is still bound
        String bindingValue = (bindingHeader != null) ? request.header(bindingHeader) : null;
        if (bindingValue == null)
            return fetchForRequest(call, () -> Approov.fetchApproovTokenAndWait(url.toString()));

        // set the binding value and fetch the token, holding the lock across the two SDK calls only
        Approov.TokenFetchResult approovResults;
        RuntimeException bindingFailure = null;
        RuntimeException fetchFailure = null;
        synchronized (BINDING_LOCK) {
            approovResults = null;
            try {
                Approov.setDataHashInToken(bindingValue);
            } catch (RuntimeException e) {
                bindingFailure = e;
            }
            if (bindingFailure == null) {
                try {
                    approovResults = Approov.fetchApproovTokenAndWait(url.toString());
                } catch (RuntimeException e) {
                    fetchFailure = e;
                }
            }
        }

        // report any failure once the lock is released
        if (bindingFailure != null)
            throw ApproovService.sdkFailure("setDataHashInToken", bindingFailure);
        Approov.TokenFetchResult results = approovResults;
        RuntimeException failure = fetchFailure;
        return fetchForRequest(call, () -> {
            if (failure != null)
                throw failure;
            return results;
        });
    }

    // a fetch made by the SDK on the request path
    private interface RequestFetch {
        Approov.TokenFetchResult fetch();
    }

    /**
     * Performs a token or secure string fetch for a request and records its ARC. A RuntimeException from
     * the SDK, or a fetch that returns no result, is thrown as an ApproovException and leaves no ARC.
     *
     * @param call is the name of the SDK method, for the exception message
     * @param fetch is the SDK call
     * @return the fetch result, never null
     * @throws ApproovException if the SDK throws or returns no result
     */
    private static Approov.TokenFetchResult fetchForRequest(String call, RequestFetch fetch)
            throws ApproovException {
        Approov.TokenFetchResult approovResults;
        try {
            approovResults = fetch.fetch();
        } catch (RuntimeException e) {
            ApproovService.recordLastARC(null);
            throw ApproovService.sdkFailure(call, e);
        }
        if (approovResults == null) {
            ApproovService.recordLastARC(null);
            throw ApproovService.sdkNoResult(call);
        }
        ApproovService.recordLastARC(approovResults);
        return approovResults;
    }

    /**
     * Sets a header that this layer adds or substitutes. A value a header cannot carry, or a header name
     * OkHttp rejects, fails the request with an ApproovException naming the header, never quoting the
     * value, since the OkHttp exception message quotes it.
     *
     * @param builder is the request builder
     * @param name is the header name
     * @param value is the header value
     * @throws ApproovException if the name or the value cannot be set
     */
    private static void setHeader(Request.Builder builder, String name, String value) throws ApproovException {
        if (!ApproovService.isSafeHeaderValue(value))
            throw ApproovService.unsafeHeaderValue(name);
        try {
            builder.header(name, value);
        } catch (IllegalArgumentException e) {
            String message = "Approov header " + name + ": invalid name";
            ApproovLog.e(TAG, message);
            throw new ApproovException(message);
        }
    }
}

// the pin check of the Approov interceptor, which checks the current pins for the host of every request; it is not
// added to a client itself, but it remains an interceptor so that the pin check can be run on its own
class ApproovPinningInterceptor implements Interceptor {
    // logging tag
    private final static String TAG = "ApproovPinningInterceptor";

    // the certificate pinner to use for pinning that may be rebuilt if there is a change in the pinning
    // configuration
    private CertificatePinner certificatePinner = new CertificatePinner.Builder().build();

    // true if the last attempt to read the pins from the SDK failed, in which case no pins are held and every
    // connection check reads them again, using OS trust while they cannot be read
    private boolean rebuildRequired = false;

    // the Approov domains, in lowercase, with no pins of their own while the managed trust roots (the "*"
    // pin set) are empty or absent, which are validated by OS trust only
    private Set<String> osTrustOnlyHosts = Collections.emptySet();

    // the OS trust only hosts that have already been warned about
    private final Set<String> warnedOsTrustOnlyHosts = new HashSet<>();

    /**
     * Construct a new pinning interceptor. If the SDK fails to provide the pins then they are read again
     * before the next connection check.
     */
    public ApproovPinningInterceptor() {
        try {
            buildPins();
        } catch (ApproovException e) {
            ApproovLog.e(TAG, "Approov pins not read: " + e.getMessage());
        }
    }

    /**
     * Rebuild the pinning configuration. This is called when the dynamic configuration changes and we
     * need to update the pinning information, and the next connection check uses the new pins.
     *
     * @throws ApproovException if the SDK fails to provide pins that the layer can use, in which case the pins
     * read earlier are dropped and every connection check reads them again, using OS trust while they cannot be
     * read; it is not logged here, so the caller logs it
     */
    public void buildPins() throws ApproovException {
        // read the protection state before taking this lock, as the lock order is always ApproovService then
        // pinning interceptor
        boolean protectionEnabled = ApproovService.isApproovProtectionEnabled();
        synchronized (this) {
            buildPinsLocked(protectionEnabled);
        }
    }

    /**
     * Rebuilds the pinning configuration while holding the lock.
     *
     * @param protectionEnabled is true if Approov protection is enabled
     * @throws ApproovException if the SDK fails to provide pins that the layer can use
     */
    private void buildPinsLocked(boolean protectionEnabled) throws ApproovException {
        CertificatePinner.Builder pinBuilder = new CertificatePinner.Builder();
        if (!protectionEnabled) {
            // before initialization and in bypass mode no Approov pinning is applied and the SDK is not asked
            // for pins, even if another caller initialized it
            certificatePinner = pinBuilder.build();
            osTrustOnlyHosts = Collections.emptySet();
            rebuildRequired = false;
            return;
        }
        Set<String> osTrustOnly = new HashSet<>();
        Set<String> pinnedHosts = new HashSet<>();
        Map<String, List<String>> allPins;
        try {
            allPins = Approov.getPins("public-key-sha256");
        } catch (RuntimeException e) {
            throw pinsNotRead(new ApproovException("Approov SDK getPins failed: " + e, e));
        }
        if (allPins == null)
            throw pinsNotRead(new ApproovException("Approov SDK getPins returned no pins"));
        CertificatePinner pinner;
        try {
            pinner = buildPinner(allPins, osTrustOnly, pinnedHosts);
        } catch (RuntimeException e) {
            // content that cannot be used, such as a null entry or a malformed pin; the message of the exception
            // may quote a pin, so only its class is kept
            throw pinsNotRead(new ApproovException("Approov SDK getPins gave pins that cannot be used: "
                    + e.getClass().getName()));
        }
        certificatePinner = pinner;
        // a host with pins under any spelling is never OS trust only
        osTrustOnly.removeAll(pinnedHosts);
        osTrustOnlyHosts = osTrustOnly;
        rebuildRequired = false;
    }

    /**
     * Builds a certificate pinner from a pin set given by the SDK.
     *
     * @param allPins is the pin set, mapping each Approov domain to its pins, with the managed trust roots under "*"
     * @param osTrustOnly receives each normalized domain that has no pins and no managed trust roots
     * @param pinnedHosts receives each normalized domain that has pins
     * @return the certificate pinner
     * @throws RuntimeException if the pin set holds content that cannot be used, such as a null entry or a
     * malformed pin, whose message may quote a pin
     */
    static CertificatePinner buildPinner(Map<String, List<String>> allPins, Set<String> osTrustOnly,
                                         Set<String> pinnedHosts) {
        CertificatePinner.Builder pinBuilder = new CertificatePinner.Builder();
        for (Map.Entry<String, List<String>> entry : allPins.entrySet()) {
            String domain = entry.getKey();
            if (!domain.equals("*")) {
                // the * domain is for managed trust roots and should not be added directly
                List<String> pins = entry.getValue();

                // if there are no pins then we try and use any managed trust roots
                if (pins.isEmpty() && (allPins.get("*") != null))
                    pins = allPins.get("*");

                // with no pins and no managed trust roots the host is validated by OS trust only
                if (pins.isEmpty())
                    osTrustOnly.add(normalizeHost(domain));
                else
                    pinnedHosts.add(normalizeHost(domain));

                // add the required pins for the domain
                for (String pin : pins)
                    pinBuilder = pinBuilder.add(normalizeHost(domain), "sha256/" + pin);
            }
        }
        return pinBuilder.build();
    }

    /**
     * Drops the pins read earlier after a failed read, so that they are never used, and makes every connection
     * check read them again. A connection uses OS trust while the pins cannot be read. Called with the lock held.
     *
     * @param failure is the failure of the read, which never quotes a pin
     * @return the failure, to be thrown
     */
    private ApproovException pinsNotRead(ApproovException failure) {
        dropPinsAfterFailedRead();
        return failure;
    }

    /**
     * Drops the pins read earlier after a read of the pins failed elsewhere, so that they are never used, and
     * makes the next connection check read them again. The caller holds no ApproovService lock, so the lock order
     * stays ApproovService then pinning interceptor.
     */
    synchronized void dropPinsAfterFailedRead() {
        certificatePinner = new CertificatePinner.Builder().build();
        osTrustOnlyHosts = Collections.emptySet();
        rebuildRequired = true;
    }

    // normalizes a host as the pins are looked up, in lowercase with one trailing dot removed
    static String normalizeHost(String host) {
        String lower = host.toLowerCase(Locale.ROOT);
        return lower.endsWith(".") ? lower.substring(0, lower.length() - 1) : lower;
    }

    /**
     * Warns once per host that an Approov domain with no pins of its own is validated by OS trust only,
     * because the managed trust roots are empty or absent. This is a valid development setup, but should
     * not be silent. The host is named, never a pin.
     *
     * @param host is the host being connected to
     */
    private void warnIfOsTrustOnly(String host) {
        String normalized = normalizeHost(host);
        synchronized (this) {
            if (!osTrustOnlyHosts.contains(normalized) || !warnedOsTrustOnlyHosts.add(normalized))
                return;
        }
        ApproovLog.w(TAG, "Approov domain " + normalized + ": no pins and no managed trust roots, OS trust only");
    }

    /**
     * Determines if the last attempt to read the pins from the SDK failed, so that they must be read again
     * before a connection check.
     *
     * @return true if the pins must be rebuilt, false otherwise
     */
    private synchronized boolean isRebuildRequired() {
        return rebuildRequired;
    }

    /**
     * Gets the current CertificatePinner for checking peer certificate on a TLS handshake.
     *
     * @return the current CertificatePinner
     */
    synchronized CertificatePinner getCertificatePinner() {
        return certificatePinner;
    }

    @Override
    public Response intercept(Chain chain) throws IOException {
        // before initialization and in bypass mode no Approov pinning is applied, only OS trust
        Request request = chain.request();
        if (ApproovService.isApproovProtectionEnabled())
            check(chain, request);
        return chain.proceed(request);
    }

    /**
     * Checks the connection of a network attempt against the current pins for the host of the attempt.
     *
     * @param chain is the network chain of the attempt
     * @param request is the attempt as it is to be sent
     * @throws IOException if the connection does not match the pins; pins that cannot be read never fail it
     */
    void check(Chain chain, Request request) throws IOException {
        // there is no TLS handshake on a cleartext connection, so there is nothing to pin: the request is
        // handed over unchanged, as the request policy of the Approov interceptor decides whether a cleartext
        // request to an Approov API domain fails
        Connection connection = chain.connection();
        Handshake handshake = (connection != null) ? connection.handshake() : null;
        if (handshake == null)
            return;

        // the pins are looked up for the normalized host, so that neither a pin key nor a request spelled with
        // a different case or a trailing dot escapes the pins
        String host = normalizeHost(request.url().host());

        // the pins may not have been available when this interceptor was constructed (the SDK only holds
        // pins once a token has been fetched) so build them now if there are still none, or if the last
        // attempt to read them failed. A connection whose pins cannot be read uses OS trust, and one error line
        // names the host and the cause, never a pin
        if (isRebuildRequired() || getCertificatePinner().getPins().isEmpty()) {
            try {
                buildPins();
            } catch (ApproovException e) {
                ApproovLog.e(TAG, "Approov pinning: pins not read for " + host + ", OS trust used: "
                        + e.getMessage());
                return;
            }
        }
        warnIfOsTrustOnly(host);

        // check the peer certificates against the current pins for this host on every connection check,
        // using the chain OkHttp has already cleaned and validated
        List<Certificate> certs = handshake.peerCertificates();
        try {
            getCertificatePinner().check(host, certs);
        } catch (SSLPeerUnverifiedException e) {
            // only this request fails and the connection is not closed, since OkHttp may have coalesced this
            // host onto the HTTP/2 connection of another host; the OkHttp message quotes the pins, so only the
            // host is logged
            ApproovLog.e(TAG, "Approov pinning: no pin matches for " + host);
            throw e;
        }
    }
}

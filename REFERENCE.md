# Reference
This page lists every public method of `ApproovService`, the entry point of the Approov Package for OkHttp, and the other public types of the package. To use them, import:

**Java:**
```Java
import io.approov.service.okhttp.ApproovService;
```

**Kotlin:**
```kotlin
import io.approov.service.okhttp.ApproovService
```

## Requests and exceptions

A request sent through an `OkHttpClient` from `getOkHttpClient` gets what [what each request carries](ADVANCED.md#what-each-request-carries) describes. When its token fetch returns a failure status, it goes ahead, unless the [request decision](#setrequestdecision) of your app stops it.

Only an `IOException` ever reaches `execute()` or `Callback.onFailure`, and nothing is rethrown on OkHttp's dispatcher thread. These exceptions can reach your code from a request:

* An `ApproovFetchStatusException` (or a subclass) when the [request decision](#setrequestdecision) of your app stops the request.
* An `ApproovException` when the request decision of your app throws or returns `null`.
* `javax.net.ssl.SSLPeerUnverifiedException` when the connection fails the Approov connection check, as for any OkHttp pinning failure.
* An `ApproovException` when the Approov SDK throws while the request is processed. Its cause is the SDK's exception, and its message is `Wrapped <exception class>: <exception message>`.
* An `ApproovException` when a token or trace ID from the SDK has a character that a header cannot carry. The message names the header and never quotes the value. A configuration method never sets a header name or a token prefix that OkHttp cannot send.
* An `ApproovException` with the message `Approov interceptor added as an application interceptor: use addNetworkInterceptor`, if you add the [network interceptor](#networkinterceptor) with `addInterceptor`.

A secure string outcome never fails a request. Signing never fails a request.

`ApproovException` is an `IOException`, so it is a checked exception. It has these subclasses:

* `ApproovFetchStatusException` carries the SDK fetch status in `getTokenFetchStatus()`.
* `ApproovNetworkException`, a subclass of `ApproovFetchStatusException`, means a network status caused the failure: `NO_NETWORK`, `POOR_NETWORK`, `UNTRUSTED_NETWORK` or `CAPTIVE_PORTAL`. Your app can let the user retry.
* `ApproovRejectionException`, a subclass of `ApproovFetchStatusException`, means that `fetchSecureString` or `fetchCustomJWT` returned `REJECTED`, because the app failed attestation. A token fetch never returns `REJECTED`. `getARC()` returns the [Attestation Response Code](https://approov.io/docs/latest/approov-usage-documentation/#attestation-response-code). Your user can give it to your app support, who can then find the reason for the failure. `getRejectionReasons()` returns the [Rejection Reasons](https://approov.io/docs/latest/approov-usage-documentation/#rejection-reasons) as a comma separated list, if the feature is enabled.

A status that the package does not know is a failure status, and not a network status.

Every method that calls the Approov SDK first checks [isApproovProtectionEnabled](#isapproovprotectionenabled). While it is `false`, the method throws `ApproovException` with the message `<method>: SDK not initialized`, without calling the SDK. These methods are `setDevKey`, `getDeviceID`, `getServerAdjustedCurrentTimeMS`, `setDataHashInToken`, `fetchToken`, `fetchSecureString`, `fetchCustomJWT`, `setInstallAttributes` and `setInstallAttrsInToken`.

## initialize
Initializes the Approov SDK, which turns on Approov protection.

**Java:**
```Java
void initialize(Context context, String config)
void initialize(Context context, String config, String comment)
```

**Kotlin:**
```kotlin
fun initialize(context: Context, config: String)
fun initialize(context: Context, config: String, comment: String?)
```

* `context` is the [application context](https://developer.android.com/reference/android/content/Context#getApplicationContext()).
* `config` is your Approov config string. It is in your onboarding email, and the Approov CLI gives it with `approov sdk -getConfigString`. It is not a secret, and it is the same for every app in your account.
* `comment` is passed to the Approov SDK unchanged. A string that starts with `options:` forwards startup options to the SDK. `null`, and the two-argument form, mean no comment. `null` and `""` are different comments to the SDK.

The package passes every non-empty Approov config string to the Approov SDK, with the comment, and the SDK decides:

* The first initialization succeeds.
* A call with the same Approov config string and comment again returns at once. So every part of your app that uses Approov may call it.
* Anything else the SDK rejects throws the SDK's own `IllegalStateException` or `IllegalArgumentException`, unchanged. That includes a different Approov config string or comment, and an Approov config string that did not reach the app intact. The package state stays as it was.
* A `null` context throws `IllegalArgumentException` with the message `initialize: null context`. A `null` Approov config string throws `IllegalArgumentException` with the message `Approov config string must not be null; pass "" for bypass mode`.

An empty string starts bypass mode: the package is enabled, but the SDK is not called and requests go out with no Approov processing. A later `initialize` with the Approov config string turns on protection. Once protection is on, the package ignores an empty string. See [initialization](ADVANCED.md#initialization).

`initialize` never resets your configuration. Settings made before or after it are kept, whatever the result of `initialize`. A request made before any `initialize` goes out without Approov processing.

## isApproovServiceEnabled
Returns `true` once any `initialize` has succeeded, bypass mode included.

**Java:**
```java
boolean isApproovServiceEnabled()
boolean isInitialized()
```

**Kotlin:**
```kotlin
fun isApproovServiceEnabled(): Boolean
fun isInitialized(): Boolean
```

`isInitialized()` is the same method under another name.

## isApproovProtectionEnabled
Returns `true` once the Approov SDK is initialized and Approov protection is on. Returns `false` before `initialize` and in bypass mode.

**Java:**
```java
boolean isApproovProtectionEnabled()
boolean isApproovEnabled()
```

**Kotlin:**
```kotlin
fun isApproovProtectionEnabled(): Boolean
fun isApproovEnabled(): Boolean
```

`isApproovEnabled()` is the same method under another name.

## getOkHttpClient
Gets an `OkHttpClient` with Approov protection. The client adds the Approov headers, substitutes secure strings, signs requests and checks the connection of each request it protects.

**Java:**
```Java
OkHttpClient getOkHttpClient()
OkHttpClient getOkHttpClient(String builderName)
```

**Kotlin:**
```kotlin
fun getOkHttpClient(): OkHttpClient
fun getOkHttpClient(builderName: String): OkHttpClient
```

The client is built from a copy of the builder that you set with [setOkHttpClientBuilder](#setokhttpclientbuilder). It is built the first time you ask for it, and is cached until the builder changes. Your builder does not change. You can get the client at any time, including before `initialize`. Its requests are protected from the time that `initialize` turns on protection.

A pin failure fails only that request. The connection is not closed, so other hosts that OkHttp has merged onto the same HTTP/2 connection are not affected.

## setOkHttpClientBuilder
Sets the `OkHttpClient.Builder` used to build the client, so that you can add your own interceptors and properties. It takes effect on the next `getOkHttpClient` call.

**Java:**
```Java
void setOkHttpClientBuilder(OkHttpClient.Builder builder)
void setOkHttpClientBuilder(String builderName, OkHttpClient.Builder builder)
```

**Kotlin:**
```kotlin
fun setOkHttpClientBuilder(builder: OkHttpClient.Builder)
fun setOkHttpClientBuilder(builderName: String, builder: OkHttpClient.Builder)
```

`getOkHttpClient` adds one Approov network interceptor to the builder, after it removes any Approov interceptor that is already on it. The Approov interceptor is the last network interceptor, so it runs immediately before each network attempt is sent. The package adds no application interceptor.

So your interceptors, at the application layer and at the network layer, see each request without the Approov headers, the secure strings or the signatures. Each response carries the request as the Approov interceptor received it. `Response.request()` and `Response.networkResponse().request()` show the request without the changes of the package, and an OkHttp `Cache` never stores them.

## networkInterceptor
Gets a new Approov interceptor for an `OkHttpClient` that your app builds itself, for example when a library builds the client.

**Java:**
```Java
Interceptor networkInterceptor()
```

**Kotlin:**
```kotlin
fun networkInterceptor(): Interceptor
```

Add it once with `addNetworkInterceptor`, as the last network interceptor on the builder:

```kotlin
val client = OkHttpClient.Builder()
    .addInterceptor(authInterceptor)
    .addNetworkInterceptor(loggingInterceptor)
    .addNetworkInterceptor(ApproovService.networkInterceptor())
    .build()
```

OkHttp does not run network interceptors for a WebSocket upgrade or for a response that it serves fully from its cache. Those requests get no Approov processing.

## setRequestDecision
Sets the [request decision](ADVANCED.md#stopping-a-request) of your app, an `ApproovRequestDecider` that decides if a network attempt goes ahead. `null` removes it. Without one, no fetch status fails a request.

**Java:**
```java
void setRequestDecision(ApproovRequestDecider decider)
```

**Kotlin:**
```kotlin
fun setRequestDecision(decider: ApproovRequestDecider?)
```

* The package calls the function once for each network attempt, after the token fetch and the secure string fetches, and before the signatures. It calls it only for an `https` request whose token fetch returned `SUCCESS` or `UNPROTECTED_URL`, or a failure status for one of your API domains.
* It never calls it for `NO_APPROOV_SERVICE`, `BAD_URL` or `UNKNOWN_URL`, or for a failure status for a host that is not one of your API domains. It also never calls it for a request that is not `https`, for an excluded request, before `initialize` or in bypass mode.
* `ApproovDecision.FAIL` stops the attempt. Your app receives `ApproovNetworkException` for a network status and `ApproovFetchStatusException` for every other status. Both carry the token fetch status, also when that is `SUCCESS`. The message is `Approov request decision of the app stopped the request to <host>: <status>`.
* A function that throws or returns `null` stops the attempt with `ApproovException`. When it throws, the cause is the original exception, and one error line gives its class name.
* Your API domains are the keys of the SDK pin set, not counting the `*` key. Each network attempt reads the function that is set at that time.

### ApproovRequestDecider

```java
public interface ApproovRequestDecider {
    ApproovDecision decide(ApproovRequestOutcome outcome);
}
```

The function runs on the thread of the attempt, and can run on several threads at the same time. It must be fast and safe for threads. It must not send a request or call a method that fetches.

The interface has one method, so your app can write the function as a lambda in Java or Kotlin. The package does not use `java.util.function.Function`, because that needs Android API 24, and the package supports API 23.

### ApproovDecision

The enum with `PROCEED` and `FAIL`.

### ApproovRequestOutcome

What the package learned for one network attempt. It cannot be changed.

* `getHost()`: the host, in lowercase and without a trailing dot.
* `getTokenFetchStatus()`: the status of the token fetch. A failed attestation gives `SUCCESS`, with a token that your backend rejects.
* `getARC()`: the ARC of the token fetch, or an empty string if there is none.
* `getPlaceholders()`: one `ApproovPlaceholderOutcome` for each secure string that the package looked up, in the order of the lookups. A value that the package did not look up has no entry. The list cannot be changed.

The outcome never has the request, the URL, the token, a placeholder value or a secure string.

### ApproovPlaceholderOutcome

The outcome of one secure string that the package looked up. It cannot be changed.

* `getKind()`: `ApproovPlaceholderOutcome.Kind.HEADER` or `QUERY_PARAMETER`.
* `getName()`: the name of the header or the query parameter.
* `getStatus()`: the status of the secure string fetch. `UNKNOWN_KEY` is common, because substitution headers often carry ordinary values. `REJECTED` means that the app failed attestation.

## setMessageSigningEnabled
Turns [message signing](ADVANCED.md#message-signing) on or off. It is on by default. While it is off, the package adds no `Signature`, `Signature-Input` or `Content-Digest` header. The change applies to each network attempt after the call.

**Java:**
```java
void setMessageSigningEnabled(boolean enabled)
boolean isMessageSigningEnabled()
```

**Kotlin:**
```kotlin
fun setMessageSigningEnabled(enabled: Boolean)
fun isMessageSigningEnabled(): Boolean
```

## setTokenHeader
Sets the `header` that carries the Approov token, and an optional `prefix` such as "`Bearer `". The default is `Approov-Token` with no prefix.

**Java:**
```Java
void setTokenHeader(String header, String prefix)
String getTokenHeader()
String getTokenPrefix()
```

**Kotlin:**
```kotlin
fun setTokenHeader(header: String, prefix: String?)
fun getTokenHeader(): String
fun getTokenPrefix(): String
```

* A `null` prefix means no prefix. It never adds the literal text "null".
* If no token could be fetched and the request goes ahead, the package adds no token header and no signature. A token header that your app set stays as it is. The [status header](#setstatusheader) gives the reason.
* A `null` header, or a header name or a prefix that OkHttp cannot send, changes nothing: the header and the prefix stay as they are. The package logs an error that names the method and never the prefix.

## setTraceIDHeader
Sets the name of the header that carries the optional Approov TraceID debug value. The default is `Approov-TraceID`. `null` turns the header off. A name that OkHttp cannot send changes nothing, and the package logs an error that names the method.

**Java:**
```java
void setTraceIDHeader(String header)
String getTraceIDHeader()
```

**Kotlin:**
```kotlin
fun setTraceIDHeader(header: String?)
fun getTraceIDHeader(): String?
```

## setStatusHeader
Sets the name of the header that carries the token fetch status. The default is `Approov-Status`. `null` turns the header off. A name that OkHttp cannot send changes nothing, and the package logs an error that names the method.

**Java:**
```java
void setStatusHeader(String header)
String getStatusHeader()
```

**Kotlin:**
```kotlin
fun setStatusHeader(header: String?)
fun getStatusHeader(): String?
```

The package sets the header on every request that it processes for one of your API domains, a successful one included. The value is the SDK token fetch status name, unchanged, such as `SUCCESS`, `NO_NETWORK` or `INTERNAL_ERROR`. A secure string outcome never changes it. Each attempt carries the status of its own token fetch. The status is information and not proof. Anyone can send or change it, so your backend must not trust a request more because of its status.

The package does not send the header for `UNKNOWN_URL` or `UNPROTECTED_URL`, or for a failure on a host that is not one of your API domains. It does not send it for an excluded request or for a request that is not `https`.

## setLoggingLevel
Sets the level of the package's own logging: `ApproovLogLevel.OFF`, `ERROR`, `WARNING`, `INFO` (the default) or `DEBUG`. Each level includes the ones before it. `DEBUG` adds the [loggable form](https://approov.io/docs/latest/approov-usage-documentation/#loggable-tokens) of each request's token, whose claims include the device ID. `OFF` writes nothing.

**Java:**
```Java
void setLoggingLevel(ApproovLogLevel level)
```

**Kotlin:**
```kotlin
fun setLoggingLevel(level: ApproovLogLevel)
```

You can set the level at any time. `null` changes nothing, and the package logs an error that names the method. The Approov SDK's own logging is not affected. `adb shell setprop log.tag.ApproovService DEBUG` raises any level except `OFF` to `DEBUG` without a rebuild (see [Diagnostics](ADVANCED.md#diagnostics)).

## setBindingHeader
Sets a binding `header` for [token binding](ADVANCED.md#token-binding). If the header is present on a request, its SHA256 hash is given to Approov, and the issued token carries the matching `pay` claim.

**Java:**
```Java
void setBindingHeader(String header)
```

**Kotlin:**
```kotlin
fun setBindingHeader(header: String?)
```

The binding header cannot also be a secure string substitution header. The first setting stays: the later call changes nothing, and the package logs an error that names the method. Header names are compared without regard to case.

## addSubstitutionHeader
Adds a `header` whose value is a [secure string](ADVANCED.md#secure-strings) key. The package replaces the value with the secure string.

**Java:**
```Java
void addSubstitutionHeader(String header, String requiredPrefix)
void removeSubstitutionHeader(String header)
Map<String, String> getSubstitutionHeaders()
```

**Kotlin:**
```kotlin
fun addSubstitutionHeader(header: String, requiredPrefix: String?)
fun removeSubstitutionHeader(header: String)
fun getSubstitutionHeaders(): Map<String, String>
```

* `requiredPrefix` handles values with a fixed start, such as "`Bearer `". The value after the prefix is the key. `null` means no prefix.
* The package looks up only a value that can be a secure string key: 1 to 64 characters, all from `A-Z`, `a-z`, `0-9`, `.`, `_`, `~` and `-`. It leaves any other value as your app wrote it.
* Only a secure string fetch that returns `SUCCESS` changes the value. With any other status, the value stays as your app wrote it, and one `DEBUG` line names the header and the status. To get the reason, your app calls [fetchSecureString](#fetchsecurestring).
* A secure string is substituted only for a request over `https` whose token fetch returned `SUCCESS` or `UNPROTECTED_URL`. Any other request keeps the placeholder.
* A secure string that a header cannot carry (anything other than tab and printable ASCII) is not substituted. The placeholder stays, and a warning names the header, never the value.
* Only the first value of a repeated header is looked up and substituted. Any other value stays as your app wrote it, in the same order. If the first value is not substituted, the package does not try another.
* Header names are matched without regard to case. Adding the same header again replaces its configuration. A `null` header changes nothing, and the package logs an error that names the method.
* `getSubstitutionHeaders` returns a copy, each header mapped to its required prefix.

## addSubstitutionQueryParam
Adds the `key` of a query parameter whose value is a [secure string](ADVANCED.md#secure-strings) key. The package replaces the value with the secure string.

**Java:**
```Java
void addSubstitutionQueryParam(String key)
void removeSubstitutionQueryParam(String key)
Map<String, Pattern> getSubstitutionQueryParams()
```

**Kotlin:**
```kotlin
fun addSubstitutionQueryParam(key: String)
fun removeSubstitutionQueryParam(key: String)
fun getSubstitutionQueryParams(): Map<String, Pattern>
```

* The `key` is matched as literal text. Only its first occurrence in the query is looked up and substituted, also if that occurrence has no value. Any other occurrence stays as your app wrote it. If the first occurrence is not substituted, the package does not try another. A `null` key is logged as an error and nothing is added.
* The status rules are the same as for [addSubstitutionHeader](#addsubstitutionheader).
* The package inserts a secure string into the URL exactly as the Approov cloud returns it, without URL encoding. A secure string that OkHttp would not carry unchanged (one with `&`, `#`, a tab, CR or LF) is not substituted, and the placeholder stays. Store secure strings with reserved characters URL-encoded.
* The package substitutes query parameters only in an attempt whose URL is equal to the URL of the first attempt of the call. It compares the URLs before any substitution. It never looks up a value in any other URL, such as the URL of a redirect target. There are two limits. When an interceptor of your app sends the call again with another URL, the query stays as your app wrote it. When a network interceptor of your app changes the URL on each attempt, the query stays as your app wrote it after the first attempt.
* OkHttp can follow a redirect from its `Cache` without a network attempt. The package then takes the redirect target as the first attempt.
* `getSubstitutionQueryParams` returns a copy, each key mapped to its compiled pattern.

## addExclusionURLRegex
Adds a regular expression for URLs to [exclude](ADVANCED.md#excluding-urls). A request whose URL contains a match gets no Approov processing. It gets no token fetch, header, secure string or signature, and no Approov connection check. The connection uses OS trust only. **Excluding a URL on one of your API domains also removes its connection check.**

**Java:**
```Java
void addExclusionURLRegex(String urlRegex)
void removeExclusionURLRegex(String urlRegex)
Map<String, Pattern> getExclusionURLRegexs()
```

**Kotlin:**
```kotlin
fun addExclusionURLRegex(urlRegex: String)
fun removeExclusionURLRegex(urlRegex: String)
fun getExclusionURLRegexs(): Map<String, Pattern>
```

An invalid or `null` regular expression is logged as an error and nothing is added. `getExclusionURLRegexs` returns a copy.

## setDevKey
[Sets a development key](https://approov.io/docs/latest/approov-usage-documentation/#using-a-development-key) that makes your app pass attestation. Use it when the app has to be re-signed for a test environment.

**Java:**
```Java
void setDevKey(String devKey) throws ApproovException
```

**Kotlin:**
```kotlin
@Throws(ApproovException::class)
fun setDevKey(devKey: String)
```

It throws `ApproovException` if the SDK rejects the development key.

## getDeviceID
Gets the [device ID](https://approov.io/docs/latest/approov-usage-documentation/#extracting-the-device-id) that Approov uses to identify the app installation. The ID can change if the app is uninstalled and reinstalled.

**Java:**
```Java
String getDeviceID() throws ApproovException
```

**Kotlin:**
```kotlin
@Throws(ApproovException::class)
fun getDeviceID(): String
```

## getServerAdjustedCurrentTimeMS
Gets the current time in milliseconds since the epoch, adjusted to the Approov servers' clock. Before the installation's first attestation, and when the server time is not available, it is the device clock. Message signatures take their `created` and `expires` times from it.

**Java:**
```Java
long getServerAdjustedCurrentTimeMS() throws ApproovException
```

**Kotlin:**
```kotlin
@Throws(ApproovException::class)
fun getServerAdjustedCurrentTimeMS(): Long
```

## setDataHashInToken
Sets the [token binding](https://approov.io/docs/latest/approov-usage-documentation/#token-binding) data directly, for the Approov tokens fetched after it. The data is hashed on the device and never sent to the Approov cloud service. This is an alternative to `setBindingHeader`. Do not use both at the same time.

**Java:**
```Java
void setDataHashInToken(String data) throws ApproovException
```

**Kotlin:**
```kotlin
@Throws(ApproovException::class)
fun setDataHashInToken(data: String)
```

## fetchToken
Fetches an Approov token for the given `url`. Use it where the client cannot add the token to a request for you. Never cache the returned token. Call this method each time you need one.

**Java:**
```Java
String fetchToken(String url) throws ApproovException
```

**Kotlin:**
```kotlin
@Throws(ApproovException::class)
fun fetchToken(url: String): String
```

The request decision does not apply. Every status other than `SUCCESS` throws an `ApproovFetchStatusException`, with the status in `getTokenFetchStatus()` and the message `fetchToken: <status>`. A network status throws `ApproovNetworkException`. A token fetch never returns `REJECTED`: if the app fails attestation, the fetch returns `SUCCESS` with a token that your backend rejects. It may need network access, so do not call it from the UI thread. The package reads the pins after the fetch, and a configuration change that it reports also updates the configuration.

## fetchSecureString
Fetches the [secure string](https://approov.io/docs/latest/approov-usage-documentation/#secure-strings) with the given `key`, or defines a new one. With `newDef` set to `null`, it looks up the secure string. It returns `null` if no secure string is defined for `key`. With `newDef` not `null`, it defines a secure string for this app instance and returns the new value. An empty `newDef` removes the entry. Never cache the returned string.

**Java:**
```Java
String fetchSecureString(String key, String newDef) throws ApproovException
```

**Kotlin:**
```kotlin
@Throws(ApproovException::class)
fun fetchSecureString(key: String, newDef: String?): String?
```

The request decision does not apply. `UNKNOWN_KEY` returns `null`. Every other status than `SUCCESS` throws an `ApproovFetchStatusException`, with the message `fetchSecureString <lookup|definition> for <key>: <status>`. A network status throws `ApproovNetworkException`, and `REJECTED` throws `ApproovRejectionException`. It may need network access, so do not call it from the UI thread.

## fetchCustomJWT
Fetches a [custom JWT](https://approov.io/docs/latest/approov-usage-documentation/#custom-jwts) with the given `payload`, a marshaled JSON string.

**Java:**
```Java
String fetchCustomJWT(String payload) throws ApproovException
```

**Kotlin:**
```kotlin
@Throws(ApproovException::class)
fun fetchCustomJWT(payload: String): String
```

The request decision does not apply. Every status other than `SUCCESS` throws an `ApproovFetchStatusException`, with the message `fetchCustomJWT: <status>`. A network status throws `ApproovNetworkException`, and `REJECTED` throws `ApproovRejectionException`. It may need network access, so do not call it from the UI thread.

## getLastARC
Gets the [Attestation Response Code](https://approov.io/docs/latest/approov-usage-documentation/#attestation-response-code) (ARC) from the most recent fetch that this package made. That is a token, secure string or custom JWT fetch, on the request path or in a direct method. It makes no SDK call. It returns an empty string if no fetch was made, or if the last fetch gave no ARC or failed without a result. It also returns an empty string if ARC is not enabled for your account.

**Java:**
```java
String getLastARC()
```

**Kotlin:**
```kotlin
fun getLastARC(): String
```

## setInstallAttributes
Sets an [install attributes token](https://approov.io/docs/latest/approov-usage-documentation/#application-installation-attributes), which the SDK sends to the server for future Approov token fetches. The token must be signed, within its expiry time, and bound to the correct device ID.

**Java:**
```java
void setInstallAttributes(String attrs) throws ApproovException
void setInstallAttrsInToken(String attrs) throws ApproovException
```

**Kotlin:**
```kotlin
@Throws(ApproovException::class)
fun setInstallAttributes(attrs: String)
@Throws(ApproovException::class)
fun setInstallAttrsInToken(attrs: String)
```

`setInstallAttrsInToken` is the same method under another name. It throws `ApproovException` if the SDK refuses the attributes.

# Other public types

* `ApproovRequestDecider`, `ApproovDecision`, `ApproovRequestOutcome` and `ApproovPlaceholderOutcome`. See [setRequestDecision](#setrequestdecision).
* `ApproovLogLevel`: the enum with `OFF`, `ERROR`, `WARNING`, `INFO` and `DEBUG`. See [setLoggingLevel](#setlogginglevel).
* `ApproovException`, `ApproovFetchStatusException`, `ApproovNetworkException` and `ApproovRejectionException`. See [requests and exceptions](#requests-and-exceptions).

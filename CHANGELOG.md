# Changelog

All notable changes to this package will be documented in this file.

The format is based on Keep a Changelog and this project adheres to Semantic Versioning.

## [4.0.0]

4.0.0 is a major release. Read the migration list below before you upgrade.

### Migration
- The package and the Approov SDK are now in the Approov Maven repository, `https://maven.approov.io`, not on Maven Central. Add the repository to your project. See [Adding the dependency](README.md#adding-the-dependency).
- `setServiceMutator`, `ApproovServiceMutator.CLOSE_FAILURE` and `ApproovServiceMutator.ALWAYS_PROCEED` are removed. A mutator of your own has no replacement: to skip a request, add an exclusion. To stop a request in the app, set a request decider with `setRequestDecider`.
- The package no longer fails a request for a fetch status by default. To stop a request for each status that the 3.7.x default stopped, set this request decider:

  ```java
  ApproovService.setRequestDecider(outcome -> {
      switch (outcome.getTokenFetchStatus()) {
          case SUCCESS:
          case UNPROTECTED_URL:
              return ApproovDecision.PROCEED;
          default:
              return ApproovDecision.FAIL;
      }
  });
  ```

- `NO_APPROOV_SERVICE` always goes ahead, also if the 3.7.x mutator of your app stopped it. The request decider is never called for it, or for `BAD_URL` and a request that is not `https`, which always go ahead too.
- Signing is on by default. `setMessageSigningEnabled(false)` turns it off. Remove `ApproovDefaultMessageSigning` from your app.
- `initialize` no longer resets configuration. You can configure before or after it.
- `setUseApproovStatusIfNoToken` is removed. Every protected request carries the `Approov-Status` header. `setStatusHeader` renames or disables it.
- `precheck` is removed. Use `fetchToken` or `fetchSecureString`, which throw with the status.
- `getAccountMessageSignature` and `getInstallMessageSignature` are removed. The package signs requests itself.
- `ApproovDefaultMessageSigning`, its `SignatureParametersFactory` and `RequiredBodyDigestException` are removed. Use `setMessageSigningEnabled`.
- `ApproovServiceMutator` and `ApproovRequestMutations` are removed. Use `setRequestDecider` and `addExclusionURLRegex`.
- The package depends on the Approov SDK 4.0.x, imported from `io.approov.sdk`. Code of your own that calls the SDK changes its imports from `com.criticalblue.approovsdk`.
- The network statuses are `NO_NETWORK`, `POOR_NETWORK`, `UNTRUSTED_NETWORK` and `CAPTIVE_PORTAL`. The SDK 4.0 has no `MITM_DETECTED`.
- 3.7.x substituted every occurrence of a substitution query parameter. 4.0.0 substitutes only the first occurrence. An app that sends several keys gives each its own name.
- `setStaleProtectionRefreshPeriod` is removed. Remove the call.
- `getOkHttpClient` and `setOkHttpClientBuilder` are removed. The package does not build an `OkHttpClient`. Add the Approov network interceptor to your own client:

  ```java
  // 3.7.x
  ApproovService.setOkHttpClientBuilder(new OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS));
  OkHttpClient client = ApproovService.getOkHttpClient();

  // 4.0.0
  OkHttpClient client = new OkHttpClient.Builder()
      .connectTimeout(5, TimeUnit.SECONDS)
      .addNetworkInterceptor(ApproovService.networkInterceptor())
      .build();
  ```

- There is no 4.0 package for Retrofit. If your app uses `io.approov:service.retrofit`, replace it with `io.approov:service.okhttp`, change the import to `io.approov.service.okhttp.ApproovService`, and give your client to Retrofit:

  ```kotlin
  // 3.7.x
  val retrofit = ApproovService.getRetrofit(retrofitBuilder)

  // 4.0.0
  val client = OkHttpClient.Builder()
      .addNetworkInterceptor(ApproovService.networkInterceptor())
      .build()
  val retrofit = retrofitBuilder.client(client).build()
  ```

  The other changes of this list apply too.

- `getMessageSignature`, `setApproovHeader`, `getApproovTokenHeader`, `getApproovTokenPrefix`, `setApproovTraceIDHeader` and `getApproovTraceIDHeader` are removed. Use `setTokenHeader`, `getTokenHeader`, `getTokenPrefix`, `setTraceIDHeader` and `getTraceIDHeader`.

### Added
- `ApproovService.setRequestDecider`, with `ApproovRequestDecider`, `ApproovDecision`, `ApproovRequestOutcome` and `ApproovPlaceholderOutcome`. The function of your app decides if a network attempt goes ahead.
- `ApproovService.setStatusHeader` and `getStatusHeader`. The `Approov-Status` header carries the token fetch status of each protected request.
- `ApproovService.setMessageSigningEnabled` and `isMessageSigningEnabled`.
- `ApproovService.networkInterceptor()` returns the Approov interceptor for an `OkHttpClient` that your app builds. Add it once and last with `addNetworkInterceptor`. A client that has it more than once fails each request with an `ApproovException`.

### Changed
- Only the first value of a repeated substitution header is substituted. The other values stay as your app wrote them, in the same order.
- Each request that carries the token header has the `install` signature, and the `account` signature if the account has a message signing secret. They cover the method, the target URI, the token, trace and status headers, and `Authorization`, `Content-Length`, `Content-Type` and `Content-Digest` when present.
- A request that goes ahead after a failed token fetch has the status header, but no token header and no signature. A token header that your app set stays as it is.
- A placeholder whose secure string fetch does not return `SUCCESS` stays as your app wrote it.
- A missing account signature for a token without an `mskid` claim is logged at debug level only.
- `ApproovNetworkException` is no longer deprecated.
- An excluded request is not checked against the Approov pins. It uses OS trust only.
- The getters return the current values before `initialize`, and do not throw.
- The package does all its work in one network interceptor, which runs last, immediately before each network attempt. Your own interceptors no longer see the token, the secure strings or the signatures.
- Each response carries the request as the package received it. `Response.request()` and `Response.networkResponse().request()` show the request without the Approov changes, and an OkHttp `Cache` never stores the token, a secure string or a signature.
- Each network attempt gets its own token fetch, status header and signatures, also a redirect, a retry or an `Authenticator` retry.
- The package substitutes query parameters only in an attempt whose URL is equal to the URL of the first attempt of the call. It never looks up a value in another URL, such as the URL of a redirect target.
- Each network attempt reads the request decider and the exclusions. A change applies from the next attempt, also of a call in flight.
- If the app cancels a call during a token or secure string fetch, the package does not send the request. The call fails with `IOException("Canceled")`.
- For any URL other than the URL of the first attempt, the debug log line gives the host only.
- The interceptor logs under the `ApproovInterceptor` tag. The pin check logs under the `ApproovPins` tag, in place of `ApproovPinningInterceptor`.
- A configuration method never throws for a bad argument. It changes nothing and logs an error that names the method.
- A connection uses OS trust when the SDK cannot give the pins.
- A value that cannot be a secure string key is not looked up.
- The error message of a request that the request decider stops names the host only.
- A request that is not `https` goes out as your app wrote it, for every status.
- An empty trace ID is not sent. The `Approov-TraceID` header is absent.
- The signed target URI leaves out the user info (`user:password@`).
- A request body that the package can read twice gets a `Content-Digest`, also when its length is unknown. A duplex body gets none.
- The package reads the pins after every token fetch, and after a secure string or custom JWT fetch that reports a configuration change.
- The package no longer has R8 rules for the Approov SDK, because the SDK AAR has its own.

## [3.7.2] - 2026-12-07

### Fixed
- A redirect, an `Authenticator` retry or another rebuilt attempt calls `handleInterceptorProcessedRequest` of your mutator again, whatever `supportsProtectionRefresh()` returns, so the request keeps the headers it renames or adds. With `combined(decisions)`, it calls the hook of your `decisions` again and then signs. `supportsProtectionRefresh()` now controls only the stale protection refresh.

## [3.7.1] - 2026-12-01

### Added
- `ApproovDefaultMessageSigning.combined()` and `combined(ApproovServiceMutator decisions)` give a signer that adds both the install and the account signature and makes the decisions you pass, for example `ApproovDefaultMessageSigning.combined(ApproovServiceMutator.ALWAYS_PROCEED)`. See [message signing](ADVANCED.md#message-signing).

### Changed
- A missing install or account signature is logged as a warning once per process, and a request sent unsigned as an error once per process. Later occurrences are logged at debug level. A line that the logging level hides does not use up the one time.
- With `combined(decisions)`, a redirect or a stale protection refresh calls `handleInterceptorProcessedRequest` of your `decisions` mutator again only if its `supportsProtectionRefresh()` returns `true`. The signer still signs the request again. A stale refresh keeps the headers that your `decisions` added. A redirect is protected for what it sends, without them.
- The package no longer changes a request that is not `https` or whose token fetch returns `BAD_URL`, when the mutator lets it go ahead. It has no token or trace header, no secure strings and no signature. If the server redirects it to `https`, the package protects the redirect as a new request and calls `handleInterceptorProcessedRequest` of your mutator for it.

### Fixed
- `Parameters.forEach` and `Parameters.getOrDefault` work again on Android 6 (API 23). In 3.7.0 they threw `NoSuchMethodError` there.

## [3.7.0] - 2026-11-25

Entries marked **Breaking** need a source change. See [Upgrading from 3.5.x](README.md#upgrading-from-35x).

### Changed
- BouncyCastle is replaced by Google Tink 1.23.0, bundled in the AAR and relocated, so it cannot clash with your own dependencies and the published POM adds none. The release AAR shrinks from 5.7 MB to 3.4 MB.
- **Breaking:** The message signing helper classes moved from `io.approov.util.http.sfv` and `io.approov.util.sig` to `io.approov.util.okhttp.http.sfv` and `io.approov.util.okhttp.sig`. Update imports of classes such as `SignatureParameters` and `ComponentProvider`.
- **Breaking:** `SignatureParametersFactory` has a new protected field, `useInstallMessageSigning`, which starts `true`. A subclass that sets `useAccountMessageSigning = true` directly now produces both signatures. Call `setUseAccountMessageSigning()` to produce the account signature only.
- The package depends on OkHttp 5.3.2, where 3.5.x depended on 4.12.0. OkHttp 5 brings Happy Eyeballs: it tries IPv6 and IPv4 addresses side by side, so requests connect on networks that drop IPv6. Apps that compile Kotlin need Kotlin 2.1 or later. See [OkHttp version](ADVANCED.md#okhttp-version).
- The package depends on Approov SDK 3.7.0, where 3.5.x depended on 3.5.3.
- A failed secure string fetch no longer fails the request. The status name replaces the placeholder, such as `X-Api-Key: REJECTED`, so a backend that checks the value must expect it. A value that is not a secure string key (`UNKNOWN_KEY`) is left as your app wrote it, as in 3.5.x. See [secure strings](ADVANCED.md#secure-strings).
- A failed token fetch only affects requests to your Approov API domains, the hosts in your pin set. Requests to other hosts are sent unchanged.
- A WebSocket upgrade request is sent untouched, with no Approov token, secure strings or signature.
- `getOkHttpClient()` no longer throws before `initialize`. Requests through that client go out without Approov protection until `initialize` is called.
- `initialize` throws `IllegalArgumentException` for a null context, also in bypass mode (`""`).
- An `ApproovException` that your own mutator throws, such as an `ApproovNetworkException`, reaches your app as a plain `ApproovException` with the original as its cause.
- The token fetch exception message names the URL without its query, user info or fragment.

### Deprecated
- `getMessageSignature(message)`. Use `getAccountMessageSignature`.
- `setApproovHeader`, `setApproovTraceIDHeader`, `getApproovTokenHeader`, `getApproovTokenPrefix` and `getApproovTraceIDHeader`. Use `setTokenHeader(header, prefix)`, `getTokenHeader()`, `getTokenPrefix()`, `setTraceIDHeader(header)` and `getTraceIDHeader()`.

### Added
- `ApproovServiceMutator.CLOSE_FAILURE`, the default, which keeps the 3.5.x decisions, and `ALWAYS_PROCEED`, which never aborts a request. See [what happens by default](ADVANCED.md#what-happens-by-default).
- `ApproovService.getServerAdjustedCurrentTimeMS()`, the current time corrected to the Approov servers' clock. Message signatures take their `created` and `expires` times from it.
- `ApproovService.setLoggingLevel(ApproovLogLevel)`, `INFO` by default. See [diagnostics](ADVANCED.md#diagnostics).
- Message signing can produce the account signature as well as the install signature: `SignatureParametersFactory.setUseInstallAndAccountMessageSigning()`. See [message signing](ADVANCED.md#message-signing).
- The names shared by all Approov packages: `isApproovServiceEnabled()`, `isApproovProtectionEnabled()`, `setInstallAttributes(String)` and the header methods listed under Deprecated.

### Removed
- `setProceedOnNetworkFail(boolean)` and `getProceedOnNetworkFail()`, which had no effect in 3.5.x. Use `ALWAYS_PROCEED` or `setUseApproovStatusIfNoToken(true)`.
- `prefetch()`. The SDK manages prefetching itself.
- `setApproovInterceptorExtensions`, `getApproovInterceptorExtensions` and the `ApproovInterceptorExtensions` interface. Use `setServiceMutator` with an `ApproovServiceMutator`.

### Fixed
- An exception from your mutator hook, from the Approov SDK or from a required body digest that cannot be generated fails the request with an `ApproovException` whose cause is the original, and never crashes an enqueued call.
- Cleartext requests are no longer blocked by the pinning interceptor.
- A connection that fails validation is no longer closed. Only the request fails. OkHttp can share one HTTP/2 connection between several hosts, so leaving it open keeps requests to the other hosts on it from failing.
- Each request's token is bound to its own binding header value.
- APIs added with `approov api -add <domain> -noApproovToken` get their secure strings.
- Redirects, `Authenticator` retries and stale refreshes are protected for what they send, with the mutator the request was first processed with.
- Message signing signs the request exactly as OkHttp sends it, as RFC 9421 requires.
- The body digest is calculated as the body is written, without a copy of the body in memory. A body that fails while it is written is signed without a digest, unless the digest is configured as required.
- `getLastARC()` makes no token fetch of its own.

## [3.5.8] - 2026-07-16

### Added
- Stale protection refresh: a new network interceptor detects requests that were held between Approov protection being applied and actual transmission (for example by a device deep sleep or doze period, or an app-level request queueing/backoff mechanism) and refreshes the Approov token and any message signature immediately before the request is sent, instead of transmitting expired credentials. Since it operates per network attempt it also refreshes protection on OkHttp generated retries and redirect followups. Configurable via `ApproovService.setStaleProtectionRefreshPeriod()` (default 3000ms, `<=0` disables). Because a refresh reinvokes the mutator's `handleInterceptorProcessedRequest` callback, it is gated on the new `ApproovServiceMutator.supportsProtectionRefresh()` capability: the default mutator and `ApproovDefaultMessageSigning` support it, while custom mutator implementations are never reinvoked unless they opt in.
- Service-layer version is now baked into the AAR at build time via `BuildConfig.APPROOV_SERVICE_VERSION` and reported to the Approov SDK via `setUserProperty("approov-service-okhttp/X.Y.Z")` during initialization. Local builds report `dev`.
- Manual `Release to Maven` workflow for publishing an existing release tag from `main`. It validates the requested semantic-version tag, verifies that the tag belongs to `main`, and requires the top CHANGELOG entry to match both on `main` and at the tagged commit before publishing.

### Changed
- Android build migrated from the unmaintained `com.github.johnrengelman.shadow` 8.1.1 plugin to the maintained fork `com.gradleup.shadow` 8.3.11 for Gradle 9 compatibility (Gradle 9 removed `FileCopyDetails.mode`, making the old plugin fail with a `MissingPropertyException`). Shaded BouncyCastle jar verified byte-identical; minimum supported Gradle remains 8.3.
- Publish workflow now passes `-PapproovServiceVersion` to `assembleRelease`, keeping the runtime version in lockstep with the Maven artifact version.
- **Breaking:** the HTTP `Signature` header now encodes install and account signatures as RFC 9421 Structured Fields Byte Sequences (`install=:<base64>:` / `account=:<base64>:`), matching every other Approov service layer. Verifiers that only accept the legacy quoted-String form must be updated.

### Fixed
- **Message-signing fail-open conformance**: a body digest configured as *required* that cannot be generated now fails **closed** (aborting the request) instead of being silently skipped. All other signing failures (signature unavailable, base64 decode, ASN.1/DER decode, account-branch errors) continue to fail **open** (the request proceeds unsigned) but are now logged at **error** level for production visibility. Unsupported signing algorithms still fail closed.
- **Token binding header**: the binding header is now matched case-insensitively (HTTP header names are case-insensitive) and a present-but-empty value is forwarded to the SDK, while an absent header is skipped.
- **Substitution header configuration**: adding and removing secure-string substitution headers now matches names case-insensitively. Re-adding the same logical header replaces its configuration without creating duplicate entries.
- **Binding/substitution conflict**: configuring the same header for both token binding and secure-string substitution now fails fast with `IllegalArgumentException`, preventing a token from being bound to a placeholder that differs from the substituted value sent to the backend.
- **Trace ID header**: an empty trace ID returned by the SDK is now emitted as an empty header value rather than omitted, so the backend has evidence that Approov processing occurred.
- **`NO_APPROOV_SERVICE`**: the request now proceeds emitting an **empty** `Approov-Token` header (and a trace ID if the SDK provides one) as evidence that Approov processing occurred, instead of omitting the headers. `UNKNOWN_URL`/`UNPROTECTED_URL` still send no headers.
- **REFERENCE.md**: corrected the deprecated `setApproovInterceptorExtensions` signature: its parameter is an `ApproovServiceMutator` (the legacy `ApproovInterceptorExtensions` interface is a deprecated subtype), not `ApproovInterceptorExtensions`.

## [3.5.7] - 2026-04-09

### Added
- Integrated a localized testing framework for comprehensive service layer verification.
- Added extensive test coverage for token management, pinning synchronization, and request mutation scenarios.
- Enhanced internal service components to improve testability.
- Added `ApproovService.isInitialized()` to expose the service-layer initialization state.
- Consumer ProGuard rules (`consumer-rules.pro`) to automatically preserve native SDK interfaces and internal cryptography bounds.

### Changed
- `setProceedOnNetworkFail()` and `getProceedOnNetworkFail()` are now obsolete no-ops. Mutator defaults dynamically enforce exceptions upon network drops.
- Shaded and relocated the BouncyCastle dependency (`io.approov.internal.okhttp.bouncycastle`) to prevent version collisions for consuming applications.
- Removed the transitive `org.bouncycastle:bcprov-jdk18on` dependency from `pom.xml`.
- Simplified `initialize`: removed the service-layer re-initialization guards (same-config short-circuit, `reinit` comment check). The service layer now always resets its own state and forwards non-empty config directly to the platform SDK. The SDK returns `false` if already initialized with the same config (service layer logs and continues), or throws `IllegalStateException` for a different config (service layer re-throws).

### Fixed
- Enforced SDK initialization gating across all public API endpoints (`fetchCustomJWT`, `getDeviceID`, `setDataHashInToken`, `setInstallAttrsInToken`, etc.) to prevent unhandled `IllegalStateException` crashes from the platform SDK when the service layer is operating in bypass/uninitialized mode.
- Prevented premature construction of the `ApproovPinningInterceptor` and immediate `getPins()` calls when the Approov service layer is initialized with an empty configuration string.
- Initializing with an empty config string now keeps the service layer initialized while returning a plain `OkHttpClient` without Approov processing.
- Initializing first with an empty config string and later with a valid non-empty config string now enables Approov at runtime instead of being rejected as a different-config reinitialization.
- `initialize` now explicitly throws `IllegalArgumentException` when `config` is `null`, with a clear message directing callers to pass `""` for bypass mode. Passing `null` previously caused a silent coercion to `""` which masked caller errors.
- The 2-arg `initialize(context, config)` overload now correctly passes `null` (not `""`) as the comment to the native SDK, preventing unexpected re-initialization mismatches on subsequent calls.


## [3.5.6] - 2026-02-11

### Added
- ApproovServiceMutator protocol with default behavior to centralize decision points in the service flow.
- Mutator hooks for precheck, token fetch, secure string fetch, custom JWT fetch, interceptor decisions, and pinning.
- REFERENCE.md & CHANGELOG.md & USAGE.md
- Added `setUseApproovStatusIfNoToken` to allow using status as token value when token is missing.
### Changed
- ApproovService now routes decision logic through the service mutator and exposes set/get APIs.
- Pinning logic is now applied via `ApproovPinningInterceptor` which checks `ApproovServiceMutator.handlePinningShouldProcessRequest`.
### Fixed
- Prevented exceptions when key-pair generation fails. The service now logs an error and continues without the install message signature, allowing the backend to decide whether to reject the request.
### Deprecated
- ApproovInterceptorExtensions in favor of ApproovServiceMutator.
- setProceedOnNetworkFail() and getProceedOnNetworkFail() in favor of ApproovServiceMutator.
- prefetch() is now automatically called when the service is initialized.

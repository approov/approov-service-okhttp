# Advanced Options

The `approov-service-okhttp` package works through the Approov network interceptor that you add to your `OkHttpClient`. After you call `initialize` with your Approov config string, the package adds an Approov token to each request to your API domains. The token is a signed JWT that provides proof of attestation, which your backend can check.

A standard integration of the Approov Package for OkHttp needs nothing from this document. You add the dependency, initialize, and add the interceptor to your client, as the [README](README.md) shows. The options below change the defaults. You can find every method used in this document in [REFERENCE.md](REFERENCE.md).

| What you need | Read |
| :--- | :--- |
| Understand what reaches your backend | [What each request carries](#what-each-request-carries) |
| Stop requests in the app for a fetch status | [Stopping a request](#stopping-a-request) |
| Check the signatures, or turn them off | [Message signing](#message-signing) |
| Replace an embedded API secret | [Secure strings](#secure-strings) |
| Catch an initialization error, or start without Approov | [Initialization](#initialization) |
| Investigate an unexpected result | [Diagnostics](#diagnostics) |

## What each request carries

What the package adds to a request depends on two things:

* the kind of host: a token-protected API domain, a secrets-only API domain, or a host not protected by Approov (one you have not added)
* the status of the token fetch for the request

| Request goes to | Status | What the package adds |
| :--- | :--- | :--- |
| a token-protected domain: an API domain you added to Approov | `SUCCESS` | the token header, the status header, and the trace header when the SDK gives a trace ID. Your [secure strings](#secure-strings). The [signatures](#message-signing). A checked connection. |
| a secrets-only domain: an API domain you added with `approov api -add <domain> -noApproovToken` | `UNPROTECTED_URL` | your secure strings. A checked connection. No token, status or trace header, and no signatures. |
| a host not protected by Approov | `UNKNOWN_URL` | nothing. The connection relies on the device's trust store. |
| an API domain you added to Approov | a failure status | unless your app [stops the request](#stopping-a-request): the status header, and the trace header when the SDK gives a trace ID. No token header, no signatures and no secure strings. A checked connection. |
| a host not protected by Approov | a failure status | nothing. |

A failure status means the app could not complete the attestation, for example because there was no network. A token fetch never returns `REJECTED`. If the app fails attestation, the fetch returns `SUCCESS` with a token that your backend rejects.

The headers your backend may receive:

* `Approov-Token` carries the Approov token. A request without a token has no token header. Only your backend can tell from the token whether the app passed. See [Approov tokens](https://docs.approov.io/core-concepts/approov-tokens/architecture-and-security/).
* `Approov-Status` carries the status of the token fetch, such as `SUCCESS`, `NO_NETWORK` or `INTERNAL_ERROR`. It tells your backend why a request has no token. The value is the SDK status name, unchanged. The status is information and not proof. Anyone can send or change it, so your backend must not trust a request more because of its status.
* `Signature` and `Signature-Input` carry the [signatures](#message-signing). `Content-Digest` carries a digest of the body when the package can read the body twice.
* `Approov-TraceID` is an optional debug header. Your backend passes it through unchanged.

The package sets these headers itself. Where the table gives a request one of these headers, the package replaces a value that your app put on it. A token header that your app set on a request without a token stays as it is.

The package does not process a request before `initialize`, in [bypass mode](#initialization), a WebSocket upgrade, or a request to an [excluded URL](#excluding-urls). OkHttp also skips the network interceptors for a response that it serves fully from its cache.

## Stopping a request

By default, no fetch status fails a request. After a failed token fetch, a request to one of your API domains goes ahead with the status header, and your backend decides.

To stop a request in the app, set a request decider, an `ApproovRequestDecider`. This is a function that gets the outcome of the fetches for one network attempt. It returns `ApproovDecision.PROCEED` or `ApproovDecision.FAIL`. The outcome has the host, the token fetch status and the ARC. It also has the name and the status of each secure string that the package looked up. It never has the request, the URL, the token, a placeholder value or a secure string.

Stop a request on `POOR_NETWORK`:

```java
ApproovService.setRequestDecider(outcome -> {
    if (outcome.getTokenFetchStatus() == Approov.TokenFetchStatus.POOR_NETWORK)
        return ApproovDecision.FAIL;
    return ApproovDecision.PROCEED;
});
```

Stop a request on `POOR_NETWORK` or `UNTRUSTED_NETWORK`:

```java
ApproovService.setRequestDecider(outcome -> {
    switch (outcome.getTokenFetchStatus()) {
        case POOR_NETWORK:
        case UNTRUSTED_NETWORK:
            return ApproovDecision.FAIL;
        default:
            return ApproovDecision.PROCEED;
    }
});
```

Stop a request to one host only:

```java
ApproovService.setRequestDecider(outcome -> {
    if (!outcome.getHost().equals("payments.example.com"))
        return ApproovDecision.PROCEED;
    switch (outcome.getTokenFetchStatus()) {
        case POOR_NETWORK:
        case UNTRUSTED_NETWORK:
            return ApproovDecision.FAIL;
        default:
            return ApproovDecision.PROCEED;
    }
});
```

In Kotlin:

```kotlin
ApproovService.setRequestDecider { outcome ->
    when (outcome.tokenFetchStatus) {
        TokenFetchStatus.POOR_NETWORK, TokenFetchStatus.UNTRUSTED_NETWORK -> ApproovDecision.FAIL
        else -> ApproovDecision.PROCEED
    }
}
```

The package does not send a request that the function stops. Your app receives `ApproovNetworkException` for a network status, and `ApproovFetchStatusException` for every other status. Both carry the token fetch status in `getTokenFetchStatus()`, also when that status is `SUCCESS`:

```java
try (Response response = client.newCall(request).execute()) {
    // ...
} catch (ApproovNetworkException e) {
    // e.getTokenFetchStatus() is POOR_NETWORK or UNTRUSTED_NETWORK: offer the user a retry
}
```

The package calls the function once for each network attempt, after the token fetch and the secure string fetches, and before the signatures. A redirect and a retry get their own call. It calls the function only for an `https` request whose token fetch returned `SUCCESS` or `UNPROTECTED_URL`, or a failure status for one of your API domains. It never calls it:

* for `NO_APPROOV_SERVICE`. That request always goes ahead, so that an outage of the Approov service cannot stop your app.
* for `BAD_URL`, `UNKNOWN_URL`, or a failure status for a host that is not one of your API domains. Your API domains are the hosts that the SDK has pins for.
* for a request that is not `https`. Such a request goes out as your app wrote it, for every status.
* for an excluded request, before `initialize`, or in bypass mode.

Write the function with care:

* It must be fast and safe for threads. It runs on the thread of the attempt, and can run on several threads at the same time. It must not send a request or call a method that fetches.
* If it throws or returns `null`, the package does not send the attempt and throws `ApproovException`. One error line gives the class name of the exception.
* `UNKNOWN_KEY` is common, because substitution headers often carry ordinary values. A function that stops a request for every secure string status other than `SUCCESS` also stops ordinary requests.
* A failed attestation gives the token fetch status `SUCCESS`. The function can see the failure only as `REJECTED` for a secure string, or in the ARC if ARC is enabled on your account. Your backend must always check the token.

Each network attempt reads the request decider and the exclusions that are set at that time. A change applies from the next attempt, also when that attempt is a retry, a redirect or an authenticator retry of a call in flight. `setRequestDecider(null)` removes the function.

The direct methods, such as `fetchToken`, do not use the request decider. They throw for every status other than `SUCCESS`, except that `fetchSecureString` returns `null` for `UNKNOWN_KEY`.

## Message signing

Message signing is on by default. The package adds [RFC 9421](https://www.rfc-editor.org/rfc/rfc9421) message signatures to every request that carries the token header, as the last change it makes to the request. A request that goes ahead after a failed token fetch has no token header and is not signed. Your backend needs the claims of a token to check a signature.

The signatures are members of one `Signature` and one `Signature-Input` header:

* `install`, with the algorithm `ecdsa-p256-sha256`, on every signed request. It uses a key unique to the app installation, held in the Android Keystore. The Keystore keeps the private key in the device's secure hardware when the device has it.
* `account`, with the algorithm `hmac-sha256`, only if your account has a message signing secret. It uses a key specific to the account and the device. The app gets this key when it passes attestation.

Both signatures cover the same components:

* `@method` and `@target-uri`
* the token header, the trace header and the status header, when the request carries them
* `Authorization`, `Content-Length` and `Content-Type`, when the request carries them
* `Content-Digest`, a SHA-256 digest of the body, when the package can read the body twice. A one-shot body and a duplex body get no digest.

Each signature has `created` and an `expires` 15 seconds later, from the server adjusted time (see [getServerAdjustedCurrentTimeMS](REFERENCE.md#getserveradjustedcurrenttimems)). The signed target URI leaves out a default port: `:443` for `https` and `:80` for `http`.

If one signature cannot be produced, the request goes ahead with the other one. If neither can, the request goes ahead unsigned. Signing never fails a request. The package logs under the `ApproovMsgSign` tag: a missing signature as a warning, and a request sent unsigned as an error. It logs each one at that level once per process, and later ones at debug level. If the token has no `mskid` claim, the account has no message signing secret, so a missing account signature is logged at debug level only.

To turn signing off:

```kotlin
ApproovService.setMessageSigningEnabled(false)
```

The package then adds no `Signature`, `Signature-Input` or `Content-Digest` header.

Your backend can check the install signature only if the Approov token carries the install public key. Turn that on for your account with `approov policy -setInstallPubKey on`. Your backend verifies the signatures as [Installation Message Signing](https://docs.approov.io/operations/message-signing/installation/) and [Account Message Signing](https://docs.approov.io/operations/message-signing/account/) describe.

## Header names

You can change the names of the token, trace and status headers, and the prefix in front of the token. By default, the token goes in `Approov-Token` with no prefix, the trace ID in `Approov-TraceID` and the status in `Approov-Status`. `null` turns the trace header or the status header off.

```kotlin
ApproovService.setTokenHeader("Authorization", "Bearer ")   // default "Approov-Token", no prefix
ApproovService.setTraceIDHeader(null)                       // default "Approov-TraceID"; null disables
ApproovService.setStatusHeader("X-Approov-Status")          // default "Approov-Status"; null disables
```

## Initialization

`initialize` is synchronous and does not need network access. It throws if the Approov config string did not reach the app intact. It also throws if the SDK is already initialized with a different Approov config string or comment. To run without Approov when that happens, catch the error and initialize with an empty string, which starts **bypass mode**:

```kotlin
try {
    ApproovService.initialize(applicationContext, "<your-approov-config-string>")
} catch (e: Exception) {
    Log.e("YourApp", "Approov not initialized, bypass mode", e)
    ApproovService.initialize(applicationContext, "")
}
if (ApproovService.isApproovServiceEnabled() && ApproovService.isApproovProtectionEnabled())
    Log.i("YourApp", "Approov protection on")
```

* `isApproovServiceEnabled()` is `true` once any `initialize` succeeded, bypass mode included.
* `isApproovProtectionEnabled()` is `true` once the SDK is initialized. It is `false` before `initialize` and in bypass mode.

In bypass mode, and before any `initialize`, requests through a client with the interceptor go out with no Approov processing. There is no token, signature, secure string or Approov connection check, only OS trust. The methods that call the SDK throw `ApproovException` without calling it. You can also use bypass mode as a feature flag, or while your app fetches the Approov config string remotely. A later `initialize` with the Approov config string turns Approov on, and clients that already have the interceptor protect their requests from then on. Once protection is on, the package ignores an `initialize` with an empty string.

`initialize` never resets your configuration. This covers the header names and the prefix, the binding header, the substitutions and the exclusions. It also covers the request decider, the signing switch and the logging level. Configure immediately next to `initialize`. You can also configure before it. A setting applies to requests sent after you make it.

When the SDK initializes, `initialize` logs `initialize: Approov protection enabled` at `INFO`. In bypass mode it logs `initialize: bypass mode, Approov protection not active` at `INFO`.

## Token binding

[Token binding](https://docs.approov.io/backend-integration/token-binding/) ties the Approov token to the value of a header on the request, typically an OAuth `Authorization` header. A token then cannot be replayed with different credentials.

```kotlin
ApproovService.setBindingHeader("Authorization")
```

Each request's token is bound to that request's own header value, also when requests with different values are in flight at once. Each new value makes the package fetch a new token. Do not call `setDataHashInToken` or `fetchToken` while requests that carry the binding header are in flight, as that can bind a token to the wrong value.

## Secure strings

[Secure strings](https://docs.approov.io/backend-integration/secure-strings/) let you remove API keys and other secrets from your app. You put a placeholder in a request header or query parameter, and the package replaces it with the secret before the request is sent.

```kotlin
ApproovService.addSubstitutionHeader("X-Api-Key", null)          // whole value is the key
ApproovService.addSubstitutionHeader("Authorization", "Bearer ") // value after the prefix is the key
ApproovService.addSubstitutionQueryParam("api_key")
```

A request can carry several API keys, each under its own header or query parameter name. A name has one placeholder. The package looks up only its first occurrence in a request, and leaves any other occurrence as your app wrote it.

A secure string key has 1 to 64 characters, all from `A-Z`, `a-z`, `0-9`, `.`, `_`, `~` and `-`. The package looks up only a value that can be a key. That is the header value after its prefix, or the query value as it is in the encoded URL. The package leaves any other value as your app wrote it, for example an app token in `Authorization`. It logs a `DEBUG` line that names the header or the query parameter.

The package substitutes a secure string only for a request with the status `SUCCESS` or `UNPROTECTED_URL`, over `https`. Only a secure string fetch that returns `SUCCESS` changes a placeholder. With any other status, the placeholder stays as your app wrote it and the request goes ahead. To get the reason, your app calls `fetchSecureString`. Header names are matched without regard to case. A header cannot be both a binding header and a substitution header. Do not give a substitution header the name of the token header, the status header or the trace header. The secure string then replaces the value that the package set.

The package substitutes query parameters only in an attempt whose URL is equal to the URL of the first attempt of the call. It compares the URLs before any substitution. It never looks up a value in any other URL, such as the URL of a redirect target, which the server wrote. This has two limits. When an interceptor of your app sends the call again with another URL, the query stays as your app wrote it. When a network interceptor of your app changes the URL on each attempt, the query stays as your app wrote it after the first attempt. OkHttp can also follow a redirect from its cache without a network attempt. The package then takes the redirect target as the first attempt.

The package puts a secure string into a query exactly as the Approov cloud gives it. A `+` in a query value can reach your backend as a space. A secure string that a header or a query cannot carry is not substituted. Your app can get such a value with `fetchSecureString` and send it in a form that your backend accepts.

When your backend does not receive the secret, the `Secure string not substituted` log line gives the reason. Most of these log lines are at `DEBUG` (see [Diagnostics](#diagnostics)).

## Excluding URLs

A request whose URL contains a match for an exclusion regular expression is sent untouched. The package fetches no token, adds no header, substitutes no secure string, adds no signature and does not check the connection against the Approov pins. The connection uses OS trust only. The expression is not anchored, and the package compares it with the full URL, query included. The URL of a redirect target comes from the server, so its query can also match. Start each expression with the scheme and the host, as in the example below, so that it matches only the URLs that you mean.

```kotlin
ApproovService.addExclusionURLRegex("^https://api\\.example\\.com/health.*")
```

**Excluding a URL on one of your API domains also removes its Approov connection check.** The package gets new pins only from a token fetch, and an excluded request makes no token fetch. An excluded request that kept the check could become unable to connect after a pin change. Exclusions are the only way to remove the connection check from a request.

`addExclusionURLRegex` logs the expression at `DEBUG`. An invalid regular expression is logged as an error and nothing is added.

## Connection validation

The package checks the TLS connection of each request that it processes to a domain you added to Approov. It checks against the certificate public keys configured for the domain. For a domain with none defined, it uses the Managed Trust Roots. The package reads the pins after every token fetch. The check uses the pins after the token fetch of the request, so new pins apply at once.

The Approov token is a bearer token: whoever copies it can use it until it expires. The connection check stops an intercepting party from reading the token and the secure strings. An app that does not pin a domain can use [message signing](#message-signing) instead, if its backend checks the signatures. Signing does not hide the secure strings, the credentials of the user or the response. It does not stop an exact copy of a request in the 15 seconds before the signature expires. It does not cover a body without a `Content-Digest`.

A request whose connection fails the check fails with `SSLPeerUnverifiedException`, the same exception that OkHttp's own `CertificatePinner` throws. A certificate that OS trust rejects fails earlier, with `SSLHandshakeException`. The check uses the certificate chain that your device's trust store accepted, never a certificate the server only appends. A failure logs an error under the `ApproovPins` tag that names the host.

When the SDK cannot give the pins, or gives pins that the package cannot use, the connection uses OS trust only. The package then logs an error that names the host and the cause. The package reads the pins again before the next connection that it checks.

## OkHttp version

The package depends on OkHttp 5.3.2. OkHttp 5 tries a host's IPv6 and IPv4 addresses side by side, so requests still go through on a network that drops IPv6 traffic. OkHttp 5.3.2 is a minimum: Gradle uses the highest OkHttp version that anything in your app asks for.

The package also works on OkHttp 4.12 and later, and is tested on 4.12.0. To keep your app on OkHttp 4, pin every OkHttp artifact with the BOM:

```kotlin
implementation(enforcedPlatform("com.squareup.okhttp3:okhttp-bom:4.12.0"))
```

## Diagnostics

The package writes a diagnostic line for each token fetch, and for each secure string it does not deliver. These lines are at debug level, which is off by default (see [setLoggingLevel](REFERENCE.md#setlogginglevel)).

```Java
ApproovService.setLoggingLevel(ApproovLogLevel.DEBUG);
```

You can also enable debug logging for the `ApproovService` tag, with no rebuild. This works on any installed build. It raises any level except `OFF` to `DEBUG`, for all of the package's tags, until you set it back or the device reboots:

```sh
adb shell setprop log.tag.ApproovService DEBUG
```

The package never logs a token. For each request it processes, it logs the [loggable form](https://docs.approov.io/core-concepts/approov-tokens/architecture-and-security/#loggable-tokens) of the result. Its `arc` claim, the [Attestation Response Code](https://docs.approov.io/app-integration/frontend/attestation/#attestation-response-code), tells why attestation gave that result. For example:

```
D/ApproovInterceptor: Token for https://api.example.com/v1/items: {"did":"...","exp":1757400000,"arc":"IXPSB7TRK26LXE3M", ...,"sip":"a1b2c3"}
```

The URL in the line is the request URL without its user info, query or fragment. For any URL other than the URL of the first attempt of the call, such as a redirect target, the line gives the host only.

To find the reasons behind an `arc`, see [decoding an Attestation Response Code](https://docs.approov.io/app-integration/frontend/attestation/#decoding-an-attestation-response-code). A [development signing certificate](https://docs.approov.io/operations/app-signing-certificates/development-and-testing/#development-app-signing-certificates) lets debug builds and emulators pass attestation.

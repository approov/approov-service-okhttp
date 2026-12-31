# Approov Package for OkHttp

![Java](https://img.shields.io/badge/Java-8%2B-007396?logo=openjdk&logoColor=white)
![Android](https://img.shields.io/badge/Android-minSdk%2023-3DDC84?logo=android&logoColor=white)
![Maven](https://img.shields.io/maven-metadata/v?metadataUrl=https%3A%2F%2Fmaven.approov.io%2Fio%2Fapproov%2Fservice.okhttp%2Fmaven-metadata.xml&logo=apachemaven&logoColor=white&label=Maven)
![Message Signing](https://img.shields.io/badge/Message%20Signing-RFC%209421-1f6feb)
![Build](https://github.com/approov/approov-service-okhttp/actions/workflows/build_and_test.yml/badge.svg)

This package adds [Approov](https://www.approov.io) to an Android app that uses OkHttp. After you initialize it, the package adds an Approov token to each request that your app sends to your API domains through its `OkHttpClient`. The token, a signed JWT, provides proof of attestation. Your backend checks it to decide whether to accept or reject the request. A valid token shows that the request came from a genuine, unmodified copy of your app on a device that passed Approov's checks.

The package also checks the TLS connection to each of your API domains. A request goes ahead only if both the operating system and the [Managed Trust Roots](https://docs.approov.io/security-configuration/dynamic-pinning/#managed-trust-roots) configuration in your Approov account trust the connection. [Connection validation](ADVANCED.md#connection-validation) has the details.

When a request to one of your API domains gets a token, it carries the token header, the status header and the `install` signature. It also carries the `account` signature if your account has a message signing secret. It goes out on a checked connection. [What each request carries](ADVANCED.md#what-each-request-carries) gives the other cases, such as a failed token fetch or a secrets-only domain.

## BEFORE YOU START

You need:

* an Approov account, trial or paid, and its [Approov config string](#your-approov-config-string)
* your API domains [added to Approov](https://docs.approov.io/getting-started/add-api-domains/). The package adds a token only to requests to these domains.

Then follow the steps below. Each step makes the next one possible:

1. [Add the dependency](#adding-the-dependency). This gives your app `ApproovService`.
2. [Initialize](#initializing) `ApproovService` with your Approov config string. This turns on Approov protection.
3. [Add the Approov network interceptor](#making-requests) to your OkHttp client. Your requests to your API domains then carry a token.
4. [Look in the debug log](ADVANCED.md#diagnostics) to see that each request gets a token.
5. [Register your app and check tokens on your backend](#next-steps). Until your backend checks the token, your API is not protected.

The [Approov documentation for this package](https://docs.approov.io/app-integration/packages/android-okhttp/) has more background. Optional features are in [ADVANCED.md](ADVANCED.md). Every method is in [REFERENCE.md](REFERENCE.md).

## ADDING THE DEPENDENCY

The package and the Approov SDK are in the Approov Maven repository, not on Maven Central. Add the Approov repository to the `settings.gradle` file of your project. Keep `mavenCentral()` for the other dependencies:

```groovy
// settings.gradle
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven {
            url = uri("https://maven.approov.io")
            content { includeGroup("io.approov") }
        }
    }
}
```

Then add the package to your app's Gradle dependencies:

```groovy
implementation("io.approov:service.okhttp:4.0.0")
implementation("com.squareup.okhttp3:okhttp:5.3.2")
```

Your app uses OkHttp types, such as `OkHttpClient`, so declare OkHttp in your app too. Gradle uses the highest OkHttp version that anything in your app asks for. The package brings in the Approov SDK 4.0.x, which your app imports from `io.approov.sdk` if it uses the SDK directly.

The package supports Android 6.0 (API level 23) and later. It works with OkHttp 5.3.2 or later, and also if your app stays on OkHttp 4.12 or later. OkHttp 3.x is not supported. If your app compiles Kotlin, it needs Kotlin 2.1 or later. See [OkHttp version](ADVANCED.md#okhttp-version).

Add these permissions to your app manifest:

```xml
<uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
<uses-permission android:name="android.permission.INTERNET" />
```

If the manifest merge reports a conflict on `application@label`, add `tools:replace="android:label"` to your `<application>` element. The `tools` prefix needs `xmlns:tools="http://schemas.android.com/tools"` on the `<manifest>` element.

Next, [initialize the package](#initializing).

## INITIALIZING

Initialize `ApproovService` once, when your app starts, with your Approov config string. Do this in the `onCreate` method of your `Application` class. If your app sends a request through a client with the Approov interceptor before `initialize`, the request goes out without Approov protection.

```kotlin
import io.approov.service.okhttp.ApproovService

class YourApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // your Approov config string, from your onboarding email or "approov sdk -getConfigString"
        ApproovService.initialize(applicationContext, "<your-approov-config-string>")
    }
}
```

<details>
<summary>Java</summary>

```java
import io.approov.service.okhttp.ApproovService;

public class YourApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        // your Approov config string, from your onboarding email or "approov sdk -getConfigString"
        ApproovService.initialize(getApplicationContext(), "<your-approov-config-string>");
    }
}
```
</details>

`initialize` throws if the Approov config string did not reach the app intact. [Initialization](ADVANCED.md#initialization) shows how to catch the error, how to check the result, and how to start without Approov.

Make your configuration calls, such as `setTokenHeader` or `addSubstitutionHeader`, immediately next to `initialize`. `initialize` keeps every setting, so you can also configure first. A setting applies to requests sent after you make it.

### Your Approov config string

Your Approov config string is in your onboarding email. You can also get it at any time from the Approov CLI:

```sh
approov sdk -getConfigString
```

It looks like this made-up example: `#your-account#AbCdEfGh0123456789AbCdEfGh0123456789AbCdEf0=`

The Approov config string is the same for every app in your account, and it is not a secret. You can keep it in your source code or deliver it with your app's configuration. The whole value must reach the app unchanged, including its punctuation.

When the package is initialized, [make your requests](#making-requests) through a client with its interceptor.

## MAKING REQUESTS

Add the Approov network interceptor to each `OkHttpClient` that sends requests to your API. Add it once, with `addNetworkInterceptor`, after your own network interceptors. It then runs last, immediately before each request is sent.

```kotlin
val client = OkHttpClient.Builder()
    .connectTimeout(5, TimeUnit.SECONDS)
    .addNetworkInterceptor(ApproovService.networkInterceptor())
    .build()
```

<details>
<summary>Java</summary>

```java
OkHttpClient client = new OkHttpClient.Builder()
    .connectTimeout(5, TimeUnit.SECONDS)
    .addNetworkInterceptor(ApproovService.networkInterceptor())
    .build();
```
</details>

A client from `client.newBuilder()` keeps the interceptor. Do not add it again. A client with more than one Approov interceptor fails each request.

### Retrofit

Give the client to Retrofit:

```kotlin
val retrofit = Retrofit.Builder()
    .baseUrl("https://api.example.com/")
    .client(client)
    .build()
```

<details>
<summary>Java</summary>

```java
Retrofit retrofit = new Retrofit.Builder()
    .baseUrl("https://api.example.com/")
    .client(client)
    .build();
```
</details>

### gRPC

Give the client to a Wire `GrpcClient`:

```kotlin
val grpcClient = GrpcClient.Builder()
    .client(client)
    .baseUrl("https://api.example.com/")
    .build()
```

<details>
<summary>Java</summary>

```java
GrpcClient grpcClient = new GrpcClient.Builder()
    .client(client)
    .baseUrl("https://api.example.com/")
    .build();
```
</details>

grpc-java does not take an `OkHttpClient`, so the interceptor cannot protect its calls.

## CUSTOMIZING THE BEHAVIOUR

[ADVANCED.md](ADVANCED.md) explains how the package behaves and how to customize it:

* [What each request carries](ADVANCED.md#what-each-request-carries), and [stopping a request](ADVANCED.md#stopping-a-request). By default, a request goes ahead when the token fetch fails, and your backend decides. A request decider of your app can stop such a request in the app instead.
* [Message signing](ADVANCED.md#message-signing), which is on by default. Your backend can check the install signature only if the Approov token carries the install public key. Turn that on for your account with `approov policy -setInstallPubKey on` (see [installation message signing](https://docs.approov.io/operations/message-signing/installation/)).
* [Header names](ADVANCED.md#header-names), [secure strings](ADVANCED.md#secure-strings), [token binding](ADVANCED.md#token-binding) and [excluded URLs](ADVANCED.md#excluding-urls)
* [Diagnostics](ADVANCED.md#diagnostics), which show the result of each token fetch in the log

Then continue with the [next steps](#next-steps).

## NEXT STEPS

1. [Register your app's signing certificate](https://docs.approov.io/getting-started/add-app-signing-certificates/), so that your release builds pass attestation.
2. [Check tokens on your backend](https://docs.approov.io/getting-started/integrate-backend/), and the message signatures. This is the step that protects your API.
3. [Go live](https://docs.approov.io/getting-started/go-live/). Monitor first, then let your backend reject requests without a valid token.

## UPGRADING FROM 3.7.x

4.0.0 is a major release. The [changelog](CHANGELOG.md) lists each change that needs a code change, with its replacement. Test your app and backend together.

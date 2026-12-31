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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import com.squareup.wire.GrpcCall;
import com.squareup.wire.GrpcClient;
import com.squareup.wire.GrpcMethod;
import com.squareup.wire.ProtoAdapter;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import okhttp3.Headers;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.ResponseBody;
import okhttp3.internal.platform.Jdk9Platform;
import okhttp3.internal.platform.Platform;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;
import okio.Buffer;
import retrofit2.Retrofit;
import retrofit2.http.GET;
import retrofit2.http.Header;

/**
 * Libraries that take an OkHttpClient send their requests through the Approov network interceptor that the app adds
 * to that client: a Retrofit call, and a Wire gRPC call over HTTP/2. Each call is sent before initialize, without a
 * token or signature, and after it, with a token and both signatures, which verify, through the same client. A
 * placeholder that Retrofit sets from a Header parameter arrives as the secure string after initialize.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
// the JDK TLS negotiates HTTP/2 on each platform, where the Conscrypt TLS of Robolectric does not
@ConscryptMode(ConscryptMode.Mode.OFF)
public class Libraries400Test {
    private static final String PLACEHOLDER = "api-key-placeholder";
    private static final String SECRET = "real-api-key-value";

    // the fixture of the Retrofit test, with secure strings
    private TwoOriginFixture fixture;

    // the fixture of the gRPC test, whose server negotiates HTTP/2 on both OkHttp versions
    private LocalHttpsFixture local;

    // a Retrofit service with one call
    interface Echo {
        @GET("echo")
        retrofit2.Call<ResponseBody> echo(@Header("Api-Key") String apiKey);
    }

    @Before
    public void setUp() {
        ApproovService.reset();
        TestClient.reset();
    }

    @After
    public void tearDown() throws Exception {
        if (fixture != null)
            fixture.shutdown();
        if (local != null)
            local.shutdown();
        ApproovService.reset();
        TestClient.reset();
    }


    // sends one Retrofit call and returns the request that the server received
    private RecordedRequest sendRetrofit(Echo echo) throws Exception {
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        retrofit2.Response<ResponseBody> response = echo.echo(PLACEHOLDER).execute();
        assertEquals(200, response.code());
        assertEquals("ok", response.body().string());
        RecordedRequest recorded = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(recorded);
        assertEquals("/echo", recorded.getPath());
        return recorded;
    }

    @Test
    public void aRetrofitCallGoesThroughTheInterceptor() throws Exception {
        fixture = new TwoOriginFixture(false, PLACEHOLDER, SECRET);
        ApproovService.addSubstitutionHeader("Api-Key", null);
        OkHttpClient client = fixture.trustingBuilder()
                .addNetworkInterceptor(ApproovService.networkInterceptor()).build();
        Echo echo = new Retrofit.Builder()
                .baseUrl(fixture.protectedServer.url("/"))
                .client(client)
                .build()
                .create(Echo.class);

        RecordedRequest before = sendRetrofit(echo);
        assertNull("no token before initialize", before.getHeader("Approov-Token"));
        assertEquals("the placeholder before initialize", PLACEHOLDER, before.getHeader("Api-Key"));
        assertNull("no signature before initialize", before.getHeader("Signature"));
        fixture.initialize();
        RecordedRequest after = sendRetrofit(echo);
        assertNotNull("a token after initialize", after.getHeader("Approov-Token"));
        assertEquals("the secure string after initialize", SECRET, after.getHeader("Api-Key"));
        SignatureCheck.assertBothSignaturesVerify("the Retrofit call", after, fixture.protectedServer.url("/echo"));
    }

    // sends one Wire gRPC call and returns the request that the server received
    private RecordedRequest sendGrpc(GrpcCall<String, String> call) throws Exception {
        byte[] message = ProtoAdapter.STRING_VALUE.encode("pong");
        Buffer body = new Buffer().writeByte(0).writeInt(message.length).write(message);
        local.server.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/grpc")
                .setBody(body)
                .setTrailers(Headers.of("grpc-status", "0")));
        assertEquals("pong", call.executeBlocking("ping"));
        RecordedRequest recorded = local.server.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(recorded);
        assertEquals("/test.Echo/Echo", recorded.getPath());
        return recorded;
    }

    @Test
    public void aWireGrpcCallGoesThroughTheInterceptor() throws Exception {
        // under Robolectric OkHttp takes its Android platform, which does not negotiate HTTP/2 on the JVM; gRPC needs
        // HTTP/2, so this test uses the JVM platform of OkHttp. The fixture is created after the switch, because the
        // TLS of its server also comes from the platform, and a platform that an earlier test class left would give
        // the server a TLS that does not agree with the client on HTTP/2
        Platform platform = Platform.Companion.get();
        Platform.Companion.resetForTests(new Jdk9Platform());
        try {
            local = new LocalHttpsFixture(false);
            // an app network interceptor before the Approov one records the protocol of each attempt
            List<Protocol> protocols = new CopyOnWriteArrayList<>();
            OkHttpClient grpcClient = local.trustingBuilder()
                    .addNetworkInterceptor(chain -> {
                        protocols.add(chain.connection().protocol());
                        return chain.proceed(chain.request());
                    })
                    .addNetworkInterceptor(ApproovService.networkInterceptor())
                    .build();
            GrpcClient grpc = new GrpcClient.Builder()
                    .client(grpcClient)
                    .baseUrl(local.server.url("/"))
                    .build();
            GrpcMethod<String, String> method =
                    new GrpcMethod<>("/test.Echo/Echo", ProtoAdapter.STRING_VALUE, ProtoAdapter.STRING_VALUE);

            RecordedRequest before = sendGrpc(grpc.newCall(method));
            assertNull("no token before initialize", before.getHeader("Approov-Token"));
            assertNull("no signature before initialize", before.getHeader("Signature"));
            assertEquals("the call is sent over HTTP/2", Arrays.asList(Protocol.HTTP_2), protocols);
            ApproovService.initialize(local.context, LocalHttpsFixture.CONFIG);
            RecordedRequest after = sendGrpc(grpc.newCall(method));
            assertNotNull("a token after initialize", after.getHeader("Approov-Token"));
            SignatureCheck.assertBothSignaturesVerify("the gRPC call", after, local.server.url("/test.Echo/Echo"));
            assertNull("the gRPC body gets no Content-Digest", after.getHeader("Content-Digest"));
            assertEquals("each call is sent over HTTP/2", Arrays.asList(Protocol.HTTP_2, Protocol.HTTP_2), protocols);
        } finally {
            Platform.Companion.resetForTests(platform);
        }
    }
}

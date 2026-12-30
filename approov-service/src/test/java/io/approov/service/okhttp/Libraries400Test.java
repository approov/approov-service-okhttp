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

import java.util.concurrent.TimeUnit;

import okhttp3.Headers;
import okhttp3.OkHttpClient;
import okhttp3.ResponseBody;
import okhttp3.internal.platform.Jdk9Platform;
import okhttp3.internal.platform.Platform;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;
import okio.Buffer;
import retrofit2.Retrofit;
import retrofit2.http.GET;

/**
 * Libraries that take an OkHttpClient send their requests through the Approov network interceptor that the app adds
 * to that client: a Retrofit call, and a Wire gRPC call over HTTP/2. Each call is sent before initialize, without a
 * token, and after it, with a token, through the same client.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class Libraries400Test {
    private LocalHttpsFixture local;
    private OkHttpClient client;

    // a Retrofit service with one call
    interface Echo {
        @GET("echo")
        retrofit2.Call<ResponseBody> echo();
    }

    @Before
    public void setUp() throws Exception {
        local = new LocalHttpsFixture(false);
        ApproovService.reset();
        TestClient.reset();
        client = local.trustingBuilder().addNetworkInterceptor(ApproovService.networkInterceptor()).build();
    }

    @After
    public void tearDown() throws Exception {
        local.shutdown();
        ApproovService.reset();
        TestClient.reset();
    }

    // enables Approov protection for the requests sent after it
    private void initialize() {
        ApproovService.initialize(local.context, LocalHttpsFixture.CONFIG);
    }

    // sends one Retrofit call and returns the request that the server received
    private RecordedRequest sendRetrofit(Echo echo) throws Exception {
        local.server.enqueue(new MockResponse().setBody("ok"));
        retrofit2.Response<ResponseBody> response = echo.echo().execute();
        assertEquals(200, response.code());
        assertEquals("ok", response.body().string());
        RecordedRequest recorded = local.server.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(recorded);
        assertEquals("/echo", recorded.getPath());
        return recorded;
    }

    @Test
    public void aRetrofitCallGoesThroughTheInterceptor() throws Exception {
        Echo echo = new Retrofit.Builder()
                .baseUrl(local.server.url("/"))
                .client(client)
                .build()
                .create(Echo.class);

        assertNull("no token before initialize", sendRetrofit(echo).getHeader("Approov-Token"));
        initialize();
        assertNotNull("a token after initialize", sendRetrofit(echo).getHeader("Approov-Token"));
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
        assertEquals("HTTP/2", recorded.getRequestLine().substring(recorded.getRequestLine().lastIndexOf(' ') + 1));
        return recorded;
    }

    @Test
    public void aWireGrpcCallGoesThroughTheInterceptor() throws Exception {
        // under Robolectric OkHttp takes its Android platform, which offers no ALPN on the JVM, so the connection
        // would fall back to HTTP/1.1; gRPC needs HTTP/2, so this test uses the JVM platform of OkHttp
        Platform platform = Platform.Companion.get();
        Platform.Companion.resetForTests(new Jdk9Platform());
        try {
            sendGrpcBeforeAndAfterInitialize();
        } finally {
            Platform.Companion.resetForTests(platform);
        }
    }

    private void sendGrpcBeforeAndAfterInitialize() throws Exception {
        GrpcClient grpc = new GrpcClient.Builder()
                .client(client)
                .baseUrl(local.server.url("/"))
                .build();
        GrpcMethod<String, String> method =
                new GrpcMethod<>("/test.Echo/Echo", ProtoAdapter.STRING_VALUE, ProtoAdapter.STRING_VALUE);

        assertNull("no token before initialize", sendGrpc(grpc.newCall(method)).getHeader("Approov-Token"));
        initialize();
        assertNotNull("a token after initialize", sendGrpc(grpc.newCall(method)).getHeader("Approov-Token"));
    }
}

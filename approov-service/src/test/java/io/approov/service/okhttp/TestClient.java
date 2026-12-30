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

import okhttp3.OkHttpClient;

/**
 * The one place where the tests get the OkHttpClient that they send requests through. A test sets the builder of the
 * client with setBuilder, and gets the client with get, which is built from that builder with the Approov network
 * interceptor added last, as an app does. The client is kept until the builder changes. reset clears both, and runs
 * wherever ApproovService.reset runs.
 */
final class TestClient {
    // the builder that the client is built from, or null for a default builder
    private static OkHttpClient.Builder builder = null;

    // the client built from the builder, or null until get is called
    private static OkHttpClient client = null;

    private TestClient() {
    }

    // sets the builder that the client is built from
    static synchronized void setBuilder(OkHttpClient.Builder newBuilder) {
        builder = newBuilder;
        client = null;
    }

    // gets the client to send requests through, with the Approov network interceptor added last
    static synchronized OkHttpClient get() {
        if (client == null) {
            OkHttpClient.Builder base = (builder == null) ? new OkHttpClient.Builder() : builder.build().newBuilder();
            client = base.addNetworkInterceptor(ApproovService.networkInterceptor()).build();
        }
        return client;
    }

    // clears the builder and the client
    static synchronized void reset() {
        builder = null;
        client = null;
    }
}

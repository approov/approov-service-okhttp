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
 * client with setBuilder, and gets the client with get. reset clears both, and runs wherever ApproovService.reset
 * runs.
 */
final class TestClient {
    private TestClient() {
    }

    // sets the builder that the client is built from
    static void setBuilder(OkHttpClient.Builder builder) {
        ApproovService.setOkHttpClientBuilder(builder);
    }

    // gets the client to send requests through
    static OkHttpClient get() {
        return ApproovService.getOkHttpClient();
    }

    // clears the builder and the client
    static void reset() {
        // ApproovService.reset clears the builders and the cached clients
    }
}

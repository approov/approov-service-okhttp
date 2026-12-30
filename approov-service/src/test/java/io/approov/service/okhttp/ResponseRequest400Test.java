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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.Cache;
import okhttp3.HttpUrl;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * A response carries the request as the Approov interceptor received it. The network interceptors of the app, the
 * network response and the OkHttp cache never see the token, a secure string or a signature that the package added.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class ResponseRequest400Test {
    private static final String PLACEHOLDER = "api-key-placeholder";
    private static final String SECRET = "real-api-key-value";

    private TwoOriginFixture fixture;
    private File cacheDir;

    @Before
    public void setUp() throws Exception {
        fixture = new TwoOriginFixture(true, PLACEHOLDER, SECRET);
        ApproovService.reset();
        TestClient.reset();
        fixture.initialize();
        TestSigning.install();
        ApproovService.addSubstitutionHeader("Api-Key", null);
        ApproovService.addSubstitutionQueryParam("key");
        cacheDir = Files.createTempDirectory("approov-cache").toFile();
    }

    @After
    public void tearDown() throws Exception {
        fixture.shutdown();
        ApproovService.reset();
        TestClient.reset();
        deleteTree(cacheDir);
    }

    private static void deleteTree(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children)
                deleteTree(child);
        }
        file.delete();
    }

    // every file in the cache directory, as text
    private static List<String> cacheFiles(File dir) throws Exception {
        List<String> contents = new ArrayList<>();
        File[] children = dir.listFiles();
        if (children == null)
            return contents;
        for (File child : children) {
            if (child.isDirectory())
                contents.addAll(cacheFiles(child));
            else
                contents.add(new String(Files.readAllBytes(child.toPath()), StandardCharsets.ISO_8859_1));
        }
        return contents;
    }

    @Test
    public void aCachedResponseHoldsNothingThatThePackageAdded() throws Exception {
        Cache cache = new Cache(cacheDir, 1024 * 1024);
        AtomicReference<Request> seenByApp = new AtomicReference<>();
        TestClient.setBuilder(fixture.trustingBuilder()
                .cache(cache)
                .addNetworkInterceptor(chain -> {
                    Response response = chain.proceed(chain.request());
                    seenByApp.set(response.request());
                    return response;
                }));
        fixture.protectedServer.enqueue(new MockResponse()
                .setHeader("Cache-Control", "max-age=600")
                .setHeader("Vary", "Api-Key")
                .setBody("cached"));
        HttpUrl url = fixture.protectedServer.url("/c").newBuilder().addQueryParameter("key", PLACEHOLDER).build();
        Request request = new Request.Builder().url(url).header("Api-Key", PLACEHOLDER).build();

        try (Response response = TestClient.get().newCall(request).execute()) {
            assertEquals("cached", response.body().string());
            Request network = response.networkResponse().request();
            assertEquals(PLACEHOLDER, network.header("Api-Key"));
            assertEquals(PLACEHOLDER, network.url().queryParameter("key"));
            assertNull(network.header("Approov-Token"));
            assertNull(network.header("Signature"));
            assertNull(network.header("Signature-Input"));
        }

        // the server received what the package added
        RecordedRequest recorded = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(recorded);
        assertEquals(SECRET, recorded.getHeader("Api-Key"));
        assertEquals(SECRET, recorded.getRequestUrl().queryParameter("key"));
        String token = recorded.getHeader("Approov-Token");
        String signature = recorded.getHeader("Signature");
        assertNotNull("control: the request carries a token", token);
        assertNotNull("control: the request is signed", signature);

        // an app network interceptor sees the request as the app wrote it
        Request app = seenByApp.get();
        assertNotNull(app);
        assertEquals(PLACEHOLDER, app.header("Api-Key"));
        assertEquals(PLACEHOLDER, app.url().queryParameter("key"));
        assertNull(app.header("Approov-Token"));
        assertNull(app.header("Approov-Status"));
        assertNull(app.header("Signature"));
        assertNull(app.header("Signature-Input"));
        assertNull(app.header("Content-Digest"));

        // the cache holds no secure string, token or signature
        cache.flush();
        List<String> files = cacheFiles(cacheDir);
        assertFalse("the cache has an entry", files.isEmpty());
        for (String content : files) {
            assertFalse("no secure string in the cache", content.contains(SECRET));
            assertFalse("no token in the cache", content.contains(token));
            assertFalse("no signature in the cache", content.contains(signature));
        }

        // the cached entry matches the request of the app, so the second call is served from the cache
        try (Response response = TestClient.get().newCall(request).execute()) {
            assertEquals("cached", response.body().string());
            assertNull("served from the cache", response.networkResponse());
        }
        assertEquals("one request on the wire", 1, fixture.protectedServer.getRequestCount());
        cache.close();
    }
}

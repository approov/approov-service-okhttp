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
import static org.junit.Assert.assertSame;
import static org.junit.Assert.fail;

import android.content.Context;
import android.util.Log;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;

/**
 * An SDK exception in initialize reaches the caller unchanged. Its error line names the exception class only, as
 * the message of the exception can quote the Approov config string.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class InitializeFailureLog400Test {
    private static final String CONFIG = "#test#CONFIGMARKAbCdEfGh0123456789=";
    private final IllegalArgumentException thrown = new IllegalArgumentException("config not accepted: " + CONFIG);

    @Before
    public void setUp() {
        ApproovService.reset();
        TestClient.reset();
        RecordingSdk.install(new RecordingSdk() {
            @Override
            public boolean initialize(Context context, String config, String updateConfig, String comment) {
                throw thrown;
            }
        });
        ShadowLog.reset();
    }

    @After
    public void tearDown() {
        ApproovService.reset();
        TestClient.reset();
        RecordingSdk.uninstall();
    }

    @Test
    public void theErrorLineNeverQuotesTheConfigString() {
        try {
            ApproovService.initialize(RuntimeEnvironment.getApplication(), CONFIG);
            fail("initialize must throw");
        } catch (IllegalArgumentException e) {
            assertSame("the SDK exception reaches the caller unchanged", thrown, e);
        }
        int errors = 0;
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            assertFalse("no line quotes the config string: " + item.msg, item.msg.contains("CONFIGMARK"));
            if ((item.type == Log.ERROR) && item.msg.contains("initialize: Approov SDK failed")
                    && item.msg.contains(IllegalArgumentException.class.getName()))
                errors++;
        }
        assertEquals("one error line naming the exception class", 1, errors);
    }
}

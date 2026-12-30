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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.util.Log;

import androidx.test.core.app.ApplicationProvider;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;

import java.lang.reflect.Method;
import java.util.Collections;

/**
 * Public API decisions, the same on every Approov package:
 * addExclusionURLRegex logs an error for an invalid regular expression and adds
 * nothing, without throwing (as in 3.5.8), and there is no request decider
 * until the app sets one.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class PublicApiDecisions370Test {
    @Before
    public void setUp() {
        ApproovService.reset();
        TestClient.reset();
        // the exclusions can only be read once the service is initialized, here in bypass mode
        ApproovService.initialize(ApplicationProvider.getApplicationContext(), "");
        ShadowLog.reset();
    }

    // true if the package logged an error naming the regular expression
    private static boolean loggedErrorFor(String regex) {
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            if ((item.type == Log.ERROR) && item.msg.contains("addExclusionURLRegex " + regex))
                return true;
        }
        return false;
    }

    @After
    public void tearDown() {
        ApproovService.reset();
        TestClient.reset();
    }

    @Test
    public void anInvalidExclusionRegexIsLoggedAsAnErrorAndAddsNothing() {
        ApproovService.addExclusionURLRegex("(");
        assertTrue("an error names the pattern: " + ShadowLog.getLogs(), loggedErrorFor("("));
        assertEquals(Collections.emptyMap(), ApproovService.getExclusionURLRegexs());
    }

    @Test
    public void anInvalidExclusionRegexLeavesTheValidOnesInPlace() {
        ApproovService.addExclusionURLRegex("^https://health\\.example\\.com/");
        ApproovService.addExclusionURLRegex("[unclosed");
        assertTrue(loggedErrorFor("[unclosed"));
        assertEquals(Collections.singleton("^https://health\\.example\\.com/"),
                ApproovService.getExclusionURLRegexs().keySet());
        assertTrue(ApproovService.getExclusionURLRegexs().get("^https://health\\.example\\.com/")
                .matcher("https://health.example.com/ping").find());
    }

    @Test
    public void addExclusionURLRegexDeclaresNoCheckedException() throws Exception {
        Method method = ApproovService.class.getMethod("addExclusionURLRegex", String.class);
        assertEquals("no checked exception, so 3.5.x callers still compile", 0, method.getExceptionTypes().length);
    }

    @Test
    public void thereIsNoRequestDeciderByDefault() throws Exception {
        assertNull("the out-of-the-box decision", ApproovService.getRequestDecider());
        assertEquals("two answers", java.util.Arrays.asList(ApproovDecision.PROCEED, ApproovDecision.FAIL),
                java.util.Arrays.asList(ApproovDecision.values()));

        // initialize keeps the configuration, the request decider included
        ApproovRequestDecider decision = outcome -> ApproovDecision.PROCEED;
        ApproovService.setRequestDecider(decision);
        ApproovService.initialize(ApplicationProvider.getApplicationContext(), "");
        assertSame(decision, ApproovService.getRequestDecider());

        // null removes it
        ApproovService.setRequestDecider(null);
        assertNull(ApproovService.getRequestDecider());

        // the setter declares no checked exception
        Method method = ApproovService.class.getMethod("setRequestDecider", ApproovRequestDecider.class);
        assertEquals(0, method.getExceptionTypes().length);
    }
}

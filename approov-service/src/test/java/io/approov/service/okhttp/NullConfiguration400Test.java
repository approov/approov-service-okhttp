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
import static org.junit.Assert.assertTrue;

import android.util.Log;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;

/**
 * A null exclusion expression or a null query parameter name is logged as an error. Nothing is added, the earlier
 * values stay, and nothing is thrown.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class NullConfiguration400Test {
    @Before
    public void setUp() {
        ApproovService.reset();
        TestClient.reset();
    }

    @After
    public void tearDown() {
        ApproovService.reset();
        TestClient.reset();
    }

    private static int errorLines(String text) {
        int errors = 0;
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            if ((item.type == Log.ERROR) && item.msg.contains(text))
                errors++;
        }
        return errors;
    }

    @Test
    public void aNullExclusionIsAnErrorAndAddsNothing() {
        ApproovService.addExclusionURLRegex("^https://excluded\\.example\\.com/");
        ShadowLog.reset();
        ApproovService.addExclusionURLRegex(null);
        assertEquals("the earlier exclusion stays and nothing is added", 1,
                ApproovService.getExclusionURLRegexs().size());
        assertTrue(ApproovService.getExclusionURLRegexs().containsKey("^https://excluded\\.example\\.com/"));
        assertEquals("one error line", 1, errorLines("addExclusionURLRegex"));
    }

    @Test
    public void aNullQueryParameterNameIsAnErrorAndAddsNothing() {
        ApproovService.addSubstitutionQueryParam("key");
        ShadowLog.reset();
        ApproovService.addSubstitutionQueryParam(null);
        assertEquals("the earlier name stays and nothing is added", 1,
                ApproovService.getSubstitutionQueryParams().size());
        assertTrue(ApproovService.getSubstitutionQueryParams().containsKey("key"));
        assertEquals("one error line", 1, errorLines("addSubstitutionQueryParam"));
    }
}

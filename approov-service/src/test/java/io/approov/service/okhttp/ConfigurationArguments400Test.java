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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.util.Log;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;

import java.util.ArrayList;
import java.util.List;

/**
 * A method that changes the configuration never throws for a bad argument. It changes nothing, and it logs one line
 * at error level that names the method and never holds a header value or a prefix.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class ConfigurationArguments400Test {
    @Before
    public void setUp() {
        ApproovService.reset();
        ShadowLog.reset();
    }

    @After
    public void tearDown() {
        ApproovService.reset();
    }

    // the error lines logged since the last reset
    private static List<String> errors() {
        List<String> lines = new ArrayList<>();
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            if (item.type == Log.ERROR)
                lines.add(item.msg);
        }
        return lines;
    }

    // asserts one error line since the last reset, which names the method and holds none of the texts
    private static void assertOneError(String method, String... texts) {
        List<String> lines = errors();
        assertEquals(method + ": " + lines, 1, lines.size());
        assertTrue(lines.get(0), lines.get(0).startsWith(method + ":"));
        for (String text : texts)
            assertFalse(lines.get(0), lines.get(0).contains(text));
        ShadowLog.reset();
    }

    @Test
    public void aNullLoggingLevelChangesNothing() {
        ApproovService.setLoggingLevel(ApproovLogLevel.WARNING);
        ShadowLog.reset();
        ApproovService.setLoggingLevel(null);
        assertSame(ApproovLogLevel.WARNING, ApproovLog.getLevel());
        assertOneError("setLoggingLevel");
    }

    @Test
    public void aNullHostPolicyChangesNothing() {
        ApproovService.setRequestPolicy(ApproovRequestPolicy.CLOSE_FAILURE);
        ShadowLog.reset();
        ApproovService.setRequestPolicy(null, ApproovRequestPolicy.ALWAYS_PROCEED);
        assertSame(ApproovRequestPolicy.CLOSE_FAILURE, ApproovService.getRequestPolicy());
        assertSame(ApproovRequestPolicy.CLOSE_FAILURE, ApproovService.getRequestPolicy("example.com"));
        assertOneError("setRequestPolicy");
    }

    @Test
    public void getRequestPolicyForANullHostIsThePolicyForAllHosts() {
        ApproovService.setRequestPolicy(ApproovRequestPolicy.CLOSE_FAILURE);
        ApproovService.setRequestPolicy("example.com", ApproovRequestPolicy.ALWAYS_PROCEED);
        ShadowLog.reset();
        assertSame(ApproovRequestPolicy.CLOSE_FAILURE, ApproovService.getRequestPolicy(null));
        assertTrue("nothing logged: " + ShadowLog.getLogs(), ShadowLog.getLogs().isEmpty());
    }

    @Test
    public void aNullSubstitutionHeaderChangesNothing() {
        ApproovService.addSubstitutionHeader("Api-Key", null);
        ShadowLog.reset();
        ApproovService.addSubstitutionHeader(null, "Secret-Prefix ");
        assertEquals(1, ApproovService.getSubstitutionHeaders().size());
        assertTrue(ApproovService.getSubstitutionHeaders().containsKey("Api-Key"));
        assertOneError("addSubstitutionHeader", "Secret-Prefix");
    }

    @Test
    public void aSubstitutionHeaderThatIsTheBindingHeaderChangesNothing() {
        ApproovService.setBindingHeader("Authorization");
        ShadowLog.reset();
        ApproovService.addSubstitutionHeader("authorization", "Secret-Prefix ");
        assertTrue(ApproovService.getSubstitutionHeaders().isEmpty());
        assertEquals("Authorization", ApproovService.getBindingHeader());
        assertOneError("addSubstitutionHeader", "Secret-Prefix");
    }

    @Test
    public void aBindingHeaderThatIsASubstitutionHeaderChangesNothing() {
        ApproovService.setBindingHeader("X-Bound");
        ApproovService.addSubstitutionHeader("Authorization", "Bearer ");
        ShadowLog.reset();
        ApproovService.setBindingHeader("authorization");
        assertEquals("X-Bound", ApproovService.getBindingHeader());
        assertEquals("Bearer ", ApproovService.getSubstitutionHeaders().get("Authorization"));
        assertOneError("setBindingHeader");
    }

    @Test
    public void aTokenHeaderNameThatOkHttpCannotSendChangesNothing() {
        ApproovService.setTokenHeader("X-Token", "Bearer ");
        for (String name : new String[] {"", "Bad Header", "Bad\u00e9Header", "Bad\nHeader"}) {
            ShadowLog.reset();
            ApproovService.setTokenHeader(name, "Other ");
            assertEquals(name, "X-Token", ApproovService.getTokenHeader());
            assertEquals(name, "Bearer ", ApproovService.getTokenPrefix());
            assertOneError("setTokenHeader", "Other");
        }
    }

    @Test
    public void aTokenPrefixThatOkHttpCannotSendChangesNothing() {
        ApproovService.setTokenHeader("X-Token", "Bearer ");
        for (String prefix : new String[] {"Secret\u00e9 ", "Secret\n", "Secret\r\n"}) {
            ShadowLog.reset();
            ApproovService.setTokenHeader("Authorization", prefix);
            assertEquals("the name does not change either", "X-Token", ApproovService.getTokenHeader());
            assertEquals("Bearer ", ApproovService.getTokenPrefix());
            assertOneError("setTokenHeader", "Secret");
        }
    }

    @Test
    public void aTraceHeaderNameThatOkHttpCannotSendChangesNothing() {
        ApproovService.setTraceIDHeader("X-Trace");
        ShadowLog.reset();
        ApproovService.setTraceIDHeader("Bad Header");
        assertEquals("X-Trace", ApproovService.getTraceIDHeader());
        assertOneError("setTraceIDHeader");
        ApproovService.setTraceIDHeader(null);
        assertNull("null still turns off the trace header", ApproovService.getTraceIDHeader());
        assertTrue(errors().isEmpty());
    }

    @Test
    public void aStatusHeaderNameThatOkHttpCannotSendChangesNothing() {
        ApproovService.setStatusHeader("X-Status");
        ShadowLog.reset();
        ApproovService.setStatusHeader("Bad Header");
        assertEquals("X-Status", ApproovService.getStatusHeader());
        assertOneError("setStatusHeader");
        ApproovService.setStatusHeader(null);
        assertNull("null still turns off the status header", ApproovService.getStatusHeader());
        assertTrue(errors().isEmpty());
    }

    @Test
    public void aValidTokenHeaderAndPrefixAreSet() {
        ApproovService.setTokenHeader("Authorization", "Bearer ");
        assertEquals("Authorization", ApproovService.getTokenHeader());
        assertEquals("Bearer ", ApproovService.getTokenPrefix());
        ApproovService.setTokenHeader("X-Token", null);
        assertEquals("X-Token", ApproovService.getTokenHeader());
        assertEquals("", ApproovService.getTokenPrefix());
        assertTrue(errors().isEmpty());
    }
}

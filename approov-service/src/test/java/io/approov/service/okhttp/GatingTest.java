package io.approov.service.okhttp;
import org.junit.Test;
import org.junit.After;
import org.junit.Before;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import androidx.test.core.app.ApplicationProvider;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
public class GatingTest {
    @Before
    @After
    public void resetApproovServiceState() {
        ApproovService.reset();
        TestClient.reset();
    }

    @Test
    public void testFetchCustomJWTWithEmptyConfig() {
        ApproovService.initialize(ApplicationProvider.getApplicationContext(), "");
        try {
            ApproovService.fetchCustomJWT("{\"test\": 1}");
            fail("Expected ApproovException but none was thrown");
        } catch (ApproovException e) {
            assertEquals("fetchCustomJWT: SDK not initialized", e.getMessage());
        }
    }

    @Test
    public void testNetworkInterceptorBeforeInitialization() {
        // the interceptor is available before initialize, with one warning, and its requests go out without
        // Approov processing until protection is enabled
        org.robolectric.shadows.ShadowLog.reset();
        assertNotNull(ApproovService.networkInterceptor());
        int warnings = 0;
        for (org.robolectric.shadows.ShadowLog.LogItem item : org.robolectric.shadows.ShadowLog.getLogs()) {
            if ((item.type == android.util.Log.WARN) && item.msg.contains("networkInterceptor"))
                warnings++;
        }
        assertEquals("one warning", 1, warnings);

        // no warning after initialize
        ApproovService.initialize(ApplicationProvider.getApplicationContext(), "");
        org.robolectric.shadows.ShadowLog.reset();
        assertNotNull(ApproovService.networkInterceptor());
        for (org.robolectric.shadows.ShadowLog.LogItem item : org.robolectric.shadows.ShadowLog.getLogs())
            assertFalse(item.msg, (item.type == android.util.Log.WARN) && item.msg.contains("networkInterceptor"));
    }

    @Test
    public void testGetOkHttpClientWithEmptyConfig() {
        ApproovService.initialize(ApplicationProvider.getApplicationContext(), "");
        assertNotNull(TestClient.get());
    }

    @Test
    public void testInitializationWithEmptyConfigAndNullComment() {
        ApproovService.initialize(ApplicationProvider.getApplicationContext(), "", null);
        assertTrue(ApproovService.isApproovServiceEnabled());
        assertFalse(ApproovService.isApproovProtectionEnabled());
    }

    @Test
    public void testGetMethodsBeforeInitialization() {
        // the substitution and exclusion maps can be read before initialize, which keeps them
        assertTrue(ApproovService.getSubstitutionHeaders().isEmpty());
        assertTrue(ApproovService.getSubstitutionQueryParams().isEmpty());
        assertTrue(ApproovService.getExclusionURLRegexs().isEmpty());
        ApproovService.addExclusionURLRegex("^https://before\\.example\\.com/");
        ApproovService.initialize(ApplicationProvider.getApplicationContext(), "");
        assertEquals("kept by initialize", 1, ApproovService.getExclusionURLRegexs().size());
        ApproovService.removeExclusionURLRegex("^https://before\\.example\\.com/");
        assertTrue(ApproovService.getSubstitutionHeaders().isEmpty());
        assertTrue(ApproovService.getSubstitutionQueryParams().isEmpty());
        assertTrue(ApproovService.getExclusionURLRegexs().isEmpty());
        ApproovService.addSubstitutionHeader("Api-Key", null);
        ApproovService.addSubstitutionQueryParam("api_key");
        ApproovService.addExclusionURLRegex("^https://excluded\\.example\\.com/");
        assertEquals(1, ApproovService.getSubstitutionHeaders().size());
        assertEquals(1, ApproovService.getSubstitutionQueryParams().size());
        assertEquals(1, ApproovService.getExclusionURLRegexs().size());
    }
}


package io.approov.service.okhttp;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import static org.junit.Assert.*;

import okhttp3.Interceptor;
import okhttp3.OkHttpClient;

/**
 * The stale protection refresh period is deprecated and has no effect. The layer stores the value that the
 * app sets, but the client it builds does not change.
 */
@RunWith(RobolectricTestRunner.class)
public class FreshnessInterceptorTest {
    @Before
    @After
    public void resetApproovServiceState() {
        ApproovService.reset();
    }

    // the number of Approov network interceptors on the client, after checking that it has no Approov
    // application interceptor
    private static int approovNetworkInterceptors(OkHttpClient client) {
        for (Interceptor application : client.interceptors())
            assertFalse("no Approov application interceptor: " + application,
                    application instanceof ApproovInterceptor);
        int count = 0;
        for (Interceptor network : client.networkInterceptors()) {
            if (network instanceof ApproovInterceptor)
                count++;
        }
        return count;
    }

    @Test
    public void testStaleProtectionRefreshPeriodDefaultAndReset() {
        assertEquals(3000, ApproovService.getStaleProtectionRefreshPeriod());
        ApproovService.setStaleProtectionRefreshPeriod(10000);
        assertEquals(10000, ApproovService.getStaleProtectionRefreshPeriod());
        ApproovService.reset();
        assertEquals(3000, ApproovService.getStaleProtectionRefreshPeriod());
    }

    @Test
    public void testStaleProtectionRefreshPeriodIsStoredWhateverTheValue() {
        for (long period : new long[] {0, 1, 500, 60000}) {
            ApproovService.setStaleProtectionRefreshPeriod(period);
            assertEquals(period, ApproovService.getStaleProtectionRefreshPeriod());
        }
    }

    @Test
    public void testStaleProtectionRefreshPeriodDoesNotChangeTheClient() {
        assertEquals("control: the default period", 1, approovNetworkInterceptors(ApproovService.getOkHttpClient()));
        for (long period : new long[] {0, 1, 60000}) {
            ApproovService.reset();
            ApproovService.setStaleProtectionRefreshPeriod(period);
            OkHttpClient client = ApproovService.getOkHttpClient();
            assertEquals("period " + period, 1, approovNetworkInterceptors(client));
        }
    }
}

package io.approov.consumer;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;

import io.approov.service.okhttp.ApproovService;

public class MainActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Log.i("consumer", "Approov class: " + ApproovService.class.getName());
    }
}

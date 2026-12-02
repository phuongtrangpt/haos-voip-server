package vn.vietphuong.voip;

import android.app.Application;
import android.content.SharedPreferences;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;

public class VoipApplication extends Application {
    @Override public void onCreate() {
        super.onCreate();
        SharedPreferences preferences = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        String appId = preferences.getString("app_id", "");
        if (!appId.isEmpty() && FirebaseApp.getApps(this).isEmpty()) {
            FirebaseApp.initializeApp(this, new FirebaseOptions.Builder()
                    .setApplicationId(appId).setProjectId(preferences.getString("project", ""))
                    .setApiKey(preferences.getString("api_key", "")).setGcmSenderId(appId.split(":")[1])
                    .build());
        }
    }
}

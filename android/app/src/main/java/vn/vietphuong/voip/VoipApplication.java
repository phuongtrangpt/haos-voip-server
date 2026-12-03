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
        String project = preferences.getString("project", "");
        String apiKey = preferences.getString("api_key", "");
        if (appId.matches("1:[0-9]+:android:[A-Za-z0-9]+") && !project.isEmpty()
                && !apiKey.isEmpty() && FirebaseApp.getApps(this).isEmpty()) {
            try {
                FirebaseApp.initializeApp(this, new FirebaseOptions.Builder()
                        .setApplicationId(appId).setProjectId(project).setApiKey(apiKey)
                        .setGcmSenderId(appId.split(":")[1]).build());
            } catch (IllegalArgumentException | IllegalStateException error) {
                android.util.Log.w("VoipApplication", "Firebase startup failed: " + error.getClass().getSimpleName());
            }
        }
    }
}

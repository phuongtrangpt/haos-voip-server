package vn.vietphuong.voip;

import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;

public class WakeService extends FirebaseMessagingService {
    @Override public void onMessageReceived(RemoteMessage message) {
        String extension = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE).getString("extension", "");
        String call = message.getData().get("call");
        if (!"incoming_call".equals(message.getData().get("event"))
                || !extension.equals(message.getData().get("extension"))
                || call == null || !call.matches("[a-f0-9]{32}")
                || message.getSentTime() + CallAlerts.WINDOW_MS <= System.currentTimeMillis()) return;
        CallAlerts.show(this, call, message.getSentTime() + CallAlerts.WINDOW_MS);
    }
}

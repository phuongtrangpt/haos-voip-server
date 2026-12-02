package vn.vietphuong.voip;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.content.ClipboardManager;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import com.google.firebase.messaging.FirebaseMessaging;

public class MainActivity extends Activity {
    static final String PREFS = "voip";
    private static final String[] KEYS = {"host", "extension", "password", "project", "app_id", "api_key"};
    private static final String[] LABELS = {
        "IP LAN của tổng đài", "Máy lẻ", "Mật khẩu SIP", "Firebase Project ID",
        "Firebase App ID", "Firebase API key"
    };
    private final EditText[] fields = new EditText[KEYS.length];
    private TextView status;
    private TextView pushStatus;
    private final SharedPreferences.OnSharedPreferenceChangeListener pushListener =
            (preferences, key) -> { if ("push_time".equals(key)) refreshPushStatus(); };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        SharedPreferences preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        CallAlerts.createChannel(this);
        ScrollView scroll = new ScrollView(this);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(32, 32, 32, 32);
        scroll.addView(form);
        TextView heading = new TextView(this);
        heading.setText("VoIP Server");
        heading.setTextSize(24);
        form.addView(heading);
        EditText destination = new EditText(this);
        destination.setSingleLine(true);
        destination.setInputType(InputType.TYPE_CLASS_NUMBER);
        destination.setHint("Số máy lẻ cần gọi");
        form.addView(destination);
        Button dial = new Button(this);
        dial.setText("Gọi");
        dial.setOnClickListener(view -> {
            String number = destination.getText().toString().trim();
            if (!number.matches("[1-9][0-9]{2,5}")) {
                status.setText("Nhập số máy lẻ từ 3 đến 6 chữ số.");
            } else if (preferences.getString("host", "").isEmpty()) {
                status.setText("Lưu cấu hình máy lẻ trước khi gọi.");
            } else {
                startActivity(new Intent(this, AnswerActivity.class).putExtra("outgoing", number));
            }
        });
        form.addView(dial);
        for (int i = 0; i < KEYS.length; i++) {
            EditText field = new EditText(this);
            field.setSingleLine(true);
            field.setHint(LABELS[i]);
            field.setText(preferences.getString(KEYS[i], ""));
            if (i == 2) field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            fields[i] = field;
            form.addView(field);
        }
        Button save = new Button(this);
        save.setText("Lưu và sao chép mã thiết bị");
        save.setOnClickListener(view -> save(preferences));
        form.addView(save);
        status = new TextView(this);
        form.addView(status);
        pushStatus = new TextView(this);
        form.addView(pushStatus);
        setContentView(scroll);
        if (state == null) openIncomingCall(getIntent());
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.RECORD_AUDIO}, 1);
        } else {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1);
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        openIncomingCall(intent);
    }

    private void openIncomingCall(Intent intent) {
        if (!"incoming_call".equals(intent.getStringExtra("event"))) return;
        String call = intent.getStringExtra("call");
        String extension = getSharedPreferences(PREFS, MODE_PRIVATE).getString("extension", "");
        if (call == null || !call.matches("[a-f0-9]{32}")
                || !extension.equals(intent.getStringExtra("extension"))) return;
        long deadline;
        try {
            deadline = Long.parseLong(intent.getStringExtra("deadline"));
        } catch (NumberFormatException exception) {
            return;
        }
        if (deadline <= System.currentTimeMillis() || deadline > System.currentTimeMillis() + CallAlerts.WINDOW_MS) {
            status.setText("Cuộc gọi đã hết thời gian chờ. Hãy gọi lại.");
            return;
        }
        startActivity(new Intent(this, AnswerActivity.class)
                .putExtra("call", call).putExtra("deadline", deadline));
    }

    @Override protected void onStart() {
        super.onStart();
        getSharedPreferences(PREFS, MODE_PRIVATE).registerOnSharedPreferenceChangeListener(pushListener);
        refreshPushStatus();
    }

    @Override protected void onStop() {
        getSharedPreferences(PREFS, MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(pushListener);
        super.onStop();
    }

    private void refreshPushStatus() {
        SharedPreferences preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        long time = preferences.getLong("push_time", 0);
        String stamp = time == 0 ? "" : android.text.format.DateFormat.format("HH:mm:ss", time) + " — ";
        pushStatus.setText(stamp + preferences.getString("push_status", "Chưa nhận được gói Push nào."));
    }

    private void save(SharedPreferences preferences) {
        String[] values = new String[KEYS.length];
        for (int i = 0; i < KEYS.length; i++) values[i] = fields[i].getText().toString().trim();
        if (!values[0].matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")
                || !values[1].matches("[1-9][0-9]{2,5}")
                || !values[2].matches("[A-Za-z0-9_-]{20,96}")
                || !values[3].matches("[a-z][a-z0-9-]{4,29}")
                || !values[4].matches("1:[0-9]+:android:[A-Za-z0-9]+")
                || values[5].isEmpty()) {
            status.setText("Kiểm tra IP, máy lẻ, mật khẩu và thông tin Firebase.");
            return;
        }
        FirebaseOptions options = new FirebaseOptions.Builder()
                .setProjectId(values[3]).setApplicationId(values[4]).setApiKey(values[5])
                .setGcmSenderId(values[4].split(":")[1]).build();
        if (!FirebaseApp.getApps(this).isEmpty()
                && !FirebaseApp.getInstance().getOptions().equals(options)) {
            status.setText("Đã kết nối dự án Firebase khác. Xóa dữ liệu app trước khi đổi dự án.");
            return;
        }
        SharedPreferences.Editor editor = preferences.edit();
        for (int i = 0; i < KEYS.length; i++) editor.putString(KEYS[i], values[i]);
        editor.apply();
        if (FirebaseApp.getApps(this).isEmpty()) FirebaseApp.initializeApp(this, options);
        status.setText("Đang lấy mã thiết bị…");
        FirebaseMessaging.getInstance().getToken().addOnCompleteListener(this, task -> {
            if (!task.isSuccessful()) {
                status.setText("Không lấy được mã FCM. Kiểm tra Internet, dịch vụ Google Play và dự án Firebase.");
                return;
            }
            getSystemService(ClipboardManager.class).setPrimaryClip(
                    ClipData.newPlainText("VoIP FCM token", task.getResult()));
            status.setText("Đã sao chép mã thiết bị. Dán vào push_device_token trên HAOS.");
        });
    }
}

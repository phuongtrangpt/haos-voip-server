package vn.vietphuong.voip;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.content.ClipboardManager;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.graphics.Insets;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.Switch;
import android.widget.Toast;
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
        "IP LAN hoặc tên miền tổng đài", "Máy lẻ", "Mật khẩu SIP", "Firebase Project ID",
        "Firebase App ID", "Firebase API key"
    };
    private final EditText[] fields = new EditText[KEYS.length];
    private TextView status;
    private Switch secureTransport;
    private TextView pushStatus;
    private final SharedPreferences.OnSharedPreferenceChangeListener pushListener =
            (preferences, key) -> { if ("push_time".equals(key)) refreshPushStatus(); };

    private static final int BACKGROUND = 0xff101b2b;
    private static final int KEY = 0xff20334a;
    private static final int INK = 0xfff4f8fc;
    private static final int MUTED = 0xffacc0d0;
    private static final int GREEN = 0xff4be192;
    private final StringBuilder digits = new StringBuilder();
    private boolean settingsOpen;
    private TextView numberDisplay;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) digits.append(state.getString("digits", ""));
        CallAlerts.createChannel(this);
        if (state != null && state.getBoolean("settings")) showSettings();
        else showDialer();
        if (state == null) openIncomingCall(getIntent());
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.RECORD_AUDIO}, 1);
        } else {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1);
        }
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putString("digits", digits.toString());
        state.putBoolean("settings", settingsOpen);
        super.onSaveInstanceState(state);
    }

    @Override public void onBackPressed() {
        if (settingsOpen) showDialer();
        else super.onBackPressed();
    }

    private void showDialer() {
        settingsOpen = false;
        status = null;
        pushStatus = null;
        LinearLayout screen = screen(BACKGROUND);
        LinearLayout header = row();
        TextView title = label("VoIP Server", 24, INK, true);
        header.addView(title, new LinearLayout.LayoutParams(0, dp(52), 1f));
        TextView settings = action("Cài đặt", 14, INK, KEY, 22);
        settings.setPadding(dp(16), 0, dp(16), 0);
        settings.setOnClickListener(view -> showSettings());
        header.addView(settings, new LinearLayout.LayoutParams(-2, dp(46)));
        screen.addView(header);

        SharedPreferences preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        String extension = preferences.getString("extension", "");
        TextView identity = label(extension.isEmpty() ? "Chưa cấu hình máy lẻ" : "Máy lẻ " + extension,
                15, MUTED, false);
        screen.addView(identity);

        numberDisplay = label("", 42, INK, true);
        numberDisplay.setGravity(Gravity.CENTER);
        numberDisplay.setSingleLine(true);
        numberDisplay.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        LinearLayout.LayoutParams display = new LinearLayout.LayoutParams(-1, dp(100));
        display.topMargin = dp(10);
        screen.addView(numberDisplay, display);
        refreshDigits();

        String[] keyLetters = {"", "", "ABC", "DEF", "GHI", "JKL", "MNO", "PQRS", "TUV", "WXYZ"};
        String[] rows = {"123", "456", "789", " 0 "};
        for (String keys : rows) {
            LinearLayout band = row();
            for (int i = 0; i < keys.length(); i++) {
                char digit = keys.charAt(i);
                LinearLayout.LayoutParams cell = new LinearLayout.LayoutParams(0, dp(66), 1f);
                cell.setMargins(dp(6), dp(5), dp(6), dp(5));
                if (digit == ' ') {
                    band.addView(new View(this), cell);
                    continue;
                }
                String text = String.valueOf(digit);
                LinearLayout key = new LinearLayout(this);
                key.setOrientation(LinearLayout.VERTICAL);
                key.setGravity(Gravity.CENTER);
                key.setBackground(surface(KEY, 30));
                key.setContentDescription(text);
                TextView numeral = label(text, 25, INK, true);
                numeral.setGravity(Gravity.CENTER);
                key.addView(numeral);
                TextView letters = label(keyLetters[digit - '0'], 10, MUTED, true);
                letters.setGravity(Gravity.CENTER);
                letters.setLetterSpacing(0.14f);
                key.addView(letters);
                key.setOnClickListener(view -> {
                    if (digits.length() < 6) digits.append(digit);
                    refreshDigits();
                });
                band.addView(key, cell);
            }
            screen.addView(band);
        }

        LinearLayout controls = row();
        LinearLayout.LayoutParams controlsLayout = new LinearLayout.LayoutParams(-1, dp(59));
        controlsLayout.topMargin = dp(16);
        screen.addView(controls, controlsLayout);
        controls.addView(new View(this), new LinearLayout.LayoutParams(0, -1, 1f));
        TextView dial = action("☎  Gọi", 20, BACKGROUND, GREEN, 32);
        dial.setContentDescription("Gọi máy lẻ");
        dial.setOnClickListener(view -> dial(preferences));
        controls.addView(dial, new LinearLayout.LayoutParams(0, -1, 2f));
        TextView erase = action("⌫", 24, INK, BACKGROUND, 26);
        erase.setContentDescription("Xóa một chữ số. Giữ để xóa hết.");
        erase.setOnClickListener(view -> {
            if (digits.length() > 0) digits.deleteCharAt(digits.length() - 1);
            refreshDigits();
        });
        erase.setOnLongClickListener(view -> {
            digits.setLength(0);
            refreshDigits();
            return true;
        });
        controls.addView(erase, new LinearLayout.LayoutParams(0, -1, 1f));
    }

    private void refreshDigits() {
        boolean empty = digits.length() == 0;
        numberDisplay.setText(empty ? "Nhập số máy lẻ" : digits.toString());
        numberDisplay.setTextSize(empty ? 20 : 42);
        numberDisplay.setTextColor(empty ? MUTED : INK);
    }

    private void dial(SharedPreferences preferences) {
        String number = digits.toString();
        if (preferences.getString("host", "").isEmpty()) {
            showSettings();
            status.setText("Lưu cấu hình máy lẻ trước khi gọi.");
        } else if (!number.matches("[1-9][0-9]{2,5}")) {
            Toast.makeText(this, "Nhập số máy lẻ từ 3 đến 6 chữ số.", Toast.LENGTH_SHORT).show();
        } else {
            startActivity(new Intent(this, AnswerActivity.class).putExtra("outgoing", number));
        }
    }

    private void showSettings() {
        settingsOpen = true;
        SharedPreferences preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        LinearLayout form = screen(0xfff4f7fa);
        TextView back = action("‹  Bàn phím", 16, BACKGROUND, 0xffdde8ef, 20);
        back.setOnClickListener(view -> showDialer());
        form.addView(back, new LinearLayout.LayoutParams(dp(126), dp(46)));
        TextView heading = label("Cài đặt", 27, BACKGROUND, true);
        LinearLayout.LayoutParams headingLayout = new LinearLayout.LayoutParams(-1, -2);
        headingLayout.topMargin = dp(18);
        headingLayout.bottomMargin = dp(12);
        form.addView(heading, headingLayout);
        for (int i = 0; i < KEYS.length; i++) {
            EditText field = new EditText(this);
            field.setSingleLine(true);
            field.setId(View.generateViewId());
            field.setText(preferences.getString(KEYS[i], ""));
            if (i == 2) field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            fields[i] = field;
            TextView fieldLabel = label(LABELS[i], 14, 0xff374755, true);
            fieldLabel.setLabelFor(field.getId());
            form.addView(fieldLabel);
            form.addView(field);
        }
        secureTransport = new Switch(this);
        secureTransport.setText("Kết nối Internet (TLS + SRTP)");
        secureTransport.setChecked(preferences.getBoolean("sip_tls", false));
        form.addView(secureTransport);
        Button save = new Button(this);
        save.setText("Lưu và sao chép mã thiết bị");
        save.setOnClickListener(view -> save(preferences));
        form.addView(save);
        status = label("", 15, BACKGROUND, false);
        form.addView(status);
        pushStatus = label("", 14, 0xff46576a, false);
        form.addView(pushStatus);
        refreshPushStatus();
    }

    private LinearLayout screen(int color) {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(color);
        getWindow().getInsetsController().setSystemBarsAppearance(color == BACKGROUND ? 0 :
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
        scroll.setFillViewport(true);
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(safe.left, safe.top, safe.right,
                    Math.max(safe.bottom, insets.getInsets(WindowInsets.Type.ime()).bottom));
            return insets;
        });
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(22), dp(14), dp(22), dp(24));
        scroll.addView(content, new ScrollView.LayoutParams(-1, -2));
        setContentView(scroll);
        scroll.requestApplyInsets();
        return content;
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    private TextView label(String text, int size, int color, boolean bold) {
        TextView label = new TextView(this);
        label.setText(text);
        label.setTextSize(size);
        label.setTextColor(color);
        label.setGravity(Gravity.CENTER_VERTICAL);
        if (bold) label.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return label;
    }

    private TextView action(String text, int size, int color, int background, int radius) {
        TextView button = label(text, size, color, true);
        button.setGravity(Gravity.CENTER);
        button.setBackground(surface(background, radius));
        return button;
    }

    private RippleDrawable surface(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return new RippleDrawable(ColorStateList.valueOf(0x387d9aaa), shape, null);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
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
            Toast.makeText(this, "Cuộc gọi đã hết thời gian chờ. Hãy gọi lại.", Toast.LENGTH_SHORT).show();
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
        if (pushStatus == null) return;
        SharedPreferences preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        long time = preferences.getLong("push_time", 0);
        String stamp = time == 0 ? "" : android.text.format.DateFormat.format("HH:mm:ss", time) + " — ";
        pushStatus.setText(stamp + preferences.getString("push_status", "Chưa nhận được gói Push nào."));
    }

    private boolean validHost(String host, boolean tls) {
        if (tls) {
            return host.matches("(?i)(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z][a-z0-9-]{0,62}");
        }
        if (!host.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) return false;
        for (String part : host.split("\\.")) if (Integer.parseInt(part) > 255) return false;
        return true;
    }

    private void save(SharedPreferences preferences) {
        String[] values = new String[KEYS.length];
        for (int i = 0; i < KEYS.length; i++) values[i] = fields[i].getText().toString().trim();
        if (!validHost(values[0], secureTransport.isChecked())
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
        editor.putBoolean("sip_tls", secureTransport.isChecked());
        editor.apply();
        if (FirebaseApp.getApps(this).isEmpty()) FirebaseApp.initializeApp(this, options);
        status.setText("Đang lấy mã thiết bị…");
        TextView saveStatus = status;
        FirebaseMessaging.getInstance().getToken().addOnCompleteListener(this, task -> {
            if (!task.isSuccessful()) {
                saveStatus.setText("Không lấy được mã FCM. Kiểm tra Internet, dịch vụ Google Play và dự án Firebase.");
                return;
            }
            getSystemService(ClipboardManager.class).setPrimaryClip(
                    ClipData.newPlainText("VoIP FCM token", task.getResult()));
            saveStatus.setText("Đã sao chép mã thiết bị. Dán vào push_device_token trên HAOS.");
        });
    }
}

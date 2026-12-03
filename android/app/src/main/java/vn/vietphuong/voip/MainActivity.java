package vn.vietphuong.voip;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.provider.Settings;
import android.app.NotificationManager;
import java.util.LinkedHashMap;
import java.util.Map;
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
import android.net.Uri;
import android.widget.ImageView;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.Switch;
import android.widget.Toast;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.List;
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
    private PhoneBook book;
    private LinearLayout shell;
    private FrameLayout contentArea;
    private LinearLayout tabBar;
    private final TextView[] tabs = new TextView[4];
    private final String[] tabNames = {"Bàn phím", "Danh bạ", "Lịch sử", "Chat"};
    private ChatPanel chat;
    private boolean started;
    private String currentTab = "";
    private EditText contactName;
    private EditText contactNumber;
    private String editingNumber;
    private String avatarUri;
    private ImageView avatarPreview;
    private static final int PICK_AVATAR = 32;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) digits.append(state.getString("digits", ""));
        book = new PhoneBook(this);
        CallAlerts.createChannel(this);
        createShell();
        if (state != null && state.getBoolean("settings")) showSettings();
        else if (state != null && "Chat".equals(state.getString("tab"))) showChat(state.getString("peer"));
        else if (state != null && "Danh bạ".equals(state.getString("tab"))) showContacts();
        else if (state != null && "Lịch sử".equals(state.getString("tab"))) showHistory();
        else showDialer();
        if (state == null) openLaunchIntent(getIntent());
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.RECORD_AUDIO}, 1);
        } else {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1);
        }
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putString("digits", digits.toString());
        state.putBoolean("settings", settingsOpen);
        state.putString("tab", currentTab);
        if (chat != null) state.putString("peer", chat.peer());
        super.onSaveInstanceState(state);
    }

    @Override public void onBackPressed() {
        if ("Chat".equals(currentTab) && chat != null && chat.backToThreads()) return;
        if (settingsOpen || !"Bàn phím".equals(currentTab)) showDialer();
        else super.onBackPressed();
    }

    private void showDialer() {
        settingsOpen = false;
        currentTab = "Bàn phím";
        status = null;
        pushStatus = null;
        LinearLayout screen = screen(BACKGROUND);
        LinearLayout header = row();
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.call_family_logo);
        LinearLayout.LayoutParams logoSize = new LinearLayout.LayoutParams(dp(42), dp(42));
        logoSize.rightMargin = dp(10);
        header.addView(logo, logoSize);
        TextView title = label("Call Gia đình", 23, INK, true);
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
        addQuickCalls(screen);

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

    private void addQuickCalls(LinearLayout panel) {
        List<PhoneBook.Contact> contacts = book.contacts();
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (PhoneBook.CallEntry entry : book.history()) {
            if (!entry.incoming && entry.number.matches("[1-9][0-9]{2,5}")) {
                counts.merge(entry.number, 1, Integer::sum);
            }
        }
        Map<String, PhoneBook.Contact> suggestions = new LinkedHashMap<>();
        counts.entrySet().stream().sorted((left, right) -> Integer.compare(right.getValue(), left.getValue()))
                .limit(3).forEach(entry -> suggestions.put(entry.getKey(), book.contact(entry.getKey())));
        for (PhoneBook.Contact contact : contacts) {
            if (suggestions.size() >= 3) break;
            suggestions.putIfAbsent(contact.number, contact);
        }
        if (suggestions.isEmpty()) return;
        panel.addView(label("Gọi nhanh", 15, MUTED, true), new LinearLayout.LayoutParams(-1, dp(36)));
        for (Map.Entry<String, PhoneBook.Contact> item : suggestions.entrySet()) {
            String number = item.getKey();
            addPerson(panel, item.getValue(), number, "Máy lẻ " + number, () -> callNumber(number));
        }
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
            showAccountSettings();
            status.setText("Lưu cấu hình máy lẻ trước khi gọi.");
        } else if (!number.matches("[1-9][0-9]{2,5}")) {
            Toast.makeText(this, "Nhập số máy lẻ từ 3 đến 6 chữ số.", Toast.LENGTH_SHORT).show();
        } else {
            startActivity(new Intent(this, AnswerActivity.class).putExtra("outgoing", number));
        }
    }

    private void createShell() {
        shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setBackgroundColor(BACKGROUND);
        shell.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(safe.left, safe.top, safe.right,
                    Math.max(safe.bottom, insets.getInsets(WindowInsets.Type.ime()).bottom));
            return insets;
        });
        contentArea = new FrameLayout(this);
        shell.addView(contentArea, new LinearLayout.LayoutParams(-1, 0, 1));
        tabBar = row();
        tabBar.setBackgroundColor(0xff17263b);
        tabBar.setPadding(dp(7), dp(6), dp(7), dp(6));
        shell.addView(tabBar, new LinearLayout.LayoutParams(-1, dp(60)));
        Runnable[] actions = {this::showDialer, this::showContacts, this::showHistory, () -> showChat(null)};
        for (int i = 0; i < tabNames.length; i++) {
            TextView button = action(tabNames[i], 13, INK, KEY, 16);
            tabs[i] = button;
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, -1, 1);
            size.setMargins(dp(3), 0, dp(3), 0);
            tabBar.addView(button, size);
            Runnable callback = actions[i];
            button.setOnClickListener(view -> callback.run());
        }
        setContentView(shell);
        shell.requestApplyInsets();
    }

    private void showContent(View content, int color) {
        if (chat != null) chat.setActive(started && "Chat".equals(currentTab));
        contentArea.removeAllViews();
        if (content.getParent() != null) ((android.view.ViewGroup) content.getParent()).removeView(content);
        contentArea.addView(content, new FrameLayout.LayoutParams(-1, -1));
        for (int i = 0; i < tabs.length; i++) {
            boolean active = tabNames[i].equals(currentTab)
                    || (i == 1 && "Sửa liên hệ".equals(currentTab));
            tabs[i].setSelected(active);
            tabs[i].setTextColor(active ? 0xff84edd1 : INK);
            tabs[i].setBackground(surface(active ? 0xff0c1424 : KEY, 16));
            tabs[i].setTranslationY(active ? dp(2) : 0);
        }
        int flags = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS;
        WindowInsetsController controller = shell.getWindowInsetsController();
        if (controller != null) controller.setSystemBarsAppearance(color == BACKGROUND ? 0 : flags, flags);
    }

    private void showChat(String peer) {
        currentTab = "Chat";
        settingsOpen = false;
        pushStatus = null;
        status = null;
        if (chat == null) chat = new ChatPanel(this, book);
        if (peer != null) chat.openConversation(peer);
        showContent(chat, BACKGROUND);
    }

    private LinearLayout openList(String tab) {
        settingsOpen = false;
        status = null;
        pushStatus = null;
        currentTab = tab;
        LinearLayout panel = screen(BACKGROUND);
        panel.addView(label(tab, 28, INK, true), new LinearLayout.LayoutParams(-1, dp(62)));
        return panel;
    }

    private void showContacts() {
        LinearLayout panel = openList("Danh bạ");
        TextView add = action("+ Thêm liên hệ", 16, BACKGROUND, GREEN, 24);
        panel.addView(add, new LinearLayout.LayoutParams(-1, dp(49)));
        add.setOnClickListener(view -> editContact(null));
        List<PhoneBook.Contact> contacts = book.contacts();
        if (contacts.isEmpty()) panel.addView(label("Chưa có liên hệ", 16, MUTED, false));
        for (PhoneBook.Contact contact : contacts) {
            addPerson(panel, contact, contact.number, "Máy lẻ " + contact.number,
                    () -> new AlertDialog.Builder(this).setTitle(contact.name)
                            .setItems(new String[]{"Gọi " + contact.number, "Sửa liên hệ", "Xóa liên hệ"}, (dialog, item) -> {
                                if (item == 0) callNumber(contact.number);
                                else if (item == 1) editContact(contact);
                                else new AlertDialog.Builder(this).setTitle("Xóa " + contact.name + "?")
                                        .setNegativeButton("Hủy", null)
                                        .setPositiveButton("Xóa", (confirm, button) -> {
                                            book.delete(contact.number);
                                            showContacts();
                                        }).show();
                            }).show());
        }
    }

    private void showHistory() {
        LinearLayout panel = openList("Lịch sử");
        List<PhoneBook.CallEntry> calls = book.history();
        if (calls.isEmpty()) panel.addView(label("Chưa có cuộc gọi", 16, MUTED, false));
        for (PhoneBook.CallEntry entry : calls) {
            PhoneBook.Contact contact = entry.number.isEmpty() ? null : book.contact(entry.number);
            String stamp = android.text.format.DateFormat.format("dd/MM HH:mm", entry.time).toString();
            String detail = (entry.incoming ? "Gọi đến" : "Gọi đi") + " · " + stamp + " · " + entry.status;
            if (entry.seconds > 0) detail += " · " + entry.seconds + " giây";
            addPerson(panel, contact, entry.number, detail,
                    entry.number.isEmpty() ? null : () -> callNumber(entry.number));
        }
    }

    private void addPerson(LinearLayout panel, PhoneBook.Contact contact, String number,
                           String detail, Runnable onClick) {
        LinearLayout band = row();
        band.setPadding(dp(10), dp(8), dp(10), dp(8));
        band.setBackground(surface(KEY, 20));
        LinearLayout.LayoutParams rowSize = new LinearLayout.LayoutParams(-1, -2);
        rowSize.topMargin = dp(8);
        panel.addView(band, rowSize);
        ImageView image = new ImageView(this);
        setAvatar(image, contact == null ? "" : contact.avatar);
        band.addView(image, new LinearLayout.LayoutParams(dp(48), dp(48)));
        LinearLayout text = new LinearLayout(this);
        text.setOrientation(LinearLayout.VERTICAL);
        text.setPadding(dp(12), 0, 0, 0);
        String title = contact != null ? contact.name : number.isEmpty() ? "Máy lẻ nội bộ" : number;
        text.addView(label(title, 19, INK, true));
        text.addView(label(detail, 13, MUTED, false));
        band.addView(text, new LinearLayout.LayoutParams(0, -2, 1));
        if (onClick != null) band.setOnClickListener(view -> onClick.run());
    }

    private void setAvatar(ImageView image, String uri) {
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        GradientDrawable shape = new GradientDrawable();
        shape.setShape(GradientDrawable.OVAL);
        shape.setColor(0xff4a637a);
        image.setBackground(shape);
        image.setClipToOutline(true);
        image.setImageResource(android.R.drawable.ic_menu_myplaces);
        if (uri.isEmpty()) return;
        try {
            android.graphics.ImageDecoder.Source source =
                    android.graphics.ImageDecoder.createSource(getContentResolver(), Uri.parse(uri));
            image.setImageBitmap(android.graphics.ImageDecoder.decodeBitmap(source, (decoder, info, src) -> {
                int size = Math.max(info.getSize().getWidth(), info.getSize().getHeight());
                decoder.setTargetSampleSize(Math.max(1, size / 160));
            }));
        } catch (java.io.IOException | SecurityException | IllegalArgumentException ignored) {
            // The picker provider may no longer grant access to a deleted photo.
        }
    }

    private void editContact(PhoneBook.Contact contact) {
        LinearLayout panel = openList("Danh bạ");
        currentTab = "Sửa liên hệ";
        editingNumber = contact == null ? null : contact.number;
        avatarUri = contact == null ? "" : contact.avatar;
        avatarPreview = new ImageView(this);
        setAvatar(avatarPreview, avatarUri);
        panel.addView(avatarPreview, new LinearLayout.LayoutParams(dp(86), dp(86)));
        TextView choose = action("Chọn ảnh đại diện", 15, INK, KEY, 20);
        panel.addView(choose, new LinearLayout.LayoutParams(-1, dp(46)));
        choose.setOnClickListener(view -> {
            Intent image = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("image/*");
            image.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(image, PICK_AVATAR);
        });
        TextView clear = action("Bỏ ảnh", 14, MUTED, BACKGROUND, 20);
        clear.setOnClickListener(view -> {
            avatarUri = "";
            setAvatar(avatarPreview, avatarUri);
        });
        panel.addView(clear, new LinearLayout.LayoutParams(-1, dp(42)));
        contactName = new EditText(this);
        contactName.setHint("Tên liên hệ");
        contactName.setSingleLine();
        contactNumber = new EditText(this);
        contactNumber.setHint("Số máy lẻ");
        contactNumber.setInputType(InputType.TYPE_CLASS_NUMBER);
        for (EditText field : new EditText[]{contactName, contactNumber}) {
            field.setTextColor(INK);
            field.setHintTextColor(MUTED);
            panel.addView(field);
        }
        if (contact != null) {
            contactName.setText(contact.name);
            contactNumber.setText(contact.number);
        }
        TextView saveContact = action("Lưu liên hệ", 16, BACKGROUND, GREEN, 23);
        panel.addView(saveContact, new LinearLayout.LayoutParams(-1, dp(50)));
        saveContact.setOnClickListener(view -> {
            String name = contactName.getText().toString().trim();
            String number = contactNumber.getText().toString().trim();
            if (name.isEmpty() || name.length() > 100 || !number.matches("[1-9][0-9]{2,5}")) {
                Toast.makeText(this, "Nhập tên và số máy lẻ từ 3 đến 6 chữ số.", Toast.LENGTH_SHORT).show();
            } else if (book.save(editingNumber, new PhoneBook.Contact(number, name, avatarUri))) {
                showContacts();
            } else {
                Toast.makeText(this, "Số này đã có trong danh bạ.", Toast.LENGTH_SHORT).show();
            }
        });
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != PICK_AVATAR || result != RESULT_OK || data == null
                || data.getData() == null || !"Sửa liên hệ".equals(currentTab)) return;
        Uri uri = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            avatarUri = uri.toString();
            setAvatar(avatarPreview, avatarUri);
        } catch (SecurityException error) {
            Toast.makeText(this, "Không giữ được quyền đọc ảnh này. Hãy chọn ảnh khác.", Toast.LENGTH_SHORT).show();
        }
    }

    private void callNumber(String number) {
        digits.setLength(0);
        digits.append(number);
        dial(getSharedPreferences(PREFS, MODE_PRIVATE));
    }

    @Override protected void onResume() {
        super.onResume();
        if ("Lịch sử".equals(currentTab)) showHistory();
        else if (!settingsOpen && "Bàn phím".equals(currentTab)) showDialer();
    }

    @Override protected void onDestroy() {
        if (chat != null) chat.close();
        book.close();
        super.onDestroy();
    }

    private void showSettings() {
        settingsOpen = true;
        currentTab = "";
        LinearLayout panel = screen(BACKGROUND);
        TextView back = action("‹  Bàn phím", 16, INK, KEY, 20);
        back.setOnClickListener(view -> showDialer());
        panel.addView(back, new LinearLayout.LayoutParams(dp(126), dp(46)));
        panel.addView(label("Cài đặt", 28, INK, true), new LinearLayout.LayoutParams(-1, dp(64)));
        TextView account = action("Tài khoản", 17, INK, KEY, 20);
        account.setOnClickListener(view -> showAccountSettings());
        panel.addView(account, new LinearLayout.LayoutParams(-1, dp(56)));
        TextView ringtones = action("Nhạc chuông và rung", 17, INK, KEY, 20);
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, dp(56));
        size.topMargin = dp(10);
        panel.addView(ringtones, size);
        ringtones.setOnClickListener(view -> {
            CallAlerts.createChannel(this);
            startActivity(new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName())
                    .putExtra(Settings.EXTRA_CHANNEL_ID, CallAlerts.CHANNEL));
        });
    }

    private void showAccountSettings() {
        settingsOpen = true;
        currentTab = "";
        SharedPreferences preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        LinearLayout form = screen(0xfff4f7fa);
        TextView back = action("‹  Cài đặt", 16, BACKGROUND, 0xffdde8ef, 20);
        back.setOnClickListener(view -> showSettings());
        form.addView(back, new LinearLayout.LayoutParams(dp(126), dp(46)));
        TextView heading = label("Tài khoản", 27, BACKGROUND, true);
        LinearLayout.LayoutParams headingLayout = new LinearLayout.LayoutParams(-1, -2);
        headingLayout.topMargin = dp(18);
        headingLayout.bottomMargin = dp(12);
        form.addView(heading, headingLayout);
        for (int i = 0; i < KEYS.length; i++) {
            EditText field = new EditText(this);
            field.setSingleLine(true);
            field.setId(View.generateViewId());
            String fallback = i == 0 ? "192.168.12.116" : "";
            field.setText(preferences.getString(KEYS[i], fallback));
            if (i == 2) field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            fields[i] = field;
            TextView fieldLabel = label(LABELS[i], 14, 0xff374755, true);
            fieldLabel.setLabelFor(field.getId());
            if (i < 3 || BuildConfig.FIREBASE_API_KEY.isEmpty()) {
                form.addView(fieldLabel);
                form.addView(field);
            }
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
        scroll.setFillViewport(true);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(22), dp(14), dp(22), dp(24));
        scroll.addView(content, new ScrollView.LayoutParams(-1, -2));
        showContent(scroll, color);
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
        openLaunchIntent(intent);
    }

    private void openLaunchIntent(Intent intent) {
        String peer = intent.getStringExtra("chat_peer");
        if (intent.getBooleanExtra("open_history", false)) showHistory();
        else if (peer != null && peer.matches("[1-9][0-9]{2,5}")) showChat(peer);
        else openIncomingCall(intent);
    }

    private void openIncomingCall(Intent intent) {
        if (!"incoming_call".equals(intent.getStringExtra("event"))) return;
        String call = intent.getStringExtra("call");
        String extension = getSharedPreferences(PREFS, MODE_PRIVATE).getString("extension", "");
        if (call == null || !call.matches("[a-f0-9]{32}")
                || !extension.equals(intent.getStringExtra("extension"))) return;
        if (CallAlerts.wasCancelled(this, call)) {
            Toast.makeText(this, "Người gọi đã kết thúc cuộc gọi.", Toast.LENGTH_SHORT).show();
            return;
        }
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
        started = true;
        if (chat != null) chat.setActive("Chat".equals(currentTab));
        getSharedPreferences(PREFS, MODE_PRIVATE).registerOnSharedPreferenceChangeListener(pushListener);
        refreshPushStatus();
    }

    @Override protected void onStop() {
        started = false;
        if (chat != null) chat.setActive(false);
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
        if (!BuildConfig.FIREBASE_API_KEY.isEmpty()) {
            values[3] = BuildConfig.FIREBASE_PROJECT;
            values[4] = BuildConfig.FIREBASE_APP_ID;
            values[5] = BuildConfig.FIREBASE_API_KEY;
        }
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

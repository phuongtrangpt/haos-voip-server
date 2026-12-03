package vn.vietphuong.voip;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.provider.Settings;
import android.provider.MediaStore;
import android.content.ActivityNotFoundException;
import android.app.NotificationManager;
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
import android.widget.PopupMenu;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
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
    private boolean settingsOpen;
    private TextView sipStatus;
    private PhoneBook book;
    private LinearLayout shell;
    private FrameLayout contentArea;
    private LinearLayout tabBar;
    private final TextView[] tabs = new TextView[4];
    private final String[] tabNames = {"Gia đình", "Danh bạ", "Lịch sử", "Chat"};
    private ChatPanel chat;
    private boolean started;
    private String currentTab = "";
    private EditText contactName;
    private EditText contactNumber;
    private String editingNumber;
    private String avatarUri;
    private android.graphics.Bitmap croppedAvatar;
    private ImageView avatarPreview;
    private static final int PICK_AVATAR = 32;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        book = new PhoneBook(this);
        CallAlerts.createChannel(this);
        createShell();
        if (state != null && state.getBoolean("settings")) showSettings();
        else if (state != null && "Chat".equals(state.getString("tab"))) showChat(state.getString("peer"));
        else if (state != null && "Danh bạ".equals(state.getString("tab"))) showContacts();
        else if (state != null && "Lịch sử".equals(state.getString("tab"))) showHistory();
        else showFamily();
        if (state == null) openLaunchIntent(getIntent());
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.RECORD_AUDIO}, 1);
        } else {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1);
        }
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putBoolean("settings", settingsOpen);
        state.putString("tab", currentTab);
        if (chat != null) state.putString("peer", chat.peer());
        super.onSaveInstanceState(state);
    }

    @Override public void onBackPressed() {
        if ("Chat".equals(currentTab) && chat != null && chat.backToThreads()) return;
        if (settingsOpen || !"Gia đình".equals(currentTab)) showFamily();
        else super.onBackPressed();
    }

    private void showFamily() {
        settingsOpen = false;
        currentTab = "Gia đình";
        status = null;
        pushStatus = null;
        View family = getLayoutInflater().inflate(R.layout.activity_family_grid, contentArea, false);
        sipStatus = family.findViewById(R.id.family_sip_status);
        refreshSipStatus();

        SharedPreferences preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        List<PhoneBook.Contact> contacts = book.contacts();
        int selected = preferences.getInt("family_grid_capacity", 0);
        int capacity = selected == 0 ? FamilyGridAdapter.autoCapacity(contacts.size()) : selected;
        FamilyGridAdapter adapter = new FamilyGridAdapter(contacts, capacity, this::callNumber,
                () -> editContact(null));
        RecyclerView cards = family.findViewById(R.id.family_cards);
        cards.setLayoutManager(new GridLayoutManager(this, adapter.columns()));
        cards.setAdapter(adapter);
        cards.setItemAnimator(null);
        cards.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) ->
                adapter.setViewport(bottom - top - cards.getPaddingTop() - cards.getPaddingBottom()));

        View layoutButton = family.findViewById(R.id.family_layout_menu);
        layoutButton.setOnClickListener(anchor -> {
            PopupMenu menu = new PopupMenu(this, anchor);
            int[] values = {0, 4, 6, 8, 12};
            String[] labels = {"Tự động", "4 ô · 2 × 2", "6 ô · 2 × 3", "8 ô · 2 × 4", "12 ô · 3 × 4"};
            for (int i = 0; i < values.length; i++) {
                menu.getMenu().add(1, values[i], i, labels[i]).setChecked(selected == values[i]);
            }
            menu.getMenu().setGroupCheckable(1, true, true);
            menu.setOnMenuItemClickListener(item -> {
                preferences.edit().putInt("family_grid_capacity", item.getItemId()).apply();
                showFamily();
                return true;
            });
            menu.show();
        });
        family.findViewById(R.id.family_contacts).setOnClickListener(view -> showContacts());
        family.findViewById(R.id.family_settings).setOnClickListener(view -> showSettings());
        showContent(family, BACKGROUND);
    }

    private void refreshSipStatus() {
        if (sipStatus == null || !"Gia đình".equals(currentTab)) return;
        boolean connected = SipIndicator.isRegistered();
        GradientDrawable dot = new GradientDrawable();
        dot.setShape(GradientDrawable.OVAL);
        dot.setColor(connected ? 0xff61d9a2 : 0xffe98888);
        dot.setBounds(0, 0, dp(8), dp(8));
        sipStatus.setCompoundDrawablesRelative(dot, null, null, null);
        sipStatus.setText(connected ? "SIP đã đăng ký" : "SIP chờ cuộc gọi");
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
        Runnable[] actions = {this::showFamily, this::showContacts, this::showHistory, () -> showChat(null)};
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
        croppedAvatar = null;
        avatarPreview = new ImageView(this);
        setAvatar(avatarPreview, avatarUri);
        panel.addView(avatarPreview, new LinearLayout.LayoutParams(dp(86), dp(86)));
        TextView choose = action("Chọn ảnh đại diện", 15, INK, KEY, 20);
        panel.addView(choose, new LinearLayout.LayoutParams(-1, dp(46)));
        choose.setOnClickListener(view -> chooseAvatar());
        TextView clear = action("Bỏ ảnh", 14, MUTED, BACKGROUND, 20);
        clear.setOnClickListener(view -> {
            avatarUri = "";
            croppedAvatar = null;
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
            } else {
                saveContactWithAvatar(number, name);
            }
        });
    }

    private void chooseAvatar() {
        Intent[] pickers = {
                new Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*"),
                new Intent(Intent.ACTION_PICK)
                        .setDataAndType(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image/*"),
                new Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE).setType("image/*")
        };
        for (Intent picker : pickers) {
            try {
                startActivityForResult(picker, PICK_AVATAR);
                return;
            } catch (ActivityNotFoundException ignored) {
                // Try the next picker supported by this device.
            }
        }
        Toast.makeText(this, "Máy này không có trình chọn ảnh.", Toast.LENGTH_SHORT).show();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != PICK_AVATAR || result != RESULT_OK || data == null
                || data.getData() == null || !"Sửa liên hệ".equals(currentTab)) return;
        ImageView preview = avatarPreview;
        AvatarCrop.open(this, data.getData(), bitmap -> {
            if (preview != avatarPreview || !"Sửa liên hệ".equals(currentTab)) return;
            croppedAvatar = bitmap;
            preview.setImageBitmap(bitmap);
        });
    }

    private void saveContactWithAvatar(String number, String name) {
        java.io.File photo = null;
        try {
            if (croppedAvatar != null) photo = AvatarCrop.save(this, croppedAvatar);
            String uri = photo == null ? avatarUri : Uri.fromFile(photo).toString();
            if (book.save(editingNumber, new PhoneBook.Contact(number, name, uri))) {
                croppedAvatar = null;
                showContacts();
                return;
            }
            if (photo != null) photo.delete();
            Toast.makeText(this, "Số này đã có trong danh bạ.", Toast.LENGTH_SHORT).show();
        } catch (java.io.IOException error) {
            Toast.makeText(this, "Không lưu được ảnh. Hãy thử lại.", Toast.LENGTH_SHORT).show();
        }
    }

    private void callNumber(String number) {
        SharedPreferences preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (preferences.getString("host", "").isEmpty()) {
            showAccountSettings();
            status.setText("Lưu cấu hình máy lẻ trước khi gọi.");
        } else if (number.matches("[1-9][0-9]{2,5}")) {
            startActivity(new Intent(this, AnswerActivity.class).putExtra("outgoing", number));
        }
    }

    @Override protected void onResume() {
        super.onResume();
        if ("Lịch sử".equals(currentTab)) showHistory();
        else if (!settingsOpen && "Gia đình".equals(currentTab)) showFamily();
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
        TextView back = action("‹  Gia đình", 16, INK, KEY, 20);
        back.setOnClickListener(view -> showFamily());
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
        SipIndicator.observe(this::refreshSipStatus);
        if (chat != null) chat.setActive("Chat".equals(currentTab));
        getSharedPreferences(PREFS, MODE_PRIVATE).registerOnSharedPreferenceChangeListener(pushListener);
        refreshPushStatus();
    }

    @Override protected void onStop() {
        started = false;
        SipIndicator.observe(null);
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

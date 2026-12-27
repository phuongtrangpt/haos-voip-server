package vn.vietphuong.voip;

import android.Manifest;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.PickVisualMediaRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.PopupMenu;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import com.google.android.material.bottomnavigation.BottomNavigationView;
import com.google.android.gms.common.moduleinstall.InstallStatusListener;
import com.google.android.gms.common.moduleinstall.ModuleInstall;
import com.google.android.gms.common.moduleinstall.ModuleInstallClient;
import com.google.android.gms.common.moduleinstall.ModuleInstallRequest;
import com.google.android.gms.common.moduleinstall.ModuleInstallStatusUpdate;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.navigation.NavigationBarView;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.mlkit.vision.codescanner.GmsBarcodeScanner;
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {
    static final String PREFS = "voip";
    private static final String[] KEYS = {"host", "extension", "password", "project", "app_id", "api_key"};
    private static final String[] LABELS = {
        "IP LAN hoặc tên miền tổng đài", "Máy lẻ", "Mật khẩu SIP", "Firebase Project ID",
        "Firebase App ID", "Firebase API key"
    };
    private static final String FAMILY = "Gia đình";
    private static final String KEYPAD = "Bàn phím số";
    private static final String HISTORY = "Lịch sử";
    private static final String CHAT = "Chat";
    private static final long STALE_LIMIT_MS = 60_000;

    private final EditText[] fields = new EditText[KEYS.length];
    private TextView status;
    private MaterialSwitch secureTransport;
    private TextView pushStatus;
    private final SharedPreferences.OnSharedPreferenceChangeListener pushListener =
            (preferences, key) -> { if ("push_time".equals(key)) refreshPushStatus(); };

    private enum SettingsPage { NONE, ROOT, DIRECTORY, ACCOUNT, RELIABILITY }
    private SettingsPage settingsPage = SettingsPage.NONE;
    private static final int[] ACCOUNT_FIELD_IDS = {
            R.id.account_host, R.id.account_extension, R.id.account_password,
            R.id.account_firebase_project, R.id.account_firebase_app, R.id.account_firebase_key
    };
    private TextView sipStatus;
    private PhoneBook book;
    private AppUpdater updater;
    private LinearLayout shell;
    private FrameLayout contentArea;
    private BottomNavigationView navigation;
    private boolean selectingTab;
    private TextView chatBadge;
    private ChatPanel chat;
    /** Máy nhận tệp đang chọn; giữ qua savedInstanceState vì Activity có thể bị hủy lúc màn hình chọn đang mở. */
    private String attachPeer = "";
    private final ActivityResultLauncher<PickVisualMediaRequest> pickPhotos = registerForActivityResult(
            new ActivityResultContracts.PickMultipleVisualMedia(FileTransfers.MAX_PICK),
            uris -> attachPicked(uris, true));
    private final ActivityResultLauncher<String[]> pickFiles = registerForActivityResult(
            new ActivityResultContracts.OpenMultipleDocuments(), uris -> attachPicked(uris, false));
    private boolean started;
    private String currentTab = "";
    private String dialed = "";
    private boolean syncingDirectory;
    private TextView directoryStatus;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService presenceExecutor = Executors.newSingleThreadExecutor();
    private FamilyGridAdapter familyAdapter;
    private DeviceSync.Presence presence;
    private DeviceSync.Config presenceConfig;
    private long presenceAt;
    private boolean presenceStale;
    private boolean presenceUnavailable;
    private boolean presenceInFlight;
    private final Runnable pollPresence = this::pollPresence;
    private final Runnable badgeTick = new Runnable() {
        @Override public void run() {
            refreshBadge();
            handler.postDelayed(this, 3_000);
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        book = new PhoneBook(this);
        updater = new AppUpdater(this);
        ChatReads.initialize(this);
        CallAlerts.createChannel(this);
        createShell();
        dialed = state == null ? "" : state.getString("dialed", "");
        attachPeer = state == null ? "" : state.getString("attach_peer", "");
        String page = state == null ? "" : state.getString("settings_page", "");
        String tab = state == null ? "" : state.getString("tab", "");
        if (SettingsPage.DIRECTORY.name().equals(page)) showDirectorySettings();
        else if (SettingsPage.ACCOUNT.name().equals(page)) showAccountSettings();
        else if (SettingsPage.RELIABILITY.name().equals(page)) showReliability();
        else if (SettingsPage.ROOT.name().equals(page)) showSettings();
        else if (CHAT.equals(tab)) showChat(state.getString("peer"));
        else if (KEYPAD.equals(tab)) showKeypad();
        else if (HISTORY.equals(tab)) showHistory();
        else showFamily();
        if (state == null) openLaunchIntent(getIntent());
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                if (CHAT.equals(currentTab) && chat != null && chat.backToThreads()) return;
                if (settingsPage != SettingsPage.NONE && settingsPage != SettingsPage.ROOT) showSettings();
                else if (settingsPage == SettingsPage.ROOT || !FAMILY.equals(currentTab)) showFamily();
                else finish();
            }
        });
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putString("settings_page", settingsPage.name());
        state.putString("tab", currentTab);
        state.putString("dialed", dialed);
        state.putString("attach_peer", attachPeer);
        if (chat != null) state.putString("peer", chat.peer());
        super.onSaveInstanceState(state);
    }

    private void createShell() {
        shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setBackgroundColor(color(R.color.app_background));
        shell.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT < 30) {
                view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
                return insets.consumeSystemWindowInsets();
            }
            Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(safe.left, safe.top, safe.right,
                    Math.max(safe.bottom, insets.getInsets(WindowInsets.Type.ime()).bottom));
            return WindowInsets.CONSUMED;
        });

        LinearLayout top = row();
        top.setPadding(dp(16), dp(4), dp(8), dp(4));
        TextView title = label("Call Gia đình", 22, R.color.app_on_surface, true);
        top.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        FrameLayout chatArea = new FrameLayout(this);
        chatArea.addView(iconButton(R.drawable.ic_chat, CHAT, () -> showChat(null)),
                new FrameLayout.LayoutParams(dp(56), dp(56)));
        chatBadge = label("", 11, R.color.on_call_red, true);
        chatBadge.setGravity(Gravity.CENTER);
        chatBadge.setMinWidth(dp(20));
        chatBadge.setPadding(dp(4), 0, dp(4), 0);
        chatBadge.setBackground(surface(R.color.call_red, 10));
        chatBadge.setVisibility(View.GONE);
        chatArea.addView(chatBadge, new FrameLayout.LayoutParams(-2, dp(20), Gravity.TOP | Gravity.END));
        top.addView(chatArea);
        top.addView(iconButton(R.drawable.ic_settings, "Cài đặt", this::showSettings),
                new LinearLayout.LayoutParams(dp(56), dp(56)));
        shell.addView(top, new LinearLayout.LayoutParams(-1, -2));

        contentArea = new FrameLayout(this);
        shell.addView(contentArea, new LinearLayout.LayoutParams(-1, 0, 1));

        navigation = new BottomNavigationView(this);
        navigation.inflateMenu(R.menu.main_nav);
        navigation.setLabelVisibilityMode(NavigationBarView.LABEL_VISIBILITY_LABELED);
        navigation.setBackgroundColor(color(R.color.app_surface));
        navigation.setItemIconSize(dp(30));
        navigation.setItemTextAppearanceActive(com.google.android.material.R.style.TextAppearance_Material3_TitleSmall);
        navigation.setItemTextAppearanceInactive(com.google.android.material.R.style.TextAppearance_Material3_TitleSmall);
        navigation.setOnItemSelectedListener(item -> {
            if (selectingTab) return true;
            if (item.getItemId() == R.id.nav_keypad) showKeypad();
            else if (item.getItemId() == R.id.nav_history) showHistory();
            else showFamily();
            return true;
        });
        shell.addView(navigation, new LinearLayout.LayoutParams(-1, -2));
        setContentView(shell);
        shell.requestApplyInsets();
    }

    private ImageButton iconButton(int icon, String description, Runnable action) {
        ImageButton button = new ImageButton(this);
        button.setImageResource(icon);
        button.setImageTintList(ColorStateList.valueOf(color(R.color.app_on_surface)));
        button.setContentDescription(description);
        button.setBackground(new RippleDrawable(
                ColorStateList.valueOf(0x387d9aaa), null, null));
        button.setOnClickListener(view -> action.run());
        return button;
    }

    private void showContent(View content) {
        if (chat != null) chat.setActive(started && CHAT.equals(currentTab));
        if (settingsPage != SettingsPage.DIRECTORY) directoryStatus = null;
        contentArea.removeAllViews();
        if (content.getParent() != null) ((ViewGroup) content.getParent()).removeView(content);
        contentArea.addView(content, new FrameLayout.LayoutParams(-1, -1));
        int tab = FAMILY.equals(currentTab) ? R.id.nav_family : KEYPAD.equals(currentTab) ? R.id.nav_keypad
                : HISTORY.equals(currentTab) ? R.id.nav_history : 0;
        // Trang Chat và Cài đặt không thuộc tab nào nên bỏ đánh dấu.
        navigation.getMenu().setGroupCheckable(0, tab != 0, true);
        if (tab != 0) {
            selectingTab = true;
            navigation.setSelectedItemId(tab);
            selectingTab = false;
        }
        schedulePresence(0);
        refreshBadge();
    }

    private void leaveForms(String tab) {
        currentTab = tab;
        settingsPage = SettingsPage.NONE;
        status = null;
        pushStatus = null;
    }

    private void showFamily() {
        leaveForms(FAMILY);
        View family = getLayoutInflater().inflate(R.layout.activity_family_grid, contentArea, false);
        sipStatus = family.findViewById(R.id.family_sip_status);
        refreshSipStatus();

        SharedPreferences preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        List<PhoneBook.Contact> contacts = book.contacts();
        int selected = preferences.getInt("family_grid_capacity", 0);
        int capacity = selected == 0 ? FamilyGridAdapter.autoCapacity(contacts.size()) : selected;
        familyAdapter = new FamilyGridAdapter(contacts, capacity, this::callNumber);
        applyPresence();
        FamilyGridAdapter adapter = familyAdapter;
        RecyclerView cards = family.findViewById(R.id.family_cards);
        cards.setLayoutManager(new GridLayoutManager(this, adapter.columns()));
        cards.setAdapter(adapter);
        cards.setItemAnimator(null);
        // Khung thiết lập QR chỉ hiện khi chưa có máy chủ VÀ danh bạ trống; khi có khung thì ẩn "Chưa có liên hệ"
        // để tránh hai khung chiếm chỗ lưới trên màn hình nhỏ.
        boolean noAccount = preferences.getString("host", "").isEmpty();
        boolean showSetup = noAccount && contacts.isEmpty();
        family.findViewById(R.id.family_empty).setVisibility(contacts.isEmpty() && !showSetup ? View.VISIBLE : View.GONE);

        MaterialButton warning = family.findViewById(R.id.family_warning);
        if (!preferences.getString("host", "").isEmpty()
                && (!Reliability.notificationsAllowed(this) || !Reliability.fullScreenAllowed(this))) {
            warning.setText("Cần cấp quyền để nhận cuộc gọi. Chạm để mở.");
            warning.setVisibility(View.VISIBLE);
            warning.setOnClickListener(view -> showReliability());
        }

        // Chưa có tài khoản và chưa có liên hệ: nút quét QR nổi bật ở lần mở đầu, nhập tay vẫn có sẵn.
        View setup = family.findViewById(R.id.family_setup);
        setup.setVisibility(showSetup ? View.VISIBLE : View.GONE);
        if (showSetup) {
            TextView setupStatus = family.findViewById(R.id.family_setup_status);
            family.findViewById(R.id.family_setup_qr).setOnClickListener(view -> startQrSetup(setupStatus));
            family.findViewById(R.id.family_setup_manual).setOnClickListener(view -> showAccountSettings());
        }

        family.findViewById(R.id.family_layout_menu).setOnClickListener(anchor -> {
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
        showContent(family);
    }

    private void refreshSipStatus() {
        if (sipStatus == null || !FAMILY.equals(currentTab)) return;
        boolean connected = SipIndicator.isRegistered();
        GradientDrawable dot = new GradientDrawable();
        dot.setShape(GradientDrawable.OVAL);
        dot.setColor(color(connected ? R.color.presence_online : R.color.presence_offline));
        dot.setBounds(0, 0, dp(10), dp(10));
        sipStatus.setCompoundDrawablesRelative(dot, null, null, null);
        sipStatus.setText(connected ? "SIP đã đăng ký" : "SIP chờ cuộc gọi");
    }

    private void schedulePresence(long delay) {
        handler.removeCallbacks(pollPresence);
        if (started && FAMILY.equals(currentTab)) handler.postDelayed(pollPresence, delay);
    }

    /** Chỉ hỏi presence khi màn hình Gia đình đang hiển thị, theo max_age_seconds của máy chủ. */
    private void pollPresence() {
        if (!started || !FAMILY.equals(currentTab) || presenceInFlight) return;
        DeviceSync.Config config = DeviceSync.config(this);
        if (config == null || !config.sameAs(presenceConfig)) {
            presence = null;
            presenceUnavailable = false;
            presenceConfig = config;
            applyPresence();
        }
        if (config == null || presenceUnavailable) return;
        presenceInFlight = true;
        presenceExecutor.execute(() -> {
            DeviceSync.Presence result = null;
            boolean failed = false;
            try {
                result = DeviceSync.presence(config);
            } catch (java.io.IOException error) {
                failed = true;
            }
            DeviceSync.Presence answer = result;
            boolean error = failed;
            handler.post(() -> finishPresence(config, answer, error));
        });
    }

    private void finishPresence(DeviceSync.Config config, DeviceSync.Presence answer, boolean failed) {
        presenceInFlight = false;
        if (isDestroyed() || !config.sameAs(presenceConfig)) {
            schedulePresence(0);
            return;
        }
        long next = 15_000;
        if (failed) {
            // Giữ đèn cũ ở dạng mờ một lúc, quá hạn thì ẩn chứ không đoán.
            presenceStale = true;
            if (System.currentTimeMillis() - presenceAt > STALE_LIMIT_MS) presence = null;
        } else if (answer == null) {
            // Máy chủ cũ trả 404: ẩn trạng thái, thử lại ở lần mở ứng dụng sau.
            presence = null;
            presenceUnavailable = true;
        } else {
            presence = answer;
            presenceStale = answer.stale;
            presenceAt = System.currentTimeMillis();
            next = Math.max(5, Math.min(60, answer.maxAgeSeconds)) * 1000L;
        }
        applyPresence();
        if (!presenceUnavailable) schedulePresence(next);
    }

    private void applyPresence() {
        if (familyAdapter == null) return;
        familyAdapter.setPresence(presence == null ? Collections.emptyMap() : presence.statuses, presenceStale);
    }

    private void refreshBadge() {
        int unread = ChatReads.unread(this, book);
        chatBadge.setText(unread > 99 ? "99+" : Integer.toString(unread));
        chatBadge.setVisibility(unread > 0 ? View.VISIBLE : View.GONE);
    }

    private void showChat(String peer) {
        leaveForms(CHAT);
        if (chat == null) chat = new ChatPanel(this, book);
        if (peer != null) chat.openConversation(peer);
        showContent(chat);
    }

    void pickAttachment(String peer, boolean photos) {
        attachPeer = peer;
        try {
            if (photos) {
                pickPhotos.launch(new PickVisualMediaRequest.Builder()
                        .setMediaType(ActivityResultContracts.PickVisualMedia.ImageOnly.INSTANCE).build());
            } else {
                pickFiles.launch(new String[]{"*/*"});
            }
        } catch (android.content.ActivityNotFoundException error) {
            Toast.makeText(this, "Điện thoại không có ứng dụng chọn tệp.", Toast.LENGTH_SHORT).show();
        }
    }

    private void attachPicked(List<Uri> uris, boolean photos) {
        String peer = attachPeer;
        attachPeer = "";
        if (uris.isEmpty() || !peer.matches("[1-9][0-9]{2,5}")) return;
        if (uris.size() > FileTransfers.MAX_PICK) {
            Toast.makeText(this, "Mỗi lần gửi tối đa " + FileTransfers.MAX_PICK + " tệp; đã lấy "
                    + FileTransfers.MAX_PICK + " tệp đầu.", Toast.LENGTH_LONG).show();
        }
        for (Uri uri : uris.subList(0, Math.min(uris.size(), FileTransfers.MAX_PICK))) {
            FileTransfers.attach(this, peer, uri, photos);
        }
    }

    private void showKeypad() {
        leaveForms(KEYPAD);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout pad = column();
        pad.setPadding(dp(16), dp(4), dp(16), dp(12));
        scroll.addView(pad, new ScrollView.LayoutParams(-1, -1));

        TextView number = label("", 40, R.color.app_on_surface, true);
        number.setGravity(Gravity.CENTER);
        number.setContentDescription("Số đang bấm");
        pad.addView(number, new LinearLayout.LayoutParams(-1, dp(64)));
        TextView name = label("", 18, R.color.app_on_surface_variant, false);
        name.setGravity(Gravity.CENTER);
        pad.addView(name, new LinearLayout.LayoutParams(-1, dp(32)));

        MaterialButton erase = keyButton("");
        Runnable update = () -> {
            number.setText(dialed);
            PhoneBook.Contact contact = dialed.isEmpty() ? null : book.contact(dialed);
            name.setText(contact == null ? "" : contact.name);
            erase.setEnabled(!dialed.isEmpty());
        };
        String[][] keys = {{"1", "2", "3"}, {"4", "5", "6"}, {"7", "8", "9"}, {"", "0", "xóa"}};
        for (String[] line : keys) {
            LinearLayout row = row();
            pad.addView(row, new LinearLayout.LayoutParams(-1, 0, 1));
            for (String key : line) {
                View view;
                if (key.isEmpty()) {
                    view = new View(this);
                } else if ("xóa".equals(key)) {
                    erase.setIconResource(R.drawable.ic_backspace);
                    erase.setIconGravity(MaterialButton.ICON_GRAVITY_TEXT_START);
                    erase.setIconPadding(0);
                    erase.setIconSize(dp(30));
                    erase.setContentDescription("Xóa số");
                    erase.setOnClickListener(button -> {
                        if (!dialed.isEmpty()) dialed = dialed.substring(0, dialed.length() - 1);
                        update.run();
                    });
                    erase.setOnLongClickListener(button -> {
                        dialed = "";
                        update.run();
                        return true;
                    });
                    view = erase;
                } else {
                    MaterialButton digit = keyButton(key);
                    digit.setOnClickListener(button -> {
                        if (dialed.length() < 6) dialed += key;
                        update.run();
                    });
                    view = digit;
                }
                LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, -1, 1);
                size.setMargins(dp(5), dp(4), dp(5), dp(4));
                row.addView(view, size);
            }
            row.setMinimumHeight(dp(68));
        }
        MaterialButton call = keyButton("Gọi");
        call.setTextSize(22);
        call.setIconResource(R.drawable.ic_call);
        call.setBackgroundTintList(ColorStateList.valueOf(color(R.color.call_green)));
        call.setTextColor(color(R.color.on_call_green));
        call.setIconTint(ColorStateList.valueOf(color(R.color.on_call_green)));
        call.setIconGravity(MaterialButton.ICON_GRAVITY_TEXT_START);
        call.setOnClickListener(view -> {
            if (dialed.matches("[1-9][0-9]{2,5}")) callNumber(dialed);
            else Toast.makeText(this, "Nhập số máy lẻ từ 3 đến 6 chữ số.", Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams callSize = new LinearLayout.LayoutParams(-1, dp(72));
        callSize.topMargin = dp(8);
        pad.addView(call, callSize);
        update.run();
        showContent(scroll);
    }

    private MaterialButton keyButton(String text) {
        MaterialButton button = new MaterialButton(this, null,
                com.google.android.material.R.attr.materialButtonStyle);
        button.setText(text);
        button.setTextSize(30);
        button.setInsetTop(0);
        button.setInsetBottom(0);
        button.setCornerRadius(dp(24));
        button.setBackgroundTintList(ColorStateList.valueOf(color(R.color.app_surface_variant)));
        button.setTextColor(color(R.color.app_on_surface));
        button.setIconTint(ColorStateList.valueOf(color(R.color.app_on_surface)));
        return button;
    }

    private void showHistory() {
        leaveForms(HISTORY);
        LinearLayout panel = screen();
        panel.addView(label(HISTORY, 26, R.color.app_on_surface, true));
        List<PhoneBook.CallEntry> calls = book.history();
        if (calls.isEmpty()) panel.addView(label("Chưa có cuộc gọi", 18, R.color.app_on_surface_variant, false));
        for (PhoneBook.CallEntry entry : calls) addCall(panel, entry);
    }

    private void addCall(LinearLayout panel, PhoneBook.CallEntry entry) {
        boolean missed = CallOutcome.missed(entry.incoming, entry.seconds, entry.status);
        String kind = missed ? "Gọi nhỡ" : entry.incoming ? "Gọi đến" : "Gọi đi";
        int tone = missed ? R.color.call_red : entry.incoming ? R.color.call_green : R.color.app_primary;
        int icon = missed ? R.drawable.ic_call_missed
                : entry.incoming ? R.drawable.ic_call_received : R.drawable.ic_call_made;
        String title = entry.number.isEmpty() ? "Máy lẻ nội bộ" : book.nameOf(entry.number);
        String detail = android.text.format.DateFormat.format("dd/MM HH:mm", entry.time).toString();
        // "Đã kết nối" và trạng thái nhỡ thông thường đã thể hiện qua loại cuộc gọi.
        if (!CallOutcome.CONNECTED.equals(entry.status)
                && !(missed && (CallOutcome.NOT_CONNECTED.equals(entry.status)
                || CallOutcome.NOT_ANSWERED.equals(entry.status)))) {
            detail += " · " + entry.status;
        }
        if (entry.seconds > 0) detail += " · " + entry.seconds + " giây";

        LinearLayout band = row();
        band.setPadding(dp(14), dp(12), dp(14), dp(12));
        band.setMinimumHeight(dp(76));
        band.setBackground(surface(R.color.app_surface, 20));
        ImageView mark = new ImageView(this);
        mark.setImageResource(icon);
        mark.setImageTintList(ColorStateList.valueOf(color(tone)));
        band.addView(mark, new LinearLayout.LayoutParams(dp(34), dp(34)));
        LinearLayout text = column();
        text.setPadding(dp(14), 0, 0, 0);
        text.addView(label(title, 19, missed ? R.color.call_red : R.color.app_on_surface, true));
        text.addView(label(kind, 15, tone, true));
        text.addView(label(detail, 14, R.color.app_on_surface_variant, false));
        band.addView(text, new LinearLayout.LayoutParams(0, -2, 1));
        band.setContentDescription(kind + ", " + title + ", " + detail);
        if (!entry.number.isEmpty()) band.setOnClickListener(view -> callNumber(entry.number));
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, -2);
        size.topMargin = dp(10);
        panel.addView(band, size);
    }

    private void callNumber(String number) {
        SharedPreferences preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (preferences.getString("host", "").isEmpty()) {
            showAccountSettings();
            status.setText("Lưu cấu hình máy lẻ trước khi gọi.");
        } else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Cấp quyền microphone trước khi gọi.", Toast.LENGTH_SHORT).show();
            startActivity(new Intent(this, PermissionsActivity.class));
        } else if (number.matches("[1-9][0-9]{2,5}")) {
            startActivity(new Intent(this, AnswerActivity.class).putExtra("outgoing", number));
        }
    }

    @Override protected void onResume() {
        super.onResume();
        // Không chen hộp thoại cập nhật vào lúc mở từ thông báo cuộc gọi.
        if (!"incoming_call".equals(getIntent().getStringExtra("event"))) updater.resume();
        syncDirectory();
        if (settingsPage == SettingsPage.RELIABILITY) showReliability();
        else if (settingsPage == SettingsPage.ROOT) showSettings();
        else if (HISTORY.equals(currentTab)) showHistory();
        else if (settingsPage == SettingsPage.NONE && FAMILY.equals(currentTab)) showFamily();
    }

    @Override protected void onDestroy() {
        updater.close();
        if (chat != null) chat.close();
        handler.removeCallbacksAndMessages(null);
        presenceExecutor.shutdown();
        book.close();
        super.onDestroy();
    }

    private void openSettingsPage(SettingsPage page) {
        settingsPage = page;
        currentTab = "";
        status = null;
        pushStatus = null;
    }

    private void showSettings() {
        openSettingsPage(SettingsPage.ROOT);
        LinearLayout panel = screen();
        panel.addView(button("‹ Gia đình", false, this::showFamily), wrap());
        panel.addView(label("Cài đặt", 26, R.color.app_on_surface, true));
        panel.addView(button("Tài khoản", true, this::showAccountSettings), block());
        panel.addView(button("Đồng bộ danh bạ", true, this::showDirectorySettings), block());
        panel.addView(button("Quyền ứng dụng", true,
                () -> startActivity(new Intent(this, PermissionsActivity.class))), block());
        if (!PermissionsActivity.incomingEnabled(this)) {
            panel.addView(label("Kiểm tra quyền để nhận cuộc gọi khi chạy nền hoặc khóa màn hình.",
                    14, R.color.app_on_surface_variant, false), block());
        }
        panel.addView(button("Nhận cuộc gọi ổn định", true, this::showReliability), block());
        panel.addView(button("Nhạc chuông và rung", true, () -> {
            CallAlerts.createChannel(this);
            startActivity(new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName())
                    .putExtra(Settings.EXTRA_CHANNEL_ID, CallAlerts.CHANNEL));
        }), block());
        addUpdateSettings(panel);
        SharedPreferences preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        panel.addView(toggle(preferences, "Chẩn đoán đăng ký SIP", SipRegistrationDiagnostics.PREFERENCE), block());
        panel.addView(toggle(preferences, "Thử DNS SIP 1.1.1.1",
                SipRegistrationDiagnostics.DNS_OVERRIDE_PREFERENCE), block());
    }

    private MaterialSwitch toggle(SharedPreferences preferences, String text, String key) {
        MaterialSwitch toggle = new MaterialSwitch(this);
        toggle.setText(text);
        toggle.setTextSize(16);
        toggle.setMinHeight(dp(52));
        toggle.setChecked(preferences.getBoolean(key, false));
        toggle.setOnCheckedChangeListener((view, enabled) -> preferences.edit().putBoolean(key, enabled).apply());
        return toggle;
    }

    private void addUpdateSettings(LinearLayout panel) {
        panel.addView(button("Kiểm tra cập nhật", true, () -> updater.check(true)), block());
        panel.addView(label("Phiên bản " + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")",
                14, R.color.app_on_surface_variant, false), block());
    }

    private void showReliability() {
        openSettingsPage(SettingsPage.RELIABILITY);
        LinearLayout panel = screen();
        panel.addView(button("‹ Cài đặt", false, this::showSettings), wrap());
        panel.addView(label("Nhận cuộc gọi ổn định", 24, R.color.app_on_surface, true));
        step(panel, "Thông báo: " + (Reliability.notificationsAllowed(this) ? "đã bật" : "ĐANG TẮT, sẽ không có chuông"),
                "Mở cài đặt thông báo", () -> Reliability.openNotifications(this));
        if (Build.VERSION.SDK_INT >= 34) {
            step(panel, "Màn hình gọi toàn màn hình: "
                            + (Reliability.fullScreenAllowed(this) ? "đã cho phép"
                            : "CHƯA cho phép, khi khóa máy chỉ hiện thông báo"),
                    "Cuộc gọi toàn màn hình", () -> Reliability.openFullScreen(this));
        }
        step(panel, "Pin: " + (Reliability.batteryUnrestricted(this) ? "không bị hạn chế"
                        : "đang tối ưu pin, máy có thể ngắt ứng dụng khi ngủ. Chọn Call Gia đình và bỏ tối ưu."),
                "Cài đặt tối ưu pin", () -> Reliability.openBattery(this));
        if (Reliability.xiaomi()) {
            step(panel, "Xiaomi: bật Tự khởi động cho Call Gia đình. Ứng dụng không đọc được trạng thái mục này.",
                    "Mở Tự khởi động", () -> Reliability.openAutostart(this));
            step(panel, "Xiaomi: trong Quyền khác, bật Hiển thị trên màn hình khóa và Mở cửa sổ khi chạy nền."
                            + " Trong Tiết kiệm pin, chọn Không hạn chế.",
                    "Mở quyền khác", () -> Reliability.openXiaomiPermissions(this));
        }
    }

    private void step(LinearLayout panel, String text, String action, Runnable run) {
        TextView note = label(text, 16, R.color.app_on_surface, false);
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, -2);
        size.topMargin = dp(18);
        panel.addView(note, size);
        panel.addView(button(action, true, run), block());
    }

    private void showDirectorySettings() {
        openSettingsPage(SettingsPage.DIRECTORY);
        SharedPreferences preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        LinearLayout form = screen();
        form.addView(button("‹ Cài đặt", false, this::showSettings), wrap());
        form.addView(label("Đồng bộ danh bạ", 26, R.color.app_on_surface, true));
        EditText address = field(form, "Địa chỉ danh bạ", InputType.TYPE_TEXT_VARIATION_URI);
        address.setId(R.id.directory_address);
        address.setText(preferences.getString(DirectorySync.URL_KEY, ""));
        address.setHint("Ví dụ: https://danhba.example.com hoặc http://192.168.1.10:8100");
        EditText code = field(form, "Mã đồng bộ", InputType.TYPE_TEXT_VARIATION_PASSWORD);
        code.setId(R.id.directory_code);
        code.setText(preferences.getString(DirectorySync.TOKEN_KEY, ""));
        TextView[] result = new TextView[1];
        form.addView(button("Lưu và đồng bộ", true, () -> {
            String endpoint = address.getText().toString().trim();
            String token = code.getText().toString().trim();
            if (preferences.getString("extension", "").isEmpty()) {
                result[0].setText("Cài tài khoản máy lẻ trước khi đồng bộ.");
                return;
            }
            if (!DirectorySync.validEndpoint(endpoint) || !token.matches("[A-Za-z0-9_-]{43}")) {
                result[0].setText("Nhập địa chỉ HTTPS (hoặc http với IP trong mạng nội bộ) và mã trong trang quản lý danh bạ.");
                return;
            }
            if (!endpoint.equals(preferences.getString(DirectorySync.URL_KEY, ""))
                    || !token.equals(preferences.getString(DirectorySync.TOKEN_KEY, ""))) {
                DeviceSync.Config old = DeviceSync.config(this);
                book.replaceContacts(Collections.emptyList());
                preferences.edit().putString(DirectorySync.URL_KEY, endpoint)
                        .putString(DirectorySync.TOKEN_KEY, token).remove(DirectorySync.TAG_KEY).apply();
                DeviceSync.release(this, old);
            }
            DeviceWorker.schedule(getApplicationContext());
            syncDirectory();
        }), block());
        directoryStatus = label("", 16, R.color.app_on_surface_variant, false);
        result[0] = directoryStatus;
        form.addView(directoryStatus);
    }

    private EditText field(LinearLayout form, String hint, int variation) {
        EditText field = new EditText(this);
        field.setSingleLine(true);
        field.setMinHeight(dp(52));
        field.setTextColor(color(R.color.app_on_surface));
        field.setHintTextColor(color(R.color.app_on_surface_variant));
        field.setHint(hint);
        field.setInputType(InputType.TYPE_CLASS_TEXT | variation);
        form.addView(field, block());
        return field;
    }

    private void syncDirectory() {
        if (syncingDirectory) return;
        SharedPreferences preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        String endpoint = preferences.getString(DirectorySync.URL_KEY, "");
        String token = preferences.getString(DirectorySync.TOKEN_KEY, "");
        String tag = preferences.getString(DirectorySync.TAG_KEY, "");
        String extension = preferences.getString("extension", "");
        if (endpoint.isEmpty() || token.isEmpty() || extension.isEmpty()) return;

        syncingDirectory = true;
        if (directoryStatus != null) directoryStatus.setText("Đang đồng bộ…");
        android.content.Context context = getApplicationContext();
        new Thread(() -> {
            try {
                DirectorySync.Snapshot snapshot = DirectorySync.load(context, endpoint, token, extension, tag);
                runOnUiThread(() -> finishDirectorySync(preferences, endpoint, token, snapshot, true, false));
            } catch (DirectorySync.AccessDenied error) {
                runOnUiThread(() -> finishDirectorySync(preferences, endpoint, token, null, false, true));
            } catch (Exception error) {
                runOnUiThread(() -> finishDirectorySync(preferences, endpoint, token, null, false, false));
            }
        }, "family-directory").start();
    }

    private void finishDirectorySync(SharedPreferences preferences, String endpoint, String token,
                                     DirectorySync.Snapshot snapshot, boolean success, boolean denied) {
        syncingDirectory = false;
        if (isDestroyed() || isFinishing()) return;
        if (!endpoint.equals(preferences.getString(DirectorySync.URL_KEY, ""))
                || !token.equals(preferences.getString(DirectorySync.TOKEN_KEY, ""))) {
            syncDirectory();
            return;
        }

        if (snapshot != null || denied) {
            book.replaceContacts(denied ? Collections.emptyList() : snapshot.contacts);
            preferences.edit().putString(DirectorySync.TAG_KEY, denied ? "" : snapshot.tag).apply();
            if (FAMILY.equals(currentTab)) showFamily();
        }
        if (directoryStatus != null) directoryStatus.setText(success
                ? "Đã đồng bộ danh bạ." : denied ? "Mã đồng bộ đã hết hiệu lực hoặc sai máy lẻ."
                : "Chưa đồng bộ được. App vẫn dùng danh bạ đã lưu.");
        if (success) registerDevice();
    }

    /** Đăng ký Push token với danh bạ và báo kết quả nếu đang ở trang đồng bộ. */
    private void registerDevice() {
        android.content.Context context = getApplicationContext();
        DeviceSync.QUEUE.execute(() -> {
            DeviceSync.Result result = DeviceSync.register(context, false);
            if (result == DeviceSync.Result.RETRY) DeviceWorker.retryRegistration(context);
            handler.post(() -> {
                if (directoryStatus == null || FirebaseApp.getApps(this).isEmpty()) return;
                directoryStatus.setText("Đã đồng bộ danh bạ.\n" + (result == DeviceSync.Result.OK
                        ? "Máy đã đăng ký nhận cuộc gọi."
                        : result == DeviceSync.Result.MISSING
                        ? "Máy chủ danh bạ bản cũ: vào Tài khoản, sao chép mã thiết bị và dán vào push_token."
                        : result == DeviceSync.Result.RETRY
                        ? "Chưa đăng ký được nhận cuộc gọi, ứng dụng sẽ tự thử lại."
                        : "Máy chủ từ chối đăng ký nhận cuộc gọi. Kiểm tra mã đồng bộ."));
            });
        });
    }

    private void showAccountSettings() {
        openSettingsPage(SettingsPage.ACCOUNT);
        SharedPreferences preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        LinearLayout form = screen();
        form.addView(button("‹ Cài đặt", false, this::showSettings), wrap());
        form.addView(label("Tài khoản", 26, R.color.app_on_surface, true));
        form.addView(button("Quét mã QR thiết lập", true, () -> startQrSetup(status)), block());
        form.addView(label("Mã QR lấy từ trang quản trị danh bạ, quét bằng camera. Có thể nhập tay bên dưới.",
                14, R.color.app_on_surface_variant, false));
        for (int i = 0; i < KEYS.length; i++) {
            EditText field = new EditText(this);
            field.setSingleLine(true);
            field.setMinHeight(dp(52));
            field.setTextColor(color(R.color.app_on_surface));
            field.setId(ACCOUNT_FIELD_IDS[i]);
            field.setText(preferences.getString(KEYS[i], ""));
            field.setHint(i == 0 ? "Ví dụ: 192.168.1.10 hoặc tên miền" : LABELS[i]);
            if (i == 2) field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            fields[i] = field;
            TextView fieldLabel = label(LABELS[i], 15, R.color.app_on_surface_variant, true);
            fieldLabel.setLabelFor(field.getId());
            if (i < 3 || BuildConfig.FIREBASE_API_KEY.isEmpty()) {
                form.addView(fieldLabel);
                form.addView(field);
            }
        }
        secureTransport = new MaterialSwitch(this);
        secureTransport.setId(R.id.account_secure_transport);
        secureTransport.setText("Kết nối Internet (TLS + SRTP)");
        secureTransport.setTextSize(16);
        secureTransport.setMinHeight(dp(52));
        secureTransport.setChecked(preferences.getBoolean("sip_tls", !preferences.contains("host")));
        form.addView(secureTransport, block());
        form.addView(button("Lưu tài khoản", true, () -> save(preferences)), block());
        form.addView(button("Sao chép mã thiết bị", false, this::copyDeviceToken), block());
        status = label("", 16, R.color.app_on_surface, false);
        form.addView(status);
        pushStatus = label("", 14, R.color.app_on_surface_variant, false);
        form.addView(pushStatus);
        refreshPushStatus();
    }

    private LinearLayout screen() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout content = column();
        content.setPadding(dp(18), dp(8), dp(18), dp(24));
        scroll.addView(content, new ScrollView.LayoutParams(-1, -2));
        showContent(scroll);
        return content;
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    private LinearLayout column() {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    private TextView label(String text, int size, int colorResource, boolean bold) {
        TextView label = new TextView(this);
        label.setText(text);
        label.setTextSize(size);
        label.setTextColor(color(colorResource));
        label.setGravity(Gravity.CENTER_VERTICAL);
        if (bold) label.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return label;
    }

    private MaterialButton button(String text, boolean filled, Runnable action) {
        MaterialButton button = new MaterialButton(this, null, filled
                ? com.google.android.material.R.attr.materialButtonStyle
                : com.google.android.material.R.attr.materialButtonOutlinedStyle);
        button.setText(text);
        button.setTextSize(17);
        button.setMinHeight(dp(56));
        button.setCornerRadius(dp(20));
        button.setOnClickListener(view -> action.run());
        return button;
    }

    private static LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(-2, -2);
    }

    private LinearLayout.LayoutParams block() {
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, -2);
        size.topMargin = dp(8);
        return size;
    }

    private RippleDrawable surface(int colorResource, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color(colorResource));
        shape.setCornerRadius(dp(radius));
        return new RippleDrawable(ColorStateList.valueOf(0x387d9aaa), shape, null);
    }

    private int color(int resource) {
        return getColor(resource);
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
        presenceUnavailable = false;
        SipIndicator.observe(this::refreshSipStatus);
        if (chat != null) chat.setActive(CHAT.equals(currentTab));
        getSharedPreferences(PREFS, MODE_PRIVATE).registerOnSharedPreferenceChangeListener(pushListener);
        refreshPushStatus();
        schedulePresence(0);
        handler.post(badgeTick);
    }

    @Override protected void onStop() {
        started = false;
        handler.removeCallbacks(pollPresence);
        handler.removeCallbacks(badgeTick);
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

    private void save(SharedPreferences preferences) {
        String[] values = new String[KEYS.length];
        for (int i = 0; i < KEYS.length; i++) values[i] = fields[i].getText().toString().trim();
        String problem = persistAccount(preferences, values, secureTransport.isChecked(), null);
        if (problem != null) {
            status.setText(problem);
            return;
        }
        if (DeviceSync.config(this) != null) {
            DeviceSync.registerAsync(this);
            status.setText("Đã lưu. Máy tự đăng ký nhận cuộc gọi qua danh bạ.");
        } else {
            status.setText("Đã lưu. Mở Đồng bộ danh bạ và nhập mã đồng bộ để nhận cuộc gọi.");
        }
    }

    /**
     * Kiểm tra và lưu tài khoản máy lẻ, dùng chung cho nhập tay (save) và mã QR.
     * directory là {địa chỉ, mã đồng bộ} để lưu cùng lúc, hoặc null để giữ nguyên danh bạ.
     * Trả thông báo lỗi, hoặc null khi đã lưu.
     */
    private String persistAccount(SharedPreferences preferences, String[] values, boolean tls, String[] directory) {
        if (!BuildConfig.FIREBASE_API_KEY.isEmpty()) {
            values[3] = BuildConfig.FIREBASE_PROJECT;
            values[4] = BuildConfig.FIREBASE_APP_ID;
            values[5] = BuildConfig.FIREBASE_API_KEY;
        }
        if (!NetworkStatus.validHost(values[0], tls)
                || !values[1].matches("[1-9][0-9]{2,5}")
                || !values[2].matches("[A-Za-z0-9_-]{20,96}")
                || !values[3].matches("[a-z][a-z0-9-]{4,29}")
                || !values[4].matches("1:[0-9]+:android:[A-Za-z0-9]+")
                || values[5].isEmpty()) {
            return "Kiểm tra IP, máy lẻ, mật khẩu và thông tin Firebase.";
        }
        FirebaseOptions options = new FirebaseOptions.Builder()
                .setProjectId(values[3]).setApplicationId(values[4]).setApiKey(values[5])
                .setGcmSenderId(values[4].split(":")[1]).build();
        if (!FirebaseApp.getApps(this).isEmpty()
                && !FirebaseApp.getInstance().getOptions().equals(options)) {
            return "Đã kết nối dự án Firebase khác. Xóa dữ liệu app trước khi đổi dự án.";
        }
        DeviceSync.Config old = DeviceSync.config(this);
        boolean changedExtension = !values[1].equals(preferences.getString("extension", ""));
        boolean changedDirectory = directory != null
                && (!directory[0].equals(preferences.getString(DirectorySync.URL_KEY, ""))
                || !directory[1].equals(preferences.getString(DirectorySync.TOKEN_KEY, "")));
        SharedPreferences.Editor editor = preferences.edit();
        if (changedExtension) editor.remove(DirectorySync.TOKEN_KEY);
        if (changedExtension || changedDirectory) {
            editor.remove(DirectorySync.TAG_KEY);
            book.replaceContacts(Collections.emptyList());
        }
        if (directory != null) {
            editor.putString(DirectorySync.URL_KEY, directory[0]).putString(DirectorySync.TOKEN_KEY, directory[1]);
        }
        for (int i = 0; i < KEYS.length; i++) editor.putString(KEYS[i], values[i]);
        editor.putBoolean("sip_tls", tls);
        editor.apply();
        if (changedExtension || changedDirectory) DeviceSync.release(this, old);
        if (FirebaseApp.getApps(this).isEmpty()) FirebaseApp.initializeApp(this, options);
        return null;
    }

    /** Mở trình quét mã QR của Google Play; nếu mô-đun chưa có thì tải về trước. Không cần quyền camera. */
    private void startQrSetup(TextView feedback) {
        GmsBarcodeScanner scanner = GmsBarcodeScanning.getClient(this);
        ModuleInstall.getClient(this).areModulesAvailable(scanner)
                .addOnSuccessListener(response -> {
                    if (response.areModulesAvailable()) {
                        scanQr(scanner, feedback);
                    } else {
                        installScannerModule(scanner, feedback);
                    }
                })
                .addOnFailureListener(error -> feedback.setText(
                        "Không kiểm tra được trình quét mã QR của Google Play. Có thể nhập tay."));
    }

    /**
     * Tải mô-đun quét mã. Task của installModules chỉ báo yêu cầu đã được nhận, nên chỉ mở máy quét
     * khi trạng thái COMPLETED (hoặc khi đã có sẵn). Listener được gỡ ngay khi kết thúc.
     */
    private void installScannerModule(GmsBarcodeScanner scanner, TextView feedback) {
        feedback.setText("Đang tải trình quét mã QR của Google Play…");
        ModuleInstallClient client = ModuleInstall.getClient(this);
        boolean[] finished = {false};
        InstallStatusListener listener = new InstallStatusListener() {
            @Override
            public void onInstallStatusUpdated(ModuleInstallStatusUpdate update) {
                if (finished[0]) return;
                int state = update.getInstallState();
                if (state == ModuleInstallStatusUpdate.InstallState.STATE_COMPLETED) {
                    finished[0] = true;
                    client.unregisterListener(this);
                    scanQr(scanner, feedback);
                } else if (state == ModuleInstallStatusUpdate.InstallState.STATE_FAILED
                        || state == ModuleInstallStatusUpdate.InstallState.STATE_CANCELED) {
                    finished[0] = true;
                    client.unregisterListener(this);
                    feedback.setText("Chưa tải được trình quét mã QR. Kiểm tra mạng và dịch vụ Google Play, hoặc nhập tay.");
                }
            }
        };
        ModuleInstallRequest request = ModuleInstallRequest.newBuilder()
                .addApi(scanner)
                .setListener(listener)
                .build();
        client.installModules(request)
                .addOnSuccessListener(response -> {
                    // Mô-đun đã có sẵn thì không có sự kiện COMPLETED nữa; mở máy quét ngay.
                    if (response.areModulesAlreadyInstalled() && !finished[0]) {
                        finished[0] = true;
                        client.unregisterListener(listener);
                        scanQr(scanner, feedback);
                    }
                })
                .addOnFailureListener(error -> {
                    if (!finished[0]) {
                        finished[0] = true;
                        client.unregisterListener(listener);
                        feedback.setText("Chưa tải được trình quét mã QR. Kiểm tra mạng và dịch vụ Google Play, hoặc nhập tay.");
                    }
                });
    }

    private void scanQr(GmsBarcodeScanner scanner, TextView feedback) {
        feedback.setText("");
        scanner.startScan()
                .addOnSuccessListener(barcode -> handleScannedSetup(barcode.getRawValue(), feedback))
                .addOnCanceledListener(() -> feedback.setText("Đã hủy quét mã."))
                .addOnFailureListener(error -> feedback.setText(
                        "Không mở được trình quét mã QR. Có thể nhập tay."));
    }

    /** Kiểm tra nội dung quét được, hiện máy chủ và số máy để người dùng xác nhận trước khi lưu. */
    private void handleScannedSetup(String raw, TextView feedback) {
        SetupCode setup;
        try {
            setup = SetupCode.parse(raw);
        } catch (IllegalArgumentException error) {
            feedback.setText(error.getMessage());
            return;
        }
        SharedPreferences preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        String oldHost = preferences.getString("host", "");
        String oldExtension = preferences.getString("extension", "");
        StringBuilder message = new StringBuilder()
                .append("Máy chủ: ").append(setup.host)
                .append(setup.tls ? " (Internet, TLS + SRTP)" : " (mạng nội bộ)")
                .append("\nMáy lẻ: ").append(setup.extension)
                .append("\n\nLưu tài khoản và tải danh bạ ngay.");
        if (!oldHost.isEmpty() || !oldExtension.isEmpty()) {
            message.append("\n\nĐang có tài khoản máy lẻ ").append(oldExtension)
                    .append(" tại ").append(oldHost)
                    .append(". Tiếp tục sẽ thay tài khoản này và xóa danh bạ cũ trong máy.");
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle("Xác nhận thiết lập")
                .setMessage(message)
                .setPositiveButton("Lưu và đồng bộ", (dialog, which) -> applyScannedSetup(setup, feedback))
                .setNegativeButton("Hủy", null)
                .show();
    }

    private void applyScannedSetup(SetupCode setup, TextView feedback) {
        SharedPreferences preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        // Firebase của APK phát hành đã có sẵn; bản tự build chưa có khóa thì phải nhập tay Firebase trước.
        String[] values = {setup.host, setup.extension, setup.password,
                preferences.getString(KEYS[3], ""), preferences.getString(KEYS[4], ""),
                preferences.getString(KEYS[5], "")};
        String problem = persistAccount(preferences, values, setup.tls,
                new String[]{setup.directoryUrl, setup.directoryCode});
        if (problem != null) {
            feedback.setText(problem);
            return;
        }
        DeviceWorker.schedule(getApplicationContext());
        if (DeviceSync.config(this) != null) DeviceSync.registerAsync(this);
        Toast.makeText(this, "Đã lưu tài khoản và danh bạ. Đang đồng bộ…", Toast.LENGTH_LONG).show();
        showFamily();
        syncDirectory();
    }

    /** Chỉ cần cho máy chủ cũ chưa nhận đăng ký tự động. */
    private void copyDeviceToken() {
        if (FirebaseApp.getApps(this).isEmpty()) {
            status.setText("Lưu tài khoản trước khi lấy mã thiết bị.");
            return;
        }
        status.setText("Đang lấy mã thiết bị…");
        TextView saveStatus = status;
        FirebaseMessaging.getInstance().getToken().addOnCompleteListener(this, task -> {
            if (!task.isSuccessful()) {
                saveStatus.setText("Không lấy được mã FCM. Kiểm tra Internet, dịch vụ Google Play và dự án Firebase.");
                return;
            }
            getSystemService(ClipboardManager.class).setPrimaryClip(
                    ClipData.newPlainText("VoIP FCM token", task.getResult()));
            saveStatus.setText("Đã sao chép mã thiết bị. Dán vào push_token của máy lẻ này trên HAOS.");
        });
    }
}

package vn.vietphuong.voip;

import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Typeface;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import androidx.appcompat.app.AlertDialog;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import org.linphone.core.Account;
import org.linphone.core.AccountParams;
import org.linphone.core.Address;
import org.linphone.core.ChatMessage;
import org.linphone.core.ChatMessageListenerStub;
import org.linphone.core.ChatRoom;
import org.linphone.core.ChatRoomParams;
import org.linphone.core.Core;
import org.linphone.core.Factory;
import org.linphone.core.Transports;

final class ChatPanel extends LinearLayout {
    private final MainActivity activity;
    private final PhoneBook book;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final LinearLayout messages;
    private final ScrollView scroll;
    private final EditText composer;
    private final TextView status;
    private final TextView title;
    private final TextView back;
    private final TextView send;
    private final LinearLayout entry;
    private Core core;
    private String peer = "";
    private String pending;
    private String rendered = "";
    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            render(false);
            handler.postDelayed(this, 2_000);
        }
    };
    private final Runnable timeout = () -> complete("failed", "Chưa nhận được phản hồi từ tổng đài.");

    ChatPanel(MainActivity activity, PhoneBook book) {
        super(activity);
        this.activity = activity;
        this.book = book;
        setOrientation(VERTICAL);
        setPadding(dp(14), dp(12), dp(14), dp(8));
        setBackgroundColor(color(R.color.app_background));
        LinearLayout header = new LinearLayout(activity);
        header.setGravity(Gravity.CENTER_VERTICAL);
        addView(header, new LayoutParams(-1, dp(54)));
        back = button("‹", color(R.color.app_surface_variant), color(R.color.app_on_surface));
        back.setContentDescription("Danh sách đoạn chat");
        back.setOnClickListener(view -> backToThreads());
        header.addView(back, new LayoutParams(dp(48), dp(48)));
        title = text("Tin nhắn", 24, color(R.color.app_on_surface));
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setPadding(dp(10), 0, dp(6), 0);
        header.addView(title, new LayoutParams(0, -2, 1));
        TextView start = button("+ Tin mới", color(R.color.app_primary), color(R.color.app_on_primary));
        start.setOnClickListener(view -> selectRecipient());
        header.addView(start, new LayoutParams(dp(100), dp(48)));

        scroll = new ScrollView(activity);
        messages = new LinearLayout(activity);
        messages.setOrientation(VERTICAL);
        scroll.addView(messages);
        addView(scroll, new LayoutParams(-1, 0, 1));
        status = text("", 14, color(R.color.app_on_surface_variant));
        addView(status);
        entry = new LinearLayout(activity);
        entry.setGravity(Gravity.CENTER_VERTICAL);
        addView(entry, new LayoutParams(-1, -2));
        composer = new EditText(activity);
        composer.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        composer.setMaxLines(3);
        composer.setHint("Nhập tin nhắn");
        composer.setTextColor(color(R.color.app_on_surface));
        composer.setHintTextColor(color(R.color.app_on_surface_variant));
        composer.setPadding(dp(12), dp(9), dp(12), dp(9));
        composer.setBackground(shape(color(R.color.app_surface_variant), 20));
        entry.addView(composer, new LayoutParams(0, -2, 1));
        send = button("Gửi", color(R.color.app_primary), color(R.color.app_on_primary));
        send.setOnClickListener(view -> sendMessage());
        LayoutParams sendSize = new LayoutParams(dp(62), dp(48));
        sendSize.leftMargin = dp(8);
        entry.addView(send, sendSize);
        render(true);
    }

    String peer() {
        return peer;
    }

    void openConversation(String number) {
        if (!number.matches("[1-9][0-9]{2,5}")) return;
        if (!number.equals(peer)) {
            peer = number;
            composer.setText("");
            status.setText("");
        }
        render(true);
    }

    boolean backToThreads() {
        if (peer.isEmpty()) return false;
        peer = "";
        status.setText("");
        render(true);
        return true;
    }

    void setActive(boolean active) {
        handler.removeCallbacks(refresh);
        if (active) handler.post(refresh);
    }

    void close() {
        handler.removeCallbacksAndMessages(null);
        stopCore();
    }

    private void selectRecipient() {
        EditText number = new EditText(activity);
        number.setHint("Số máy lẻ");
        number.setInputType(InputType.TYPE_CLASS_NUMBER);
        AlertDialog dialog = new MaterialAlertDialogBuilder(activity).setTitle("Tin nhắn mới")
                .setView(number).setNegativeButton("Hủy", null).setPositiveButton("Mở chat", null).create();
        dialog.setOnShowListener(unused -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            String target = number.getText().toString().trim();
            if (!target.matches("[1-9][0-9]{2,5}")) {
                number.setError("Nhập số máy lẻ từ 3 đến 6 chữ số.");
                return;
            }
            dialog.dismiss();
            openConversation(target);
        }));
        dialog.show();
    }

    private void render(boolean force) {
        boolean threads = peer.isEmpty();
        back.setVisibility(threads ? View.GONE : View.VISIBLE);
        entry.setVisibility(threads ? View.GONE : View.VISIBLE);
        title.setText(threads ? "Tin nhắn" : contactName(peer));
        if (!threads && isShown()) ChatReads.markRead(activity, peer);
        try (Cursor rows = threads ? book.threads() : book.messages(peer)) {
            StringBuilder signature = new StringBuilder(peer).append(':').append(rows.getCount());
            while (rows.moveToNext()) signature.append(':').append(rows.getString(threads ? 3 : 4))
                    .append(threads ? "" : rows.getString(3));
            String latest = signature.toString();
            if (!force && latest.equals(rendered)) return;
            rendered = latest;
            messages.removeAllViews();
            if (rows.getCount() == 0) {
                TextView empty = text(threads ? "Chưa có đoạn chat" : "Chưa có tin nhắn", 16, color(R.color.app_on_surface_variant));
                empty.setPadding(dp(12), dp(18), dp(12), dp(18));
                messages.addView(empty);
            }
            rows.moveToPosition(-1);
            while (rows.moveToNext()) {
                if (threads) addThread(rows.getString(0), rows.getString(1), rows.getLong(2));
                else addBubble(rows.getInt(0) != 0, rows.getString(1), rows.getLong(2), rows.getString(3));
            }
        }
        if (!threads) scroll.post(() -> scroll.fullScroll(ScrollView.FOCUS_DOWN));
        else scroll.scrollTo(0, 0);
    }

    private void addThread(String number, String body, long time) {
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(VERTICAL);
        card.setBackground(shape(color(R.color.app_surface), 20));
        card.setPadding(dp(14), dp(10), dp(14), dp(10));
        TextView name = text(contactName(number) + " · " + number, 18, color(R.color.app_on_surface));
        name.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        card.addView(name);
        TextView preview = text(body.replace('\n', ' '), 15, color(R.color.app_on_surface_variant));
        preview.setMaxLines(1);
        preview.setEllipsize(android.text.TextUtils.TruncateAt.END);
        card.addView(preview);
        card.addView(text(android.text.format.DateFormat.format("dd/MM HH:mm", time).toString(), 12, color(R.color.app_on_surface_variant)));
        LayoutParams size = new LayoutParams(-1, -2);
        size.bottomMargin = dp(8);
        messages.addView(card, size);
        card.setOnClickListener(view -> openConversation(number));
    }

    private void addBubble(boolean incoming, String body, long time, String result) {
        LinearLayout bubble = new LinearLayout(activity);
        bubble.setOrientation(VERTICAL);
        bubble.setBackground(shape(color(incoming
                ? R.color.app_surface_variant : R.color.app_primary_container), 20));
        bubble.setPadding(dp(13), dp(9), dp(13), dp(7));
        int ink = color(incoming ? R.color.app_on_surface : R.color.app_on_primary_container);
        TextView words = text(body, 17, ink);
        words.setMaxWidth(dp(280));
        bubble.addView(words);
        String stamp = android.text.format.DateFormat.format("dd/MM HH:mm", time).toString();
        if (!incoming && "failed".equals(result)) stamp += " · Gửi thất bại";
        else if (!incoming && !"sent".equals(result)) stamp += " · Chưa xác nhận";
        bubble.addView(text(stamp, 12, ink));
        LayoutParams size = new LayoutParams(-2, -2);
        size.gravity = incoming ? Gravity.START : Gravity.END;
        size.setMargins(dp(3), dp(5), dp(3), dp(5));
        messages.addView(bubble, size);
    }

    private String contactName(String number) {
        PhoneBook.Contact contact = book.contact(number);
        return contact == null ? "Máy lẻ " + number : contact.name;
    }

    private int color(int resource) {
        return getContext().getColor(resource);
    }

    private TextView text(String value, int size, int color) {
        TextView view = new TextView(activity);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    private TextView button(String value, int color, int ink) {
        TextView button = text(value, 15, ink);
        button.setGravity(Gravity.CENTER);
        button.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        button.setBackground(shape(color, 18));
        return button;
    }

    private GradientDrawable shape(int color, int corners) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(corners));
        return drawable;
    }

    private int dp(int size) {
        return Math.round(size * getResources().getDisplayMetrics().density);
    }

    private void sendMessage() {
        if (peer.isEmpty()) return;
        String body = composer.getText().toString().trim();
        if (body.isEmpty() || body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 1000) {
            status.setText("Nhập tin nhắn tối đa 1.000 byte.");
            return;
        }
        SharedPreferences settings = activity.getSharedPreferences(MainActivity.PREFS, android.content.Context.MODE_PRIVATE);
        String host = settings.getString("host", "");
        String number = settings.getString("extension", "");
        String password = settings.getString("password", "");
        if (host.isEmpty() || number.isEmpty() || password.isEmpty()) {
            status.setText("Lưu thông tin tài khoản trước khi chat.");
            return;
        }
        String blocked = NetworkStatus.blockReason(activity, host, settings.getBoolean("sip_tls", false));
        if (blocked != null) {
            status.setText(blocked);
            return;
        }
        String destination = peer;
        pending = java.util.UUID.randomUUID().toString();
        book.saveMessage(pending, destination, false, body, "pending");
        composer.setText("");
        render(true);
        send.setEnabled(false);
        status.setText("Đang gửi…");
        try {
            boolean tls = settings.getBoolean("sip_tls", false);
            String route = tls ? ":5061;transport=tls" : ":5060;transport=udp";
            Factory factory = Factory.instance();
            core = factory.createCore(null, null, activity.getApplicationContext());
            if (core == null) throw new IllegalStateException();
            Transports transports = factory.createTransports();
            transports.setUdpPort(tls ? 0 : -1);
            transports.setTcpPort(0);
            transports.setTlsPort(tls ? -1 : 0);
            if (core.setTransports(transports) != 0) throw new IllegalStateException();
            core.verifyServerCertificates(true);
            core.verifyServerCn(true);
            Address identity = factory.createAddress("sip:" + number + "@" + host);
            Address proxy = factory.createAddress("sip:" + host + route);
            Address other = factory.createAddress("sip:" + destination + "@" + host + route);
            if (identity == null || proxy == null || other == null) throw new IllegalStateException();
            AccountParams params = core.createAccountParams();
            params.setIdentityAddress(identity);
            params.setServerAddress(proxy);
            params.setRegisterEnabled(false);
            core.addAuthInfo(factory.createAuthInfo(number, null, password, null, null, host));
            Account account = core.createAccount(params);
            if (core.addAccount(account) != 0) throw new IllegalStateException();
            core.setDefaultAccount(account);
            if (core.start() != 0) throw new IllegalStateException();

            ChatRoomParams chat = core.createDefaultChatRoomParams();
            chat.setBackend(ChatRoom.Backend.Basic);
            chat.setEncryptionEnabled(false);
            chat.setGroupEnabled(false);
            ChatRoom room = core.createChatRoom(chat, identity, "", new Address[]{other});
            if (room == null) throw new IllegalStateException();
            ChatMessage message = room.createMessageFromUtf8(body);
            message.addListener(new ChatMessageListenerStub() {
                @Override public void onMsgStateChanged(ChatMessage message, ChatMessage.State state) {
                    if (state == ChatMessage.State.Delivered) handler.post(() -> {
                        if (core == null) return;
                        complete("sent", "Tổng đài đã nhận tin nhắn.");
                    });
                    else if (state == ChatMessage.State.NotDelivered) handler.post(() -> {
                        if (core != null) complete("failed", "Gửi thất bại. Kiểm tra kết nối và tài khoản.");
                    });
                }
            });
            handler.postDelayed(timeout, 15_000);
            message.send();
        } catch (RuntimeException error) {
            complete("failed", "Không tạo được kết nối chat.");
        }
    }


    private void complete(String result, String description) {
        handler.removeCallbacks(timeout);
        if (pending != null) book.markMessage(pending, result);
        pending = null;
        stopCore();
        send.setEnabled(true);
        status.setText(description);
        render(true);
    }

    private void stopCore() {
        Core current = core;
        core = null;
        if (current != null) current.stop();
    }
}

package vn.vietphuong.voip;

import android.app.Activity;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.widget.Button;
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

public class ChatActivity extends Activity {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private PhoneBook book;
    private Core core;
    private EditText recipient;
    private EditText composer;
    private TextView status;
    private LinearLayout messages;
    private ScrollView scroll;
    private Button send;
    private String peer = "";
    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            renderMessages();
            handler.postDelayed(this, 2_000);
        }
    };
    private final Runnable timeout = () -> complete("Không nhận được phản hồi từ tổng đài.");

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        book = new PhoneBook(this);
        LinearLayout screen = new LinearLayout(this);
        screen.setOrientation(LinearLayout.VERTICAL);
        screen.setPadding(dp(18), dp(28), dp(18), dp(18));
        screen.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets safe = insets.getInsets(android.view.WindowInsets.Type.systemBars()
                    | android.view.WindowInsets.Type.displayCutout() | android.view.WindowInsets.Type.ime());
            view.setPadding(safe.left + dp(18), safe.top + dp(12), safe.right + dp(18), safe.bottom + dp(12));
            return insets;
        });
        Button back = new Button(this);
        back.setText("‹ Quay lại");
        back.setOnClickListener(view -> finish());
        screen.addView(back);
        recipient = new EditText(this);
        recipient.setHint("Máy lẻ để chat");
        recipient.setInputType(InputType.TYPE_CLASS_NUMBER);
        screen.addView(recipient);
        Button open = new Button(this);
        open.setText("Mở tin nhắn");
        open.setOnClickListener(view -> selectPeer());
        screen.addView(open);
        scroll = new ScrollView(this);
        messages = new LinearLayout(this);
        messages.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(messages);
        screen.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        composer = new EditText(this);
        composer.setHint("Nhập tin nhắn");
        composer.setMaxLines(3);
        screen.addView(composer);
        send = new Button(this);
        send.setText("Gửi");
        send.setOnClickListener(view -> sendMessage());
        screen.addView(send);
        status = new TextView(this);
        screen.addView(status);
        setContentView(screen);
        String initial = state == null ? getIntent().getStringExtra("peer") : state.getString("peer");
        if (initial != null && initial.matches("[1-9][0-9]{2,5}")) {
            recipient.setText(initial);
            selectPeer();
        }
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putString("peer", peer);
        super.onSaveInstanceState(state);
    }

    @Override protected void onStart() {
        super.onStart();
        handler.post(refresh);
    }

    @Override protected void onStop() {
        handler.removeCallbacks(refresh);
        super.onStop();
    }

    private int dp(int size) {
        return Math.round(size * getResources().getDisplayMetrics().density);
    }

    private boolean selectPeer() {
        String number = recipient.getText().toString().trim();
        if (!number.matches("[1-9][0-9]{2,5}")) {
            status.setText("Nhập số máy lẻ từ 3 đến 6 chữ số.");
            return false;
        }
        if (!peer.equals(number)) messages.removeAllViews();
        peer = number;
        renderMessages();
        return true;
    }

    private void renderMessages() {
        if (peer.isEmpty()) return;
        try (Cursor rows = book.messages(peer)) {
            if (messages.getChildCount() == rows.getCount() && rows.getCount() < 100) return;
            messages.removeAllViews();
            while (rows.moveToNext()) {
                boolean incoming = rows.getInt(0) != 0;
                TextView bubble = new TextView(this);
                bubble.setText(rows.getString(1));
                bubble.setTextSize(16);
                bubble.setTextColor(0xff142333);
                bubble.setBackgroundColor(incoming ? 0xffe3edf6 : 0xffcef5df);
                bubble.setPadding(dp(12), dp(8), dp(12), dp(8));
                LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-2, -2);
                size.gravity = incoming ? Gravity.START : Gravity.END;
                size.setMargins(dp(4), dp(4), dp(4), dp(4));
                messages.addView(bubble, size);
            }
        }
        scroll.post(() -> scroll.fullScroll(ScrollView.FOCUS_DOWN));
    }

    private void sendMessage() {
        if (!selectPeer()) return;
        String body = composer.getText().toString().trim();
        if (body.isEmpty() || body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 1000) {
            status.setText("Nhập tin nhắn tối đa 1.000 byte.");
            return;
        }
        SharedPreferences settings = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        String host = settings.getString("host", "");
        String number = settings.getString("extension", "");
        String password = settings.getString("password", "");
        if (host.isEmpty() || number.isEmpty() || password.isEmpty()) {
            status.setText("Lưu thông tin tài khoản trước khi chat.");
            return;
        }
        String destination = peer;
        send.setEnabled(false);
        status.setText("Đang gửi…");
        try {
            boolean tls = settings.getBoolean("sip_tls", false);
            String route = tls ? ":5061;transport=tls" : ":5060;transport=udp";
            Factory factory = Factory.instance();
            core = factory.createCore(null, null, getApplicationContext());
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
                        book.saveMessage(java.util.UUID.randomUUID().toString(), destination, false, body);
                        if (body.equals(composer.getText().toString().trim())) composer.setText("");
                        renderMessages();
                        complete("Tổng đài đã nhận tin nhắn.");
                    });
                    else if (state == ChatMessage.State.NotDelivered) handler.post(() -> {
                        if (core != null) complete("Gửi thất bại. Kiểm tra kết nối và tài khoản.");
                    });
                }
            });
            handler.postDelayed(timeout, 15_000);
            message.send();
        } catch (RuntimeException error) {
            complete("Không tạo được kết nối chat.");
        }
    }

    private void complete(String result) {
        handler.removeCallbacks(timeout);
        stopCore();
        send.setEnabled(true);
        status.setText(result);
    }

    private void stopCore() {
        Core current = core;
        core = null;
        if (current != null) current.stop();
    }

    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        stopCore();
        book.close();
        super.onDestroy();
    }
}

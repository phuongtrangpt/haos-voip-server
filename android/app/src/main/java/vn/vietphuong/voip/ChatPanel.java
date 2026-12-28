package vn.vietphuong.voip;

import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.widget.PopupMenu;
import com.bumptech.glide.Glide;
import com.bumptech.glide.load.MultiTransformation;
import com.bumptech.glide.load.engine.DiskCacheStrategy;
import com.bumptech.glide.load.resource.bitmap.CenterCrop;
import com.bumptech.glide.load.resource.bitmap.RoundedCorners;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.imageview.ShapeableImageView;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Danh sách đoạn chat và một đoạn chat. Chỉ hiển thị: gửi, nhận và chuyển tệp chạy ở mức ứng dụng. */
final class ChatPanel extends LinearLayout {
    private static final Handler SEND = new Handler(Looper.getMainLooper());
    /** Tiến độ tệp vẽ lại tối đa 5 lần mỗi giây. */
    private static final long FILE_REFRESH_MS = 200;

    private final MainActivity activity;
    private final PhoneBook book;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final LinearLayout messages;
    private final ScrollView scroll;
    private final EditText composer;
    private final TextView status;
    private final TextView title;
    private final TextView back;
    private final LinearLayout entry;
    private String peer = "";
    private boolean active;
    /** Người dùng đang ở cuối đoạn chat (hoặc vừa gửi) nên nội dung mới phải kéo theo. */
    private boolean stickToBottom;
    private String rendered = "";
    private String renderedPeer;
    /** Bong bóng đang hiện, theo mã tin; thứ tự nằm trong khung messages. */
    private final Map<String, Bubble> bubbles = new HashMap<>();
    private final Set<String> changedFiles = new HashSet<>();
    private boolean filesScheduled;
    private final Runnable refresh = () -> render(false);
    private final Runnable refreshFiles = this::renderFiles;
    private final Runnable hold = () -> ChatSender.get(getContext()).hold(this);
    private final ChatEvents.Listener events = new ChatEvents.Listener() {
        @Override public void messagesChanged() {
            handler.removeCallbacks(refresh);
            handler.post(refresh);
        }

        @Override public void fileChanged(String id) {
            changedFiles.add(id);
            if (filesScheduled) return;
            filesScheduled = true;
            handler.postDelayed(refreshFiles, FILE_REFRESH_MS);
        }
    };
    private final BroadcastReceiver incoming = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            handler.removeCallbacks(refresh);
            handler.post(refresh);
        }
    };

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
        // Chỉ tin sự kiện cuộn khi không có layout đang chờ; lúc đang chờ, số đo cũ không nói lên ý người dùng.
        scroll.setOnScrollChangeListener((view, x, y, oldX, oldY) -> {
            if (!layoutPending()) stickToBottom = !peer.isEmpty() && atBottom();
        });
        // Tin mới, ảnh tải xong hay bàn phím mở đều đổi bố cục: đang bám đáy thì cuộn ngay khi có số đo mới.
        OnLayoutChangeListener follow = (view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) ->
                followBottom();
        messages.addOnLayoutChangeListener(follow);
        scroll.addOnLayoutChangeListener(follow);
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
        composer.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {
            }

            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {
            }

            @Override public void afterTextChanged(Editable text) {
                // Kết nối nghỉ lâu thì nối lại ngay từ lúc bắt đầu gõ, không đợi bấm Gửi.
                if (text.length() > 0 && active && !peer.isEmpty()) ChatSender.get(activity).warm();
            }
        });
        ImageButton attach = new ImageButton(activity);
        attach.setImageResource(R.drawable.ic_attach);
        attach.setImageTintList(ColorStateList.valueOf(color(R.color.app_on_surface)));
        attach.setContentDescription("Đính kèm");
        attach.setBackground(shape(color(R.color.app_surface_variant), 18));
        attach.setOnClickListener(this::chooseAttachment);
        LayoutParams attachSize = new LayoutParams(dp(48), dp(48));
        attachSize.rightMargin = dp(8);
        entry.addView(attach, attachSize);
        entry.addView(composer, new LayoutParams(0, -2, 1));
        TextView send = button("Gửi", color(R.color.app_primary), color(R.color.app_on_primary));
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
        updatePresence();
    }

    boolean backToThreads() {
        if (peer.isEmpty()) return false;
        peer = "";
        status.setText("");
        render(true);
        updatePresence();
        return true;
    }

    /** Đoạn chat đang hiện thì giữ kết nối SIP và không báo thông báo cho nó; rời ra thì thả. */
    private void updatePresence() {
        boolean showing = active && !peer.isEmpty();
        ChatInbox.setVisiblePeer(activity, showing ? peer : null);
        handler.removeCallbacks(hold);
        // Vẽ xong đoạn chat rồi mới tạo Core, để mở chat không bị khựng.
        if (showing) handler.postDelayed(hold, 50);
        else ChatSender.get(activity).release(this);
    }

    void setActive(boolean active) {
        if (this.active == active) return;
        this.active = active;
        if (active) {
            androidx.core.content.ContextCompat.registerReceiver(activity, incoming,
                    new IntentFilter(ChatInbox.CHAT_STORED), androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED);
            // Vẽ sau khi khung chat đã gắn vào cửa sổ để tin đang xem được đánh dấu đã đọc.
            ChatEvents.add(events);
            handler.post(refresh);
        } else {
            activity.unregisterReceiver(incoming);
            ChatEvents.remove(events);
            handler.removeCallbacks(refresh);
            handler.removeCallbacks(refreshFiles);
            filesScheduled = false;
        }
        updatePresence();
    }

    void close() {
        setActive(false);
        handler.removeCallbacksAndMessages(null);
    }

    /**
     * Chọn người nhận từ danh bạ: có ảnh, tên và số, tìm được theo tên hoặc số. Số lạ hợp lệ không có trong danh bạ
     * hiện một dòng riêng, phải chạm mới mở; bấm Enter không tự chọn ai.
     */
    private void selectRecipient() {
        String own = activity.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE).getString("extension", "");
        List<PhoneBook.Contact> all = book.contacts();

        LinearLayout panel = new LinearLayout(activity);
        panel.setOrientation(VERTICAL);
        panel.setPadding(dp(8), dp(4), dp(8), 0);
        EditText search = new EditText(activity);
        search.setHint("Tìm theo tên hoặc số máy lẻ");
        search.setSingleLine(true);
        search.setInputType(InputType.TYPE_CLASS_TEXT);
        search.setImeOptions(EditorInfo.IME_ACTION_DONE);
        search.setTextColor(color(R.color.app_on_surface));
        search.setHintTextColor(color(R.color.app_on_surface_variant));
        search.setPadding(dp(12), dp(9), dp(12), dp(9));
        search.setBackground(shape(color(R.color.app_surface_variant), 20));
        panel.addView(search, new LayoutParams(-1, -2));

        LinearLayout rows = new LinearLayout(activity);
        rows.setOrientation(VERTICAL);
        ScrollView list = new ScrollView(activity);
        list.addView(rows);
        // Chiều cao cố định theo màn hình: danh sách dài vẫn cuộn, bàn phím mở trên màn hình thấp vẫn còn chỗ.
        int height = Math.max(dp(160), Math.round(activity.getResources().getDisplayMetrics().heightPixels * 0.36f));
        panel.addView(list, new LayoutParams(-1, height));

        AlertDialog dialog = new MaterialAlertDialogBuilder(activity).setTitle("Tin nhắn mới")
                .setView(panel).setNegativeButton("Hủy", null).create();
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {
            }

            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {
                fillRecipients(rows, dialog, all, own, text.toString());
            }

            @Override public void afterTextChanged(Editable text) {
            }
        });
        fillRecipients(rows, dialog, all, own, "");
        dialog.show();
    }

    /** Vẽ lại danh sách người nhận theo chữ đang gõ. */
    private void fillRecipients(LinearLayout rows, AlertDialog dialog, List<PhoneBook.Contact> all, String own,
                                String query) {
        rows.removeAllViews();
        List<PhoneBook.Contact> shown = RecipientRules.visible(all, own, query);
        boolean stranger = RecipientRules.strangerRow(all, own, query);
        if (stranger) {
            String number = query.trim();
            rows.addView(recipientRow("Máy lẻ " + number, number, "", "Không có trong danh bạ. Chạm để nhắn",
                    dialog, number));
        }
        for (PhoneBook.Contact contact : shown) {
            rows.addView(recipientRow(contact.name, contact.number, contact.avatar, "", dialog, contact.number));
        }
        if (shown.isEmpty() && !stranger) {
            String words = RecipientRules.visible(all, own, "").isEmpty()
                    ? "Danh bạ chưa có liên hệ nào. Có thể nhập đủ số máy lẻ (3 đến 6 chữ số) để nhắn."
                    : "Không tìm thấy \"" + query.trim() + "\" trong danh bạ.";
            TextView empty = text(words, 16, color(R.color.app_on_surface_variant));
            empty.setPadding(dp(12), dp(18), dp(12), dp(18));
            rows.addView(empty);
        }
    }

    /** Một dòng người nhận: ảnh (hoặc chữ cái đầu), tên, số máy lẻ. Chạm vào mới đóng hộp thoại và mở chat. */
    private View recipientRow(String name, String number, String avatar, String note, AlertDialog dialog,
                              String target) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(64));
        row.setPadding(dp(10), dp(8), dp(10), dp(8));
        TypedValue ripple = new TypedValue();
        activity.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, ripple, true);
        row.setBackgroundResource(ripple.resourceId);

        FrameLayout avatarView = new FrameLayout(activity);
        TextView initial = new TextView(activity);
        String trimmed = name.trim();
        initial.setText(trimmed.isEmpty() ? "?" : new String(Character.toChars(Character.toUpperCase(trimmed.codePointAt(0)))));
        initial.setGravity(Gravity.CENTER);
        initial.setTextSize(20);
        initial.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        initial.setTextColor(color(R.color.app_on_primary_container));
        initial.setBackground(shape(color(R.color.app_primary_container), 24));
        initial.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        avatarView.addView(initial, new LayoutParams(-1, -1));
        if (!avatar.isEmpty()) {
            ShapeableImageView photo = new ShapeableImageView(activity);
            photo.setShapeAppearanceModel(photo.getShapeAppearanceModel().withCornerSize(dp(24)));
            photo.setScaleType(ImageView.ScaleType.CENTER_CROP);
            photo.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            Glide.with(photo).load(Uri.parse(avatar)).centerCrop().dontAnimate().into(photo);
            avatarView.addView(photo, new LayoutParams(-1, -1));
        }
        row.addView(avatarView, new LayoutParams(dp(48), dp(48)));

        LinearLayout labels = new LinearLayout(activity);
        labels.setOrientation(VERTICAL);
        labels.setPadding(dp(12), 0, dp(4), 0);
        TextView nameView = text(name, 18, color(R.color.app_on_surface));
        nameView.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        nameView.setMaxLines(1);
        nameView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        nameView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        labels.addView(nameView);
        TextView sub = text(note.isEmpty() ? "Máy lẻ " + number : note, 14, color(R.color.app_on_surface_variant));
        sub.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        labels.addView(sub);
        row.addView(labels, new LayoutParams(0, -2, 1));

        // Trợ năng: đọc được tên và số; dòng số lạ đọc thêm lời giải thích.
        row.setContentDescription(note.isEmpty() ? name + ", máy lẻ " + number : name + ". " + note);
        row.setOnClickListener(view -> {
            dialog.dismiss();
            openConversation(target);
        });
        LayoutParams size = new LayoutParams(-1, -2);
        size.bottomMargin = dp(6);
        row.setLayoutParams(size);
        return row;
    }

    /** force: cuộn xuống tin mới nhất (vừa mở đoạn chat hoặc chính người dùng vừa gửi). */
    private void render(boolean force) {
        boolean threads = peer.isEmpty();
        back.setVisibility(threads ? View.GONE : View.VISIBLE);
        entry.setVisibility(threads ? View.GONE : View.VISIBLE);
        title.setText(threads ? "Tin nhắn" : contactName(peer));
        if (!peer.equals(renderedPeer)) {
            renderedPeer = peer;
            rendered = "";
            bubbles.clear();
            messages.removeAllViews();
        }
        if (threads) {
            stickToBottom = false;
            renderThreads(force);
            return;
        }
        if (isShown()) ChatReads.markRead(activity, peer);
        if (force) stickToBottom = true;
        renderMessages();
        // Không có gì đổi bố cục thì sẽ không có sự kiện layout, phải cuộn ngay.
        if (!layoutPending()) followBottom();
    }

    private boolean layoutPending() {
        return scroll.isLayoutRequested() || messages.isLayoutRequested();
    }

    /** Dùng scrollTo thay cho fullScroll, vì fullScroll có thể lấy mất con trỏ của ô nhập. */
    private void followBottom() {
        if (stickToBottom) scroll.scrollTo(0, Math.max(0, messages.getHeight() - scroll.getHeight()));
    }

    private boolean atBottom() {
        return messages.getHeight() - scroll.getHeight() - scroll.getScrollY() < dp(48);
    }

    private void addEmpty(String words) {
        TextView empty = text(words, 16, color(R.color.app_on_surface_variant));
        empty.setPadding(dp(12), dp(18), dp(12), dp(18));
        messages.addView(empty);
    }

    private void renderThreads(boolean force) {
        try (Cursor rows = book.threads()) {
            StringBuilder signature = new StringBuilder("#").append(rows.getCount());
            while (rows.moveToNext()) signature.append(':').append(rows.getString(3)).append(rows.getString(1));
            String latest = signature.toString();
            if (!force && latest.equals(rendered)) return;
            rendered = latest;
            messages.removeAllViews();
            if (rows.getCount() == 0) addEmpty("Chưa có đoạn chat");
            rows.moveToPosition(-1);
            while (rows.moveToNext()) addThread(rows.getString(0), rows.getString(1), rows.getLong(2));
        }
        if (force) scroll.scrollTo(0, 0);
    }

    /** Đối chiếu danh sách tin với các bong bóng đang có: chỉ thêm, bỏ hoặc sửa phần thay đổi. */
    private void renderMessages() {
        try (Cursor rows = book.messages(peer)) {
            Map<String, PhoneBook.FileEntry> files = book.files(peer);
            Set<String> wanted = new HashSet<>();
            while (rows.moveToNext()) wanted.add(rows.getString(4));
            int removedAbove = 0;
            for (int i = messages.getChildCount() - 1; i >= 0; i--) {
                View view = messages.getChildAt(i);
                Object id = view.getTag();
                if (id != null && wanted.contains(id)) continue;
                // Bỏ tin cũ nhất phía trên thì phải kéo vị trí cuộn theo để chỗ đang đọc không nhảy.
                if (id != null && view.getBottom() <= scroll.getScrollY()) {
                    LayoutParams size = (LayoutParams) view.getLayoutParams();
                    removedAbove += view.getHeight() + size.topMargin + size.bottomMargin;
                }
                messages.removeViewAt(i);
                if (id != null) bubbles.remove(id);
            }
            if (removedAbove > 0) scroll.scrollBy(0, -removedAbove);
            if (rows.getCount() == 0) {
                addEmpty("Chưa có tin nhắn");
                return;
            }
            rows.moveToPosition(-1);
            for (int at = 0; rows.moveToNext(); at++) {
                String id = rows.getString(4);
                Bubble bubble = bubbles.get(id);
                if (bubble == null) {
                    bubble = new Bubble(id, rows.getInt(0) != 0, rows.getLong(2));
                    bubbles.put(id, bubble);
                    messages.addView(bubble.view, at, bubble.size());
                } else if (messages.getChildAt(at) != bubble.view) {
                    messages.removeView(bubble.view);
                    messages.addView(bubble.view, at, bubble.size());
                }
                bubble.show(rows.getString(1), rows.getString(3), files.get(id));
            }
        }
    }

    /** Chỉ vẽ lại các tệp vừa đổi, không đụng tới các bong bóng khác. */
    private void renderFiles() {
        filesScheduled = false;
        for (String id : changedFiles) {
            Bubble bubble = bubbles.get(id);
            PhoneBook.FileEntry entry = bubble == null ? null : book.file(id);
            if (entry != null) bubble.show("", "", entry);
        }
        changedFiles.clear();
    }

    /** Một tin trong đoạn chat: chữ, hoặc ảnh/tệp kèm tiến độ. */
    private final class Bubble {
        final LinearLayout view = new LinearLayout(activity);
        private final String id;
        private final boolean incoming;
        private final int ink;
        private final String time;
        private TextView words;
        private TextView stamp;
        private ImageView photo;
        private TextView progressText;
        private LinearProgressIndicator bar;
        private String shown;
        private String shownPhoto = "";
        private PhoneBook.FileEntry file;

        Bubble(String id, boolean incoming, long time) {
            this.id = id;
            this.incoming = incoming;
            this.time = android.text.format.DateFormat.format("dd/MM HH:mm", time).toString();
            ink = color(incoming ? R.color.app_on_surface : R.color.app_on_primary_container);
            view.setTag(id);
            view.setOrientation(VERTICAL);
            view.setBackground(shape(color(incoming
                    ? R.color.app_surface_variant : R.color.app_primary_container), 20));
            view.setPadding(dp(13), dp(9), dp(13), dp(7));
        }

        LayoutParams size() {
            LayoutParams size = new LayoutParams(-2, -2);
            size.gravity = incoming ? Gravity.START : Gravity.END;
            size.setMargins(dp(3), dp(5), dp(3), dp(5));
            return size;
        }

        void show(String body, String result, PhoneBook.FileEntry entry) {
            String latest = entry == null ? result + '|' + body
                    : entry.state + '|' + entry.doneChunks + '|' + entry.detail + '|' + entry.name + '|' + entry.size
                    + '|' + entry.path + '|' + entry.offers;
            if (latest.equals(shown)) return;
            shown = latest;
            if (words == null) {
                words = text("", 17, ink);
                words.setMaxWidth(dp(280));
                view.addView(words);
                stamp = text("", 12, ink);
                view.addView(stamp);
            }
            if (entry != null) {
                showFile(entry);
                return;
            }
            words.setText(body);
            String suffix = "";
            if (!incoming && "failed".equals(result)) suffix = " · Gửi thất bại";
            else if (!incoming && "pending".equals(result)) suffix = " · ◷ Đang gửi";
            else if (!incoming && !"sent".equals(result)) suffix = " · Chưa xác nhận";
            stamp.setText(time + suffix);
        }

        private void showFile(PhoneBook.FileEntry entry) {
            boolean first = file == null;
            file = entry;
            if (first) {
                photo = new ImageView(activity);
                photo.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
                view.addView(photo, 0, new LayoutParams(dp(220), dp(220)));
                progressText = text("", 14, ink);
                view.addView(progressText, 2);
                bar = new LinearProgressIndicator(activity);
                bar.setIndicatorColor(color(R.color.app_primary));
                bar.setTrackColor(color(R.color.app_surface));
                LayoutParams barSize = new LayoutParams(dp(220), -2);
                barSize.setMargins(0, dp(6), 0, dp(6));
                view.addView(bar, 3, barSize);
                view.setOnClickListener(clicked -> openFile(file));
                view.setOnLongClickListener(clicked -> {
                    fileMenu(id);
                    return true;
                });
                stamp.setText(time);
            }
            boolean preview = FileOffer.isImage(entry.mime) && !entry.path.isEmpty();
            photo.setVisibility(preview ? VISIBLE : GONE);
            words.setVisibility(preview ? GONE : VISIBLE);
            if (preview && !entry.path.equals(shownPhoto) && !activity.isDestroyed()) {
                shownPhoto = entry.path;
                // Không để lại bản thu nhỏ trong bộ nhớ đệm trên đĩa sau khi người dùng xóa ảnh.
                Glide.with(activity).asBitmap().load(new File(entry.path)).diskCacheStrategy(DiskCacheStrategy.NONE)
                        .transform(new MultiTransformation<>(new CenterCrop(), new RoundedCorners(dp(14))))
                        .into(photo);
            }
            String name = FileOffer.label(entry.name, entry.mime);
            if (entry.size > 0) name += " · " + FileOffer.sizeText(entry.size);
            words.setText(name);
            int percent = entry.size > 0 && FileCrypto.validSize(entry.size)
                    ? Math.min(100, entry.doneChunks * 100 / FileCrypto.chunks(entry.size)) : 0;
            String progress = fileStatus(entry, percent);
            progressText.setText(progress);
            progressText.setVisibility(progress.isEmpty() ? GONE : VISIBLE);
            boolean moving = FileTransfers.ACTIVE.equals(entry.state) || FileTransfers.PAUSED.equals(entry.state);
            bar.setVisibility(moving ? VISIBLE : GONE);
            if (moving) bar.setProgressCompat(percent, false);
            view.setContentDescription(name + (progress.isEmpty() ? "" : ", " + progress) + ", " + time);
        }
    }

    private static String fileStatus(PhoneBook.FileEntry entry, int percent) {
        switch (entry.state) {
            case FileTransfers.PREPARING: return "Đang chuẩn bị…";
            case FileTransfers.QUEUED: return entry.incoming ? "Đang chờ nhận…" : "Đang chờ gửi…";
            case FileTransfers.ACTIVE: return (entry.incoming ? "Đang nhận " : "Đang gửi ") + percent + "%";
            case FileTransfers.PAUSED: return "Tạm dừng khi đang gọi";
            case FileTransfers.METERED: return "Tải về · đang dùng mạng di động";
            case FileTransfers.DONE: return entry.incoming ? "" : "Đã nhận";
            case FileTransfers.WAITING:
                if (entry.incoming) return "Chờ máy kia gửi tiếp · Bấm để thử lại";
                return entry.offers == 0 ? "Chưa gửi được · Bấm để thử lại" : "Chờ máy kia mở để nhận";
            default:
                return "Lỗi: " + entry.detail + (entry.incoming || !entry.path.isEmpty() ? " · Bấm để thử lại" : "");
        }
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

    private String contactName(String number) {
        return book.nameOf(number);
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
        // Chữ gõ tay không bao giờ được thành tin điều khiển của ứng dụng.
        String body = FileOffer.defuse(composer.getText().toString().trim());
        if (body.isEmpty() || FileOffer.bytes(body) > FileOffer.MAX_BODY) {
            status.setText("Nhập tin nhắn tối đa 1.000 byte.");
            return;
        }
        SharedPreferences settings = activity.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
        String host = settings.getString("host", "");
        if (host.isEmpty() || settings.getString("extension", "").isEmpty()
                || settings.getString("password", "").isEmpty()) {
            status.setText("Lưu thông tin tài khoản trước khi chat.");
            return;
        }
        String blocked = NetworkStatus.blockReason(activity, host, settings.getBoolean("sip_tls", false));
        if (blocked != null) {
            status.setText(blocked);
            return;
        }
        long started = SystemClock.elapsedRealtime();
        String id = java.util.UUID.randomUUID().toString().replace("-", "");
        if (!book.saveMessage(id, peer, false, body, "pending")) {
            status.setText("Không lưu được tin nhắn trên thiết bị.");
            return;
        }
        composer.setText("");
        status.setText("");
        render(true);
        ChatSender.trace(id, "local_render", started);
        String destination = peer;
        ChatSender sender = ChatSender.get(activity);
        // Cho tin kịp hiện một khung hình. Dùng handler của ứng dụng vì tin phải đi cả khi khung chat vừa đóng.
        SEND.postDelayed(() -> sender.send(id, destination, body, started), 16);
    }

    private void chooseAttachment(View anchor) {
        if (DeviceSync.config(activity) == null) {
            status.setText("Thiết lập Đồng bộ danh bạ trong Cài đặt để gửi ảnh và tệp.");
            return;
        }
        String destination = peer;
        PopupMenu menu = new PopupMenu(activity, anchor);
        menu.getMenu().add("Ảnh").setOnMenuItemClickListener(item -> {
            activity.pickAttachment(destination, true);
            return true;
        });
        menu.getMenu().add("Tệp").setOnMenuItemClickListener(item -> {
            activity.pickAttachment(destination, false);
            return true;
        });
        menu.show();
    }

    private void openFile(PhoneBook.FileEntry entry) {
        boolean ready = !entry.path.isEmpty();
        boolean finished = FileTransfers.DONE.equals(entry.state);
        if (FileTransfers.PREPARING.equals(entry.state)) return;
        if (ready && (finished || FileTransfers.ACTIVE.equals(entry.state)
                || FileTransfers.PAUSED.equals(entry.state))) {
            try {
                activity.startActivity(FileStore.viewIntent(activity, entry));
            } catch (ActivityNotFoundException error) {
                toast("Không có ứng dụng mở được loại tệp này.");
            } catch (IllegalArgumentException | SecurityException error) {
                toast("Không mở được tệp.");
            }
        } else if (!entry.incoming && !ready) {
            toast("Hãy chọn lại tệp.");
        } else {
            FileTransfers.retry(activity, entry);
        }
    }

    private void fileMenu(String id) {
        PhoneBook.FileEntry entry = book.file(id);
        if (entry == null) return;
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        if (!entry.path.isEmpty()) {
            labels.add("Lưu vào máy");
            actions.add(() -> saveFile(entry));
            labels.add("Chia sẻ");
            actions.add(() -> {
                try {
                    activity.startActivity(FileStore.sendIntent(activity, entry));
                } catch (ActivityNotFoundException | IllegalArgumentException error) {
                    toast("Không chia sẻ được tệp.");
                }
            });
        }
        labels.add("Xóa khỏi máy này");
        actions.add(() -> FileTransfers.delete(activity, id));
        new MaterialAlertDialogBuilder(activity).setTitle(entry.name)
                .setItems(labels.toArray(new String[0]), (dialog, which) -> actions.get(which).run()).show();
    }

    private void saveFile(PhoneBook.FileEntry entry) {
        Context app = activity.getApplicationContext();
        FileTransfers.LIGHT.execute(() -> {
            String message;
            try {
                message = "Đã lưu vào " + FileStore.saveToDevice(app, entry);
            } catch (IOException error) {
                message = "Không lưu được tệp vào máy.";
            }
            String shown = message;
            SEND.post(() -> Toast.makeText(app, shown, Toast.LENGTH_LONG).show());
        });
    }

    private void toast(String message) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
    }
}

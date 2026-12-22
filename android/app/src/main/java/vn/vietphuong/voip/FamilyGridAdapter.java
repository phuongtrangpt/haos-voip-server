package vn.vietphuong.voip;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;
import com.bumptech.glide.Glide;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.imageview.ShapeableImageView;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

final class FamilyGridAdapter extends RecyclerView.Adapter<FamilyGridAdapter.Card> {
    /** Đủ chỗ cho avatar, tên, trạng thái và nút gọi; lưới nhiều ô thì cuộn. */
    private static final int MIN_ROW_DP = 196;
    private final List<PhoneBook.Contact> contacts;
    private final int columns;
    private final int rows;
    private final Consumer<String> call;
    private int viewport;
    private Map<String, String> presence = Collections.emptyMap();
    private boolean stale;

    FamilyGridAdapter(List<PhoneBook.Contact> contacts, int capacity, Consumer<String> call) {
        this.contacts = contacts;
        columns = capacity == 12 ? 3 : 2;
        rows = capacity / columns;
        this.call = call;
    }

    static int autoCapacity(int contacts) {
        if (contacts <= 4) return 4;
        if (contacts <= 6) return 6;
        return contacts <= 8 ? 8 : 12;
    }

    int columns() {
        return columns;
    }

    void setViewport(int height) {
        if (height <= 0 || height == viewport) return;
        viewport = height;
        notifyItemRangeChanged(0, getItemCount());
    }

    /** Danh sách rỗng nghĩa là chưa biết trạng thái: không hiển thị đèn. */
    void setPresence(Map<String, String> statuses, boolean isStale) {
        if (presence.equals(statuses) && stale == isStale) return;
        presence = statuses;
        stale = isStale;
        notifyItemRangeChanged(0, getItemCount(), "presence");
    }

    @Override public int getItemCount() {
        return contacts.size();
    }

    @NonNull @Override public Card onCreateViewHolder(@NonNull ViewGroup parent, int type) {
        return new Card(LayoutInflater.from(parent.getContext()).inflate(R.layout.item_family_card, parent, false));
    }

    @Override public void onBindViewHolder(@NonNull Card item, int position, @NonNull List<Object> payloads) {
        if (payloads.isEmpty()) onBindViewHolder(item, position);
        else bindPresence(item, contacts.get(position));
    }

    @Override public void onBindViewHolder(@NonNull Card item, int position) {
        Context context = item.itemView.getContext();
        ViewGroup.MarginLayoutParams size = (ViewGroup.MarginLayoutParams) item.card.getLayoutParams();
        int row = (position / columns) % rows;
        int rowHeight = viewport == 0 ? 0 : viewport / rows + (row < viewport % rows ? 1 : 0);
        size.height = Math.max(dp(context, MIN_ROW_DP), rowHeight) - size.topMargin - size.bottomMargin;
        item.card.setLayoutParams(size);

        PhoneBook.Contact contact = contacts.get(position);
        item.name.setTextSize(columns == 3 ? 16 : 19);
        item.name.setText(contact.name);
        String name = contact.name.trim();
        item.initial.setText(name.isEmpty() ? "?" :
                new String(Character.toChars(Character.toUpperCase(name.codePointAt(0)))));
        GradientDrawable circle = new GradientDrawable();
        circle.setCornerRadius(dp(context, 18));
        circle.setColor(context.getColor(R.color.app_primary_container));
        item.initial.setBackground(circle);
        item.photo.setShapeAppearanceModel(item.photo.getShapeAppearanceModel().withCornerSize(dp(context, 18)));
        Glide.with(item.photo).clear(item.photo);
        item.photo.setImageDrawable(null);
        item.photo.setVisibility(contact.avatar.isEmpty() ? View.INVISIBLE : View.VISIBLE);
        if (!contact.avatar.isEmpty()) {
            Glide.with(item.photo).load(Uri.parse(contact.avatar)).centerCrop().dontAnimate().into(item.photo);
        }
        item.card.setOnClickListener(view -> call.accept(contact.number));
        item.button.setOnClickListener(view -> call.accept(contact.number));
        bindPresence(item, contact);
    }

    private void bindPresence(Card item, PhoneBook.Contact contact) {
        Context context = item.itemView.getContext();
        PresenceLight light = PresenceLight.of(presence.get(contact.number));
        String description = "Gọi " + contact.name + ", máy lẻ " + contact.number;
        if (light == null) {
            item.presence.setVisibility(View.GONE);
        } else {
            item.presence.setVisibility(View.VISIBLE);
            item.presence.setText(light.label);
            GradientDrawable dot = new GradientDrawable();
            dot.setShape(GradientDrawable.OVAL);
            dot.setColor(context.getColor(light.color));
            dot.setAlpha(stale ? 90 : 255);
            dot.setBounds(0, 0, dp(context, 12), dp(context, 12));
            item.presence.setCompoundDrawablesRelative(dot, null, null, null);
            description += ", " + light.label + (stale ? " (có thể đã cũ)" : "");
        }
        item.card.setContentDescription(description);
    }

    @Override public void onViewRecycled(@NonNull Card item) {
        Glide.with(item.photo).clear(item.photo);
        super.onViewRecycled(item);
    }

    private static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    static final class Card extends RecyclerView.ViewHolder {
        final MaterialCardView card;
        final ShapeableImageView photo;
        final TextView initial;
        final TextView name;
        final TextView presence;
        final View button;

        Card(View item) {
            super(item);
            card = (MaterialCardView) item;
            photo = item.findViewById(R.id.family_photo);
            initial = item.findViewById(R.id.family_initial);
            name = item.findViewById(R.id.family_name);
            presence = item.findViewById(R.id.family_presence);
            button = item.findViewById(R.id.family_call);
        }
    }
}

package vn.vietphuong.voip;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.view.ContextThemeWrapper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;
import com.bumptech.glide.Glide;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.imageview.ShapeableImageView;
import java.util.List;
import java.util.function.Consumer;

final class FamilyGridAdapter extends RecyclerView.Adapter<FamilyGridAdapter.Card> {
    private static final int[] PASTELS = {0xffe5defc, 0xffd6f1e5, 0xfff8dfeb, 0xffdceaff};
    private static final int[] PORTRAITS = {0xff7358b7, 0xff397961, 0xffa34c74, 0xff496ca3};
    private final List<PhoneBook.Contact> contacts;
    private final int columns;
    private final int rows;
    private final Consumer<String> call;
    private final Runnable add;
    private int viewport;

    FamilyGridAdapter(List<PhoneBook.Contact> contacts, int capacity, Consumer<String> call, Runnable add) {
        this.contacts = contacts;
        columns = capacity == 12 ? 3 : 2;
        rows = capacity / columns;
        this.call = call;
        this.add = add;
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

    @Override public int getItemCount() {
        return Math.max(contacts.size(), rows * columns);
    }

    @NonNull @Override public Card onCreateViewHolder(@NonNull ViewGroup parent, int type) {
        Context theme = new ContextThemeWrapper(parent.getContext(),
                com.google.android.material.R.style.Theme_Material3_DayNight_NoActionBar);
        View view = LayoutInflater.from(theme).inflate(R.layout.item_family_card, parent, false);
        return new Card(view);
    }

    @Override public void onBindViewHolder(@NonNull Card item, int position) {
        Context context = item.itemView.getContext();
        int row = (position / columns) % rows;
        ViewGroup.MarginLayoutParams size = (ViewGroup.MarginLayoutParams) item.card.getLayoutParams();
        int rowHeight = viewport == 0 ? dp(context, 110) : viewport / rows + (row < viewport % rows ? 1 : 0);
        size.height = Math.max(1, rowHeight - size.topMargin - size.bottomMargin);
        item.card.setLayoutParams(size);

        ViewGroup.LayoutParams portraitSize = item.portrait.getLayoutParams();
        int ideal = rows == 2 ? 72 : rows == 3 ? 64 : 56;
        portraitSize.width = portraitSize.height =
                Math.max(dp(context, 17), Math.min(dp(context, ideal), size.height - dp(context, 48)));
        item.portrait.setLayoutParams(portraitSize);
        item.name.setTextSize(columns == 3 ? 15 : 16);

        Glide.with(item.photo).clear(item.photo);
        item.photo.setImageDrawable(null);
        int palette = position % PASTELS.length;
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(PORTRAITS[palette]);
        item.initial.setBackground(circle);
        if (position >= contacts.size()) {
            boolean addCard = position == contacts.size();
            item.card.setCardBackgroundColor(addCard ? 0xff2d415d : 0xff1b2a40);
            item.portrait.setVisibility(addCard ? View.VISIBLE : View.INVISIBLE);
            item.initial.setText(addCard ? "+" : "");
            item.name.setTextColor(0xffd5e3f6);
            item.name.setText(addCard ? "Thêm thành viên" : "");
            item.number.setText("");
            item.card.setContentDescription(addCard ? "Thêm thành viên" : null);
            item.card.setOnClickListener(addCard ? view -> add.run() : null);
            item.card.setClickable(addCard);
            item.card.setImportantForAccessibility(addCard ? View.IMPORTANT_FOR_ACCESSIBILITY_YES
                    : View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            return;
        }

        PhoneBook.Contact contact = contacts.get(position);
        item.card.setCardBackgroundColor(PASTELS[palette]);
        item.card.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        item.portrait.setVisibility(View.VISIBLE);
        item.name.setTextColor(0xff20324c);
        item.name.setText(contact.name);
        item.number.setText("Máy lẻ " + contact.number);
        String name = contact.name.trim();
        item.initial.setText(name.isEmpty() ? "?" :
                new String(Character.toChars(Character.toUpperCase(name.codePointAt(0)))));
        if (!contact.avatar.isEmpty()) {
            Glide.with(item.photo).load(Uri.parse(contact.avatar)).centerCrop()
                    .override(portraitSize.width, portraitSize.height).into(item.photo);
        }
        item.card.setContentDescription("Gọi " + contact.name + ", máy lẻ " + contact.number);
        item.card.setOnClickListener(view -> call.accept(contact.number));
        item.card.setClickable(true);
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
        final FrameLayout portrait;
        final ShapeableImageView photo;
        final TextView initial;
        final TextView name;
        final TextView number;

        Card(View item) {
            super(item);
            card = (MaterialCardView) item;
            portrait = item.findViewById(R.id.family_portrait);
            photo = item.findViewById(R.id.family_photo);
            initial = item.findViewById(R.id.family_initial);
            name = item.findViewById(R.id.family_name);
            number = item.findViewById(R.id.family_number);
        }
    }
}

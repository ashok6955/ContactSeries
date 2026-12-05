package com.nityam.contactseries;

import android.content.res.ColorStateList;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.List;

public class ContactsAdapter extends RecyclerView.Adapter<ContactsAdapter.VH> {
    public interface Listener {
        void onSelectionChanged();
        void onSingleEdit(ContactItem item);
    }

    private final List<ContactItem> visibleList = new ArrayList<>();
    private final Listener listener;
    private String activeMode = ContactRepository.CAT_SERIES;

    public ContactsAdapter(Listener listener) {
        this.listener = listener;
    }

    public void setActiveMode(String mode) {
        this.activeMode = mode;
        notifyDataSetChanged();
    }

    public void setItems(List<ContactItem> items) {
        visibleList.clear();
        visibleList.addAll(items);
        notifyDataSetChanged();
    }

    public List<ContactItem> getVisibleItems() {
        return visibleList;
    }

    @NonNull
    @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View v = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_contact, parent, false);
        return new VH(v);
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int position) {
        ContactItem item = visibleList.get(position);
        h.tvName.setText(item.displayName.isEmpty() ? "(नाम खाली)" : item.displayName);
        if (item.isFraud()) {
            h.tvName.setTextColor(0xFFF87171);
        } else if (item.isGroup()) {
            h.tvName.setTextColor(0xFF38BDF8);
        } else if (item.isSeries()) {
            h.tvName.setTextColor(0xFF4ADE80);
        } else {
            h.tvName.setTextColor(0xFFF1F5F9);
        }

        if (!item.previousName.isEmpty()) {
            h.tvPhone.setText(item.phone + "  •  पहले: " + item.previousName);
        } else {
            h.tvPhone.setText(item.phone);
        }

        h.cbSelect.setOnCheckedChangeListener(null);
        h.cbSelect.setChecked(item.selected);
        h.cbSelect.setOnCheckedChangeListener((btn, checked) -> {
            item.selected = checked;
            listener.onSelectionChanged();
        });

        h.itemView.setOnClickListener(v -> {
            item.selected = !item.selected;
            h.cbSelect.setChecked(item.selected);
            listener.onSelectionChanged();
        });

        boolean alreadyInMode =
                (ContactRepository.CAT_SERIES.equals(activeMode) && item.isSeries())
                        || (ContactRepository.CAT_FRAUD.equals(activeMode) && item.isFraud())
                        || (ContactRepository.CAT_GROUP.equals(activeMode) && item.isGroup());

        if (alreadyInMode) {
            h.btnSingleEdit.setText("Done ✓");
            h.btnSingleEdit.setBackgroundTintList(ColorStateList.valueOf(0xFF16A34A));
        } else if (ContactRepository.CAT_FRAUD.equals(activeMode)) {
            h.btnSingleEdit.setText("Fraud");
            h.btnSingleEdit.setBackgroundTintList(ColorStateList.valueOf(0xFFDC2626));
        } else if (ContactRepository.CAT_GROUP.equals(activeMode)) {
            h.btnSingleEdit.setText("Group");
            h.btnSingleEdit.setBackgroundTintList(ColorStateList.valueOf(0xFF0284C7));
        } else {
            h.btnSingleEdit.setText("Normal");
            h.btnSingleEdit.setBackgroundTintList(ColorStateList.valueOf(0xFF16A34A));
        }
        h.btnSingleEdit.setOnClickListener(v -> listener.onSingleEdit(item));
    }

    @Override
    public int getItemCount() {
        return visibleList.size();
    }

    static class VH extends RecyclerView.ViewHolder {
        CheckBox cbSelect;
        TextView tvName, tvPhone;
        Button btnSingleEdit;

        VH(@NonNull View v) {
            super(v);
            cbSelect = v.findViewById(R.id.cbSelect);
            tvName = v.findViewById(R.id.tvName);
            tvPhone = v.findViewById(R.id.tvPhone);
            btnSingleEdit = v.findViewById(R.id.btnSingleEdit);
        }
    }
}

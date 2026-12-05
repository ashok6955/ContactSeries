package com.nityam.contactseries;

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

public class HistoryAdapter extends RecyclerView.Adapter<HistoryAdapter.VH> {
    public interface Listener {
        void onSelectionChanged();
        void onSingleUndo(ContactRepository.HistoryEntry entry);
    }

    private final List<ContactRepository.HistoryEntry> visible = new ArrayList<>();
    private final Listener listener;

    public HistoryAdapter(Listener listener) {
        this.listener = listener;
    }

    public void setItems(List<ContactRepository.HistoryEntry> items) {
        visible.clear();
        visible.addAll(items);
        notifyDataSetChanged();
    }

    public List<ContactRepository.HistoryEntry> getItems() {
        return visible;
    }

    @NonNull
    @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View v = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_history, parent, false);
        return new VH(v);
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int position) {
        ContactRepository.HistoryEntry he = visible.get(position);
        String oldDisp = (he.oldName == null || he.oldName.isEmpty()) ? "(खाली)" : he.oldName;
        h.tvNames.setText(he.newName + "  ←  " + oldDisp);
        if (ContactRepository.CAT_FRAUD.equals(he.category)) {
            h.tvNames.setTextColor(0xFFF87171);
        } else if (ContactRepository.CAT_GROUP.equals(he.category)) {
            h.tvNames.setTextColor(0xFF38BDF8);
        } else if (ContactRepository.CAT_DELETED_DUP.equals(he.category)) {
            h.tvNames.setTextColor(0xFFFB923C);
        } else {
            h.tvNames.setTextColor(0xFF4ADE80);
        }
        h.tvMeta.setText(he.phone + "  •  " + he.time);

        h.cbSel.setOnCheckedChangeListener(null);
        h.cbSel.setChecked(he.selected);
        h.cbSel.setOnCheckedChangeListener((b, checked) -> {
            he.selected = checked;
            listener.onSelectionChanged();
        });

        h.btnSingleUndo.setOnClickListener(v -> listener.onSingleUndo(he));
    }

    @Override
    public int getItemCount() {
        return visible.size();
    }

    static class VH extends RecyclerView.ViewHolder {
        CheckBox cbSel;
        TextView tvNames, tvMeta;
        Button btnSingleUndo;

        VH(@NonNull View v) {
            super(v);
            cbSel = v.findViewById(R.id.cbHistSel);
            tvNames = v.findViewById(R.id.tvHistNames);
            tvMeta = v.findViewById(R.id.tvHistMeta);
            btnSingleUndo = v.findViewById(R.id.btnHistSingleUndo);
        }
    }
}

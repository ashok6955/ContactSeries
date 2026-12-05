package com.nityam.contactseries;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.List;

public class DuplicateAdapter extends RecyclerView.Adapter<DuplicateAdapter.VH> {
    public interface Listener {
        void onCleanGroup(ContactRepository.DuplicateGroup group);
    }

    private final List<ContactRepository.DuplicateGroup> list = new ArrayList<>();
    private final Listener listener;

    public DuplicateAdapter(Listener listener) {
        this.listener = listener;
    }

    public void setItems(List<ContactRepository.DuplicateGroup> items) {
        list.clear();
        list.addAll(items);
        notifyDataSetChanged();
    }

    @NonNull
    @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View v = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_duplicate, parent, false);
        return new VH(v);
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int position) {
        ContactRepository.DuplicateGroup g = list.get(position);
        h.tvPhoneCount.setText(g.phoneDisplay + "  —  " + g.count + " बार सेव");
        StringBuilder names = new StringBuilder("नाम: ");
        for (int i = 0; i < g.items.size(); i++) {
            if (i > 0) names.append(" | ");
            String n = g.items.get(i).displayName;
            names.append(n == null || n.isEmpty() ? "(खाली)" : n);
        }
        h.tvDupNames.setText(names.toString());
        h.btnCleanOne.setOnClickListener(v -> listener.onCleanGroup(g));
    }

    @Override
    public int getItemCount() {
        return list.size();
    }

    static class VH extends RecyclerView.ViewHolder {
        TextView tvPhoneCount, tvDupNames;
        Button btnCleanOne;

        VH(@NonNull View v) {
            super(v);
            tvPhoneCount = v.findViewById(R.id.tvDupPhoneCount);
            tvDupNames = v.findViewById(R.id.tvDupNames);
            btnCleanOne = v.findViewById(R.id.btnDupCleanOne);
        }
    }
}

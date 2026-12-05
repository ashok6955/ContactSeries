package com.nityam.contactseries;

import android.Manifest;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity implements ContactsAdapter.Listener {
    private static final int REQ_CONTACTS = 101;

    private ContactRepository repo;
    private ContactsAdapter adapter;
    private final List<ContactItem> allContacts = new ArrayList<>();
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private TextView tvStats, tvStatus;
    private EditText etSearch, etFraudPhone;
    private Button btnEditSelected, btnFraudSelected;
    private ProgressBar progressBar;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        repo = new ContactRepository(this);
        tvStats = findViewById(R.id.tvStats);
        tvStatus = findViewById(R.id.tvStatus);
        etSearch = findViewById(R.id.etSearch);
        etFraudPhone = findViewById(R.id.etFraudPhone);
        btnEditSelected = findViewById(R.id.btnEditSelected);
        btnFraudSelected = findViewById(R.id.btnFraudSelected);
        progressBar = findViewById(R.id.progressBar);

        RecyclerView rv = findViewById(R.id.rvContacts);
        rv.setLayoutManager(new LinearLayoutManager(this));
        adapter = new ContactsAdapter(this);
        rv.setAdapter(adapter);

        findViewById(R.id.btnSel1).setOnClickListener(v -> selectFirstNUnedited(1));
        findViewById(R.id.btnSel5).setOnClickListener(v -> selectFirstNUnedited(5));
        findViewById(R.id.btnSelAll).setOnClickListener(v -> selectFirstNUnedited(Integer.MAX_VALUE));
        findViewById(R.id.btnClearSel).setOnClickListener(v -> clearSelection());

        btnEditSelected.setOnClickListener(v -> runBatchEdit(false));
        btnFraudSelected.setOnClickListener(v -> runBatchEdit(true));
        findViewById(R.id.btnMarkFraudPaste).setOnClickListener(v -> markPastedFraud());

        etSearch.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { applyFilter(); }
            @Override public void afterTextChanged(Editable s) {}
        });

        checkPermissionsAndLoad();
    }

    private void checkPermissionsAndLoad() {
        boolean readOk = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED;
        boolean writeOk = ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_CONTACTS) == PackageManager.PERMISSION_GRANTED;
        if (readOk && writeOk) {
            loadContactsAsync();
        } else {
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS},
                    REQ_CONTACTS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_CONTACTS) {
            boolean granted = grantResults.length >= 2
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED
                    && grantResults[1] == PackageManager.PERMISSION_GRANTED;
            if (granted) {
                loadContactsAsync();
            } else {
                tvStats.setText("⚠️ कॉन्टैक्ट्स की परमिशन ज़रूरी है।");
            }
        }
    }

    private void loadContactsAsync() {
        tvStats.setText("⏳ फोन के सभी कॉन्टैक्ट्स लोड हो रहे हैं...");
        executor.execute(() -> {
            List<ContactItem> loaded = repo.loadAllContacts();
            runOnUiThread(() -> {
                allContacts.clear();
                allContacts.addAll(loaded);
                applyFilter();
                updateHeaderStats();
            });
        });
    }

    private void applyFilter() {
        String q = etSearch.getText().toString().trim().toLowerCase();
        if (q.isEmpty()) {
            adapter.setItems(allContacts);
        } else {
            List<ContactItem> filtered = new ArrayList<>();
            for (ContactItem item : allContacts) {
                if (item.displayName.toLowerCase().contains(q) || item.phone.toLowerCase().contains(q)) {
                    filtered.add(item);
                }
            }
            adapter.setItems(filtered);
        }
        onSelectionChanged();
    }

    private void updateHeaderStats() {
        tvStats.setText(String.format(
                "कुल: %d  |  अगली सीरीज: %s  |  अगला फ्रॉड: %s",
                allContacts.size(),
                repo.peekNextSCode(),
                repo.peekNextFraudCode()
        ));
    }

    private void selectFirstNUnedited(int limit) {
        int count = 0;
        for (ContactItem item : adapter.getVisibleItems()) {
            if (!item.isSeriesOrFraud() && count < limit) {
                item.selected = true;
                count++;
            } else if (limit != Integer.MAX_VALUE) {
                item.selected = false;
            }
        }
        adapter.notifyDataSetChanged();
        onSelectionChanged();
    }

    private void clearSelection() {
        for (ContactItem item : allContacts) {
            item.selected = false;
        }
        adapter.notifyDataSetChanged();
        onSelectionChanged();
    }

    private List<ContactItem> getSelectedItems() {
        List<ContactItem> sel = new ArrayList<>();
        for (ContactItem item : allContacts) {
            if (item.selected) sel.add(item);
        }
        return sel;
    }

    @Override
    public void onSelectionChanged() {
        int count = getSelectedItems().size();
        btnEditSelected.setText("✅ Edit Selected (" + count + ")");
    }

    @Override
    public void onSingleEdit(ContactItem item) {
        executeUpdate(Collections.singletonList(item), false);
    }

    private void runBatchEdit(boolean isFraud) {
        List<ContactItem> selected = getSelectedItems();
        if (selected.isEmpty()) {
            Toast.makeText(this, "पहले कम से कम 1 कॉन्टैक्ट चुनें", Toast.LENGTH_SHORT).show();
            return;
        }
        if (selected.size() > 5) {
            String msg = isFraud
                    ? selected.size() + " कॉन्टैक्ट्स को Fraud CTM सीरीज में बदलें?"
                    : selected.size() + " कॉन्टैक्ट्स को " + repo.peekNextSCode() + " से सीरीज में बदलें? (एक भी डिलीट नहीं होगा)";
            new AlertDialog.Builder(this)
                    .setTitle("कन्फर्म करें")
                    .setMessage(msg)
                    .setPositiveButton("हाँ, एडिट करें", (d, w) -> executeUpdate(selected, isFraud))
                    .setNegativeButton("रद्द करें", null)
                    .show();
        } else {
            executeUpdate(selected, isFraud);
        }
    }

    private void executeUpdate(List<ContactItem> targets, boolean isFraud) {
        progressBar.setVisibility(View.VISIBLE);
        progressBar.setMax(targets.size());
        progressBar.setProgress(0);
        tvStatus.setVisibility(View.VISIBLE);
        tvStatus.setText("⏳ अपडेट हो रहा है...");

        executor.execute(() -> {
            try {
                int done = repo.applySeriesToContacts(targets, isFraud, (d, t) ->
                        runOnUiThread(() -> {
                            progressBar.setProgress(d);
                            tvStatus.setText("अपडेट: " + d + " / " + t);
                        })
                );
                runOnUiThread(() -> {
                    progressBar.setVisibility(View.GONE);
                    tvStatus.setText("✅ " + done + " कॉन्टैक्ट्स सुरक्षित एडिट हो गए!");
                    adapter.notifyDataSetChanged();
                    onSelectionChanged();
                    updateHeaderStats();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    progressBar.setVisibility(View.GONE);
                    tvStatus.setText("❌ Error: " + e.getMessage());
                });
            }
        });
    }

    private void markPastedFraud() {
        String raw = etFraudPhone.getText().toString().trim();
        if (raw.isEmpty()) {
            Toast.makeText(this, "कॉपी किया हुआ नंबर पेस्ट करें", Toast.LENGTH_SHORT).show();
            return;
        }
        executor.execute(() -> {
            try {
                String res = repo.markPastedNumberAsFraud(raw, allContacts);
                runOnUiThread(() -> {
                    etFraudPhone.setText("");
                    tvStatus.setVisibility(View.VISIBLE);
                    tvStatus.setText("🚫 सेव हुआ: " + res);
                    updateHeaderStats();
                    loadContactsAsync();
                });
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this, "Error: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        });
    }
}

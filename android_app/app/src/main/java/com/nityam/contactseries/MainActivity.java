package com.nityam.contactseries;

import android.Manifest;
import android.app.Dialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.ContactsContract;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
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
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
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
    private Button btnEditSelected, btnFraudSelected, btnHistory;
    private ProgressBar progressBar;
    private String pendingLookupPhone = "";
    private long pendingLookupContactId = -1;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        applySafeAreaPadding(findViewById(R.id.rootMain), 12);

        repo = new ContactRepository(this);
        tvStats = findViewById(R.id.tvStats);
        tvStatus = findViewById(R.id.tvStatus);
        etSearch = findViewById(R.id.etSearch);
        etFraudPhone = findViewById(R.id.etFraudPhone);
        btnEditSelected = findViewById(R.id.btnEditSelected);
        btnFraudSelected = findViewById(R.id.btnFraudSelected);
        btnHistory = findViewById(R.id.btnHistory);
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
        btnHistory.setOnClickListener(v -> showHistoryDialog());
        findViewById(R.id.btnMarkFraudPaste).setOnClickListener(v -> markPastedFraud());

        etSearch.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { applyFilter(); }
            @Override public void afterTextChanged(Editable s) {}
        });

        extractIncomingTarget(getIntent());
        checkPermissionsAndLoad();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        extractIncomingTarget(intent);
        if (!allContacts.isEmpty()) {
            focusIncomingContact();
        }
    }

    private void extractIncomingTarget(Intent intent) {
        pendingLookupPhone = "";
        pendingLookupContactId = -1;
        if (intent == null) return;
        Uri data = intent.getData();
        if (data == null) return;

        if ("tel".equalsIgnoreCase(data.getScheme())) {
            pendingLookupPhone = ContactRepository.normalizePhone(data.getSchemeSpecificPart());
            return;
        }
        if ("content".equalsIgnoreCase(data.getScheme())) {
            try (Cursor c = getContentResolver().query(data, new String[]{ContactsContract.Contacts._ID}, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    pendingLookupContactId = c.getLong(0);
                }
            } catch (Exception ignored) {
            }
            if (pendingLookupContactId <= 0) {
                try {
                    String last = data.getLastPathSegment();
                    if (last != null) pendingLookupContactId = Long.parseLong(last);
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void focusIncomingContact() {
        if (pendingLookupContactId > 0) {
            for (ContactItem item : allContacts) {
                if (item.contactId == pendingLookupContactId) {
                    if (!item.phoneNorm.isEmpty()) {
                        etSearch.setText(item.phoneNorm);
                        etFraudPhone.setText(item.phone);
                    } else {
                        etSearch.setText(item.displayName);
                    }
                    tvStatus.setVisibility(View.VISIBLE);
                    tvStatus.setText("📲 WhatsApp से खुला: " + (item.displayName.isEmpty() ? "(नाम खाली)" : item.displayName));
                    pendingLookupContactId = -1;
                    return;
                }
            }
        }
        if (!pendingLookupPhone.isEmpty()) {
            etSearch.setText(pendingLookupPhone);
            etFraudPhone.setText(pendingLookupPhone);
            tvStatus.setVisibility(View.VISIBLE);
            tvStatus.setText("📲 नंबर खुला: " + pendingLookupPhone);
            pendingLookupPhone = "";
        }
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
                focusIncomingContact();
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
                if (item.displayName.toLowerCase().contains(q)
                        || item.phone.toLowerCase().contains(q)
                        || item.previousName.toLowerCase().contains(q)) {
                    filtered.add(item);
                }
            }
            adapter.setItems(filtered);
        }
        onSelectionChanged();
    }

    private void updateHeaderStats() {
        int histCount = repo.loadHistory().size();
        btnHistory.setText("⚙️ Settings (" + histCount + ")");
        tvStats.setText(String.format(
                "कुल: %d  |  अगली सीरीज: %s  |  अगला फ्रॉड: %s",
                allContacts.size(),
                repo.peekNextSCode(allContacts),
                repo.peekNextFraudCode(allContacts)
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
        if (item.isSeries()) {
            Toast.makeText(this, "यह कॉन्टैक्ट पहले से " + item.displayName + " सेव है! दोबारा नहीं बदलेगा।", Toast.LENGTH_SHORT).show();
            return;
        }
        executeUpdate(Collections.singletonList(item), false);
    }

    private void applySafeAreaPadding(View view, int baseDp) {
        if (view == null) return;
        float density = getResources().getDisplayMetrics().density;
        int basePx = Math.round(baseDp * density);
        ViewCompat.setOnApplyWindowInsetsListener(view, (v, insets) -> {
            Insets sys = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(
                    basePx + sys.left,
                    basePx + sys.top,
                    basePx + sys.right,
                    basePx + sys.bottom
            );
            return insets;
        });
        ViewCompat.requestApplyInsets(view);
    }

    private void showHistoryDialog() {
        List<ContactRepository.HistoryEntry> allHistory = repo.loadHistory();
        if (allHistory.isEmpty()) {
            Toast.makeText(this, "अभी तक कोई कॉन्टैक्ट एडिट नहीं हुआ है", Toast.LENGTH_SHORT).show();
            return;
        }

        Dialog dialog = new Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(R.layout.dialog_history);
        applySafeAreaPadding(dialog.findViewById(R.id.rootHistory), 14);

        Button btnClose = dialog.findViewById(R.id.btnHistClose);
        Button btnCatNormal = dialog.findViewById(R.id.btnCatNormal);
        Button btnCatFraud = dialog.findViewById(R.id.btnCatFraud);
        Button btnSelectAll = dialog.findViewById(R.id.btnHistSelectAll);
        Button btnUndoSel = dialog.findViewById(R.id.btnHistUndoSel);
        Button btnUndoAll = dialog.findViewById(R.id.btnHistUndoAll);
        TextView tvHistEmpty = dialog.findViewById(R.id.tvHistEmpty);
        RecyclerView rvHist = dialog.findViewById(R.id.rvHistory);
        rvHist.setLayoutManager(new LinearLayoutManager(this));

        final String[] currentCat = {"SERIES"};
        final HistoryAdapter[] histAdapterHolder = new HistoryAdapter[1];

        Runnable refreshButtonsAndList = () -> {
            boolean isNormal = "SERIES".equals(currentCat[0]);
            btnCatNormal.setBackgroundTintList(ColorStateList.valueOf(isNormal ? 0xFF16A34A : 0xFF334155));
            btnCatNormal.setTextColor(isNormal ? 0xFFFFFFFF : 0xFF94A3B8);
            btnCatFraud.setBackgroundTintList(ColorStateList.valueOf(!isNormal ? 0xFFDC2626 : 0xFF334155));
            btnCatFraud.setTextColor(!isNormal ? 0xFFFFFFFF : 0xFFF87171);

            List<ContactRepository.HistoryEntry> latest = repo.loadHistory();
            int normalCount = 0;
            int fraudCount = 0;
            List<ContactRepository.HistoryEntry> filtered = new ArrayList<>();
            for (ContactRepository.HistoryEntry he : latest) {
                if ("FRAUD".equals(he.category)) fraudCount++; else normalCount++;
                if (currentCat[0].equals(he.category)) {
                    filtered.add(he);
                }
            }
            btnCatNormal.setText("✅ Normal (" + normalCount + ")");
            btnCatFraud.setText("🚫 Fraud (" + fraudCount + ")");
            tvHistEmpty.setVisibility(filtered.isEmpty() ? View.VISIBLE : View.GONE);
            histAdapterHolder[0].setItems(filtered);
            btnUndoSel.setText("↩️ Undo Selected (0)");
        };

        histAdapterHolder[0] = new HistoryAdapter(new HistoryAdapter.Listener() {
            @Override
            public void onSelectionChanged() {
                int c = 0;
                for (ContactRepository.HistoryEntry he : histAdapterHolder[0].getItems()) {
                    if (he.selected) c++;
                }
                btnUndoSel.setText("↩️ Undo Selected (" + c + ")");
            }

            @Override
            public void onSingleUndo(ContactRepository.HistoryEntry entry) {
                confirmAndUndo(Collections.singletonList(entry), dialog, refreshButtonsAndList);
            }
        });
        rvHist.setAdapter(histAdapterHolder[0]);
        refreshButtonsAndList.run();

        btnClose.setOnClickListener(v -> dialog.dismiss());
        btnCatNormal.setOnClickListener(v -> { currentCat[0] = "SERIES"; refreshButtonsAndList.run(); });
        btnCatFraud.setOnClickListener(v -> { currentCat[0] = "FRAUD"; refreshButtonsAndList.run(); });

        btnSelectAll.setOnClickListener(v -> {
            List<ContactRepository.HistoryEntry> items = histAdapterHolder[0].getItems();
            boolean anyUnselected = false;
            for (ContactRepository.HistoryEntry he : items) {
                if (!he.selected) { anyUnselected = true; break; }
            }
            for (ContactRepository.HistoryEntry he : items) {
                he.selected = anyUnselected;
            }
            histAdapterHolder[0].notifyDataSetChanged();
            int c = anyUnselected ? items.size() : 0;
            btnUndoSel.setText("↩️ Undo Selected (" + c + ")");
        });

        btnUndoSel.setOnClickListener(v -> {
            List<ContactRepository.HistoryEntry> sel = new ArrayList<>();
            for (ContactRepository.HistoryEntry he : histAdapterHolder[0].getItems()) {
                if (he.selected) sel.add(he);
            }
            if (sel.isEmpty()) {
                Toast.makeText(this, "पहले हिस्ट्री से कॉन्टैक्ट चुनें", Toast.LENGTH_SHORT).show();
                return;
            }
            confirmAndUndo(sel, dialog, refreshButtonsAndList);
        });

        btnUndoAll.setOnClickListener(v -> {
            List<ContactRepository.HistoryEntry> items = new ArrayList<>(histAdapterHolder[0].getItems());
            if (items.isEmpty()) return;
            confirmAndUndo(items, dialog, refreshButtonsAndList);
        });

        dialog.show();
    }

    private void confirmAndUndo(List<ContactRepository.HistoryEntry> list, Dialog parentDialog, Runnable onDone) {
        new AlertDialog.Builder(this)
                .setTitle("पुराने नाम वापस लाएं?")
                .setMessage(list.size() + " कॉन्टैक्ट्स को वापस उनके पहले वाले नाम पर सेट करें?")
                .setPositiveButton("हाँ, वापस लाएं", (d, w) -> executor.execute(() -> {
                    try {
                        int undone = repo.undoHistoryEntries(list, allContacts, null);
                        runOnUiThread(() -> {
                            Toast.makeText(this, "✅ " + undone + " कॉन्टैक्ट्स पुराने नाम पर वापस आ गए!", Toast.LENGTH_SHORT).show();
                            adapter.notifyDataSetChanged();
                            updateHeaderStats();
                            if (repo.loadHistory().isEmpty()) {
                                parentDialog.dismiss();
                            } else {
                                onDone.run();
                            }
                        });
                    } catch (Exception e) {
                        runOnUiThread(() -> Toast.makeText(this, "Error: " + e.getMessage(), Toast.LENGTH_LONG).show());
                    }
                }))
                .setNegativeButton("नहीं", null)
                .show();
    }

    private void runBatchEdit(boolean isFraud) {
        List<ContactItem> selected = getSelectedItems();
        if (selected.isEmpty()) {
            Toast.makeText(this, "पहले कम से कम 1 कॉन्टैक्ट चुनें", Toast.LENGTH_SHORT).show();
            return;
        }
        if (selected.size() > 5) {
            String nextCode = isFraud ? repo.peekNextFraudCode(allContacts) : repo.peekNextSCode(allContacts);
            String msg = isFraud
                    ? selected.size() + " कॉन्टैक्ट्स को " + nextCode + " से Fraud CTM में बदलें?"
                    : selected.size() + " कॉन्टैक्ट्स को " + nextCode + " से सीरीज में बदलें? (एक भी डिलीट नहीं होगा)";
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
                int done = repo.applySeriesToContacts(allContacts, targets, isFraud, (d, t) ->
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

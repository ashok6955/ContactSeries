package com.nityam.contactseries;

import android.Manifest;
import android.app.Dialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.ContactsContract;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.Window;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity implements ContactsAdapter.Listener {
    private static final int REQ_CONTACTS = 101;
    private static final int REQ_EXPORT_BACKUP = 201;
    private static final int REQ_IMPORT_BACKUP = 202;

    private ContactRepository repo;
    private ContactsAdapter adapter;
    private final List<ContactItem> allContacts = new ArrayList<>();
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private TextView tvStats, tvStatus;
    private EditText etSearch, etFraudPhone;
    private Button btnEditSelected, btnFraudSelected, btnGroupSelected, btnHistory;
    private ProgressBar progressBar;
    private String pendingLookupPhone = "";
    private long pendingLookupContactId = -1;
    private Dialog activeSettingsDialog = null;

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
        btnGroupSelected = findViewById(R.id.btnGroupSelected);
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

        btnEditSelected.setOnClickListener(v -> runBatchEdit(ContactRepository.CAT_SERIES));
        btnFraudSelected.setOnClickListener(v -> runBatchEdit(ContactRepository.CAT_FRAUD));
        btnGroupSelected.setOnClickListener(v -> runBatchEdit(ContactRepository.CAT_GROUP));
        btnHistory.setOnClickListener(v -> showHistoryDialog());

        findViewById(R.id.btnMarkFraudPaste).setOnClickListener(v -> markPastedNumber(ContactRepository.CAT_FRAUD));
        findViewById(R.id.btnMarkGroupPaste).setOnClickListener(v -> markPastedNumber(ContactRepository.CAT_GROUP));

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

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();

        if (requestCode == REQ_EXPORT_BACKUP) {
            executor.execute(() -> {
                try {
                    File src = repo.getInternalHistoryFile();
                    if (!src.exists()) {
                        runOnUiThread(() -> Toast.makeText(this, "अभी कोई बैकअप डेटा नहीं है", Toast.LENGTH_SHORT).show());
                        return;
                    }
                    try (FileInputStream fis = new FileInputStream(src);
                         OutputStream os = getContentResolver().openOutputStream(uri)) {
                        byte[] buf = new byte[4096];
                        int n;
                        while ((n = fis.read(buf)) > 0) {
                            if (os != null) os.write(buf, 0, n);
                        }
                    }
                    runOnUiThread(() -> Toast.makeText(this, "✅ बैकअप फाइल सुरक्षित सेव हो गई!", Toast.LENGTH_LONG).show());
                } catch (Exception e) {
                    runOnUiThread(() -> Toast.makeText(this, "Error: " + e.getMessage(), Toast.LENGTH_LONG).show());
                }
            });
        } else if (requestCode == REQ_IMPORT_BACKUP) {
            executor.execute(() -> {
                try {
                    int count = repo.importBackupFromUri(uri);
                    runOnUiThread(() -> {
                        Toast.makeText(this, "✅ " + count + " कॉन्टैक्ट्स की हिस्ट्री रिस्टोर हो गई!", Toast.LENGTH_LONG).show();
                        updateHeaderStats();
                        if (activeSettingsDialog != null && activeSettingsDialog.isShowing()) {
                            activeSettingsDialog.dismiss();
                            showHistoryDialog();
                        }
                    });
                } catch (Exception e) {
                    runOnUiThread(() -> Toast.makeText(this, "Error: " + e.getMessage(), Toast.LENGTH_LONG).show());
                }
            });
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
                "कुल: %d | %s | %s | %s",
                allContacts.size(),
                repo.peekNextCode(allContacts, ContactRepository.CAT_SERIES),
                repo.peekNextCode(allContacts, ContactRepository.CAT_FRAUD),
                repo.peekNextCode(allContacts, ContactRepository.CAT_GROUP)
        ));
    }

    private void selectFirstNUnedited(int limit) {
        int count = 0;
        for (ContactItem item : adapter.getVisibleItems()) {
            if (!item.isTagged() && count < limit) {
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
        btnEditSelected.setText("✅ Edit (" + count + ")");
    }

    @Override
    public void onSingleEdit(ContactItem item) {
        if (item.isSeries()) {
            Toast.makeText(this, "यह कॉन्टैक्ट पहले से " + item.displayName + " सेव है! दोबारा नहीं बदलेगा।", Toast.LENGTH_SHORT).show();
            return;
        }
        executeUpdate(Collections.singletonList(item), ContactRepository.CAT_SERIES);
    }

    private void applySafeAreaPadding(View view, int baseDp) {
        if (view == null) return;
        float density = getResources().getDisplayMetrics().density;
        int basePx = Math.round(baseDp * density);
        ViewCompat.setOnApplyWindowInsetsListener(view, (v, insets) -> {
            Insets sys = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(basePx + sys.left, basePx + sys.top, basePx + sys.right, basePx + sys.bottom);
            return insets;
        });
        ViewCompat.requestApplyInsets(view);
    }

    private void showHistoryDialog() {
        Dialog dialog = new Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(R.layout.dialog_history);
        applySafeAreaPadding(dialog.findViewById(R.id.rootHistory), 14);
        activeSettingsDialog = dialog;

        Button btnBack = dialog.findViewById(R.id.btnHistBack);
        Button btnClose = dialog.findViewById(R.id.btnHistClose);
        TextView tvTitle = dialog.findViewById(R.id.tvHistTitle);

        View layoutHome = dialog.findViewById(R.id.layoutSettingsHome);
        View layoutList = dialog.findViewById(R.id.layoutCategoryList);

        TextView tvBoxNormalTitle = dialog.findViewById(R.id.tvBoxNormalTitle);
        TextView tvBoxFraudTitle = dialog.findViewById(R.id.tvBoxFraudTitle);
        TextView tvBoxGroupTitle = dialog.findViewById(R.id.tvBoxGroupTitle);

        Button btnSelectAll = dialog.findViewById(R.id.btnHistSelectAll);
        Button btnUndoSel = dialog.findViewById(R.id.btnHistUndoSel);
        Button btnUndoAll = dialog.findViewById(R.id.btnHistUndoAll);
        TextView tvHistEmpty = dialog.findViewById(R.id.tvHistEmpty);
        RecyclerView rvHist = dialog.findViewById(R.id.rvHistory);
        rvHist.setLayoutManager(new LinearLayoutManager(this));

        final String[] activeCategory = {ContactRepository.CAT_SERIES};
        final HistoryAdapter[] histAdapterHolder = new HistoryAdapter[1];

        Runnable refreshHomeCounts = () -> {
            int nCnt = 0, fCnt = 0, gCnt = 0;
            for (ContactRepository.HistoryEntry he : repo.loadHistory()) {
                if (ContactRepository.CAT_FRAUD.equals(he.category)) fCnt++;
                else if (ContactRepository.CAT_GROUP.equals(he.category)) gCnt++;
                else nCnt++;
            }
            tvBoxNormalTitle.setText("✅ Normal Customer (" + nCnt + ")");
            tvBoxFraudTitle.setText("🚫 Fraud Customer (" + fCnt + ")");
            tvBoxGroupTitle.setText("👥 Group Customer (" + gCnt + ")");
        };

        Runnable refreshCategoryList = () -> {
            List<ContactRepository.HistoryEntry> filtered = new ArrayList<>();
            for (ContactRepository.HistoryEntry he : repo.loadHistory()) {
                if (activeCategory[0].equals(he.category)) {
                    filtered.add(he);
                }
            }
            tvHistEmpty.setVisibility(filtered.isEmpty() ? View.VISIBLE : View.GONE);
            histAdapterHolder[0].setItems(filtered);
            btnUndoSel.setText("↩️ Undo Selected (0)");
        };

        Runnable showHome = () -> {
            layoutHome.setVisibility(View.VISIBLE);
            layoutList.setVisibility(View.GONE);
            btnBack.setVisibility(View.GONE);
            tvTitle.setText("⚙️ Settings & Backup");
            refreshHomeCounts.run();
        };

        Runnable openCategory = () -> {
            layoutHome.setVisibility(View.GONE);
            layoutList.setVisibility(View.VISIBLE);
            btnBack.setVisibility(View.VISIBLE);
            if (ContactRepository.CAT_FRAUD.equals(activeCategory[0])) tvTitle.setText("🚫 Fraud Customer");
            else if (ContactRepository.CAT_GROUP.equals(activeCategory[0])) tvTitle.setText("👥 Group Customer");
            else tvTitle.setText("✅ Normal Customer");
            refreshCategoryList.run();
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
                confirmAndUndo(Collections.singletonList(entry), refreshCategoryList, refreshHomeCounts);
            }
        });
        rvHist.setAdapter(histAdapterHolder[0]);

        dialog.findViewById(R.id.boxNormal).setOnClickListener(v -> { activeCategory[0] = ContactRepository.CAT_SERIES; openCategory.run(); });
        dialog.findViewById(R.id.boxFraud).setOnClickListener(v -> { activeCategory[0] = ContactRepository.CAT_FRAUD; openCategory.run(); });
        dialog.findViewById(R.id.boxGroup).setOnClickListener(v -> { activeCategory[0] = ContactRepository.CAT_GROUP; openCategory.run(); });

        dialog.findViewById(R.id.btnExportBackup).setOnClickListener(v -> {
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("application/json");
            intent.putExtra(Intent.EXTRA_TITLE, "ContactSeries_Backup.json");
            startActivityForResult(intent, REQ_EXPORT_BACKUP);
        });

        dialog.findViewById(R.id.btnRestoreBackup).setOnClickListener(v -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            startActivityForResult(intent, REQ_IMPORT_BACKUP);
        });

        btnBack.setOnClickListener(v -> showHome.run());
        btnClose.setOnClickListener(v -> dialog.dismiss());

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
            btnUndoSel.setText("↩️ Undo Selected (" + (anyUnselected ? items.size() : 0) + ")");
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
            confirmAndUndo(sel, refreshCategoryList, refreshHomeCounts);
        });

        btnUndoAll.setOnClickListener(v -> {
            List<ContactRepository.HistoryEntry> items = new ArrayList<>(histAdapterHolder[0].getItems());
            if (items.isEmpty()) return;
            confirmAndUndo(items, refreshCategoryList, refreshHomeCounts);
        });

        showHome.run();
        dialog.show();
    }

    private void confirmAndUndo(List<ContactRepository.HistoryEntry> list, Runnable refreshList, Runnable refreshCounts) {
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
                            refreshCounts.run();
                            refreshList.run();
                        });
                    } catch (Exception e) {
                        runOnUiThread(() -> Toast.makeText(this, "Error: " + e.getMessage(), Toast.LENGTH_LONG).show());
                    }
                }))
                .setNegativeButton("नहीं", null)
                .show();
    }

    private void runBatchEdit(String category) {
        List<ContactItem> selected = getSelectedItems();
        if (selected.isEmpty()) {
            Toast.makeText(this, "पहले कम से कम 1 कॉन्टैक्ट चुनें", Toast.LENGTH_SHORT).show();
            return;
        }
        if (selected.size() > 5) {
            String nextCode = repo.peekNextCode(allContacts, category);
            new AlertDialog.Builder(this)
                    .setTitle("कन्फर्म करें")
                    .setMessage(selected.size() + " कॉन्टैक्ट्स को " + nextCode + " से शुरू करके अपडेट करें? (एक भी डिलीट नहीं होगा)")
                    .setPositiveButton("हाँ, एडिट करें", (d, w) -> executeUpdate(selected, category))
                    .setNegativeButton("रद्द करें", null)
                    .show();
        } else {
            executeUpdate(selected, category);
        }
    }

    private void executeUpdate(List<ContactItem> targets, String category) {
        progressBar.setVisibility(View.VISIBLE);
        progressBar.setMax(targets.size());
        progressBar.setProgress(0);
        tvStatus.setVisibility(View.VISIBLE);
        tvStatus.setText("⏳ अपडेट हो रहा है...");

        executor.execute(() -> {
            try {
                int done = repo.applyCategoryToContacts(allContacts, targets, category, (d, t) ->
                        runOnUiThread(() -> {
                            progressBar.setProgress(d);
                            tvStatus.setText("अपडेट: " + d + " / " + t);
                        })
                );
                runOnUiThread(() -> {
                    progressBar.setVisibility(View.GONE);
                    tvStatus.setText("✅ " + done + " कॉन्टैक्ट्स सुरक्षित एडिट हो गए (ऑटो-बैकअप सेव)!");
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

    private void markPastedNumber(String category) {
        String raw = etFraudPhone.getText().toString().trim();
        if (raw.isEmpty()) {
            Toast.makeText(this, "कॉपी किया हुआ नंबर पेस्ट करें", Toast.LENGTH_SHORT).show();
            return;
        }
        executor.execute(() -> {
            try {
                String res = repo.markPastedNumber(raw, allContacts, category);
                runOnUiThread(() -> {
                    etFraudPhone.setText("");
                    tvStatus.setVisibility(View.VISIBLE);
                    tvStatus.setText("✅ सेव हुआ: " + res);
                    updateHeaderStats();
                    loadContactsAsync();
                });
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this, "Error: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        });
    }
}

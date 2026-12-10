package com.nityam.contactseries;

import android.Manifest;
import android.app.Dialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.database.ContentObserver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.ContactsContract;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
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
    private final ExecutorService syncExecutor = Executors.newSingleThreadExecutor();

    private TextView tvStats, tvStatus, tvDupStatus;
    private EditText etSearch, etFraudPhone;
    private Button btnModeNormal, btnModeFraud, btnModeGroup, btnPasteSave, btnEditSelected, btnDeleteSelected, btnHistory;
    private Button btnSel1, btnSel5, btnSelAll;
    private Button btnFilterPending, btnFilterDone, btnFilterAll;
    private ProgressBar progressBar;

    private String activeMode = ContactRepository.CAT_SERIES;
    private String listFilter = "PENDING"; // PENDING, DONE, ALL
    private String pendingLookupPhone = "";
    private long pendingLookupContactId = -1;
    private long pendingLookupRawId = -1;
    private Dialog activeSettingsDialog = null;
    private volatile boolean isUpdatingBatch = false;
    private volatile boolean isSyncRunning = false;
    private volatile boolean contactsChangedExternally = false;
    private ContentObserver contactsObserver;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        applySafeAreaPadding(findViewById(R.id.rootMain), 12);

        repo = new ContactRepository(this);
        tvStats = findViewById(R.id.tvStats);
        tvStatus = findViewById(R.id.tvStatus);
        tvDupStatus = findViewById(R.id.tvDupStatus);
        etSearch = findViewById(R.id.etSearch);
        etFraudPhone = findViewById(R.id.etFraudPhone);
        btnModeNormal = findViewById(R.id.btnModeNormal);
        btnModeFraud = findViewById(R.id.btnModeFraud);
        btnModeGroup = findViewById(R.id.btnModeGroup);
        btnPasteSave = findViewById(R.id.btnPasteSave);
        btnEditSelected = findViewById(R.id.btnEditSelected);
        btnDeleteSelected = findViewById(R.id.btnDeleteSelected);
        btnHistory = findViewById(R.id.btnHistory);
        progressBar = findViewById(R.id.progressBar);

        RecyclerView rv = findViewById(R.id.rvContacts);
        rv.setLayoutManager(new LinearLayoutManager(this));
        adapter = new ContactsAdapter(this);
        rv.setAdapter(adapter);

        btnModeNormal.setOnClickListener(v -> setMode(ContactRepository.CAT_SERIES));
        btnModeFraud.setOnClickListener(v -> setMode(ContactRepository.CAT_FRAUD));
        btnModeGroup.setOnClickListener(v -> setMode(ContactRepository.CAT_GROUP));

        btnSel1 = findViewById(R.id.btnSel1);
        btnSel5 = findViewById(R.id.btnSel5);
        btnSelAll = findViewById(R.id.btnSelAll);
        btnFilterPending = findViewById(R.id.btnFilterPending);
        btnFilterDone = findViewById(R.id.btnFilterDone);
        btnFilterAll = findViewById(R.id.btnFilterAll);

        btnFilterPending.setOnClickListener(v -> setListFilter("PENDING"));
        btnFilterDone.setOnClickListener(v -> setListFilter("DONE"));
        btnFilterAll.setOnClickListener(v -> setListFilter("ALL"));

        btnSel1.setOnClickListener(v -> selectFirstNUnedited(1));
        btnSel5.setOnClickListener(v -> selectFirstNUnedited(5));
        btnSelAll.setOnClickListener(v -> selectFirstNUnedited(Integer.MAX_VALUE));
        findViewById(R.id.btnClearSel).setOnClickListener(v -> clearSelection());

        btnEditSelected.setOnClickListener(v -> runBatchEdit(activeMode));
        btnDeleteSelected.setOnClickListener(v -> runBatchDelete());
        btnPasteSave.setOnClickListener(v -> markPastedNumber(activeMode));
        btnHistory.setOnClickListener(v -> showHistoryDialog());

        etSearch.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { applyFilter(); }
            @Override public void afterTextChanged(Editable s) {}
        });

        setMode(ContactRepository.CAT_SERIES);
        AutoSyncJobService.schedule(this);
        contactsObserver = new ContentObserver(new Handler(Looper.getMainLooper())) {
            @Override
            public void onChange(boolean selfChange) {
                if (!isUpdatingBatch && !isSyncRunning) {
                    contactsChangedExternally = true;
                }
            }
        };
        try {
            getContentResolver().registerContentObserver(ContactsContract.Contacts.CONTENT_URI, true, contactsObserver);
        } catch (Exception ignored) {
        }
        extractIncomingTarget(getIntent());
        checkPermissionsAndLoad();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (contactsChangedExternally && !isUpdatingBatch && !isSyncRunning
                && androidx.core.content.ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
            contactsChangedExternally = false;
            checkPermissionsAndLoad();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (contactsObserver != null) {
            try {
                getContentResolver().unregisterContentObserver(contactsObserver);
            } catch (Exception ignored) {
            }
        }
    }

    private void setMode(String mode) {
        activeMode = mode;
        boolean isN = ContactRepository.CAT_SERIES.equals(mode);
        boolean isF = ContactRepository.CAT_FRAUD.equals(mode);
        boolean isG = ContactRepository.CAT_GROUP.equals(mode);

        btnModeNormal.setBackgroundTintList(ColorStateList.valueOf(isN ? 0xFF16A34A : 0xFF334155));
        btnModeNormal.setTextColor(isN ? 0xFFFFFFFF : 0xFF4ADE80);

        btnModeFraud.setBackgroundTintList(ColorStateList.valueOf(isF ? 0xFFDC2626 : 0xFF334155));
        btnModeFraud.setTextColor(isF ? 0xFFFFFFFF : 0xFFF87171);

        btnModeGroup.setBackgroundTintList(ColorStateList.valueOf(isG ? 0xFF0284C7 : 0xFF334155));
        btnModeGroup.setTextColor(isG ? 0xFFFFFFFF : 0xFF38BDF8);

        if (isF) {
            btnPasteSave.setText("🚫 Save Fraud");
            btnPasteSave.setBackgroundTintList(ColorStateList.valueOf(0xFFDC2626));
            btnEditSelected.setBackgroundTintList(ColorStateList.valueOf(0xFFDC2626));
        } else if (isG) {
            btnPasteSave.setText("👥 Save Group");
            btnPasteSave.setBackgroundTintList(ColorStateList.valueOf(0xFF0284C7));
            btnEditSelected.setBackgroundTintList(ColorStateList.valueOf(0xFF0284C7));
        } else {
            btnPasteSave.setText("✅ Save Normal");
            btnPasteSave.setBackgroundTintList(ColorStateList.valueOf(0xFF16A34A));
            btnEditSelected.setBackgroundTintList(ColorStateList.valueOf(0xFF16A34A));
        }

        adapter.setActiveMode(mode);
        onSelectionChanged();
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
        pendingLookupRawId = -1;
        if (intent == null) return;
        Uri data = intent.getData();
        if (data == null) return;

        if ("contactseries".equalsIgnoreCase(data.getScheme()) && "auth".equalsIgnoreCase(data.getHost())) {
            executor.execute(() -> {
                try {
                    repo.getOneDrive().handleAuthRedirect(data);
                    int cnt = repo.syncToOneDriveNow(allContacts);
                    runOnUiThread(() -> {
                        Toast.makeText(this, "✅ OneDrive जुड़ गया और " + cnt + " कॉन्टैक्ट्स का बैकअप अपलोड हो गया!", Toast.LENGTH_LONG).show();
                        if (activeSettingsDialog != null && activeSettingsDialog.isShowing()) {
                            activeSettingsDialog.dismiss();
                            showHistoryDialog();
                        }
                    });
                } catch (Exception e) {
                    repo.getOneDrive().logError(e.getMessage());
                    runOnUiThread(() -> Toast.makeText(this, "OneDrive Error: " + e.getMessage(), Toast.LENGTH_LONG).show());
                }
            });
            return;
        }

        if ("tel".equalsIgnoreCase(data.getScheme())) {
            pendingLookupPhone = ContactRepository.normalizePhone(data.getSchemeSpecificPart());
            return;
        }
        if ("content".equalsIgnoreCase(data.getScheme())) {
            String uriStr = data.toString();
            if (uriStr.contains("/raw_contacts")) {
                try (Cursor c = getContentResolver().query(data,
                        new String[]{ContactsContract.RawContacts._ID, ContactsContract.RawContacts.CONTACT_ID},
                        null, null, null)) {
                    if (c != null && c.moveToFirst()) {
                        pendingLookupRawId = c.getLong(0);
                        pendingLookupContactId = c.getLong(1);
                    }
                } catch (Exception ignored) {
                }
            } else {
                try (Cursor c = getContentResolver().query(data,
                        new String[]{ContactsContract.Contacts._ID}, null, null, null)) {
                    if (c != null && c.moveToFirst()) {
                        pendingLookupContactId = c.getLong(0);
                    }
                } catch (Exception ignored) {
                }
            }

            // Also fetch phone number for that contactId as fallback
            if (pendingLookupContactId > 0) {
                try (Cursor pc = getContentResolver().query(
                        ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                        new String[]{ContactsContract.CommonDataKinds.Phone.NUMBER},
                        ContactsContract.CommonDataKinds.Phone.CONTACT_ID + "=?",
                        new String[]{String.valueOf(pendingLookupContactId)},
                        null)) {
                    if (pc != null && pc.moveToFirst()) {
                        pendingLookupPhone = ContactRepository.normalizePhone(pc.getString(0));
                    }
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void focusIncomingContact() {
        ContactItem matched = null;
        if (pendingLookupRawId > 0) {
            for (ContactItem item : allContacts) {
                if (item.primaryRawId == pendingLookupRawId) { matched = item; break; }
            }
        }
        if (matched == null && pendingLookupContactId > 0) {
            for (ContactItem item : allContacts) {
                if (item.contactId == pendingLookupContactId) { matched = item; break; }
            }
        }
        if (matched == null && !pendingLookupPhone.isEmpty()) {
            for (ContactItem item : allContacts) {
                if (pendingLookupPhone.equals(item.phoneNorm)) { matched = item; break; }
            }
        }

        if (matched != null) {
            listFilter = "ALL";
            btnFilterPending.setBackgroundTintList(ColorStateList.valueOf(0xFF334155));
            btnFilterDone.setBackgroundTintList(ColorStateList.valueOf(0xFF334155));
            btnFilterAll.setBackgroundTintList(ColorStateList.valueOf(0xFF0284C7));
            if (!matched.phoneNorm.isEmpty()) {
                etSearch.setText(matched.phoneNorm);
                etFraudPhone.setText(matched.phone);
            } else {
                etSearch.setText(matched.displayName);
            }
            String disp = matched.displayName.isEmpty() ? "(नाम खाली)" : matched.displayName;
            tvStatus.setVisibility(View.VISIBLE);
            tvStatus.setText("📲 WhatsApp से खुला: " + disp + " (" + matched.phone + ")");
            pendingLookupRawId = -1;
            pendingLookupContactId = -1;
            pendingLookupPhone = "";
            return;
        }

        if (!pendingLookupPhone.isEmpty()) {
            etSearch.setText(pendingLookupPhone);
            etFraudPhone.setText(pendingLookupPhone);
            tvStatus.setVisibility(View.VISIBLE);
            tvStatus.setText("📲 नया नंबर खुला: " + pendingLookupPhone);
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
                    runOnUiThread(() -> Toast.makeText(this, "✅ बैकअप फाइल सेव हो गई!", Toast.LENGTH_LONG).show());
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
            repo.syncPendingBackupsIfNeeded(loaded);

            String statsLine = String.format(
                    "कुल: %d | %s | %s | %s",
                    loaded.size(),
                    repo.peekNextCode(loaded, ContactRepository.CAT_SERIES),
                    repo.peekNextCode(loaded, ContactRepository.CAT_FRAUD),
                    repo.peekNextCode(loaded, ContactRepository.CAT_GROUP)
            );
            int histCount = repo.loadHistory().size();

            runOnUiThread(() -> {
                allContacts.clear();
                allContacts.addAll(loaded);
                btnHistory.setText("⚙️ Settings (" + histCount + ")");
                tvStats.setText(statsLine);
                applyFilter();
                focusIncomingContact();
            });

            // Automatic Duplicate Cleanup + 4-phone background sync on dedicated syncExecutor
            if (!isUpdatingBatch && !isSyncRunning) {
                syncExecutor.execute(() -> {
                    if (isUpdatingBatch || isSyncRunning) return;
                    isSyncRunning = true;
                    runOnUiThread(() -> {
                        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                        tvStatus.setVisibility(View.VISIBLE);
                        tvStatus.setText("🔄 नया सिंक: चालू हो रहा है...");
                        tvDupStatus.setVisibility(View.VISIBLE);
                        tvDupStatus.setText("🧹 डबल/अमान्य साफ: सिंक के साथ चालू...");
                    });
                    try {
                        List<ContactItem> working = new ArrayList<>(loaded);
                        ContactRepository.SyncResult sr = repo.autoFourPhoneSync(working, msg ->
                                runOnUiThread(() -> tvStatus.setText("🔄 सिंक: " + msg)));
                        runOnUiThread(() -> {
                            tvStatus.setVisibility(View.VISIBLE);
                            if (sr.renamedLocally > 0 || sr.addedLocally > 0 || sr.pushedToMaster > 0) {
                                tvStatus.setText("🔄 सिंक: ✅ " + sr.renamedLocally + " अपडेट, " + sr.addedLocally + " नए जुड़े, " + sr.pushedToMaster + " भेजे");
                            } else {
                                tvStatus.setText("🔄 सिंक: ✅ सब अप-टू-डेट (नए नंबर पर नज़र जारी)");
                            }
                        });
                        if ((sr.renamedLocally > 0 || sr.addedLocally > 0) && !isUpdatingBatch) {
                            List<ContactItem> midRefreshed = repo.loadAllContacts();
                            working = new ArrayList<>(midRefreshed);
                            String midStats = String.format(
                                    "कुल: %d | %s | %s | %s",
                                    midRefreshed.size(),
                                    repo.peekNextCode(midRefreshed, ContactRepository.CAT_SERIES),
                                    repo.peekNextCode(midRefreshed, ContactRepository.CAT_FRAUD),
                                    repo.peekNextCode(midRefreshed, ContactRepository.CAT_GROUP)
                            );
                            int midHist = repo.loadHistory().size();
                            runOnUiThread(() -> {
                                if (isUpdatingBatch) return;
                                allContacts.clear();
                                allContacts.addAll(midRefreshed);
                                btnHistory.setText("⚙️ Settings (" + midHist + ")");
                                tvStats.setText(midStats);
                                applyFilter();
                            });
                        }
                        final List<ContactItem> workingRef = working;
                        final long dupStartMs = System.currentTimeMillis();
                        int dupCleaned = repo.cleanAllDuplicates(workingRef, (d, t) -> {
                            long elapsedSec = Math.max(1L, (System.currentTimeMillis() - dupStartMs) / 1000L);
                            String etaText = "";
                            if (d >= 50 && t > d) {
                                long remSec = ((long) (t - d) * elapsedSec) / d;
                                etaText = remSec >= 60 ? (" (~" + ((remSec + 59) / 60) + " min बाकी)") : (" (~" + remSec + " sec बाकी)");
                            }
                            final int pendingDup = Math.max(0, t - d);
                            final String msg = "🧹 डबल साफ: " + d + " किए • " + pendingDup + " बाकी • कुल " + t + etaText;
                            runOnUiThread(() -> {
                                tvDupStatus.setVisibility(View.VISIBLE);
                                tvDupStatus.setText(msg);
                            });
                        }, () -> {
                            try {
                                runOnUiThread(() -> tvStatus.setText("🔄 सिंक: नए कॉन्टैक्ट चेक हो रहे हैं..."));
                                ContactRepository.SyncResult midSr = repo.autoFourPhoneSync(workingRef, null);
                                runOnUiThread(() -> {
                                    if (midSr.renamedLocally > 0 || midSr.addedLocally > 0 || midSr.pushedToMaster > 0) {
                                        tvStatus.setText("🔄 सिंक: ✅ +" + midSr.addedLocally + " नए, " + midSr.renamedLocally + " अपडेट (साथ-साथ चालू)");
                                    } else {
                                        tvStatus.setText("🔄 सिंक: ✅ लाइव चालू (कोई नया बदलाव नहीं)");
                                    }
                                });
                            } catch (Exception ignored) {
                            }
                        });
                        if ((dupCleaned > 0 || sr.renamedLocally > 0 || sr.addedLocally > 0) && !isUpdatingBatch) {
                            List<ContactItem> refreshed = repo.loadAllContacts();
                            String refStats = String.format(
                                    "कुल: %d | %s | %s | %s",
                                    refreshed.size(),
                                    repo.peekNextCode(refreshed, ContactRepository.CAT_SERIES),
                                    repo.peekNextCode(refreshed, ContactRepository.CAT_FRAUD),
                                    repo.peekNextCode(refreshed, ContactRepository.CAT_GROUP)
                            );
                            int refHist = repo.loadHistory().size();
                            runOnUiThread(() -> {
                                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                                if (isUpdatingBatch) return;
                                allContacts.clear();
                                allContacts.addAll(refreshed);
                                btnHistory.setText("⚙️ Settings (" + refHist + ")");
                                tvStats.setText(refStats);
                                applyFilter();
                                tvStatus.setVisibility(View.VISIBLE);
                                tvStatus.setText("🔄 सिंक: ✅ पूरा (" + sr.renamedLocally + " अपडेट, " + sr.addedLocally + " नए जुड़े)");
                                tvDupStatus.setVisibility(View.VISIBLE);
                                tvDupStatus.setText("🧹 डबल/गलत नंबर साफ: ✅ " + dupCleaned + " साफ हुए");
                            });
                        } else {
                            runOnUiThread(() -> {
                                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                                tvStatus.setVisibility(View.VISIBLE);
                                tvStatus.setText("🔄 सिंक: ✅ सब अप-टू-डेट है (" + sr.pushedToMaster + " भेजे)");
                                tvDupStatus.setVisibility(View.VISIBLE);
                                tvDupStatus.setText("🧹 डबल/गलत नंबर साफ: ✅ 0 मिले");
                            });
                        }
                    } catch (Exception e) {
                        runOnUiThread(() -> {
                            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                            tvStatus.setVisibility(View.VISIBLE);
                            tvStatus.setText("⚠️ Sync रुका: " + e.getMessage());
                        });
                    } finally {
                        isSyncRunning = false;
                        contactsChangedExternally = false;
                    }
                });
            }
        });
    }

    private void setListFilter(String filter) {
        listFilter = filter;
        boolean isP = "PENDING".equals(filter);
        boolean isD = "DONE".equals(filter);
        boolean isA = "ALL".equals(filter);
        btnFilterPending.setBackgroundTintList(ColorStateList.valueOf(isP ? 0xFFD97706 : 0xFF334155));
        btnFilterPending.setTextColor(isP ? 0xFFFFFFFF : 0xFFFACC15);
        btnFilterDone.setBackgroundTintList(ColorStateList.valueOf(isD ? 0xFF16A34A : 0xFF334155));
        btnFilterDone.setTextColor(isD ? 0xFFFFFFFF : 0xFF4ADE80);
        btnFilterAll.setBackgroundTintList(ColorStateList.valueOf(isA ? 0xFF0284C7 : 0xFF334155));
        btnFilterAll.setTextColor(isA ? 0xFFFFFFFF : 0xFFCBD5E1);
        applyFilter();
    }

    private void applyFilter() {
        final String q = etSearch.getText().toString().trim().toLowerCase();
        final String qDigits = q.replaceAll("\\D", "");
        final String currentFilter = listFilter;
        final List<ContactItem> snap = new ArrayList<>(allContacts);

        executor.execute(() -> {
            int pendingCnt = 0;
            int doneCnt = 0;
            List<ContactItem> filtered = new ArrayList<>();

            for (ContactItem item : snap) {
                boolean tagged = item.isTagged();
                boolean manualOrNonIndian = item.phoneNorm.isEmpty() || repo.isManualProtected(item);
                if (tagged) {
                    doneCnt++;
                } else if (!manualOrNonIndian) {
                    pendingCnt++;
                }

                if ("PENDING".equals(currentFilter) && (tagged || manualOrNonIndian)) continue;
                if ("DONE".equals(currentFilter) && !tagged) continue;

                if (q.isEmpty()) {
                    filtered.add(item);
                } else {
                    boolean match = item.displayName.toLowerCase().contains(q)
                            || item.phone.toLowerCase().contains(q)
                            || item.phoneNorm.contains(q)
                            || item.previousName.toLowerCase().contains(q);
                    if (!match && !qDigits.isEmpty()) {
                        match = item.phoneNorm.contains(qDigits)
                                || item.phone.replaceAll("\\D", "").contains(qDigits);
                    }
                    if (match) {
                        filtered.add(item);
                    }
                }
            }

            final int pCnt = pendingCnt;
            final int dCnt = doneCnt;
            final int totalCnt = snap.size();
            runOnUiThread(() -> {
                btnFilterPending.setText("⏳ बाकी (" + pCnt + ")");
                btnFilterDone.setText("✅ Khata (" + dCnt + ")");
                btnFilterAll.setText("📋 सभी (" + totalCnt + ")");
                adapter.setItems(filtered);
                onSelectionChanged();
            });
        });
    }

    private void updateHeaderStats() {
        final List<ContactItem> snap = new ArrayList<>(allContacts);
        executor.execute(() -> {
            int histCount = repo.loadHistory().size();
            String statsLine = String.format(
                    "कुल: %d | %s | %s | %s",
                    snap.size(),
                    repo.peekNextCode(snap, ContactRepository.CAT_SERIES),
                    repo.peekNextCode(snap, ContactRepository.CAT_FRAUD),
                    repo.peekNextCode(snap, ContactRepository.CAT_GROUP)
            );
            runOnUiThread(() -> {
                btnHistory.setText("⚙️ Settings (" + histCount + ")");
                tvStats.setText(statsLine);
            });
        });
    }

    private void updateSelHighlight(int activeLimit) {
        btnSel1.setBackgroundTintList(ColorStateList.valueOf(activeLimit == 1 ? 0xFF0284C7 : 0xFF334155));
        btnSel1.setTextColor(activeLimit == 1 ? 0xFFFFFFFF : 0xFFF1F5F9);
        btnSel5.setBackgroundTintList(ColorStateList.valueOf(activeLimit == 5 ? 0xFF0284C7 : 0xFF334155));
        btnSel5.setTextColor(activeLimit == 5 ? 0xFFFFFFFF : 0xFFF1F5F9);
        btnSelAll.setBackgroundTintList(ColorStateList.valueOf(activeLimit == Integer.MAX_VALUE ? 0xFF0284C7 : 0xFF334155));
        btnSelAll.setTextColor(activeLimit == Integer.MAX_VALUE ? 0xFFFFFFFF : 0xFFF1F5F9);
    }

    private void selectFirstNUnedited(int limit) {
        updateSelHighlight(limit);
        for (ContactItem item : allContacts) {
            item.selected = false;
        }
        int count = 0;
        List<ContactItem> visible = adapter.getVisibleItems();
        for (ContactItem item : visible) {
            if (!item.isTagged()) {
                item.selected = true;
                count++;
                if (count >= limit) break;
            }
        }
        adapter.notifyDataSetChanged();
        onSelectionChanged(count);
    }

    private void clearSelection() {
        updateSelHighlight(1);
        for (ContactItem item : allContacts) {
            item.selected = false;
        }
        adapter.notifyDataSetChanged();
        onSelectionChanged(0);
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
        int count = 0;
        for (ContactItem item : allContacts) {
            if (item.selected) count++;
        }
        onSelectionChanged(count);
    }

    private void onSelectionChanged(int count) {
        String label = ContactRepository.CAT_FRAUD.equals(activeMode)
                ? "Fraud (" + count + ")"
                : (ContactRepository.CAT_GROUP.equals(activeMode) ? "Group (" + count + ")" : "Normal (" + count + ")");
        btnEditSelected.setText(label);
        if (btnDeleteSelected != null) {
            btnDeleteSelected.setText("🗑️ (" + count + ")");
        }
    }

    private void runBatchDelete() {
        List<ContactItem> selected = getSelectedItems();
        if (selected.isEmpty()) {
            Toast.makeText(this, "पहले कम से कम 1 कॉन्टैक्ट चुनें", Toast.LENGTH_SHORT).show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("🗑️ पक्का डिलीट करें?")
                .setMessage(selected.size() + " कॉन्टैक्ट्स इस फोन और Firebase Master से हट जाएंगे ताकि वापस न आएं।\n(इनका बैकअप Archive व Settings में सुरक्षित रहेगा)")
                .setPositiveButton("हाँ, डिलीट करें", (d, w) -> {
                    isUpdatingBatch = true;
                    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    progressBar.setVisibility(View.VISIBLE);
                    progressBar.setMax(selected.size());
                    progressBar.setProgress(0);
                    tvStatus.setVisibility(View.VISIBLE);
                    tvStatus.setText("🗑️ डिलीट हो रहा है...");
                    executor.execute(() -> {
                        try {
                            int deleted = repo.deleteContactsPermanently(allContacts, selected, (done, tot) ->
                                    runOnUiThread(() -> {
                                        progressBar.setProgress(done);
                                        tvStatus.setText("🗑️ डिलीट: " + done + " / " + tot);
                                    }));
                            runOnUiThread(() -> {
                                isUpdatingBatch = false;
                                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                                progressBar.setVisibility(View.GONE);
                                tvStatus.setText("🗑️ " + deleted + " कॉन्टैक्ट्स पक्का डिलीट (Archive सुरक्षित)!");
                                applyFilter();
                                onSelectionChanged();
                                updateHeaderStats();
                            });
                        } catch (Exception e) {
                            runOnUiThread(() -> {
                                isUpdatingBatch = false;
                                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                                progressBar.setVisibility(View.GONE);
                                tvStatus.setText("❌ Error: " + e.getMessage());
                            });
                        }
                    });
                })
                .setNegativeButton("रद्द करें", null)
                .show();
    }

    @Override
    public void onSingleEdit(ContactItem item) {
        boolean already = (ContactRepository.CAT_SERIES.equals(activeMode) && item.isSeries())
                || (ContactRepository.CAT_FRAUD.equals(activeMode) && item.isFraud())
                || (ContactRepository.CAT_GROUP.equals(activeMode) && item.isGroup());
        if (already) {
            Toast.makeText(this, "यह कॉन्टैक्ट पहले से " + item.displayName + " सेव है!", Toast.LENGTH_SHORT).show();
            return;
        }
        String nextCode = repo.peekNextCode(allContacts, activeMode);
        new AlertDialog.Builder(this)
                .setTitle("कन्फर्म करें")
                .setMessage((item.displayName.isEmpty() ? item.phone : item.displayName) + " को " + nextCode + " में बदलें?\n(या 'मैन्युअल नाम' चुनें — ऐप इसे कभी नहीं छेड़ेगा)")
                .setPositiveButton("हाँ, " + nextCode + " सेव करें", (d, w) -> executeUpdate(Collections.singletonList(item), activeMode))
                .setNeutralButton("✍️ मैन्युअल नाम", (d, w) -> showManualNameDialog(item))
                .setNegativeButton("रद्द करें", null)
                .show();
    }

    private void showManualNameDialog(ContactItem item) {
        EditText input = new EditText(this);
        input.setHint("जैसे: Dubai Client या Vishal");
        if (!item.displayName.isEmpty()) {
            input.setText(item.displayName);
        }
        new AlertDialog.Builder(this)
                .setTitle("✍️ मैन्युअल नाम सेव करें")
                .setMessage("नंबर: " + item.phone + "\nयह नाम सेव होने के बाद ऐप इसे ऑटो-सिंक या डिलीट में कभी नहीं छेड़ेगा।")
                .setView(input)
                .setPositiveButton("सेव करें", (d, w) -> {
                    String newName = input.getText().toString().trim();
                    if (newName.isEmpty()) return;
                    executor.execute(() -> {
                        try {
                            repo.saveManualContactName(item, newName);
                            runOnUiThread(() -> {
                                tvStatus.setVisibility(View.VISIBLE);
                                tvStatus.setText("✋ मैन्युअल सेव: " + newName + " (सुरक्षित)");
                                applyFilter();
                            });
                        } catch (Exception e) {
                            runOnUiThread(() -> Toast.makeText(this, "Error: " + e.getMessage(), Toast.LENGTH_LONG).show());
                        }
                    });
                })
                .setNegativeButton("रद्द करें", null)
                .show();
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
        View layoutDups = dialog.findViewById(R.id.layoutDuplicatesList);

        TextView tvBoxNormalTitle = dialog.findViewById(R.id.tvBoxNormalTitle);
        TextView tvBoxFraudTitle = dialog.findViewById(R.id.tvBoxFraudTitle);
        TextView tvBoxGroupTitle = dialog.findViewById(R.id.tvBoxGroupTitle);
        TextView tvBoxDeletedTitle = dialog.findViewById(R.id.tvBoxDeletedTitle);
        TextView tvBoxDeletedForeignTitle = dialog.findViewById(R.id.tvBoxDeletedForeignTitle);
        TextView tvBoxDeletedNoPhoneTitle = dialog.findViewById(R.id.tvBoxDeletedNoPhoneTitle);
        TextView tvBoxDuplicatesTitle = dialog.findViewById(R.id.tvBoxDuplicatesTitle);
        TextView tvBoxTransferTitle = dialog.findViewById(R.id.tvBoxTransferTitle);
        TextView tvDupSummary = dialog.findViewById(R.id.tvDupSummary);
        EditText etFirebaseUrl = dialog.findViewById(R.id.etFirebaseUrl);
        Button btnFirebaseLogs = dialog.findViewById(R.id.btnFirebaseLogs);
        ProgressBar pbSettings = dialog.findViewById(R.id.pbSettingsProgress);
        TextView tvSettingsProgress = dialog.findViewById(R.id.tvSettingsProgress);
        etFirebaseUrl.setText(repo.getFirebaseUrl());
        etFirebaseUrl.setVisibility(View.GONE);

        TextView tvOneDriveStatus = dialog.findViewById(R.id.tvOneDriveStatus);
        EditText etOneDriveClientId = dialog.findViewById(R.id.etOneDriveClientId);
        Button btnOneDriveLogs = dialog.findViewById(R.id.btnOneDriveLogs);
        etOneDriveClientId.setText(repo.getOneDrive().getClientId());

        Button btnSelectAll = dialog.findViewById(R.id.btnHistSelectAll);
        Button btnUndoSel = dialog.findViewById(R.id.btnHistUndoSel);
        Button btnUndoAll = dialog.findViewById(R.id.btnHistUndoAll);
        TextView tvHistEmpty = dialog.findViewById(R.id.tvHistEmpty);
        RecyclerView rvHist = dialog.findViewById(R.id.rvHistory);
        rvHist.setLayoutManager(new LinearLayoutManager(this));
        RecyclerView rvDups = dialog.findViewById(R.id.rvDuplicates);
        rvDups.setLayoutManager(new LinearLayoutManager(this));

        final String[] activeCategory = {ContactRepository.CAT_SERIES};
        final HistoryAdapter[] histAdapterHolder = new HistoryAdapter[1];
        final DuplicateAdapter[] dupAdapterHolder = new DuplicateAdapter[1];

        Runnable refreshHomeCounts = () -> {
            tvBoxDuplicatesTitle.setText("🔁 Duplicate Numbers (गिनती हो रही है...)");
            final List<ContactItem> snap = new ArrayList<>(allContacts);
            executor.execute(() -> {
                int nCnt = 0, fCnt = 0, gCnt = 0, dCnt = 0, dfCnt = 0, dnpCnt = 0;
                for (ContactRepository.HistoryEntry he : repo.loadHistory()) {
                    if (ContactRepository.CAT_FRAUD.equals(he.category)) fCnt++;
                    else if (ContactRepository.CAT_GROUP.equals(he.category)) gCnt++;
                    else if (ContactRepository.CAT_DELETED_DUP.equals(he.category)) dCnt++;
                    else if (ContactRepository.CAT_DELETED_FOREIGN.equals(he.category)) dfCnt++;
                    else if (ContactRepository.CAT_DELETED_NO_PHONE.equals(he.category)) dnpCnt++;
                    else nCnt++;
                }
                List<ContactRepository.DuplicateGroup> dups = repo.getDuplicateGroups(snap);
                int extraCopies = 0;
                for (ContactRepository.DuplicateGroup dg : dups) extraCopies += (dg.count - 1);
                int fbLogs = repo.loadFirebaseLogs().size();
                int odLogs = repo.getOneDrive().loadLogs().size();
                int trLogs = repo.loadTransferLogs().size();
                boolean odConn = repo.getOneDrive().isConnected();

                final int fn = nCnt, ff = fCnt, fg = gCnt, fd = dCnt, fdf = dfCnt, fdnp = dnpCnt, fdups = dups.size(), fextra = extraCopies;
                runOnUiThread(() -> {
                    tvBoxNormalTitle.setText("✅ Normal Customer (" + fn + ")");
                    tvBoxFraudTitle.setText("🚫 Fraud Customer (" + ff + ")");
                    tvBoxGroupTitle.setText("👥 Group Customer (" + fg + ")");
                    tvBoxDeletedTitle.setText("🗑️ Deleted Duplicates (" + fd + ")");
                    tvBoxDeletedForeignTitle.setText("🌍 हटाए गए विदेशी / छोटे नंबर (" + fdf + ")");
                    tvBoxDeletedNoPhoneTitle.setText("📵 बिना नंबर वाले हटाए गए कॉन्टैक्ट (" + fdnp + ")");
                    tvBoxDuplicatesTitle.setText("🔁 Duplicate Numbers (" + fdups + " नंबर • " + fextra + " एक्स्ट्रा)");
                    tvBoxTransferTitle.setText("📲 4-Phone Transfer History (" + trLogs + ")");
                    btnFirebaseLogs.setText("🕒 Backup Upload History देखें (" + fbLogs + ")");
                    tvOneDriveStatus.setText(odConn ? "☁️ OneDrive Auto-Backup (Connected ✅)" : "☁️ OneDrive Auto-Backup (Not Connected)");
                    tvOneDriveStatus.setTextColor(odConn ? 0xFF4ADE80 : 0xFF38BDF8);
                    etOneDriveClientId.setVisibility(View.GONE);
                    dialog.findViewById(R.id.btnOneDriveConnect).setVisibility(odConn ? View.GONE : View.VISIBLE);
                    btnOneDriveLogs.setText("🕒 OneDrive Upload History (" + odLogs + ")");
                });
            });
        };

        Runnable refreshDuplicatesList = () -> {
            tvDupSummary.setText("⏳ डुप्लिकेट नंबर गिने जा रहे हैं...");
            final List<ContactItem> snap = new ArrayList<>(allContacts);
            executor.execute(() -> {
                List<ContactRepository.DuplicateGroup> dups = repo.getDuplicateGroups(snap);
                int extraCopies = 0;
                for (ContactRepository.DuplicateGroup dg : dups) extraCopies += (dg.count - 1);
                final int fextra = extraCopies;
                runOnUiThread(() -> {
                    tvDupSummary.setText(String.format(
                            "फोन में कुल: %d | डबल नंबर: %d | एक्स्ट्रा कॉपी: %d",
                            snap.size(), dups.size(), fextra
                    ));
                    dupAdapterHolder[0].setItems(dups);
                });
            });
        };

        Runnable refreshCategoryList = () -> {
            final String targetCat = activeCategory[0];
            executor.execute(() -> {
                List<ContactRepository.HistoryEntry> filtered = new ArrayList<>();
                for (ContactRepository.HistoryEntry he : repo.loadHistory()) {
                    if (targetCat.equals(he.category)) {
                        filtered.add(he);
                    }
                }
                runOnUiThread(() -> {
                    tvHistEmpty.setVisibility(filtered.isEmpty() ? View.VISIBLE : View.GONE);
                    histAdapterHolder[0].setItems(filtered);
                    btnUndoSel.setText("↩️ Undo Selected (0)");
                });
            });
        };

        Runnable showHome = () -> {
            layoutHome.setVisibility(View.VISIBLE);
            layoutList.setVisibility(View.GONE);
            layoutDups.setVisibility(View.GONE);
            btnBack.setVisibility(View.GONE);
            tvTitle.setText("⚙️ Settings & Backup");
            refreshHomeCounts.run();
        };

        Runnable openCategory = () -> {
            layoutHome.setVisibility(View.GONE);
            layoutList.setVisibility(View.VISIBLE);
            layoutDups.setVisibility(View.GONE);
            btnBack.setVisibility(View.VISIBLE);
            if (ContactRepository.CAT_FRAUD.equals(activeCategory[0])) tvTitle.setText("🚫 Fraud Customer");
            else if (ContactRepository.CAT_GROUP.equals(activeCategory[0])) tvTitle.setText("👥 Group Customer");
            else if (ContactRepository.CAT_DELETED_DUP.equals(activeCategory[0])) tvTitle.setText("🗑️ Deleted Duplicates");
            else if (ContactRepository.CAT_DELETED_FOREIGN.equals(activeCategory[0])) tvTitle.setText("🌍 हटाए गए विदेशी / छोटे नंबर");
            else if (ContactRepository.CAT_DELETED_NO_PHONE.equals(activeCategory[0])) tvTitle.setText("📵 बिना नंबर वाले हटाए गए कॉन्टैक्ट");
            else tvTitle.setText("✅ Normal Customer");
            refreshCategoryList.run();
        };

        dupAdapterHolder[0] = new DuplicateAdapter(new DuplicateAdapter.Listener() {
            @Override
            public void onCleanGroup(ContactRepository.DuplicateGroup group) {
                executor.execute(() -> {
                    try {
                        int removed = repo.cleanSingleDuplicateGroup(group, allContacts);
                        runOnUiThread(() -> {
                            Toast.makeText(MainActivity.this, "🧹 " + removed + " डबल कॉपी बैकअप के साथ साफ!", Toast.LENGTH_SHORT).show();
                            applyFilter();
                            updateHeaderStats();
                            refreshDuplicatesList.run();
                            refreshHomeCounts.run();
                        });
                    } catch (Exception e) {
                        runOnUiThread(() -> Toast.makeText(MainActivity.this, "Error: " + e.getMessage(), Toast.LENGTH_LONG).show());
                    }
                });
            }

            @Override
            public void onInspectGroup(ContactRepository.DuplicateGroup group) {
                String[] lines = new String[group.items.size()];
                for (int i = 0; i < group.items.size(); i++) {
                    ContactItem ci = group.items.get(i);
                    String n = (ci.displayName == null || ci.displayName.isEmpty()) ? "(नाम खाली)" : ci.displayName;
                    lines[i] = (i + 1) + ". " + n + "  [" + ci.accountInfo + "]";
                }
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle(group.phoneDisplay + " — कुल " + group.count + " कॉपी")
                        .setItems(lines, null)
                        .setPositiveButton("🧹 1 रखकर बाकी साफ करें", (d, w) -> onCleanGroup(group))
                        .setNegativeButton("बंद करें", null)
                        .show();
            }
        });
        rvDups.setAdapter(dupAdapterHolder[0]);

        dialog.findViewById(R.id.boxDuplicates).setOnClickListener(v -> {
            layoutHome.setVisibility(View.GONE);
            layoutList.setVisibility(View.GONE);
            layoutDups.setVisibility(View.VISIBLE);
            btnBack.setVisibility(View.VISIBLE);
            tvTitle.setText("🔁 Duplicate Numbers");
            refreshDuplicatesList.run();
        });

        dialog.findViewById(R.id.boxTransferHistory).setOnClickListener(v -> executor.execute(() -> {
            List<String> logs = repo.loadTransferLogs();
            runOnUiThread(() -> {
                if (logs.isEmpty()) {
                    Toast.makeText(this, "अभी तक कोई 4-Phone ट्रांसफर नहीं हुआ है", Toast.LENGTH_SHORT).show();
                    return;
                }
                new AlertDialog.Builder(this)
                        .setTitle("📲 4-Phone Transfer History (" + logs.size() + ")")
                        .setItems(logs.toArray(new String[0]), null)
                        .setNegativeButton("बंद करें", null)
                        .show();
            });
        }));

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
        dialog.findViewById(R.id.boxDeletedDup).setOnClickListener(v -> { activeCategory[0] = ContactRepository.CAT_DELETED_DUP; openCategory.run(); });
        dialog.findViewById(R.id.boxDeletedForeign).setOnClickListener(v -> { activeCategory[0] = ContactRepository.CAT_DELETED_FOREIGN; openCategory.run(); });
        dialog.findViewById(R.id.boxDeletedNoPhone).setOnClickListener(v -> { activeCategory[0] = ContactRepository.CAT_DELETED_NO_PHONE; openCategory.run(); });

        dialog.findViewById(R.id.btnImportWhatsApp).setOnClickListener(v -> {
            pbSettings.setVisibility(View.VISIBLE);
            tvSettingsProgress.setVisibility(View.VISIBLE);
            tvSettingsProgress.setText("⏳ WhatsApp / Business के नंबर जांचे जा रहे हैं...");
            executor.execute(() -> {
                try {
                    int imported = repo.importMissingWhatsAppContacts(allContacts, (done, tot) ->
                            runOnUiThread(() -> {
                                pbSettings.setMax(tot);
                                pbSettings.setProgress(done);
                                tvSettingsProgress.setText("📲 WhatsApp से लाए गए: " + done + " / " + tot);
                            }));
                    if (imported > 0) {
                        List<ContactItem> refreshed = repo.loadAllContacts();
                        runOnUiThread(() -> {
                            allContacts.clear();
                            allContacts.addAll(refreshed);
                            pbSettings.setVisibility(View.GONE);
                            tvSettingsProgress.setText("✅ WhatsApp / Business से " + imported + " नए नंबर फोन में आ गए!");
                            applyFilter();
                            updateHeaderStats();
                            refreshHomeCounts.run();
                        });
                    } else {
                        runOnUiThread(() -> {
                            pbSettings.setVisibility(View.GONE);
                            tvSettingsProgress.setText("✅ WhatsApp / Business के सभी 10-डिजिट नंबर पहले से फोन में हैं!");
                        });
                    }
                } catch (Exception e) {
                    runOnUiThread(() -> {
                        pbSettings.setVisibility(View.GONE);
                        tvSettingsProgress.setText("❌ Error: " + e.getMessage());
                    });
                }
            });
        });

        dialog.findViewById(R.id.btnCleanAllDup).setOnClickListener(v ->
                new AlertDialog.Builder(this)
                        .setTitle("डबल नंबर साफ करें?")
                        .setMessage("सभी डबल फ़ोन नंबर में से 1 रखा जाएगा और बाकी बैकअप ('Deleted Duplicates') में सेव होकर फोन से हट जाएंगे। आगे बढ़ें?")
                        .setPositiveButton("हाँ, साफ करें", (d, w) -> {
                            pbSettings.setVisibility(View.VISIBLE);
                            tvSettingsProgress.setVisibility(View.VISIBLE);
                            tvSettingsProgress.setText("⏳ डबल नंबर साफ हो रहे हैं...");
                            executor.execute(() -> {
                                try {
                                    int cleaned = repo.cleanAllDuplicates(allContacts, (done, tot) ->
                                            runOnUiThread(() -> {
                                                pbSettings.setMax(tot);
                                                pbSettings.setProgress(done);
                                                tvSettingsProgress.setText("साफ हुए: " + done + " / " + tot);
                                            }));
                                    runOnUiThread(() -> {
                                        pbSettings.setVisibility(View.GONE);
                                        tvSettingsProgress.setText("🧹 " + cleaned + " डबल नंबर बैकअप के साथ साफ हुए!");
                                        applyFilter();
                                        updateHeaderStats();
                                        refreshHomeCounts.run();
                                    });
                                } catch (Exception e) {
                                    runOnUiThread(() -> {
                                        pbSettings.setVisibility(View.GONE);
                                        tvSettingsProgress.setText("❌ Error: " + e.getMessage());
                                    });
                                }
                            });
                        })
                        .setNegativeButton("रद्द करें", null)
                        .show()
        );

        dialog.findViewById(R.id.btnMasterRestoreOriginal).setOnClickListener(v -> {
            List<ContactRepository.HistoryEntry> allHist = repo.loadHistory();
            if (allHist.isEmpty()) {
                Toast.makeText(this, "अभी कोई बदलाव नहीं हुआ है", Toast.LENGTH_SHORT).show();
                return;
            }
            new AlertDialog.Builder(this)
                    .setTitle("🔄 सब कुछ पहले जैसा करें?")
                    .setMessage("कुल " + allHist.size() + " कॉन्टैक्ट्स (बदले हुए नाम + डिलीट हुए डबल नंबर) वापस बिल्कुल पहले जैसे हो जाएंगे। आगे बढ़ें?")
                    .setPositiveButton("हाँ, सब वापस लाएं", (d, w) -> {
                        pbSettings.setVisibility(View.VISIBLE);
                        pbSettings.setMax(allHist.size());
                        pbSettings.setProgress(0);
                        tvSettingsProgress.setVisibility(View.VISIBLE);
                        tvSettingsProgress.setText("⏳ सभी कॉन्टैक्ट्स वापस आ रहे हैं...");
                        executor.execute(() -> {
                            try {
                                int undone = repo.undoHistoryEntries(allHist, allContacts, (done, tot) ->
                                        runOnUiThread(() -> {
                                            pbSettings.setMax(tot);
                                            pbSettings.setProgress(done);
                                            tvSettingsProgress.setText("वापस हो रहे हैं: " + done + " / " + tot);
                                        }));
                                runOnUiThread(() -> {
                                    pbSettings.setVisibility(View.GONE);
                                    tvSettingsProgress.setText("✅ " + undone + " कॉन्टैक्ट्स बिल्कुल पहले जैसे वापस आ गए!");
                                    loadContactsAsync();
                                    refreshHomeCounts.run();
                                });
                            } catch (Exception e) {
                                runOnUiThread(() -> {
                                    pbSettings.setVisibility(View.GONE);
                                    tvSettingsProgress.setText("❌ Error: " + e.getMessage());
                                });
                            }
                        });
                    })
                    .setNegativeButton("रद्द करें", null)
                    .show();
        });

        dialog.findViewById(R.id.btnFirebasePush).setOnClickListener(v -> {
            String url = etFirebaseUrl.getText().toString().trim();
            executor.execute(() -> {
                try {
                    int cnt = repo.syncToFirebase(url);
                    runOnUiThread(() -> {
                        Toast.makeText(this, "🔥 " + cnt + " कॉन्टैक्ट्स Firebase पर सेव हो गए!", Toast.LENGTH_LONG).show();
                        refreshHomeCounts.run();
                    });
                } catch (Exception e) {
                    runOnUiThread(() -> Toast.makeText(this, "Firebase Error: " + e.getMessage(), Toast.LENGTH_LONG).show());
                }
            });
        });

        btnFirebaseLogs.setOnClickListener(v -> {
            List<String> logs = repo.loadFirebaseLogs();
            if (logs.isEmpty()) {
                Toast.makeText(this, "अभी तक कोई Firebase बैकअप अपलोड नहीं हुआ है", Toast.LENGTH_SHORT).show();
                return;
            }
            new AlertDialog.Builder(this)
                    .setTitle("🕒 Firebase Backup Upload History")
                    .setItems(logs.toArray(new String[0]), null)
                    .setNegativeButton("बंद करें", null)
                    .show();
        });

        dialog.findViewById(R.id.btnOneDriveConnect).setOnClickListener(v -> {
            try {
                String authUrl = repo.getOneDrive().buildAuthUrl(etOneDriveClientId.getText().toString());
                openInAppOneDriveLogin(authUrl, dialog, refreshHomeCounts);
            } catch (Exception e) {
                Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show();
            }
        });

        dialog.findViewById(R.id.btnOneDrivePush).setOnClickListener(v -> executor.execute(() -> {
            try {
                int cnt = repo.syncToOneDriveNow(allContacts);
                runOnUiThread(() -> {
                    Toast.makeText(this, "☁️ " + cnt + " कॉन्टैक्ट्स OneDrive पर सेव हो गए!", Toast.LENGTH_LONG).show();
                    refreshHomeCounts.run();
                });
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this, "OneDrive Error: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }));

        dialog.findViewById(R.id.btnOneDrivePull).setOnClickListener(v -> executor.execute(() -> {
            try {
                int cnt = repo.restoreFromOneDrive();
                runOnUiThread(() -> {
                    Toast.makeText(this, "✅ OneDrive से " + cnt + " कॉन्टैक्ट्स Restore हो गए!", Toast.LENGTH_LONG).show();
                    updateHeaderStats();
                    refreshHomeCounts.run();
                });
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this, "OneDrive Error: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }));

        btnOneDriveLogs.setOnClickListener(v -> {
            List<String> logs = repo.getOneDrive().loadLogs();
            if (logs.isEmpty()) {
                Toast.makeText(this, "अभी तक कोई OneDrive अपलोड नहीं हुआ है — पहले 'Save Now' दबाकर टेस्ट करें", Toast.LENGTH_LONG).show();
                return;
            }
            new AlertDialog.Builder(this)
                    .setTitle("☁️ OneDrive Backup History (कुल " + logs.size() + ")")
                    .setItems(logs.toArray(new String[0]), null)
                    .setPositiveButton("☁️ अभी नया बैकअप भेजें", (d, w) -> dialog.findViewById(R.id.btnOneDrivePush).performClick())
                    .setNegativeButton("बंद करें", null)
                    .show();
        });

        dialog.findViewById(R.id.btnFirebasePull).setOnClickListener(v -> {
            String url = etFirebaseUrl.getText().toString().trim();
            executor.execute(() -> {
                try {
                    int cnt = repo.restoreFromFirebase(url);
                    runOnUiThread(() -> {
                        Toast.makeText(this, "✅ Firebase से " + cnt + " कॉन्टैक्ट्स Restore हो गए!", Toast.LENGTH_LONG).show();
                        updateHeaderStats();
                        refreshHomeCounts.run();
                    });
                } catch (Exception e) {
                    runOnUiThread(() -> Toast.makeText(this, "Firebase Error: " + e.getMessage(), Toast.LENGTH_LONG).show());
                }
            });
        });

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

    private void openInAppOneDriveLogin(String authUrl, Dialog settingsDialog, Runnable refreshHomeCounts) {
        Dialog webDialog = new Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        webDialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        WebView wv = new WebView(this);
        WebSettings ws = wv.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        applySafeAreaPadding(wv, 0);

        wv.setWebViewClient(new WebViewClient() {
            private boolean handled = false;

            private boolean checkRedirect(Uri uri) {
                if (uri != null && "contactseries".equalsIgnoreCase(uri.getScheme()) && "auth".equalsIgnoreCase(uri.getHost())) {
                    if (handled) return true;
                    handled = true;
                    webDialog.dismiss();
                    executor.execute(() -> {
                        try {
                            repo.getOneDrive().handleAuthRedirect(uri);
                            int cnt = repo.syncToOneDriveNow(allContacts);
                            runOnUiThread(() -> {
                                Toast.makeText(MainActivity.this, "✅ OneDrive जुड़ गया (" + cnt + " कॉन्टैक्ट्स बैकअप)!", Toast.LENGTH_LONG).show();
                                refreshHomeCounts.run();
                            });
                        } catch (Exception e) {
                            repo.getOneDrive().logError(e.getMessage());
                            runOnUiThread(() -> Toast.makeText(MainActivity.this, "OneDrive Error: " + e.getMessage(), Toast.LENGTH_LONG).show());
                        }
                    });
                    return true;
                }
                return false;
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return checkRedirect(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return checkRedirect(Uri.parse(url));
            }
        });

        wv.loadUrl(authUrl);
        webDialog.setContentView(wv);
        webDialog.show();
    }

    private void confirmAndUndo(List<ContactRepository.HistoryEntry> list, Runnable refreshList, Runnable refreshCounts) {
        new AlertDialog.Builder(this)
                .setTitle("पुराने नाम / कॉन्टैक्ट वापस लाएं?")
                .setMessage(list.size() + " कॉन्टैक्ट्स को वापस पहले जैसा करें?")
                .setPositiveButton("हाँ, वापस लाएं", (d, w) -> executor.execute(() -> {
                    try {
                        int undone = repo.undoHistoryEntries(list, allContacts, null);
                        runOnUiThread(() -> {
                            Toast.makeText(this, "✅ " + undone + " कॉन्टैक्ट्स वापस आ गए!", Toast.LENGTH_SHORT).show();
                            loadContactsAsync();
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
        String nextCode = repo.peekNextCode(allContacts, category);
        new AlertDialog.Builder(this)
                .setTitle("कन्फर्म करें")
                .setMessage(selected.size() + " कॉन्टैक्ट्स को " + nextCode + " से सेव करें?\n(डबल नंबर बैकअप में सेव होकर साफ हो जाएंगे)")
                .setPositiveButton("हाँ, सेव करें", (d, w) -> executeUpdate(selected, category))
                .setNegativeButton("रद्द करें", null)
                .show();
    }

    private void executeUpdate(List<ContactItem> targets, String category) {
        isUpdatingBatch = true;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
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
                    isUpdatingBatch = false;
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    progressBar.setVisibility(View.GONE);
                    tvStatus.setText("✅ " + done + " सेव हो गए (डबल नंबर बैकअप + साफ)!");
                    applyFilter();
                    onSelectionChanged();
                    updateHeaderStats();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    isUpdatingBatch = false;
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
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

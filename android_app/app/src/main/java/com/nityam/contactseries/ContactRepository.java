package com.nityam.contactseries;

import android.content.ContentProviderOperation;
import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.provider.ContactsContract;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public class ContactRepository {
    private static final String PREFS = "contact_series_prefs";
    private static final String KEY_NEXT_S = "next_s_number";
    private static final String KEY_NEXT_FRAUD = "next_fraud_number";
    private static final String HISTORY_FILE = "edit_history.json";

    // Read-only / third-party messenger account types that Google Contacts ignores
    private static final Set<String> READ_ONLY_ACCOUNTS = new HashSet<>(Arrays.asList(
            "com.whatsapp",
            "com.whatsapp.w4b",
            "org.telegram.messenger",
            "com.truecaller",
            "com.viber.voip",
            "com.facebook.katana",
            "com.facebook.orca",
            "com.skype.raider",
            "com.imo.android.imoim"
    ));

    private final Context context;
    private final SharedPreferences prefs;

    public interface ProgressListener {
        void onProgress(int done, int total);
    }

    public static class HistoryEntry {
        public long contactId;
        public String oldName;
        public String newName;
        public String phone;
        public String time;
    }

    public ContactRepository(Context context) {
        this.context = context.getApplicationContext();
        this.prefs = this.context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public int getNextSNumber() {
        return prefs.getInt(KEY_NEXT_S, 1);
    }

    public int getNextFraudNumber() {
        return prefs.getInt(KEY_NEXT_FRAUD, 1);
    }

    public String peekNextSCode() {
        return "S" + getNextSNumber();
    }

    public String peekNextFraudCode() {
        return "Fraud CTM " + getNextFraudNumber();
    }

    private void setNextSNumber(int val) {
        prefs.edit().putInt(KEY_NEXT_S, val).apply();
    }

    private void setNextFraudNumber(int val) {
        prefs.edit().putInt(KEY_NEXT_FRAUD, val).apply();
    }

    public static String normalizePhone(String raw) {
        if (raw == null) return "";
        String digits = raw.replaceAll("\\D", "");
        if (digits.length() >= 10) {
            return digits.substring(digits.length() - 10);
        }
        return digits;
    }

    public List<ContactItem> loadAllContacts() {
        ContentResolver cr = context.getContentResolver();

        // Collect all writable RawContacts (prioritizing com.google) per contactId
        Map<Long, List<Long>> writableRawMap = new HashMap<>();
        Map<Long, List<Long>> fallbackRawMap = new HashMap<>();

        try (Cursor rc = cr.query(
                ContactsContract.RawContacts.CONTENT_URI,
                new String[]{
                        ContactsContract.RawContacts._ID,
                        ContactsContract.RawContacts.CONTACT_ID,
                        ContactsContract.RawContacts.ACCOUNT_TYPE
                },
                ContactsContract.RawContacts.DELETED + "=0",
                null,
                null
        )) {
            if (rc != null) {
                int idxRaw = rc.getColumnIndex(ContactsContract.RawContacts._ID);
                int idxCid = rc.getColumnIndex(ContactsContract.RawContacts.CONTACT_ID);
                int idxAcc = rc.getColumnIndex(ContactsContract.RawContacts.ACCOUNT_TYPE);
                while (rc.moveToNext()) {
                    long cid = rc.getLong(idxCid);
                    long rid = rc.getLong(idxRaw);
                    String accType = idxAcc >= 0 ? rc.getString(idxAcc) : null;

                    fallbackRawMap.computeIfAbsent(cid, k -> new ArrayList<>()).add(rid);
                    if (accType == null || !READ_ONLY_ACCOUNTS.contains(accType)) {
                        List<Long> list = writableRawMap.computeIfAbsent(cid, k -> new ArrayList<>());
                        if ("com.google".equals(accType)) {
                            list.add(0, rid); // Prioritize Google account raw contacts
                        } else {
                            list.add(rid);
                        }
                    }
                }
            }
        }

        // Load history map for "previousName" display
        Map<Long, String> prevNameMap = new HashMap<>();
        for (HistoryEntry h : loadHistory()) {
            if (!prevNameMap.containsKey(h.contactId) && h.oldName != null && !h.oldName.isEmpty()) {
                prevNameMap.put(h.contactId, h.oldName);
            }
        }

        Map<Long, ContactItem> itemsMap = new LinkedHashMap<>();
        try (Cursor c = cr.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                new String[]{
                        ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                        ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY,
                        ContactsContract.CommonDataKinds.Phone.NUMBER
                },
                null,
                null,
                ContactsContract.CommonDataKinds.Phone.CONTACT_ID + " ASC"
        )) {
            if (c != null) {
                int idxCid = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.CONTACT_ID);
                int idxName = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY);
                int idxNum = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER);
                while (c.moveToNext()) {
                    long cid = c.getLong(idxCid);
                    if (itemsMap.containsKey(cid)) continue;
                    List<Long> rawIds = writableRawMap.get(cid);
                    if (rawIds == null || rawIds.isEmpty()) {
                        rawIds = fallbackRawMap.get(cid);
                    }
                    String name = c.getString(idxName);
                    String num = c.getString(idxNum);
                    ContactItem item = new ContactItem(cid, rawIds, name, num, normalizePhone(num));
                    String prev = prevNameMap.get(cid);
                    if (prev != null) {
                        item.previousName = prev;
                    }
                    itemsMap.put(cid, item);
                }
            }
        }

        return new ArrayList<>(itemsMap.values());
    }

    private boolean hasStructuredNameRow(long rawContactId) {
        ContentResolver cr = context.getContentResolver();
        try (Cursor c = cr.query(
                ContactsContract.Data.CONTENT_URI,
                new String[]{ContactsContract.Data._ID},
                ContactsContract.Data.RAW_CONTACT_ID + "=? AND " + ContactsContract.Data.MIMETYPE + "=?",
                new String[]{
                        String.valueOf(rawContactId),
                        ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE
                },
                null
        )) {
            return c != null && c.moveToFirst();
        }
    }

    private void addUpdateNameOpsForContact(ArrayList<ContentProviderOperation> ops, List<Long> rawContactIds, String newName) {
        for (long rawContactId : rawContactIds) {
            if (hasStructuredNameRow(rawContactId)) {
                ops.add(ContentProviderOperation.newUpdate(ContactsContract.Data.CONTENT_URI)
                        .withSelection(
                                ContactsContract.Data.RAW_CONTACT_ID + "=? AND " + ContactsContract.Data.MIMETYPE + "=?",
                                new String[]{
                                        String.valueOf(rawContactId),
                                        ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE
                                }
                        )
                        .withValue(ContactsContract.CommonDataKinds.StructuredName.PREFIX, "")
                        .withValue(ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME, newName)
                        .withValue(ContactsContract.CommonDataKinds.StructuredName.MIDDLE_NAME, "")
                        .withValue(ContactsContract.CommonDataKinds.StructuredName.FAMILY_NAME, "")
                        .withValue(ContactsContract.CommonDataKinds.StructuredName.SUFFIX, "")
                        .withValue(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, newName)
                        .build());
            } else {
                ops.add(ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValue(ContactsContract.Data.RAW_CONTACT_ID, rawContactId)
                        .withValue(ContactsContract.Data.MIMETYPE,
                                ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                        .withValue(ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME, newName)
                        .withValue(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, newName)
                        .build());
            }
        }
    }

    public int applySeriesToContacts(List<ContactItem> targets, boolean isFraud, ProgressListener listener) throws Exception {
        ContentResolver cr = context.getContentResolver();

        // Filter out already-assigned contacts to prevent S1 -> S2 overwrite bug!
        List<ContactItem> eligible = new ArrayList<>();
        for (ContactItem item : targets) {
            if (!isFraud && item.isSeries()) {
                item.selected = false;
                continue;
            }
            if (isFraud && item.isFraud()) {
                item.selected = false;
                continue;
            }
            if (!item.rawContactIds.isEmpty()) {
                eligible.add(item);
            }
        }

        int total = eligible.size();
        if (total == 0) return 0;

        int nextS = getNextSNumber();
        int nextFraud = getNextFraudNumber();
        String nowStr = new SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(new Date());

        ArrayList<ContentProviderOperation> ops = new ArrayList<>();
        List<HistoryEntry> newHistory = new ArrayList<>();
        int done = 0;

        for (int i = 0; i < total; i++) {
            ContactItem item = eligible.get(i);
            String oldName = item.displayName;
            String newName;
            if (isFraud) {
                newName = "Fraud CTM " + nextFraud;
                nextFraud++;
            } else {
                newName = "S" + nextS;
                nextS++;
            }
            addUpdateNameOpsForContact(ops, item.rawContactIds, newName);

            if (item.previousName.isEmpty() && !oldName.isEmpty()) {
                item.previousName = oldName;
            }
            item.displayName = newName;
            item.selected = false;

            HistoryEntry he = new HistoryEntry();
            he.contactId = item.contactId;
            he.oldName = oldName;
            he.newName = newName;
            he.phone = item.phone;
            he.time = nowStr;
            newHistory.add(he);

            if (ops.size() >= 40 || i == total - 1) {
                cr.applyBatch(ContactsContract.AUTHORITY, ops);
                ops.clear();
                done = i + 1;
                if (isFraud) {
                    setNextFraudNumber(nextFraud);
                } else {
                    setNextSNumber(nextS);
                }
                if (listener != null) {
                    listener.onProgress(done, total);
                }
            }
        }

        appendHistory(newHistory);
        return done;
    }

    public String markPastedNumberAsFraud(String rawPhone, List<ContactItem> cachedContacts) throws Exception {
        String norm = normalizePhone(rawPhone);
        if (norm.isEmpty()) {
            throw new IllegalArgumentException("सही फ़ोन नंबर डालें");
        }

        ContactItem match = null;
        for (ContactItem item : cachedContacts) {
            if (norm.equals(item.phoneNorm)) {
                match = item;
                break;
            }
        }

        if (match != null && match.isFraud()) {
            return match.displayName + " (यह पहले से Fraud CTM में है)";
        }

        int nextFraud = getNextFraudNumber();
        String fraudName = "Fraud CTM " + nextFraud;
        String nowStr = new SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(new Date());

        ContentResolver cr = context.getContentResolver();
        if (match != null) {
            String oldName = match.displayName;
            ArrayList<ContentProviderOperation> ops = new ArrayList<>();
            addUpdateNameOpsForContact(ops, match.rawContactIds, fraudName);
            cr.applyBatch(ContactsContract.AUTHORITY, ops);
            if (match.previousName.isEmpty() && !oldName.isEmpty()) {
                match.previousName = oldName;
            }
            match.displayName = fraudName;
            setNextFraudNumber(nextFraud + 1);

            HistoryEntry he = new HistoryEntry();
            he.contactId = match.contactId;
            he.oldName = oldName;
            he.newName = fraudName;
            he.phone = match.phone;
            he.time = nowStr;
            appendHistory(java.util.Collections.singletonList(he));

            return fraudName + " (मौजूदा कॉन्टैक्ट अपडेट हुआ)";
        } else {
            ArrayList<ContentProviderOperation> ops = new ArrayList<>();
            ops.add(ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                    .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                    .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null)
                    .build());
            ops.add(ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                    .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                    .withValue(ContactsContract.Data.MIMETYPE,
                            ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                    .withValue(ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME, fraudName)
                    .build());
            ops.add(ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                    .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                    .withValue(ContactsContract.Data.MIMETYPE,
                            ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE)
                    .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, rawPhone.trim())
                    .withValue(ContactsContract.CommonDataKinds.Phone.TYPE,
                            ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE)
                    .build());
            cr.applyBatch(ContactsContract.AUTHORITY, ops);
            setNextFraudNumber(nextFraud + 1);

            HistoryEntry he = new HistoryEntry();
            he.contactId = -1;
            he.oldName = "(नया नंबर)";
            he.newName = fraudName;
            he.phone = rawPhone.trim();
            he.time = nowStr;
            appendHistory(java.util.Collections.singletonList(he));

            return fraudName + " (नया फ्रॉड कॉन्टैक्ट सेव हुआ)";
        }
    }

    public boolean restoreOldName(HistoryEntry entry, List<ContactItem> cachedContacts) throws Exception {
        ContactItem target = null;
        for (ContactItem c : cachedContacts) {
            if (c.contactId == entry.contactId) {
                target = c;
                break;
            }
        }
        if (target == null || target.rawContactIds.isEmpty()) return false;

        ArrayList<ContentProviderOperation> ops = new ArrayList<>();
        addUpdateNameOpsForContact(ops, target.rawContactIds, entry.oldName);
        context.getContentResolver().applyBatch(ContactsContract.AUTHORITY, ops);
        target.displayName = entry.oldName;
        return true;
    }

    public synchronized List<HistoryEntry> loadHistory() {
        List<HistoryEntry> list = new ArrayList<>();
        File file = new File(context.getFilesDir(), HISTORY_FILE);
        if (!file.exists()) return list;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            JSONArray arr = new JSONArray(sb.toString());
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                HistoryEntry he = new HistoryEntry();
                he.contactId = o.optLong("contactId", -1);
                he.oldName = o.optString("oldName", "");
                he.newName = o.optString("newName", "");
                he.phone = o.optString("phone", "");
                he.time = o.optString("time", "");
                list.add(he);
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    private synchronized void appendHistory(List<HistoryEntry> entries) {
        if (entries == null || entries.isEmpty()) return;
        List<HistoryEntry> existing = loadHistory();
        // Newest first
        List<HistoryEntry> combined = new ArrayList<>(entries.size() + existing.size());
        for (int i = entries.size() - 1; i >= 0; i--) {
            combined.add(entries.get(i));
        }
        combined.addAll(existing);

        JSONArray arr = new JSONArray();
        int cap = Math.min(combined.size(), 5000);
        for (int i = 0; i < cap; i++) {
            HistoryEntry he = combined.get(i);
            try {
                JSONObject o = new JSONObject();
                o.put("contactId", he.contactId);
                o.put("oldName", he.oldName);
                o.put("newName", he.newName);
                o.put("phone", he.phone);
                o.put("time", he.time);
                arr.put(o);
            } catch (Exception ignored) {
            }
        }
        File file = new File(context.getFilesDir(), HISTORY_FILE);
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(arr.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }
}

package com.nityam.contactseries;

import android.content.ContentProviderOperation;
import android.content.ContentResolver;
import android.content.Context;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ContactRepository {
    private static final String HISTORY_FILE = "edit_history.json";
    private static final Pattern S_PATTERN = Pattern.compile("^S(\\d+)$");
    private static final Pattern FRAUD_PATTERN = Pattern.compile("^Fraud CTM (\\d+)$");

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

    public interface ProgressListener {
        void onProgress(int done, int total);
    }

    public static class HistoryEntry {
        public long rawContactId;
        public long contactId;
        public String oldName;
        public String newName;
        public String phone;
        public String time;
        public String category; // "SERIES" or "FRAUD"
        public boolean selected;
    }

    public ContactRepository(Context context) {
        this.context = context.getApplicationContext();
    }

    public static int nextAvailableNumber(Set<Integer> usedNumbers) {
        int n = 1;
        while (usedNumbers.contains(n)) {
            n++;
        }
        return n;
    }

    public Set<Integer> getUsedSNumbers(List<ContactItem> contacts) {
        Set<Integer> used = new HashSet<>();
        for (ContactItem c : contacts) {
            Matcher m = S_PATTERN.matcher(c.displayName.trim());
            if (m.matches()) {
                try {
                    used.add(Integer.parseInt(m.group(1)));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return used;
    }

    public Set<Integer> getUsedFraudNumbers(List<ContactItem> contacts) {
        Set<Integer> used = new HashSet<>();
        for (ContactItem c : contacts) {
            Matcher m = FRAUD_PATTERN.matcher(c.displayName.trim());
            if (m.matches()) {
                try {
                    used.add(Integer.parseInt(m.group(1)));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return used;
    }

    public String peekNextSCode(List<ContactItem> contacts) {
        return "S" + nextAvailableNumber(getUsedSNumbers(contacts));
    }

    public String peekNextFraudCode(List<ContactItem> contacts) {
        return "Fraud CTM " + nextAvailableNumber(getUsedFraudNumbers(contacts));
    }

    public static String normalizePhone(String raw) {
        if (raw == null) return "";
        String digits = raw.replaceAll("\\D", "");
        if (digits.length() >= 10) {
            return digits.substring(digits.length() - 10);
        }
        return digits;
    }

    /**
     * Load every individual writable/Google RawContact (matching Google Contacts count ~24,069,
     * including duplicates and contacts without a phone number).
     */
    public List<ContactItem> loadAllContacts() {
        ContentResolver cr = context.getContentResolver();

        Map<Long, Long> rawToContact = new LinkedHashMap<>();
        try (Cursor rc = cr.query(
                ContactsContract.RawContacts.CONTENT_URI,
                new String[]{
                        ContactsContract.RawContacts._ID,
                        ContactsContract.RawContacts.CONTACT_ID,
                        ContactsContract.RawContacts.ACCOUNT_TYPE
                },
                ContactsContract.RawContacts.DELETED + "=0",
                null,
                ContactsContract.RawContacts._ID + " ASC"
        )) {
            if (rc != null) {
                int idxRaw = rc.getColumnIndex(ContactsContract.RawContacts._ID);
                int idxCid = rc.getColumnIndex(ContactsContract.RawContacts.CONTACT_ID);
                int idxAcc = rc.getColumnIndex(ContactsContract.RawContacts.ACCOUNT_TYPE);
                while (rc.moveToNext()) {
                    String accType = idxAcc >= 0 ? rc.getString(idxAcc) : null;
                    if (accType != null && READ_ONLY_ACCOUNTS.contains(accType)) {
                        continue;
                    }
                    long rid = rc.getLong(idxRaw);
                    long cid = rc.getLong(idxCid);
                    rawToContact.put(rid, cid);
                }
            }
        }

        Map<Long, String> namesByRaw = new HashMap<>();
        Map<Long, String> phonesByRaw = new HashMap<>();

        try (Cursor dc = cr.query(
                ContactsContract.Data.CONTENT_URI,
                new String[]{
                        ContactsContract.Data.RAW_CONTACT_ID,
                        ContactsContract.Data.MIMETYPE,
                        ContactsContract.Data.DATA1
                },
                ContactsContract.Data.MIMETYPE + " IN (?, ?)",
                new String[]{
                        ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE,
                        ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE
                },
                null
        )) {
            if (dc != null) {
                int idxRid = dc.getColumnIndex(ContactsContract.Data.RAW_CONTACT_ID);
                int idxMime = dc.getColumnIndex(ContactsContract.Data.MIMETYPE);
                int idxData1 = dc.getColumnIndex(ContactsContract.Data.DATA1);
                while (dc.moveToNext()) {
                    long rid = dc.getLong(idxRid);
                    if (!rawToContact.containsKey(rid)) continue;
                    String mime = dc.getString(idxMime);
                    String val = dc.getString(idxData1);
                    if (val == null) val = "";
                    if (ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE.equals(mime)) {
                        if (!namesByRaw.containsKey(rid) || namesByRaw.get(rid).isEmpty()) {
                            namesByRaw.put(rid, val.trim());
                        }
                    } else if (ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE.equals(mime)) {
                        if (!phonesByRaw.containsKey(rid) || phonesByRaw.get(rid).isEmpty()) {
                            phonesByRaw.put(rid, val.trim());
                        }
                    }
                }
            }
        }

        Map<Long, String> prevNameMap = new HashMap<>();
        for (HistoryEntry h : loadHistory()) {
            long key = h.rawContactId > 0 ? h.rawContactId : h.contactId;
            if (!prevNameMap.containsKey(key) && h.oldName != null && !h.oldName.isEmpty()) {
                prevNameMap.put(key, h.oldName);
            }
        }

        List<ContactItem> result = new ArrayList<>(rawToContact.size());
        for (Map.Entry<Long, Long> e : rawToContact.entrySet()) {
            long rid = e.getKey();
            long cid = e.getValue();
            String name = namesByRaw.getOrDefault(rid, "");
            String phone = phonesByRaw.getOrDefault(rid, "");
            ContactItem item = new ContactItem(cid, rid, name, phone, normalizePhone(phone));
            String prev = prevNameMap.get(rid);
            if (prev == null) prev = prevNameMap.get(cid);
            if (prev != null) {
                item.previousName = prev;
            }
            result.add(item);
        }

        return result;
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

    public int applySeriesToContacts(List<ContactItem> allContacts, List<ContactItem> targets, boolean isFraud, ProgressListener listener) throws Exception {
        ContentResolver cr = context.getContentResolver();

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

        Set<Integer> usedNums = isFraud ? getUsedFraudNumbers(allContacts) : getUsedSNumbers(allContacts);
        String nowStr = new SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(new Date());

        ArrayList<ContentProviderOperation> ops = new ArrayList<>();
        List<HistoryEntry> newHistory = new ArrayList<>();
        int done = 0;

        for (int i = 0; i < total; i++) {
            ContactItem item = eligible.get(i);
            String oldName = item.displayName;
            int nextNum = nextAvailableNumber(usedNums);
            usedNums.add(nextNum);

            String newName = isFraud ? ("Fraud CTM " + nextNum) : ("S" + nextNum);
            addUpdateNameOpsForContact(ops, item.rawContactIds, newName);

            if (item.previousName.isEmpty() && !oldName.isEmpty()) {
                item.previousName = oldName;
            }
            item.displayName = newName;
            item.selected = false;

            HistoryEntry he = new HistoryEntry();
            he.rawContactId = item.primaryRawId;
            he.contactId = item.contactId;
            he.oldName = oldName;
            he.newName = newName;
            he.phone = item.phone;
            he.time = nowStr;
            he.category = isFraud ? "FRAUD" : "SERIES";
            newHistory.add(he);

            if (ops.size() >= 40 || i == total - 1) {
                cr.applyBatch(ContactsContract.AUTHORITY, ops);
                ops.clear();
                done = i + 1;
                if (listener != null) {
                    listener.onProgress(done, total);
                }
            }
        }

        appendHistory(newHistory);
        return done;
    }

    public String markPastedNumberAsFraud(String rawPhone, List<ContactItem> allContacts) throws Exception {
        String norm = normalizePhone(rawPhone);
        if (norm.isEmpty()) {
            throw new IllegalArgumentException("सही फ़ोन नंबर डालें");
        }

        ContactItem match = null;
        for (ContactItem item : allContacts) {
            if (norm.equals(item.phoneNorm)) {
                match = item;
                break;
            }
        }

        if (match != null && match.isFraud()) {
            return match.displayName + " (यह पहले से Fraud CTM में है)";
        }

        int nextFraud = nextAvailableNumber(getUsedFraudNumbers(allContacts));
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

            HistoryEntry he = new HistoryEntry();
            he.rawContactId = match.primaryRawId;
            he.contactId = match.contactId;
            he.oldName = oldName;
            he.newName = fraudName;
            he.phone = match.phone;
            he.time = nowStr;
            he.category = "FRAUD";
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

            HistoryEntry he = new HistoryEntry();
            he.rawContactId = -1;
            he.contactId = -1;
            he.oldName = "(नया नंबर)";
            he.newName = fraudName;
            he.phone = rawPhone.trim();
            he.time = nowStr;
            he.category = "FRAUD";
            appendHistory(java.util.Collections.singletonList(he));

            return fraudName + " (नया फ्रॉड कॉन्टैक्ट सेव हुआ)";
        }
    }

    public int undoHistoryEntries(List<HistoryEntry> toUndo, List<ContactItem> allContacts, ProgressListener listener) throws Exception {
        Map<Long, ContactItem> byRawId = new HashMap<>();
        Map<Long, ContactItem> byContactId = new HashMap<>();
        for (ContactItem c : allContacts) {
            if (c.primaryRawId > 0) byRawId.put(c.primaryRawId, c);
            byContactId.put(c.contactId, c);
        }

        List<HistoryEntry> valid = new ArrayList<>();
        for (HistoryEntry he : toUndo) {
            ContactItem target = he.rawContactId > 0 ? byRawId.get(he.rawContactId) : byContactId.get(he.contactId);
            if (target != null && !target.rawContactIds.isEmpty() && he.oldName != null && !he.oldName.equals("(नया नंबर)")) {
                valid.add(he);
            }
        }
        if (valid.isEmpty()) return 0;

        ContentResolver cr = context.getContentResolver();
        ArrayList<ContentProviderOperation> ops = new ArrayList<>();
        Set<Long> undoneRawIds = new HashSet<>();
        int done = 0;

        for (int i = 0; i < valid.size(); i++) {
            HistoryEntry he = valid.get(i);
            ContactItem target = he.rawContactId > 0 ? byRawId.get(he.rawContactId) : byContactId.get(he.contactId);
            if (target != null) {
                addUpdateNameOpsForContact(ops, target.rawContactIds, he.oldName);
                target.displayName = he.oldName;
                target.previousName = "";
                undoneRawIds.add(target.primaryRawId);
            }
            if (ops.size() >= 40 || i == valid.size() - 1) {
                cr.applyBatch(ContactsContract.AUTHORITY, ops);
                ops.clear();
                done = i + 1;
                if (listener != null) listener.onProgress(done, valid.size());
            }
        }

        List<HistoryEntry> remaining = new ArrayList<>();
        for (HistoryEntry he : loadHistory()) {
            if (!undoneRawIds.contains(he.rawContactId)) {
                remaining.add(he);
            }
        }
        saveHistoryList(remaining);
        return done;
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
                he.rawContactId = o.optLong("rawContactId", -1);
                he.contactId = o.optLong("contactId", -1);
                he.oldName = o.optString("oldName", "");
                he.newName = o.optString("newName", "");
                he.phone = o.optString("phone", "");
                he.time = o.optString("time", "");
                he.category = o.optString("category", he.newName.startsWith("Fraud") ? "FRAUD" : "SERIES");
                list.add(he);
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    private synchronized void appendHistory(List<HistoryEntry> entries) {
        if (entries == null || entries.isEmpty()) return;
        List<HistoryEntry> existing = loadHistory();
        List<HistoryEntry> combined = new ArrayList<>(entries.size() + existing.size());
        for (int i = entries.size() - 1; i >= 0; i--) {
            combined.add(entries.get(i));
        }
        combined.addAll(existing);
        saveHistoryList(combined);
    }

    private synchronized void saveHistoryList(List<HistoryEntry> list) {
        JSONArray arr = new JSONArray();
        for (HistoryEntry he : list) {
            try {
                JSONObject o = new JSONObject();
                o.put("rawContactId", he.rawContactId);
                o.put("contactId", he.contactId);
                o.put("oldName", he.oldName);
                o.put("newName", he.newName);
                o.put("phone", he.phone);
                o.put("time", he.time);
                o.put("category", he.category == null ? "SERIES" : he.category);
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

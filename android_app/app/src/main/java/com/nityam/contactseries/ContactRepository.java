package com.nityam.contactseries;

import android.content.ContentProviderOperation;
import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.provider.ContactsContract;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class ContactRepository {
    private static final String PREFS = "contact_series_prefs";
    private static final String KEY_NEXT_S = "next_s_number";
    private static final String KEY_NEXT_FRAUD = "next_fraud_number";

    private final Context context;
    private final SharedPreferences prefs;

    public interface ProgressListener {
        void onProgress(int done, int total);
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

        // Map contactId -> primary rawContactId
        Map<Long, Long> rawMap = new LinkedHashMap<>();
        try (Cursor rc = cr.query(
                ContactsContract.RawContacts.CONTENT_URI,
                new String[]{ContactsContract.RawContacts._ID, ContactsContract.RawContacts.CONTACT_ID},
                ContactsContract.RawContacts.DELETED + "=0",
                null,
                null
        )) {
            if (rc != null) {
                int idxRaw = rc.getColumnIndex(ContactsContract.RawContacts._ID);
                int idxCid = rc.getColumnIndex(ContactsContract.RawContacts.CONTACT_ID);
                while (rc.moveToNext()) {
                    long cid = rc.getLong(idxCid);
                    long rid = rc.getLong(idxRaw);
                    if (!rawMap.containsKey(cid)) {
                        rawMap.put(cid, rid);
                    }
                }
            }
        }

        Map<Long, ContactItem> itemsMap = new LinkedHashMap<>();
        try (Cursor c = cr.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                new String[]{
                        ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                        ContactsContract.CommonDataKinds.Phone.RAW_CONTACT_ID,
                        ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY,
                        ContactsContract.CommonDataKinds.Phone.NUMBER
                },
                null,
                null,
                ContactsContract.CommonDataKinds.Phone.CONTACT_ID + " ASC"
        )) {
            if (c != null) {
                int idxCid = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.CONTACT_ID);
                int idxRid = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.RAW_CONTACT_ID);
                int idxName = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY);
                int idxNum = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER);
                while (c.moveToNext()) {
                    long cid = c.getLong(idxCid);
                    if (itemsMap.containsKey(cid)) continue;
                    long rid = c.getLong(idxRid);
                    if (rid <= 0 && rawMap.containsKey(cid)) {
                        rid = rawMap.get(cid);
                    }
                    String name = c.getString(idxName);
                    String num = c.getString(idxNum);
                    itemsMap.put(cid, new ContactItem(cid, rid, name, num, normalizePhone(num)));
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

    private void addUpdateNameOps(ArrayList<ContentProviderOperation> ops, long rawContactId, String newName) {
        if (hasStructuredNameRow(rawContactId)) {
            ops.add(ContentProviderOperation.newUpdate(ContactsContract.Data.CONTENT_URI)
                    .withSelection(
                            ContactsContract.Data.RAW_CONTACT_ID + "=? AND " + ContactsContract.Data.MIMETYPE + "=?",
                            new String[]{
                                    String.valueOf(rawContactId),
                                    ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE
                            }
                    )
                    .withValue(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, newName)
                    .withValue(ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME, newName)
                    .withValue(ContactsContract.CommonDataKinds.StructuredName.MIDDLE_NAME, "")
                    .withValue(ContactsContract.CommonDataKinds.StructuredName.FAMILY_NAME, "")
                    .build());
        } else {
            ops.add(ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                    .withValue(ContactsContract.Data.RAW_CONTACT_ID, rawContactId)
                    .withValue(ContactsContract.Data.MIMETYPE,
                            ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                    .withValue(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, newName)
                    .withValue(ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME, newName)
                    .build());
        }
    }

    public int applySeriesToContacts(List<ContactItem> targets, boolean isFraud, ProgressListener listener) throws Exception {
        ContentResolver cr = context.getContentResolver();
        int total = targets.size();
        int done = 0;

        int nextS = getNextSNumber();
        int nextFraud = getNextFraudNumber();

        ArrayList<ContentProviderOperation> ops = new ArrayList<>();
        for (int i = 0; i < total; i++) {
            ContactItem item = targets.get(i);
            String newName;
            if (isFraud) {
                newName = "Fraud CTM " + nextFraud;
                nextFraud++;
            } else {
                newName = "S" + nextS;
                nextS++;
            }
            addUpdateNameOps(ops, item.rawContactId, newName);
            item.displayName = newName;
            item.selected = false;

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
        return done;
    }

    public String markPastedNumberAsFraud(String rawPhone, List<ContactItem> cachedContacts) throws Exception {
        String norm = normalizePhone(rawPhone);
        if (norm.isEmpty()) {
            throw new IllegalArgumentException("सही फ़ोन नंबर डालें");
        }

        int nextFraud = getNextFraudNumber();
        String fraudName = "Fraud CTM " + nextFraud;

        ContactItem match = null;
        for (ContactItem item : cachedContacts) {
            if (norm.equals(item.phoneNorm)) {
                match = item;
                break;
            }
        }

        ContentResolver cr = context.getContentResolver();
        if (match != null) {
            ArrayList<ContentProviderOperation> ops = new ArrayList<>();
            addUpdateNameOps(ops, match.rawContactId, fraudName);
            cr.applyBatch(ContactsContract.AUTHORITY, ops);
            match.displayName = fraudName;
            setNextFraudNumber(nextFraud + 1);
            return fraudName + " (मौजूदा कॉन्टैक्ट अपडेट हुआ)";
        } else {
            // Create new contact safely with Fraud CTM name and copied number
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
            return fraudName + " (नया फ्रॉड कॉन्टैक्ट सेव हुआ)";
        }
    }
}

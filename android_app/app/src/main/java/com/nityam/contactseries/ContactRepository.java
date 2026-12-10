package com.nityam.contactseries;

import android.content.ContentProviderOperation;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.ContactsContract;
import android.provider.MediaStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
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
    public static final String CAT_SERIES = "SERIES";
    public static final String CAT_FRAUD = "FRAUD";
    public static final String CAT_GROUP = "GROUP";
    public static final String CAT_DELETED_DUP = "DELETED_DUP";
    public static final String CAT_DELETED_FOREIGN = "DELETED_FOREIGN";
    public static final String CAT_DELETED_NO_PHONE = "DELETED_NO_PHONE";
    public static final String CAT_SYNCED_NEW = "SYNCED_NEW";

    private static final String PREFS = "contact_series_prefs";
    private static final String KEY_FIREBASE_URL = "firebase_db_url";
    private static final String DEFAULT_FIREBASE_URL = "https://contactseries-5b6db-default-rtdb.firebaseio.com";
    private static final String KEY_LAST_OD_SYNC_COUNT = "last_od_sync_count";
    private static final String KEY_LAST_FB_SYNC_COUNT = "last_fb_sync_count";
    private static final String HISTORY_FILE = "edit_history.json";
    private static final String FIREBASE_LOGS_FILE = "firebase_backup_logs.json";
    private static final String TRANSFER_LOGS_FILE = "transfer_logs.json";
    private static final String PUBLIC_BACKUP_NAME = "ContactSeries_Permanent_Backup.json";

    private static final Pattern S_PATTERN = Pattern.compile("^(?:Khata|खाता) (\\d+)$");
    private static final Pattern FRAUD_PATTERN = Pattern.compile("^(?:Fraud CTM|फ्रॉड कस्टमर) (\\d+)$");
    private static final Pattern GROUP_PATTERN = Pattern.compile("^(?:Group CTM|ग्रुप सीटीएम) (\\d+)$");

    private static final Set<String> READ_ONLY_ACCOUNTS = new HashSet<>(Arrays.asList(
            "com.whatsapp",
            "com.whatsapp.w4b",
            "org.telegram.messenger",
            "com.truecaller",
            "com.viber.voip",
            "com.facebook.katana",
            "com.facebook.orca",
            "com.skype.raider",
            "com.imo.android.imoim",
            "com.google.android.apps.tachyon",
            "com.google.android.gms",
            "com.google.android.apps.dynamite",
            "com.linkedin.android",
            "org.thoughtcrime.securesms",
            "im.molly.app"
    ));

    private final Context context;
    private final SharedPreferences prefs;
    private final OneDriveManager oneDrive;
    private final Object syncLock = new Object();
    private final Object historyLock = new Object();
    private final Object fbLogLock = new Object();
    private final Object transferLogLock = new Object();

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
        public String category; // SERIES, FRAUD, GROUP, DELETED_DUP
        public boolean selected;
    }

    public static class DuplicateGroup {
        public String phoneNorm;
        public String phoneDisplay;
        public int count;
        public final List<ContactItem> items = new ArrayList<>();
    }

    public ContactRepository(Context context) {
        this.context = context.getApplicationContext();
        this.prefs = this.context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        this.oneDrive = new OneDriveManager(this.context);
    }

    public OneDriveManager getOneDrive() {
        return oneDrive;
    }

    public String getFirebaseUrl() {
        String saved = prefs.getString(KEY_FIREBASE_URL, "");
        return saved.isEmpty() ? DEFAULT_FIREBASE_URL : saved;
    }

    private static String getDeviceTag() {
        String model = android.os.Build.MODEL == null ? "Phone" : android.os.Build.MODEL.replaceAll("[^a-zA-Z0-9_-]", "_");
        return model;
    }

    public void setFirebaseUrl(String url) {
        String clean = url == null ? "" : url.trim();
        while (clean.endsWith("/")) {
            clean = clean.substring(0, clean.length() - 1);
        }
        prefs.edit().putString(KEY_FIREBASE_URL, clean).apply();
    }

    public static int nextAvailableNumber(Set<Integer> usedNumbers) {
        int n = 1;
        while (usedNumbers.contains(n)) {
            n++;
        }
        return n;
    }

    public Set<Integer> getUsedNumbers(List<ContactItem> contacts, String category) {
        Pattern p = CAT_FRAUD.equals(category) ? FRAUD_PATTERN : (CAT_GROUP.equals(category) ? GROUP_PATTERN : S_PATTERN);
        Set<Integer> used = new HashSet<>();
        for (ContactItem c : contacts) {
            Matcher m = p.matcher(c.displayName.trim());
            if (m.matches()) {
                try {
                    used.add(Integer.parseInt(m.group(1)));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return used;
    }

    public String peekNextCode(List<ContactItem> contacts, String category) {
        int next = nextAvailableNumber(getUsedNumbers(contacts, category));
        if (CAT_FRAUD.equals(category)) return "Fraud CTM " + next;
        if (CAT_GROUP.equals(category)) return "Group CTM " + next;
        return "Khata " + next;
    }

    public static String normalizePhone(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        String digits = trimmed.replaceAll("\\D", "");
        if (digits.isEmpty()) return "";

        String d10 = "";
        boolean explicitIndiaPrefix = false;
        if (trimmed.startsWith("+")) {
            // Only +91 (91 + 10 digits, or 91 + 0 + 10 digits) is allowed
            if (digits.startsWith("910") && digits.length() == 13) {
                d10 = digits.substring(3);
                explicitIndiaPrefix = true;
            } else if (digits.startsWith("91") && digits.length() == 12) {
                d10 = digits.substring(2);
                explicitIndiaPrefix = true;
            } else {
                return "";
            }
        } else if (digits.length() == 12 && digits.startsWith("91")) {
            d10 = digits.substring(2);
            explicitIndiaPrefix = true;
        } else if (digits.length() == 11 && digits.startsWith("0")) {
            d10 = digits.substring(1);
        } else if (digits.length() == 10) {
            d10 = digits;
        } else {
            return "";
        }

        if (d10.length() != 10) return "";
        char first = d10.charAt(0);
        if (explicitIndiaPrefix) {
            if (first < '1' || first > '9') return "";
        } else {
            if (first < '6' || first > '9') return "";
        }
        return d10;
    }

    public static boolean isDigitsOnlyOrEmptyName(String name) {
        if (name == null) return true;
        String t = name.trim();
        if (t.isEmpty() || "(नाम खाली)".equals(t)) return true;
        String stripped = t.replaceAll("[\\s+\\-().]", "");
        if (stripped.isEmpty()) return true;
        for (int i = 0; i < stripped.length(); i++) {
            char c = stripped.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    public boolean isManualProtected(ContactItem item) {
        if (item == null) return false;
        if (!item.phoneNorm.isEmpty()) {
            Set<String> manualSet = prefs.getStringSet("manual_phones", Collections.emptySet());
            if (manualSet.contains(item.phoneNorm)) return true;
        } else if (!item.phone.trim().isEmpty()) {
            // Foreign / <10-digit / non-Indian number with a real manual name -> protected
            if (!item.isTagged() && !isDigitsOnlyOrEmptyName(item.displayName)) {
                return true;
            }
        }
        return false;
    }

    public void markPhoneManual(String phoneNorm) {
        if (phoneNorm == null || phoneNorm.isEmpty()) return;
        Set<String> set = new HashSet<>(prefs.getStringSet("manual_phones", Collections.emptySet()));
        set.add(phoneNorm);
        prefs.edit().putStringSet("manual_phones", set).apply();
    }

    public void saveManualContactName(ContactItem item, String customName) throws Exception {
        if (item == null || customName == null || customName.trim().isEmpty()) return;
        String cleanName = customName.trim();
        ContentResolver cr = context.getContentResolver();
        Set<Long> rawIdsWithName = loadRawIdsWithStructuredName();
        String googleEmail = getPrimaryGoogleAccountName();
        ArrayList<ContentProviderOperation> ops = new ArrayList<>();
        addUpdateNameOpsForContact(ops, item.rawContactIds, cleanName, rawIdsWithName);
        if (!ops.isEmpty()) {
            cr.applyBatch(ContactsContract.AUTHORITY, ops);
        }
        String old = item.displayName == null ? "" : item.displayName;
        if (item.previousName.isEmpty() && !old.isEmpty()) {
            item.previousName = old;
        }
        item.displayName = cleanName;
        markPhoneManual(item.phoneNorm);
    }

    public List<ContactItem> loadAllContacts() {
        ContentResolver cr = context.getContentResolver();

        Map<Long, Long> rawToContact = new LinkedHashMap<>();
        Map<Long, String> rawToAccount = new HashMap<>();
        try (Cursor rc = cr.query(
                ContactsContract.RawContacts.CONTENT_URI,
                new String[]{
                        ContactsContract.RawContacts._ID,
                        ContactsContract.RawContacts.CONTACT_ID,
                        ContactsContract.RawContacts.ACCOUNT_TYPE,
                        ContactsContract.RawContacts.ACCOUNT_NAME
                },
                ContactsContract.RawContacts.DELETED + "=0",
                null,
                ContactsContract.RawContacts._ID + " ASC"
        )) {
            if (rc != null) {
                int idxRaw = rc.getColumnIndex(ContactsContract.RawContacts._ID);
                int idxCid = rc.getColumnIndex(ContactsContract.RawContacts.CONTACT_ID);
                int idxAccType = rc.getColumnIndex(ContactsContract.RawContacts.ACCOUNT_TYPE);
                int idxAccName = rc.getColumnIndex(ContactsContract.RawContacts.ACCOUNT_NAME);
                while (rc.moveToNext()) {
                    String accType = idxAccType >= 0 ? rc.getString(idxAccType) : null;
                    String accName = idxAccName >= 0 ? rc.getString(idxAccName) : null;
                    if (accType != null && READ_ONLY_ACCOUNTS.contains(accType)) {
                        continue;
                    }
                    long rid = rc.getLong(idxRaw);
                    rawToContact.put(rid, rc.getLong(idxCid));
                    String label;
                    if ("com.google".equals(accType)) {
                        label = "Google: " + (accName != null ? accName : "");
                    } else if (accType == null || accType.isEmpty()) {
                        label = "Phone";
                    } else {
                        label = accType + (accName != null && !accName.isEmpty() ? " (" + accName + ")" : "");
                    }
                    rawToAccount.put(rid, label);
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
            if (CAT_DELETED_DUP.equals(h.category) || CAT_DELETED_FOREIGN.equals(h.category) || CAT_DELETED_NO_PHONE.equals(h.category)) continue;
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
            item.accountInfo = rawToAccount.getOrDefault(rid, "Phone");
            String prev = prevNameMap.get(rid);
            if (prev == null) prev = prevNameMap.get(cid);
            if (prev != null) {
                item.previousName = prev;
            }
            result.add(item);
        }

        return result;
    }

    private Set<Long> loadRawIdsWithStructuredName() {
        Set<Long> set = new HashSet<>();
        ContentResolver cr = context.getContentResolver();
        try (Cursor c = cr.query(
                ContactsContract.Data.CONTENT_URI,
                new String[]{ContactsContract.Data.RAW_CONTACT_ID},
                ContactsContract.Data.MIMETYPE + "=?",
                new String[]{ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE},
                null
        )) {
            if (c != null) {
                int idx = c.getColumnIndex(ContactsContract.Data.RAW_CONTACT_ID);
                while (c.moveToNext()) {
                    set.add(c.getLong(idx));
                }
            }
        }
        return set;
    }

    private void addUpdateNameOpsForContact(ArrayList<ContentProviderOperation> ops, List<Long> rawContactIds, String newName, Set<Long> rawIdsWithName) {
        for (long rawContactId : rawContactIds) {
            if (rawIdsWithName.contains(rawContactId)) {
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
                rawIdsWithName.add(rawContactId);
            }
        }
    }

    /**
     * Edit selected contacts in-place AND safely delete any duplicate RawContacts
     * sharing the same phone number (after backing them up to DELETED_DUP history!).
     */
    public int applyCategoryToContacts(List<ContactItem> allContacts, List<ContactItem> targets, String category, ProgressListener listener) throws Exception {
        ContentResolver cr = context.getContentResolver();

        List<ContactItem> eligible = new ArrayList<>();
        Set<String> seenPhonesInBatch = new HashSet<>();
        for (ContactItem item : targets) {
            if (CAT_SERIES.equals(category) && item.isSeries()) { item.selected = false; continue; }
            if (CAT_FRAUD.equals(category) && item.isFraud()) { item.selected = false; continue; }
            if (CAT_GROUP.equals(category) && item.isGroup()) { item.selected = false; continue; }
            if (!item.phoneNorm.isEmpty()) {
                if (seenPhonesInBatch.contains(item.phoneNorm)) {
                    item.selected = false;
                    continue; // Will be cleaned as duplicate of the kept one
                }
                seenPhonesInBatch.add(item.phoneNorm);
            }
            if (!item.rawContactIds.isEmpty()) {
                eligible.add(item);
            }
        }

        int total = eligible.size();
        if (total == 0) return 0;

        // Index allContacts by phoneNorm to find duplicates cleanly
        Map<String, List<ContactItem>> byPhone = new HashMap<>();
        for (ContactItem c : allContacts) {
            if (!c.phoneNorm.isEmpty()) {
                byPhone.computeIfAbsent(c.phoneNorm, k -> new ArrayList<>()).add(c);
            }
        }

        Set<Integer> usedNums = getUsedNumbers(allContacts, category);
        Set<Long> rawIdsWithName = loadRawIdsWithStructuredName();
        String nowStr = new SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(new Date());

        ArrayList<ContentProviderOperation> ops = new ArrayList<>();
        List<HistoryEntry> newHistory = new ArrayList<>();
        Set<ContactItem> deletedItems = new HashSet<>();
        int done = 0;

        for (int i = 0; i < total; i++) {
            ContactItem item = eligible.get(i);
            String oldName = item.displayName;
            int nextNum = nextAvailableNumber(usedNums);
            usedNums.add(nextNum);

            String newName = CAT_FRAUD.equals(category)
                    ? ("Fraud CTM " + nextNum)
                    : (CAT_GROUP.equals(category) ? ("Group CTM " + nextNum) : ("Khata " + nextNum));

            addUpdateNameOpsForContact(ops, item.rawContactIds, newName, rawIdsWithName);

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
            he.category = category;
            newHistory.add(he);

            // Back up and delete any duplicate RawContacts with the exact same phone number
            if (!item.phoneNorm.isEmpty()) {
                List<ContactItem> samePhoneList = byPhone.get(item.phoneNorm);
                if (samePhoneList != null) {
                    for (ContactItem dup : samePhoneList) {
                        if (dup.primaryRawId != item.primaryRawId && !deletedItems.contains(dup)) {
                            ops.add(ContentProviderOperation.newDelete(ContactsContract.RawContacts.CONTENT_URI)
                                    .withSelection(ContactsContract.RawContacts._ID + "=?",
                                            new String[]{String.valueOf(dup.primaryRawId)})
                                    .build());

                            HistoryEntry dh = new HistoryEntry();
                            dh.rawContactId = dup.primaryRawId;
                            dh.contactId = dup.contactId;
                            dh.oldName = dup.displayName.isEmpty() ? "(नाम खाली)" : dup.displayName;
                            dh.newName = "Dup of " + newName;
                            dh.phone = dup.phone;
                            dh.time = nowStr;
                            dh.category = CAT_DELETED_DUP;
                            newHistory.add(dh);
                            deletedItems.add(dup);
                        }
                    }
                }
            }

            if (ops.size() >= 30 || i == total - 1) {
                if (!ops.isEmpty()) {
                    try {
                        cr.applyBatch(ContactsContract.AUTHORITY, ops);
                    } catch (Exception batchEx) {
                        // Fallback: apply individually so 1 bad/deleted rawContactId never crashes the batch
                        for (ContentProviderOperation singleOp : ops) {
                            try {
                                ArrayList<ContentProviderOperation> one = new ArrayList<>(1);
                                one.add(singleOp);
                                cr.applyBatch(ContactsContract.AUTHORITY, one);
                            } catch (Exception ignored) {
                            }
                        }
                    }
                    ops.clear();
                }
                done = i + 1;
                if (listener != null) {
                    listener.onProgress(done, total);
                }
            }
        }

        if (!deletedItems.isEmpty()) {
            allContacts.removeAll(deletedItems);
        }
        appendHistory(newHistory);
        pushEditsToSharedMasterAsync(newHistory);
        return done;
    }

    /** Group all duplicate phone numbers (appearing 2+ times), sorted highest count first. */
    public List<DuplicateGroup> getDuplicateGroups(List<ContactItem> allContacts) {
        Map<String, DuplicateGroup> map = new LinkedHashMap<>();
        for (ContactItem c : allContacts) {
            if (c.phoneNorm.isEmpty()) continue;
            DuplicateGroup g = map.get(c.phoneNorm);
            if (g == null) {
                g = new DuplicateGroup();
                g.phoneNorm = c.phoneNorm;
                g.phoneDisplay = c.phone;
                map.put(c.phoneNorm, g);
            }
            g.items.add(c);
            g.count = g.items.size();
        }
        List<DuplicateGroup> dups = new ArrayList<>();
        for (DuplicateGroup g : map.values()) {
            if (g.count >= 2) {
                dups.add(g);
            }
        }
        java.util.Collections.sort(dups, (a, b) -> Integer.compare(b.count, a.count));
        return dups;
    }

    /** Clean duplicates for a single phone number group (keeps 1, backs up & deletes extras). */
    public int cleanSingleDuplicateGroup(DuplicateGroup group, List<ContactItem> allContacts) throws Exception {
        if (group == null || group.items.size() < 2) return 0;
        ContactItem keeper = group.items.get(0);
        for (ContactItem c : group.items) {
            if (c.isTagged()) {
                keeper = c;
                break;
            }
        }
        ContentResolver cr = context.getContentResolver();
        String nowStr = new SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(new Date());
        ArrayList<ContentProviderOperation> ops = new ArrayList<>();
        List<HistoryEntry> newHistory = new ArrayList<>();
        List<ContactItem> toRemove = new ArrayList<>();

        for (ContactItem dup : group.items) {
            if (dup.primaryRawId == keeper.primaryRawId) continue;
            ops.add(ContentProviderOperation.newDelete(ContactsContract.RawContacts.CONTENT_URI)
                    .withSelection(ContactsContract.RawContacts._ID + "=?",
                            new String[]{String.valueOf(dup.primaryRawId)})
                    .build());

            HistoryEntry dh = new HistoryEntry();
            dh.rawContactId = dup.primaryRawId;
            dh.contactId = dup.contactId;
            dh.oldName = dup.displayName.isEmpty() ? "(नाम खाली)" : dup.displayName;
            dh.newName = "Dup of " + (keeper.displayName.isEmpty() ? keeper.phone : keeper.displayName);
            dh.phone = dup.phone;
            dh.time = nowStr;
            dh.category = CAT_DELETED_DUP;
            newHistory.add(dh);
            toRemove.add(dup);
        }
        if (!ops.isEmpty()) {
            cr.applyBatch(ContactsContract.AUTHORITY, ops);
            allContacts.removeAll(toRemove);
            appendHistory(newHistory);
        }
        return toRemove.size();
    }

    /** Clean all duplicate phone numbers across the entire contact list safely with backup. */
    public int cleanAllDuplicates(List<ContactItem> allContacts, ProgressListener listener) throws Exception {
        return cleanAllDuplicates(allContacts, listener, null);
    }

    public int cleanAllDuplicates(List<ContactItem> allContacts, ProgressListener listener, Runnable periodicSyncHook) throws Exception {
        Map<String, ContactItem> keeperByPhone = new HashMap<>();
        List<ContactItem> duplicates = new ArrayList<>();

        for (ContactItem c : allContacts) {
            if (c.phoneNorm.isEmpty()) {
                if (c.phone.trim().isEmpty()) {
                    // Name-only / empty contact with NO phone number -> delete & log to CAT_DELETED_NO_PHONE
                    duplicates.add(c);
                } else if (c.isTagged() || isDigitsOnlyOrEmptyName(c.displayName)) {
                    // Non-Indian / <10-digit / foreign number that was auto-tagged or has no manual name
                    duplicates.add(c);
                }
                continue;
            }
            ContactItem existing = keeperByPhone.get(c.phoneNorm);
            if (existing == null) {
                keeperByPhone.put(c.phoneNorm, c);
            } else {
                // Prefer keeping already-tagged contact
                if (!existing.isTagged() && c.isTagged()) {
                    duplicates.add(existing);
                    keeperByPhone.put(c.phoneNorm, c);
                } else {
                    duplicates.add(c);
                }
            }
        }

        if (duplicates.isEmpty()) return 0;

        ContentResolver cr = context.getContentResolver();
        String nowStr = new SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(new Date());
        List<HistoryEntry> newHistory = new ArrayList<>(Math.min(duplicates.size(), 500));
        List<HistoryEntry> newForeignHistory = new ArrayList<>();
        List<HistoryEntry> newNoPhoneHistory = new ArrayList<>();
        int done = 0;

        // Batch delete using WHERE _id IN (...) in chunks of 50 so UI updates every few seconds
        // and MIUI ContactsProvider doesn't hold the SQLite write lock for 45+ seconds per batch.
        final int CHUNK = 50;
        StringBuilder inClause = new StringBuilder();
        ArrayList<ContentProviderOperation> ops = new ArrayList<>(1);
        for (int start = 0; start < duplicates.size(); start += CHUNK) {
            int end = Math.min(start + CHUNK, duplicates.size());
            inClause.setLength(0);
            for (int i = start; i < end; i++) {
                ContactItem dup = duplicates.get(i);
                ContactItem keeper = keeperByPhone.get(dup.phoneNorm);
                if (inClause.length() > 0) inClause.append(',');
                inClause.append(dup.primaryRawId);

                boolean isNoPhone = dup.phone.trim().isEmpty();
                boolean isForeignOrShort = !isNoPhone && dup.phoneNorm.isEmpty();
                if (isNoPhone) {
                    if (newNoPhoneHistory.size() < 1000) {
                        HistoryEntry nh = new HistoryEntry();
                        nh.rawContactId = dup.primaryRawId;
                        nh.contactId = dup.contactId;
                        nh.oldName = dup.displayName.isEmpty() ? "(नाम व नंबर दोनों खाली)" : dup.displayName;
                        nh.newName = "हटाया गया (बिना नंबर वाला)";
                        nh.phone = "";
                        nh.time = nowStr;
                        nh.category = CAT_DELETED_NO_PHONE;
                        newNoPhoneHistory.add(nh);
                    }
                } else if (isForeignOrShort) {
                    if (newForeignHistory.size() < 1000) {
                        HistoryEntry fh = new HistoryEntry();
                        fh.rawContactId = dup.primaryRawId;
                        fh.contactId = dup.contactId;
                        fh.oldName = dup.displayName.isEmpty() ? "(नाम खाली)" : dup.displayName;
                        fh.newName = "हटाया गया (विदेशी/छोटा नंबर)";
                        fh.phone = dup.phone;
                        fh.time = nowStr;
                        fh.category = CAT_DELETED_FOREIGN;
                        newForeignHistory.add(fh);
                    }
                } else if (newHistory.size() < 500) {
                    HistoryEntry dh = new HistoryEntry();
                    dh.rawContactId = dup.primaryRawId;
                    dh.contactId = dup.contactId;
                    dh.oldName = dup.displayName.isEmpty() ? "(नाम खाली)" : dup.displayName;
                    dh.newName = "Dup of " + (keeper != null ? keeper.displayName : "");
                    dh.phone = dup.phone;
                    dh.time = nowStr;
                    dh.category = CAT_DELETED_DUP;
                    newHistory.add(dh);
                }
            }

            ops.clear();
            ops.add(ContentProviderOperation.newDelete(ContactsContract.RawContacts.CONTENT_URI)
                    .withSelection(ContactsContract.RawContacts._ID + " IN (" + inClause + ")", null)
                    .build());
            try {
                cr.applyBatch(ContactsContract.AUTHORITY, ops);
            } catch (Exception e) {
                // Fallback to smaller per-row batch if OEM provider rejects large IN clause
                ops.clear();
                for (int i = start; i < end; i++) {
                    ops.add(ContentProviderOperation.newDelete(ContactsContract.RawContacts.CONTENT_URI)
                            .withSelection(ContactsContract.RawContacts._ID + "=?",
                                    new String[]{String.valueOf(duplicates.get(i).primaryRawId)})
                            .build());
                }
                try {
                    cr.applyBatch(ContactsContract.AUTHORITY, ops);
                } catch (Exception ignored) {
                }
            }
            done = end;
            if (listener != null) listener.onProgress(done, duplicates.size());
            if (periodicSyncHook != null && (done % 500 == 0) && end < duplicates.size()) {
                try {
                    periodicSyncHook.run();
                } catch (Exception ignored) {
                }
            }
        }

        allContacts.removeAll(duplicates);
        appendHistory(newHistory);
        appendHistory(newForeignHistory);
        appendHistory(newNoPhoneHistory);
        return done;
    }

    private String getPrimaryGoogleAccountName() {
        ContentResolver cr = context.getContentResolver();
        try (Cursor c = cr.query(
                ContactsContract.RawContacts.CONTENT_URI,
                new String[]{ContactsContract.RawContacts.ACCOUNT_NAME},
                ContactsContract.RawContacts.DELETED + "=0 AND " + ContactsContract.RawContacts.ACCOUNT_TYPE + "='com.google'",
                null,
                ContactsContract.RawContacts._ID + " ASC"
        )) {
            if (c != null) {
                int idx = c.getColumnIndex(ContactsContract.RawContacts.ACCOUNT_NAME);
                while (c.moveToNext()) {
                    String name = idx >= 0 ? c.getString(idx) : null;
                    if (name != null && !name.trim().isEmpty()) {
                        return name.trim();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private ContentProviderOperation buildNewRawContactOp(String googleEmail) {
        if (googleEmail != null && !googleEmail.isEmpty()) {
            return ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                    .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, "com.google")
                    .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, googleEmail)
                    .build();
        }
        return ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null)
                .build();
    }

    /** Move existing Phone/Local contacts into the phone's Google (Gmail) account so contacts.google.com stays 100% synced. */
    private int migrateLocalContactsToGoogle(List<ContactItem> allContacts, SyncProgressListener listener) {
        String googleEmail = getPrimaryGoogleAccountName();
        if (googleEmail == null || allContacts == null || allContacts.isEmpty()) return 0;

        Set<String> googlePhones = new HashSet<>();
        List<ContactItem> toMigrate = new ArrayList<>();
        for (ContactItem c : allContacts) {
            if (c.phoneNorm.isEmpty()) continue;
            if (c.accountInfo != null && c.accountInfo.startsWith("Google:")) {
                googlePhones.add(c.phoneNorm);
            }
        }
        for (ContactItem c : allContacts) {
            if (c.phoneNorm.isEmpty()) continue;
            if (c.accountInfo != null && c.accountInfo.startsWith("Google:")) continue;
            if (!googlePhones.contains(c.phoneNorm)) {
                googlePhones.add(c.phoneNorm);
                toMigrate.add(c);
            }
        }
        if (toMigrate.isEmpty()) return 0;

        ContentResolver cr = context.getContentResolver();
        ArrayList<ContentProviderOperation> ops = new ArrayList<>();
        int migrated = 0;
        for (int i = 0; i < toMigrate.size(); i++) {
            ContactItem item = toMigrate.get(i);
            int rawIdx = ops.size();
            ops.add(buildNewRawContactOp(googleEmail));
            if (item.displayName != null && !item.displayName.trim().isEmpty()) {
                ops.add(ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawIdx)
                        .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                        .withValue(ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME, item.displayName.trim())
                        .build());
            }
            ops.add(ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                    .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawIdx)
                    .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE)
                    .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, item.phone)
                    .withValue(ContactsContract.CommonDataKinds.Phone.TYPE, ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE)
                    .build());
            ops.add(ContentProviderOperation.newDelete(ContactsContract.RawContacts.CONTENT_URI)
                    .withSelection(ContactsContract.RawContacts._ID + "=?", new String[]{String.valueOf(item.primaryRawId)})
                    .build());

            if (ops.size() >= 200 || i == toMigrate.size() - 1) {
                if (listener != null) {
                    listener.onStage("☁️ Gmail (" + googleEmail + ") में भेज रहा है: " + (i + 1) + " / " + toMigrate.size());
                }
                try {
                    cr.applyBatch(ContactsContract.AUTHORITY, ops);
                } catch (Exception ignored) {
                }
                ops.clear();
                migrated = i + 1;
            }
        }
        return migrated;
    }

    /** Import 10-digit Indian numbers from WhatsApp / WhatsApp Business that are missing from Phone/Google Contacts. */
    public int importMissingWhatsAppContacts(List<ContactItem> existingContacts, ProgressListener listener) throws Exception {
        Set<String> knownPhones = new HashSet<>();
        if (existingContacts != null) {
            for (ContactItem c : existingContacts) {
                if (!c.phoneNorm.isEmpty()) knownPhones.add(c.phoneNorm);
            }
        }

        ContentResolver cr = context.getContentResolver();
        Set<Long> waRawIds = new HashSet<>();
        try (Cursor rc = cr.query(
                ContactsContract.RawContacts.CONTENT_URI,
                new String[]{ContactsContract.RawContacts._ID},
                ContactsContract.RawContacts.DELETED + "=0 AND " + ContactsContract.RawContacts.ACCOUNT_TYPE + " IN ('com.whatsapp.w4b', 'com.whatsapp')",
                null,
                null
        )) {
            if (rc != null) {
                int idx = rc.getColumnIndex(ContactsContract.RawContacts._ID);
                while (rc.moveToNext()) waRawIds.add(rc.getLong(idx));
            }
        }
        if (waRawIds.isEmpty()) return 0;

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
                int idxVal = dc.getColumnIndex(ContactsContract.Data.DATA1);
                while (dc.moveToNext()) {
                    long rid = dc.getLong(idxRid);
                    if (!waRawIds.contains(rid)) continue;
                    String mime = dc.getString(idxMime);
                    String val = dc.getString(idxVal);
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

        List<String[]> toInsert = new ArrayList<>();
        for (Long rid : waRawIds) {
            String rawPhone = phonesByRaw.getOrDefault(rid, "");
            String norm = normalizePhone(rawPhone);
            if (norm.isEmpty() || knownPhones.contains(norm)) continue;
            knownPhones.add(norm);
            String name = namesByRaw.getOrDefault(rid, "");
            toInsert.add(new String[]{name, rawPhone.isEmpty() ? norm : rawPhone});
        }
        if (toInsert.isEmpty()) return 0;

        String googleEmail = getPrimaryGoogleAccountName();
        ArrayList<ContentProviderOperation> ops = new ArrayList<>();
        int imported = 0;
        for (int i = 0; i < toInsert.size(); i++) {
            String name = toInsert.get(i)[0];
            String phone = toInsert.get(i)[1];
            int rawIdx = ops.size();
            ops.add(buildNewRawContactOp(googleEmail));
            if (!name.isEmpty()) {
                ops.add(ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawIdx)
                        .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                        .withValue(ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME, name)
                        .build());
            }
            ops.add(ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                    .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawIdx)
                    .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE)
                    .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, phone)
                    .withValue(ContactsContract.CommonDataKinds.Phone.TYPE, ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE)
                    .build());

            if (ops.size() >= 300 || i == toInsert.size() - 1) {
                try {
                    cr.applyBatch(ContactsContract.AUTHORITY, ops);
                } catch (Exception ignored) {
                }
                ops.clear();
                imported = i + 1;
                if (listener != null) listener.onProgress(imported, toInsert.size());
            }
        }
        return imported;
    }

    public String markPastedNumber(String rawPhone, List<ContactItem> allContacts, String category) throws Exception {
        String norm = normalizePhone(rawPhone);
        if (norm.isEmpty()) {
            throw new IllegalArgumentException("सिर्फ 10 अंकों का भारतीय मोबाइल नंबर डालें");
        }

        List<ContactItem> matches = new ArrayList<>();
        for (ContactItem item : allContacts) {
            if (norm.equals(item.phoneNorm)) {
                matches.add(item);
            }
        }

        if (!matches.isEmpty()) {
            ContactItem primary = matches.get(0);
            if (CAT_FRAUD.equals(category) && primary.isFraud()) return primary.displayName + " (पहले से Fraud में है)";
            if (CAT_GROUP.equals(category) && primary.isGroup()) return primary.displayName + " (पहले से Group में है)";
            applyCategoryToContacts(allContacts, Collections.singletonList(primary), category, null);
            return primary.displayName + " (अपडेट हुआ)";
        }

        int nextNum = nextAvailableNumber(getUsedNumbers(allContacts, category));
        String assignedName = CAT_FRAUD.equals(category) ? ("Fraud CTM " + nextNum) : ("Group CTM " + nextNum);
        String nowStr = new SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(new Date());

        ContentResolver cr = context.getContentResolver();
        ArrayList<ContentProviderOperation> ops = new ArrayList<>();
        ops.add(buildNewRawContactOp(getPrimaryGoogleAccountName()));
        ops.add(ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                .withValue(ContactsContract.Data.MIMETYPE,
                        ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                .withValue(ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME, assignedName)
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
        he.newName = assignedName;
        he.phone = rawPhone.trim();
        he.time = nowStr;
        he.category = category;
        appendHistory(java.util.Collections.singletonList(he));

        return assignedName + " (नया कॉन्टैक्ट सेव हुआ)";
    }

    public int undoHistoryEntries(List<HistoryEntry> toUndo, List<ContactItem> allContacts, ProgressListener listener) throws Exception {
        Map<Long, ContactItem> byRawId = new HashMap<>();
        Map<Long, ContactItem> byContactId = new HashMap<>();
        for (ContactItem c : allContacts) {
            if (c.primaryRawId > 0) byRawId.put(c.primaryRawId, c);
            byContactId.put(c.contactId, c);
        }

        ContentResolver cr = context.getContentResolver();
        ArrayList<ContentProviderOperation> ops = new ArrayList<>();
        Set<Long> rawIdsWithName = loadRawIdsWithStructuredName();
        String googleEmail = getPrimaryGoogleAccountName();
        Set<Long> undoneRawIds = new HashSet<>();
        int done = 0;

        for (int i = 0; i < toUndo.size(); i++) {
            HistoryEntry he = toUndo.get(i);
            if (CAT_SYNCED_NEW.equals(he.category)) {
                if (he.rawContactId > 0) {
                    ops.add(ContentProviderOperation.newDelete(ContactsContract.RawContacts.CONTENT_URI)
                            .withSelection(ContactsContract.RawContacts._ID + "=?",
                                    new String[]{String.valueOf(he.rawContactId)})
                            .build());
                    undoneRawIds.add(he.rawContactId);
                    done++;
                }
            } else if (CAT_DELETED_DUP.equals(he.category) || CAT_DELETED_FOREIGN.equals(he.category) || CAT_DELETED_NO_PHONE.equals(he.category)) {
                int rawOpIdx = ops.size();
                ops.add(buildNewRawContactOp(googleEmail));
                ops.add(ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawOpIdx)
                        .withValue(ContactsContract.Data.MIMETYPE,
                                ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                        .withValue(ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME,
                                "(नाम खाली)".equals(he.oldName) ? "" : he.oldName)
                        .build());
                if (he.phone != null && !he.phone.isEmpty()) {
                    ops.add(ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                            .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawOpIdx)
                            .withValue(ContactsContract.Data.MIMETYPE,
                                    ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE)
                            .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, he.phone)
                            .withValue(ContactsContract.CommonDataKinds.Phone.TYPE,
                                    ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE)
                            .build());
                }
                undoneRawIds.add(he.rawContactId);
                done++;
            } else {
                ContactItem target = he.rawContactId > 0 ? byRawId.get(he.rawContactId) : byContactId.get(he.contactId);
                if (target != null && !target.rawContactIds.isEmpty() && he.oldName != null && !he.oldName.equals("(नया नंबर)")) {
                    addUpdateNameOpsForContact(ops, target.rawContactIds, he.oldName, rawIdsWithName);
                    target.displayName = he.oldName;
                    target.previousName = "";
                    undoneRawIds.add(target.primaryRawId);
                    done++;
                }
            }

            if (ops.size() >= 36 || i == toUndo.size() - 1) {
                if (!ops.isEmpty()) {
                    cr.applyBatch(ContactsContract.AUTHORITY, ops);
                    ops.clear();
                }
                if (listener != null) listener.onProgress(done, toUndo.size());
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

    public File getInternalHistoryFile() {
        return new File(context.getFilesDir(), HISTORY_FILE);
    }

    public List<HistoryEntry> loadHistory() {
        synchronized (historyLock) {
            List<HistoryEntry> list = new ArrayList<>();
            File file = getInternalHistoryFile();
            if (!file.exists()) return list;
            try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                return parseHistoryJson(sb.toString());
            } catch (Exception ignored) {
            }
            return list;
        }
    }

    private List<HistoryEntry> parseHistoryJson(String json) throws Exception {
        List<HistoryEntry> list = new ArrayList<>();
        if (json == null || json.trim().isEmpty() || "null".equals(json.trim())) return list;
        JSONArray arr = new JSONArray(json);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.getJSONObject(i);
            HistoryEntry he = new HistoryEntry();
            he.rawContactId = o.optLong("rawContactId", -1);
            he.contactId = o.optLong("contactId", -1);
            he.oldName = o.optString("oldName", "");
            he.newName = o.optString("newName", "");
            he.phone = o.optString("phone", "");
            he.time = o.optString("time", "");
            String fallbackCat = (he.newName.startsWith("Fraud") || he.newName.startsWith("फ्रॉड"))
                    ? CAT_FRAUD
                    : ((he.newName.startsWith("Group") || he.newName.startsWith("ग्रुप")) ? CAT_GROUP : CAT_SERIES);
            he.category = o.optString("category", fallbackCat);
            list.add(he);
        }
        return list;
    }

    public int importBackupFromUri(Uri uri) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (InputStream is = context.getContentResolver().openInputStream(uri);
             BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
        }
        List<HistoryEntry> imported = parseHistoryJson(sb.toString());
        saveHistoryList(imported);
        return imported.size();
    }

    public int syncToFirebase(String rawUrl) throws Exception {
        String baseUrl = (rawUrl == null || rawUrl.trim().isEmpty()) ? getFirebaseUrl() : rawUrl.trim();
        if (baseUrl.isEmpty()) throw new IllegalArgumentException("Firebase Database URL डालें");
        setFirebaseUrl(baseUrl);
        String dev = getDeviceTag();
        String endpoint = getFirebaseUrl() + "/devices/" + dev + "/contact_series_backup.json";
        List<HistoryEntry> currentHist = loadHistory();

        File f = getInternalHistoryFile();
        String jsonPayload = "[]";
        if (f.exists()) {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                if (sb.length() > 0) jsonPayload = sb.toString();
            }
        }

        HttpURLConnection conn = (HttpURLConnection) new URL(endpoint).openConnection();
        conn.setRequestMethod("PUT");
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        conn.setDoOutput(true);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(jsonPayload.getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        conn.disconnect();
        if (code < 200 || code >= 300) {
            throw new RuntimeException("Firebase HTTP " + code);
        }

        // Also push a timestamped backup log entry to Firebase + local log
        String ts = new SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.getDefault()).format(new Date());
        String logMsg = ts + "  •  " + currentHist.size() + " कॉन्टैक्ट्स अपलोड हुए ✅";
        try {
            String logEndpoint = getFirebaseUrl() + "/devices/" + dev + "/backup_logs.json";
            JSONObject logObj = new JSONObject();
            logObj.put("time", ts);
            logObj.put("count", currentHist.size());
            logObj.put("status", "SUCCESS");
            HttpURLConnection logConn = (HttpURLConnection) new URL(logEndpoint).openConnection();
            logConn.setRequestMethod("POST");
            logConn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            logConn.setDoOutput(true);
            try (OutputStream os = logConn.getOutputStream()) {
                os.write(logObj.toString().getBytes(StandardCharsets.UTF_8));
            }
            logConn.getResponseCode();
            logConn.disconnect();
        } catch (Exception ignored) {
        }
        appendFirebaseLog(logMsg);
        return currentHist.size();
    }

    public void appendFirebaseLog(String entry) {
        synchronized (fbLogLock) {
            List<String> logs = loadFirebaseLogs();
            logs.add(0, entry);
            if (logs.size() > 100) logs = logs.subList(0, 100);
            JSONArray arr = new JSONArray(logs);
            try (FileOutputStream fos = new FileOutputStream(new File(context.getFilesDir(), FIREBASE_LOGS_FILE))) {
                fos.write(arr.toString().getBytes(StandardCharsets.UTF_8));
            } catch (Exception ignored) {
            }
        }
    }

    public List<String> loadFirebaseLogs() {
        synchronized (fbLogLock) {
            List<String> list = new ArrayList<>();
            File file = new File(context.getFilesDir(), FIREBASE_LOGS_FILE);
            if (!file.exists()) return list;
            try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                JSONArray arr = new JSONArray(sb.toString());
                for (int i = 0; i < arr.length(); i++) {
                    list.add(arr.getString(i));
                }
            } catch (Exception ignored) {
            }
            return list;
        }
    }

    public int restoreFromFirebase(String rawUrl) throws Exception {
        String baseUrl = (rawUrl == null || rawUrl.trim().isEmpty()) ? getFirebaseUrl() : rawUrl.trim();
        if (baseUrl.isEmpty()) throw new IllegalArgumentException("Firebase Database URL डालें");
        setFirebaseUrl(baseUrl);
        String endpoint = getFirebaseUrl() + "/devices/" + getDeviceTag() + "/contact_series_backup.json";

        HttpURLConnection conn = (HttpURLConnection) new URL(endpoint).openConnection();
        conn.setRequestMethod("GET");
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            conn.disconnect();
            throw new RuntimeException("Firebase HTTP " + code);
        }
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
        }
        conn.disconnect();

        List<HistoryEntry> imported = parseHistoryJson(sb.toString());
        saveHistoryList(imported);
        return imported.size();
    }

    private void appendHistory(List<HistoryEntry> entries) {
        if (entries == null || entries.isEmpty()) return;
        synchronized (historyLock) {
            List<HistoryEntry> existing = loadHistory();
            List<HistoryEntry> combined = new ArrayList<>(entries.size() + existing.size());
            for (int i = entries.size() - 1; i >= 0; i--) {
                combined.add(entries.get(i));
            }
            combined.addAll(existing);
            saveHistoryList(combined);
        }
    }

    private void saveHistoryList(List<HistoryEntry> list) {
        synchronized (historyLock) {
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
                    o.put("category", he.category == null ? CAT_SERIES : he.category);
                    arr.put(o);
                } catch (Exception ignored) {
                }
            }
            String payload = arr.toString();
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);

            try (FileOutputStream fos = new FileOutputStream(getInternalHistoryFile())) {
                fos.write(bytes);
            } catch (Exception ignored) {
            }

            // Mirror permanently to Downloads/ContactSeries_Backup/
            savePermanentDownloadsCopy(bytes);

            // Background auto-sync to Firebase if configured
            final String fbUrl = getFirebaseUrl();
            if (!fbUrl.isEmpty()) {
                new Thread(() -> {
                    try {
                        syncToFirebase(fbUrl);
                    } catch (Exception e) {
                        String ts = new SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.getDefault()).format(new Date());
                        appendFirebaseLog(ts + "  •  ❌ Error: " + e.getMessage());
                    }
                }).start();
            }

            // Background auto-sync to OneDrive if connected
            if (oneDrive.isConnected()) {
                final int cnt = list.size();
                final byte[] dataCopy = bytes;
                new Thread(() -> {
                    try {
                        oneDrive.uploadBackup(dataCopy, cnt);
                    } catch (Exception e) {
                        oneDrive.logError(e.getMessage());
                    }
                }).start();
            }
        }
    }

    public void appendTransferLog(String entry) {
        synchronized (transferLogLock) {
            List<String> logs = loadTransferLogs();
            logs.add(0, entry);
            if (logs.size() > 300) logs = logs.subList(0, 300);
            JSONArray arr = new JSONArray(logs);
            try (FileOutputStream fos = new FileOutputStream(new File(context.getFilesDir(), TRANSFER_LOGS_FILE))) {
                fos.write(arr.toString().getBytes(StandardCharsets.UTF_8));
            } catch (Exception ignored) {
            }
        }
    }

    public List<String> loadTransferLogs() {
        synchronized (transferLogLock) {
            List<String> list = new ArrayList<>();
            File file = new File(context.getFilesDir(), TRANSFER_LOGS_FILE);
            if (!file.exists()) return list;
            try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                JSONArray arr = new JSONArray(sb.toString());
                for (int i = 0; i < arr.length(); i++) {
                    list.add(arr.getString(i));
                }
            } catch (Exception ignored) {
            }
            return list;
        }
    }

    public static class SyncResult {
        public int pushedToMaster;
        public int renamedLocally;
        public int addedLocally;
    }

    private static boolean isTaggedName(String name) {
        if (name == null) return false;
        String n = name.trim();
        return S_PATTERN.matcher(n).matches()
                || FRAUD_PATTERN.matcher(n).matches()
                || GROUP_PATTERN.matcher(n).matches();
    }

    private String detectCategoryFromName(String name) {
        if (name == null) return CAT_SERIES;
        String n = name.trim();
        if (FRAUD_PATTERN.matcher(n).matches()) return CAT_FRAUD;
        if (GROUP_PATTERN.matcher(n).matches()) return CAT_GROUP;
        return CAT_SERIES;
    }

    /**
     * Automatic 2-way 4-phone sync via Firebase /shared_master.json.
     * - Pushes local contacts/edits to shared_master.
     * - Renames mismatched local contacts to match master (with Undo history).
     * - Adds missing master contacts to this phone (with Undo history).
     */
    public interface SyncProgressListener {
        void onStage(String message);
    }

    public SyncResult autoFourPhoneSync(List<ContactItem> allContacts) throws Exception {
        return autoFourPhoneSync(allContacts, null);
    }

    public SyncResult autoFourPhoneSync(List<ContactItem> allContacts, SyncProgressListener syncListener) throws Exception {
        synchronized (syncLock) {
        SyncResult res = new SyncResult();
        String fbUrl = getFirebaseUrl();
        if (fbUrl.isEmpty()) return res;
        if (syncListener != null) syncListener.onStage("🔄 Firebase से लिस्ट पढ़ी जा रही है...");

        String masterUrl = fbUrl + "/shared_master.json";
        HttpURLConnection getConn = (HttpURLConnection) new URL(masterUrl).openConnection();
        getConn.setRequestMethod("GET");
        getConn.setConnectTimeout(8000);
        getConn.setReadTimeout(12000);
        int code = getConn.getResponseCode();
        if (code < 200 || code >= 300) {
            getConn.disconnect();
            return res;
        }
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(getConn.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
        }
        getConn.disconnect();

        String rawJson = sb.toString().trim();
        JSONObject master = (rawJson.isEmpty() || "null".equals(rawJson)) ? new JSONObject() : new JSONObject(rawJson);

        // Fetch deleted_phones blacklist so deleted contacts never return
        Set<String> deletedSet = new HashSet<>();
        try {
            HttpURLConnection delConn = (HttpURLConnection) new URL(fbUrl + "/deleted_phones.json").openConnection();
            delConn.setRequestMethod("GET");
            delConn.setConnectTimeout(5000);
            delConn.setReadTimeout(8000);
            if (delConn.getResponseCode() >= 200 && delConn.getResponseCode() < 300) {
                StringBuilder dsb = new StringBuilder();
                try (BufferedReader dbr = new BufferedReader(new InputStreamReader(delConn.getInputStream(), StandardCharsets.UTF_8))) {
                    String dl;
                    while ((dl = dbr.readLine()) != null) dsb.append(dl);
                }
                String dRaw = dsb.toString().trim();
                if (!dRaw.isEmpty() && !"null".equals(dRaw)) {
                    JSONObject delObj = new JSONObject(dRaw);
                    java.util.Iterator<String> dk = delObj.keys();
                    while (dk.hasNext()) {
                        String key = dk.next();
                        if (delObj.optBoolean(key, false)) deletedSet.add(key);
                    }
                }
            }
            delConn.disconnect();
        } catch (Exception ignored) {
        }

        // 0. Ensure existing local Phone/Device contacts are moved into Google (Gmail) account
        int migratedToGoogle = migrateLocalContactsToGoogle(allContacts, syncListener);
        if (migratedToGoogle > 0) {
            res.renamedLocally += migratedToGoogle;
        }

        // 1. Clean any non-Indian (<10-digit / foreign) keys from shared_master
        JSONObject patchPayload = new JSONObject();
        List<String> invalidMasterKeys = new ArrayList<>();
        java.util.Iterator<String> mKeys = master.keys();
        while (mKeys.hasNext()) {
            String mk = mKeys.next();
            JSONObject obj = master.optJSONObject(mk);
            String mp = obj != null ? obj.optString("phone", mk) : mk;
            if (normalizePhone(mk).isEmpty() || normalizePhone(mp).isEmpty() || deletedSet.contains(mk)) {
                invalidMasterKeys.add(mk);
            }
        }
        for (String badKey : invalidMasterKeys) {
            patchPayload.put(badKey, JSONObject.NULL);
            master.remove(badKey);
        }

        // 2. Index local valid 10-digit Indian contacts by phoneNorm
        Map<String, ContactItem> localByPhone = new HashMap<>();
        Set<String> knownTagged = new HashSet<>(prefs.getStringSet("known_tagged_phones", Collections.emptySet()));
        boolean knownTaggedDirty = false;
        for (ContactItem c : allContacts) {
            if (!c.phoneNorm.isEmpty() && !localByPhone.containsKey(c.phoneNorm)) {
                localByPhone.put(c.phoneNorm, c);
            }
        }

        // 3. Find local contacts that should be pushed to shared_master
        long nowMs = System.currentTimeMillis();
        for (Map.Entry<String, ContactItem> e : localByPhone.entrySet()) {
            String phoneNorm = e.getKey();
            if (deletedSet.contains(phoneNorm)) continue;
            ContactItem local = e.getValue();
            String localName = local.displayName == null ? "" : local.displayName.trim();
            if (localName.isEmpty()) continue;

            if (isTaggedName(localName) && knownTagged.add(phoneNorm)) {
                knownTaggedDirty = true;
            }

            // Detect manual rename done externally in Google Contacts / Dialer:
            // If this phone previously had Khata/Fraud/Group for this number, and user changed it to a custom name
            boolean autoDetectedManual = !isTaggedName(localName)
                    && !isDigitsOnlyOrEmptyName(localName)
                    && knownTagged.contains(phoneNorm);
            if (autoDetectedManual) {
                markPhoneManual(phoneNorm);
            }

            boolean isManual = autoDetectedManual || isManualProtected(local);
            JSONObject existing = master.optJSONObject(phoneNorm);
            boolean shouldPush = false;
            if (existing == null) {
                if (!isManualProtected(local)) {
                    shouldPush = true;
                }
            } else {
                String masterName = existing.optString("name", "").trim();
                boolean masterIsManual = existing.optBoolean("manual", false);
                if (isManual && !localName.equals(masterName)) {
                    shouldPush = true;
                } else if (!isManual && !masterIsManual && !isTaggedName(masterName) && isTaggedName(localName)) {
                    shouldPush = true;
                }
            }
            if (shouldPush) {
                JSONObject obj = new JSONObject();
                obj.put("name", localName);
                obj.put("phone", local.phone);
                obj.put("sourceDevice", getDeviceTag());
                obj.put("updatedAt", nowMs);
                if (isManual) obj.put("manual", true);
                patchPayload.put(phoneNorm, obj);
                master.put(phoneNorm, obj);
                res.pushedToMaster++;
            }
        }

        if (patchPayload.length() > 0) {
            // Send in chunks of 800 keys for fast upload
            int totalPush = patchPayload.length();
            int pushedSoFar = 0;
            JSONObject chunk = new JSONObject();
            java.util.Iterator<String> pKeys = patchPayload.keys();
            int countInChunk = 0;
            while (pKeys.hasNext()) {
                String k = pKeys.next();
                chunk.put(k, patchPayload.get(k));
                countInChunk++;
                pushedSoFar++;
                if (countInChunk >= 800 || !pKeys.hasNext()) {
                    if (syncListener != null) {
                        syncListener.onStage("☁️ Firebase पर भेज रहा है: " + pushedSoFar + " / " + totalPush);
                    }
                    HttpURLConnection patchConn = (HttpURLConnection) new URL(masterUrl).openConnection();
                    patchConn.setRequestMethod("PATCH");
                    patchConn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                    patchConn.setDoOutput(true);
                    try (OutputStream os = patchConn.getOutputStream()) {
                        os.write(chunk.toString().getBytes(StandardCharsets.UTF_8));
                    }
                    patchConn.getResponseCode();
                    patchConn.disconnect();
                    chunk = new JSONObject();
                    countInChunk = 0;
                }
            }
        }

        // 3. Apply master updates & missing contacts to this phone (with Undo history!)
        ContentResolver cr = context.getContentResolver();
        Set<Long> rawIdsWithName = loadRawIdsWithStructuredName();
        String nowStr = new SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(new Date());
        ArrayList<ContentProviderOperation> ops = new ArrayList<>();
        List<HistoryEntry> newHistory = new ArrayList<>();
        List<String> batchTransferLogs = new ArrayList<>();
        String myDevice = getDeviceTag();
        String googleEmail = getPrimaryGoogleAccountName();
        int totalMaster = master.length();
        int scanned = 0;

        java.util.Iterator<String> keys = master.keys();
        while (keys.hasNext()) {
            scanned++;
            String phoneNorm = keys.next();
            if (normalizePhone(phoneNorm).isEmpty() || deletedSet.contains(phoneNorm)) continue;
            JSONObject obj = master.optJSONObject(phoneNorm);
            if (obj == null) continue;
            String masterName = obj.optString("name", "").trim();
            String masterPhone = obj.optString("phone", phoneNorm).trim();
            String srcDevice = obj.optString("sourceDevice", "Cloud");
            boolean masterIsManual = obj.optBoolean("manual", false);
            if (masterName.isEmpty() || normalizePhone(masterPhone).isEmpty()) continue;

            ContactItem local = localByPhone.get(phoneNorm);
            if (local != null) {
                if (masterIsManual) {
                    markPhoneManual(phoneNorm);
                } else if (isManualProtected(local)) {
                    continue;
                }
                String localName = local.displayName == null ? "" : local.displayName.trim();
                if (!masterName.equals(localName) && (masterIsManual || isTaggedName(masterName) || localName.isEmpty())) {
                    addUpdateNameOpsForContact(ops, local.rawContactIds, masterName, rawIdsWithName);
                    if (isTaggedName(masterName) && knownTagged.add(phoneNorm)) {
                        knownTaggedDirty = true;
                    }
                    if (local.previousName.isEmpty() && !localName.isEmpty()) {
                        local.previousName = localName;
                    }
                    local.displayName = masterName;

                    HistoryEntry he = new HistoryEntry();
                    he.rawContactId = local.primaryRawId;
                    he.contactId = local.contactId;
                    he.oldName = localName;
                    he.newName = masterName;
                    he.phone = local.phone;
                    he.time = nowStr;
                    he.category = detectCategoryFromName(masterName);
                    newHistory.add(he);
                    res.renamedLocally++;
                    if (batchTransferLogs.size() < 150) {
                        batchTransferLogs.add(nowStr + " • " + srcDevice + " → " + myDevice + "\n" + masterName + " ← " + (localName.isEmpty() ? "(खाली)" : localName) + " (" + local.phone + ")");
                    }
                }
            } else {
                // Missing on this phone -> create it directly in Google Account (or Phone fallback) with Undo record
                int rawIdx = ops.size();
                ops.add(buildNewRawContactOp(googleEmail));
                ops.add(ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawIdx)
                        .withValue(ContactsContract.Data.MIMETYPE,
                                ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                        .withValue(ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME, masterName)
                        .build());
                ops.add(ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawIdx)
                        .withValue(ContactsContract.Data.MIMETYPE,
                                ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE)
                        .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, masterPhone)
                        .withValue(ContactsContract.CommonDataKinds.Phone.TYPE,
                                ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE)
                        .build());

                HistoryEntry he = new HistoryEntry();
                he.rawContactId = -1;
                he.contactId = -1;
                he.oldName = "(4-Phone Sync से जुड़ा)";
                he.newName = masterName;
                he.phone = masterPhone;
                he.time = nowStr;
                he.category = detectCategoryFromName(masterName);
                newHistory.add(he);
                res.addedLocally++;
                if (batchTransferLogs.size() < 250) {
                    batchTransferLogs.add(nowStr + " • " + srcDevice + " → " + myDevice + "\n📲 नया जुड़ा: " + masterName + " (" + masterPhone + ")");
                }
            }

            if (ops.size() >= 100) {
                if (syncListener != null) {
                    syncListener.onStage("📲 जांचा: " + scanned + " / " + totalMaster + " • अपडेट: " + res.renamedLocally + " • नए: " + res.addedLocally);
                }
                try {
                    cr.applyBatch(ContactsContract.AUTHORITY, ops);
                } catch (Exception ignored) {
                }
                ops.clear();
            } else if (syncListener != null && (scanned % 1000 == 0)) {
                syncListener.onStage("📲 जांचा: " + scanned + " / " + totalMaster + " • अपडेट: " + res.renamedLocally + " • नए: " + res.addedLocally);
            }
        }

        if (!ops.isEmpty()) {
            try {
                cr.applyBatch(ContactsContract.AUTHORITY, ops);
            } catch (Exception ignored) {
            }
            ops.clear();
        }
        if (!newHistory.isEmpty()) {
            appendHistory(newHistory);
        }
        if (res.pushedToMaster > 0) {
            batchTransferLogs.add(0, nowStr + " • " + myDevice + " → Firebase\n☁️ " + res.pushedToMaster + " कॉन्टैक्ट्स भेजे गए");
        }
        for (int i = batchTransferLogs.size() - 1; i >= 0; i--) {
            appendTransferLog(batchTransferLogs.get(i));
        }
        if (knownTaggedDirty) {
            prefs.edit().putStringSet("known_tagged_phones", knownTagged).apply();
        }
        return res;
        }
    }

    /** Permanently delete selected contacts from this phone, remove from Firebase shared_master, mark in deleted_phones, and archive safely. */
    public int deleteContactsPermanently(List<ContactItem> allContacts, List<ContactItem> targets, ProgressListener listener) throws Exception {
        if (targets == null || targets.isEmpty()) return 0;
        ContentResolver cr = context.getContentResolver();
        String nowStr = new SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(new Date());
        List<HistoryEntry> newHistory = new ArrayList<>();
        Set<String> knownTagged = new HashSet<>(prefs.getStringSet("known_tagged_phones", Collections.emptySet()));
        boolean knownDirty = false;

        JSONObject archivePatch = new JSONObject();
        JSONObject deletedPatch = new JSONObject();
        JSONObject masterDeletePatch = new JSONObject();
        long nowMs = System.currentTimeMillis();
        String dev = getDeviceTag();

        final int CHUNK = 50;
        StringBuilder inClause = new StringBuilder();
        ArrayList<ContentProviderOperation> ops = new ArrayList<>(1);
        int done = 0;

        for (int start = 0; start < targets.size(); start += CHUNK) {
            int end = Math.min(start + CHUNK, targets.size());
            inClause.setLength(0);
            for (int i = start; i < end; i++) {
                ContactItem item = targets.get(i);
                for (Long rid : item.rawContactIds) {
                    if (inClause.length() > 0) inClause.append(',');
                    inClause.append(rid);
                }
                if (!item.phoneNorm.isEmpty()) {
                    if (knownTagged.remove(item.phoneNorm)) knownDirty = true;
                    JSONObject arch = new JSONObject();
                    arch.put("name", item.displayName == null ? "" : item.displayName);
                    arch.put("phone", item.phone);
                    arch.put("deletedBy", dev);
                    arch.put("deletedAt", nowMs);
                    archivePatch.put(item.phoneNorm, arch);
                    deletedPatch.put(item.phoneNorm, true);
                    masterDeletePatch.put(item.phoneNorm, JSONObject.NULL);
                }
                if (newHistory.size() < 500) {
                    HistoryEntry he = new HistoryEntry();
                    he.rawContactId = item.primaryRawId;
                    he.contactId = item.contactId;
                    he.oldName = item.displayName.isEmpty() ? "(नाम खाली)" : item.displayName;
                    he.newName = "हटाया गया (पक्का डिलीट)";
                    he.phone = item.phone;
                    he.time = nowStr;
                    he.category = CAT_DELETED_DUP;
                    newHistory.add(he);
                }
            }
            if (inClause.length() > 0) {
                ops.clear();
                ops.add(ContentProviderOperation.newDelete(ContactsContract.RawContacts.CONTENT_URI)
                        .withSelection(ContactsContract.RawContacts._ID + " IN (" + inClause + ")", null)
                        .build());
                try {
                    cr.applyBatch(ContactsContract.AUTHORITY, ops);
                } catch (Exception ignored) {
                }
            }
            done = end;
            if (listener != null) listener.onProgress(done, targets.size());
        }

        if (knownDirty) {
            prefs.edit().putStringSet("known_tagged_phones", knownTagged).apply();
        }
        allContacts.removeAll(targets);
        appendHistory(newHistory);

        final String fbUrl = getFirebaseUrl();
        if (!fbUrl.isEmpty() && deletedPatch.length() > 0) {
            try {
                sendFirebasePatch(fbUrl + "/archived_contacts.json", archivePatch);
                sendFirebasePatch(fbUrl + "/deleted_phones.json", deletedPatch);
                sendFirebasePatch(fbUrl + "/shared_master.json", masterDeletePatch);
            } catch (Exception ignored) {
            }
        }
        return done;
    }

    private void sendFirebasePatch(String url, JSONObject payload) throws Exception {
        if (payload == null || payload.length() == 0) return;
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("PATCH");
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(12000);
        conn.setDoOutput(true);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(payload.toString().getBytes(StandardCharsets.UTF_8));
        }
        conn.getResponseCode();
        conn.disconnect();
    }

    public void pushEditsToSharedMasterAsync(List<HistoryEntry> entries) {
        final String fbUrl = getFirebaseUrl();
        if (fbUrl.isEmpty() || entries == null || entries.isEmpty()) return;
        new Thread(() -> {
            try {
                JSONObject patch = new JSONObject();
                long nowMs = System.currentTimeMillis();
                for (HistoryEntry he : entries) {
                    if (CAT_DELETED_DUP.equals(he.category) || CAT_DELETED_FOREIGN.equals(he.category) || CAT_DELETED_NO_PHONE.equals(he.category)) continue;
                    String pNorm = normalizePhone(he.phone);
                    if (pNorm.isEmpty() || he.newName == null || he.newName.trim().isEmpty()) continue;
                    JSONObject obj = new JSONObject();
                    obj.put("name", he.newName.trim());
                    obj.put("phone", he.phone);
                    obj.put("sourceDevice", getDeviceTag());
                    obj.put("updatedAt", nowMs);
                    patch.put(pNorm, obj);
                }
                if (patch.length() == 0) return;
                HttpURLConnection conn = (HttpURLConnection) new URL(fbUrl + "/shared_master.json").openConnection();
                conn.setRequestMethod("PATCH");
                conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                conn.setDoOutput(true);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(patch.toString().getBytes(StandardCharsets.UTF_8));
                }
                conn.getResponseCode();
                conn.disconnect();
            } catch (Exception ignored) {
            }
        }).start();
    }

    public void syncPendingBackupsIfNeeded(List<ContactItem> allContacts) {
        List<HistoryEntry> hist = loadHistory();
        int count = hist.size();

        final String fbUrl = getFirebaseUrl();
        if (!fbUrl.isEmpty() && prefs.getInt(KEY_LAST_FB_SYNC_COUNT, -1) != count) {
            new Thread(() -> {
                try {
                    syncToFirebase(fbUrl);
                    prefs.edit().putInt(KEY_LAST_FB_SYNC_COUNT, count).apply();
                } catch (Exception ignored) {
                }
            }).start();
        }

        if (oneDrive.isConnected() && prefs.getInt(KEY_LAST_OD_SYNC_COUNT, -1) != count) {
            new Thread(() -> {
                try {
                    syncToOneDriveNow(allContacts);
                    prefs.edit().putInt(KEY_LAST_OD_SYNC_COUNT, count).apply();
                } catch (Exception ignored) {
                }
            }).start();
        }
    }

    public int syncToOneDriveNow(List<ContactItem> allContacts) throws Exception {
        List<HistoryEntry> list = loadHistory();
        File f = getInternalHistoryFile();
        byte[] bytes = "[]".getBytes(StandardCharsets.UTF_8);
        if (f.exists()) {
            try (FileInputStream fis = new FileInputStream(f)) {
                byte[] buf = new byte[(int) f.length()];
                int read = fis.read(buf);
                if (read > 0) bytes = buf;
            }
        }
        oneDrive.uploadBackup(bytes, list.size());

        // Also upload full contacts snapshot (name + phone) so even unedited phones are 100% backed up
        if (allContacts != null && !allContacts.isEmpty()) {
            JSONArray snap = new JSONArray();
            for (ContactItem c : allContacts) {
                try {
                    JSONObject o = new JSONObject();
                    o.put("name", c.displayName);
                    o.put("phone", c.phone);
                    o.put("account", c.accountInfo);
                    snap.put(o);
                } catch (Exception ignored) {
                }
            }
            oneDrive.uploadFullSnapshot(snap.toString().getBytes(StandardCharsets.UTF_8), allContacts.size());
            return allContacts.size();
        }
        return list.size();
    }

    public int restoreFromOneDrive() throws Exception {
        String json = oneDrive.downloadBackup();
        List<HistoryEntry> imported = parseHistoryJson(json);
        saveHistoryList(imported);
        return imported.size();
    }

    private void savePermanentDownloadsCopy(byte[] bytes) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentResolver cr = context.getContentResolver();
                cr.delete(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        MediaStore.Downloads.DISPLAY_NAME + "=?",
                        new String[]{PUBLIC_BACKUP_NAME}
                );
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, PUBLIC_BACKUP_NAME);
                cv.put(MediaStore.Downloads.MIME_TYPE, "application/json");
                cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ContactSeries_Backup");
                Uri outUri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (outUri != null) {
                    try (OutputStream os = cr.openOutputStream(outUri)) {
                        if (os != null) os.write(bytes);
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }
}

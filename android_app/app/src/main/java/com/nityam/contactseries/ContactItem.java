package com.nityam.contactseries;

import java.util.ArrayList;
import java.util.List;

public class ContactItem {
    public final long contactId;
    public final long primaryRawId;
    public final List<Long> rawContactIds = new ArrayList<>();
    public String displayName;
    public String previousName = "";
    public String accountInfo = "";
    public final String phone;
    public final String phoneNorm;
    public boolean selected;

    public ContactItem(long contactId, long primaryRawId, String displayName, String phone, String phoneNorm) {
        this.contactId = contactId;
        this.primaryRawId = primaryRawId;
        if (primaryRawId > 0) {
            this.rawContactIds.add(primaryRawId);
        }
        this.displayName = displayName == null ? "" : displayName;
        this.phone = phone == null ? "" : phone;
        this.phoneNorm = phoneNorm == null ? "" : phoneNorm;
        this.selected = false;
    }

    private static boolean hasPrefixAndDigits(String s, String prefix) {
        if (!s.startsWith(prefix) || s.length() <= prefix.length()) return false;
        for (int i = prefix.length(); i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    public boolean isSeries() {
        String n = displayName.trim();
        return hasPrefixAndDigits(n, "Khata ") || hasPrefixAndDigits(n, "खाता ");
    }

    public boolean isFraud() {
        String n = displayName.trim();
        return hasPrefixAndDigits(n, "Fraud CTM ") || hasPrefixAndDigits(n, "फ्रॉड कस्टमर ");
    }

    public boolean isGroup() {
        String n = displayName.trim();
        return hasPrefixAndDigits(n, "Group CTM ") || hasPrefixAndDigits(n, "ग्रुप सीटीएम ");
    }

    public boolean isTagged() {
        return isSeries() || isFraud() || isGroup();
    }
}

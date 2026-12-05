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

    public boolean isSeries() {
        return displayName.trim().matches("^(?:Khata|खाता) \\d+$");
    }

    public boolean isFraud() {
        return displayName.trim().matches("^(?:Fraud CTM|फ्रॉड कस्टमर) \\d+$");
    }

    public boolean isGroup() {
        return displayName.trim().matches("^(?:Group CTM|ग्रुप सीटीएम) \\d+$");
    }

    public boolean isTagged() {
        return isSeries() || isFraud() || isGroup();
    }
}

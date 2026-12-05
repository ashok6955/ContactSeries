package com.nityam.contactseries;

import java.util.ArrayList;
import java.util.List;

public class ContactItem {
    public final long contactId;
    public final List<Long> rawContactIds = new ArrayList<>();
    public String displayName;
    public String previousName = "";
    public final String phone;
    public final String phoneNorm;
    public boolean selected;

    public ContactItem(long contactId, List<Long> rawIds, String displayName, String phone, String phoneNorm) {
        this.contactId = contactId;
        if (rawIds != null) {
            this.rawContactIds.addAll(rawIds);
        }
        this.displayName = displayName == null ? "" : displayName;
        this.phone = phone == null ? "" : phone;
        this.phoneNorm = phoneNorm == null ? "" : phoneNorm;
        this.selected = false;
    }

    public boolean isSeries() {
        return displayName.trim().matches("^S\\d+$");
    }

    public boolean isFraud() {
        return displayName.trim().matches("^Fraud CTM \\d+$");
    }

    public boolean isSeriesOrFraud() {
        return isSeries() || isFraud();
    }
}

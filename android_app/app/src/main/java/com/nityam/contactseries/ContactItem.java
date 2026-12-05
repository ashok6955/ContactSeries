package com.nityam.contactseries;

public class ContactItem {
    public final long contactId;
    public final long rawContactId;
    public String displayName;
    public final String phone;
    public final String phoneNorm;
    public boolean selected;

    public ContactItem(long contactId, long rawContactId, String displayName, String phone, String phoneNorm) {
        this.contactId = contactId;
        this.rawContactId = rawContactId;
        this.displayName = displayName == null ? "" : displayName;
        this.phone = phone == null ? "" : phone;
        this.phoneNorm = phoneNorm == null ? "" : phoneNorm;
        this.selected = false;
    }

    public boolean isSeriesOrFraud() {
        String n = displayName.trim();
        return n.matches("^S\\d+$") || n.matches("^Fraud CTM \\d+$");
    }
}

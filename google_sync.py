import datetime
import json
from pathlib import Path

from google.auth.transport.requests import Request
from google.oauth2.credentials import Credentials
from google_auth_oauthlib.flow import InstalledAppFlow
from googleapiclient.discovery import build

import db

BASE_DIR = Path(__file__).resolve().parent
CREDENTIALS_FILE = BASE_DIR / "credentials.json"
ACCOUNTS_DIR = BASE_DIR / "accounts"

SCOPES = [
    "https://www.googleapis.com/auth/contacts",
    "https://www.googleapis.com/auth/userinfo.email",
    "openid",
]


def has_credentials():
    return CREDENTIALS_FILE.exists()


def get_service(account_id):
    ACCOUNTS_DIR.mkdir(parents=True, exist_ok=True)
    token_path = ACCOUNTS_DIR / f"token_{account_id}.json"
    creds = None
    if token_path.exists():
        creds = Credentials.from_authorized_user_file(str(token_path), SCOPES)
    if not creds or not creds.valid:
        if creds and creds.expired and creds.refresh_token:
            creds.refresh(Request())
            token_path.write_text(creds.to_json(), encoding="utf-8")
        else:
            return None
    return build("people", "v1", credentials=creds, cache_discovery=False)


def connect_account(account_id, label="Device"):
    if not has_credentials():
        raise FileNotFoundError(
            "credentials.json नहीं मिली। कृपया पहले d:\\contacts\\credentials.json रखें।"
        )
    ACCOUNTS_DIR.mkdir(parents=True, exist_ok=True)
    token_path = ACCOUNTS_DIR / f"token_{account_id}.json"

    flow = InstalledAppFlow.from_client_secrets_file(str(CREDENTIALS_FILE), SCOPES)
    creds = flow.run_local_server(port=0, prompt="consent")
    token_path.write_text(creds.to_json(), encoding="utf-8")

    # Fetch account email
    oauth_service = build("oauth2", "v2", credentials=creds, cache_discovery=False)
    user_info = oauth_service.userinfo().get().execute()
    email = user_info.get("email", "Connected")

    now = datetime.datetime.now().isoformat(timespec="seconds")
    conn = db.get_conn()
    conn.execute(
        """
        INSERT INTO accounts (account_id, label, email, token_path, last_synced, contact_count)
        VALUES (?, ?, ?, ?, ?, COALESCE((SELECT contact_count FROM accounts WHERE account_id = ?), 0))
        ON CONFLICT(account_id) DO UPDATE SET
            label = excluded.label,
            email = excluded.email,
            token_path = excluded.token_path
        """,
        (account_id, label, email, str(token_path), now, account_id),
    )
    conn.commit()
    conn.close()
    db.log_event("CONNECT_ACCOUNT", f"{account_id} ({label}) connected as {email}")
    return {"account_id": account_id, "label": label, "email": email}


def pull_account_contacts(account_id):
    """Fetch all contacts from Google Contacts and cache snapshot locally (read-only)."""
    service = get_service(account_id)
    if not service:
        raise RuntimeError(f"Account {account_id} is not connected or token expired.")

    conn = db.get_conn()
    next_page = None
    fetched = []

    while True:
        resp = (
            service.people()
            .connections()
            .list(
                resourceName="people/me",
                pageSize=1000,
                pageToken=next_page,
                personFields="names,phoneNumbers,organizations",
            )
            .execute()
        )
        for person in resp.get("connections", []):
            res_name = person.get("resourceName", "")
            etag = person.get("etag", "")
            names = person.get("names", [])
            display_name = names[0].get("displayName", "") if names else ""
            phones = person.get("phoneNumbers", [])
            phone_raw = phones[0].get("value", "") if phones else ""
            phone_norm = db.normalize_phone(phone_raw)
            fetched.append((account_id, res_name, etag, phone_norm, phone_raw, display_name, display_name))

        next_page = resp.get("nextPageToken")
        if not next_page:
            break

    # Save snapshot without overwriting original_name_snapshot if already captured
    for row in fetched:
        conn.execute(
            """
            INSERT INTO account_contacts
                (account_id, resource_name, etag, phone_norm, phone_raw, current_name, original_name_snapshot)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(account_id, resource_name) DO UPDATE SET
                etag = excluded.etag,
                phone_norm = excluded.phone_norm,
                phone_raw = excluded.phone_raw,
                current_name = excluded.current_name
            """,
            row,
        )

    now = datetime.datetime.now().isoformat(timespec="seconds")
    conn.execute(
        "UPDATE accounts SET last_synced = ?, contact_count = ? WHERE account_id = ?",
        (now, len(fetched), account_id),
    )
    conn.commit()
    conn.close()
    db.log_event("PULL_CONTACTS", f"{account_id}: pulled {len(fetched)} contacts")
    return len(fetched)


def apply_series_live(account_id, config, test_limit=0):
    """Update existing Google Contacts IN-PLACE using batchUpdateContacts (0 deletions)."""
    service = get_service(account_id)
    if not service:
        raise RuntimeError(f"Account {account_id} is not connected.")

    conn = db.get_conn()
    rows = conn.execute(
        """
        SELECT ac.resource_name, ac.etag, ac.phone_norm, ac.current_name, ac.original_name_snapshot,
               r.perm_num, r.category
        FROM account_contacts ac
        JOIN registry r ON ac.phone_norm = r.phone_norm
        WHERE ac.account_id = ? AND ac.phone_norm != ''
        ORDER BY r.perm_num ASC
        """,
        (account_id,),
    ).fetchall()

    if test_limit and test_limit > 0:
        rows = rows[:test_limit]

    mode = config.get("mode", "prefix_keep_name")
    joiner = config.get("joiner", " - ")
    updates = []

    for row in rows:
        code = db.format_registry_code(row["perm_num"], row["category"], config)
        base_name = (row["original_name_snapshot"] or row["current_name"] or "").strip()
        if mode == "prefix_keep_name":
            new_name = f"{code}{joiner}{base_name}" if base_name else code
        elif mode == "suffix_keep_name":
            new_name = f"{base_name} ({code})" if base_name else code
        else:
            new_name = code

        if new_name == (row["current_name"] or "").strip():
            continue

        updates.append((row["resource_name"], row["etag"], new_name))

    updated_count = 0
    # Google People API batchUpdateContacts supports up to 200 contacts per call
    for i in range(0, len(updates), 200):
        chunk = updates[i : i + 200]
        contacts_map = {}
        for res_name, etag, new_name in chunk:
            contacts_map[res_name] = {
                "resourceName": res_name,
                "etag": etag,
                "names": [{"givenName": new_name}],
            }
        resp = (
            service.people()
            .batchUpdateContacts(
                body={
                    "contacts": contacts_map,
                    "updateMask": "names",
                    "readMask": "names",
                }
            )
            .execute()
        )
        results = resp.get("updateResult", {})
        for res_name, result_obj in results.items():
            person = result_obj.get("person", {})
            new_etag = person.get("etag")
            new_names = person.get("names", [])
            applied_name = new_names[0].get("displayName", "") if new_names else ""
            if new_etag:
                conn.execute(
                    "UPDATE account_contacts SET etag = ?, current_name = ? WHERE account_id = ? AND resource_name = ?",
                    (new_etag, applied_name, account_id, res_name),
                )
                updated_count += 1
        conn.commit()

    conn.close()
    db.log_event("LIVE_UPDATE", f"{account_id}: updated {updated_count} contacts in-place (test_limit={test_limit})")
    return {"matched_in_registry": len(rows), "updated_count": updated_count}


def revert_account_names(account_id, limit=0):
    """1-Click Undo: restore original_name_snapshot in-place."""
    service = get_service(account_id)
    if not service:
        raise RuntimeError(f"Account {account_id} is not connected.")

    conn = db.get_conn()
    rows = conn.execute(
        """
        SELECT resource_name, etag, current_name, original_name_snapshot
        FROM account_contacts
        WHERE account_id = ? AND original_name_snapshot != current_name
        """,
        (account_id,),
    ).fetchall()
    if limit and limit > 0:
        rows = rows[:limit]

    reverted = 0
    for i in range(0, len(rows), 200):
        chunk = rows[i : i + 200]
        contacts_map = {
            r["resource_name"]: {
                "resourceName": r["resource_name"],
                "etag": r["etag"],
                "names": [{"givenName": r["original_name_snapshot"] or ""}],
            }
            for r in chunk
        }
        resp = (
            service.people()
            .batchUpdateContacts(
                body={"contacts": contacts_map, "updateMask": "names", "readMask": "names"}
            )
            .execute()
        )
        for res_name, result_obj in resp.get("updateResult", {}).items():
            person = result_obj.get("person", {})
            if person.get("etag"):
                conn.execute(
                    "UPDATE account_contacts SET etag = ?, current_name = original_name_snapshot WHERE account_id = ? AND resource_name = ?",
                    (person["etag"], account_id, res_name),
                )
                reverted += 1
        conn.commit()

    conn.close()
    db.log_event("REVERT_NAMES", f"{account_id}: reverted {reverted} contacts")
    return reverted


def compare_accounts(source_id, target_id):
    """Find contacts present in source_id that do not exist in target_id (by phone_norm)."""
    conn = db.get_conn()
    missing = conn.execute(
        """
        SELECT s.phone_norm, s.phone_raw, s.current_name, r.perm_num, r.category
        FROM account_contacts s
        LEFT JOIN registry r ON s.phone_norm = r.phone_norm
        WHERE s.account_id = ? AND s.phone_norm != ''
          AND s.phone_norm NOT IN (
              SELECT phone_norm FROM account_contacts WHERE account_id = ? AND phone_norm != ''
          )
        GROUP BY s.phone_norm
        """,
        (source_id, target_id),
    ).fetchall()
    conn.close()
    return [dict(m) for m in missing]


def transfer_missing_contacts(source_id, target_id, config, limit=50):
    """Copy missing contacts from source_id to target_id with the exact same Series Name."""
    service = get_service(target_id)
    if not service:
        raise RuntimeError(f"Target account {target_id} is not connected.")

    missing = compare_accounts(source_id, target_id)[:limit]
    created = 0
    mode = config.get("mode", "prefix_keep_name")
    joiner = config.get("joiner", " - ")

    for item in missing:
        if item["perm_num"]:
            code = db.format_registry_code(item["perm_num"], item["category"] or "S1", config)
            base_name = item["current_name"] or ""
            if mode == "prefix_keep_name" and not base_name.startswith(code):
                final_name = f"{code}{joiner}{base_name}" if base_name else code
            else:
                final_name = base_name or code
        else:
            final_name = item["current_name"] or item["phone_raw"]

        service.people().createContact(
            body={
                "names": [{"givenName": final_name}],
                "phoneNumbers": [{"value": item["phone_raw"], "type": "mobile"}],
            }
        ).execute()
        created += 1

    db.log_event("TRANSFER_MISSING", f"Copied {created} missing contacts from {source_id} -> {target_id}")
    return created

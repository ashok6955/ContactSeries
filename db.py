import csv
import datetime
import re
import sqlite3
from pathlib import Path

BASE_DIR = Path(__file__).resolve().parent
DATA_DIR = BASE_DIR / "data"
DB_PATH = DATA_DIR / "contacts_master.db"

CATEGORY_OPTIONS = [
    {"code": "S1", "label": "S1 — रेगुलर / अच्छा कस्टमर (Normal)", "color": "#22c55e"},
    {"code": "S2", "label": "S2 — नया / दूसरा बैच (Batch 2)", "color": "#38bdf8"},
    {"code": "SK", "label": "SK — खास / पक्का कस्टमर (Special)", "color": "#a855f7"},
    {"code": "V", "label": "V — VIP कस्टमर (Top Priority)", "color": "#f59e0b"},
    {"code": "LS", "label": "LS — लॉस / सावधानी वाला (Loss/Caution)", "color": "#ef4444"},
]


def get_conn():
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(DB_PATH, check_same_thread=False)
    conn.row_factory = sqlite3.Row
    return conn


def init_db():
    conn = get_conn()
    cur = conn.cursor()
    cur.executescript(
        """
        CREATE TABLE IF NOT EXISTS registry (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            phone_norm TEXT UNIQUE,
            phone_raw TEXT,
            perm_num INTEGER UNIQUE,
            category TEXT NOT NULL DEFAULT 'S1',
            old_name TEXT,
            org_name TEXT,
            updated_at TEXT
        );

        CREATE TABLE IF NOT EXISTS accounts (
            account_id TEXT PRIMARY KEY,
            label TEXT,
            email TEXT,
            token_path TEXT,
            last_synced TEXT,
            contact_count INTEGER DEFAULT 0
        );

        CREATE TABLE IF NOT EXISTS account_contacts (
            account_id TEXT NOT NULL,
            resource_name TEXT NOT NULL,
            etag TEXT,
            phone_norm TEXT,
            phone_raw TEXT,
            current_name TEXT,
            original_name_snapshot TEXT,
            PRIMARY KEY (account_id, resource_name)
        );

        CREATE INDEX IF NOT EXISTS idx_ac_phone ON account_contacts(phone_norm);
        CREATE INDEX IF NOT EXISTS idx_reg_perm ON registry(perm_num);

        CREATE TABLE IF NOT EXISTS sync_logs (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            timestamp TEXT,
            action TEXT,
            details TEXT
        );
        """
    )
    conn.commit()
    conn.close()


def normalize_phone(raw_phone):
    """Normalize phone to match across devices (+91/0/spaces stripped to last 10 digits when >=10)."""
    if not raw_phone:
        return ""
    first_part = str(raw_phone).split(" ::: ")[0].strip()
    digits = re.sub(r"\D", "", first_part)
    if len(digits) >= 10:
        return digits[-10:]
    return digits


def seed_registry_from_csv(csv_path):
    """Seed unique phone -> permanent number registry from master CSV (idempotent)."""
    init_db()
    conn = get_conn()
    cur = conn.cursor()
    existing_count = cur.execute("SELECT COUNT(*) FROM registry").fetchone()[0]
    if existing_count > 0:
        conn.close()
        return existing_count

    now = datetime.datetime.now().isoformat(timespec="seconds")
    next_perm = 1
    seen = set()

    with open(csv_path, "r", encoding="utf-8-sig", newline="") as f:
        reader = csv.DictReader(f)
        batch = []
        for row in reader:
            p_raw = (row.get("Phone 1 - Value") or "").strip()
            p_norm = normalize_phone(p_raw)
            if not p_norm or p_norm in seen:
                continue
            seen.add(p_norm)
            name_parts = [
                (row.get("First Name") or "").strip(),
                (row.get("Middle Name") or "").strip(),
                (row.get("Last Name") or "").strip(),
            ]
            old_name = " ".join(x for x in name_parts if x)
            org = (row.get("Organization Name") or "").strip()
            batch.append((p_norm, p_raw.split(" ::: ")[0].strip(), next_perm, "S1", old_name, org, now))
            next_perm += 1

    cur.executemany(
        """
        INSERT OR IGNORE INTO registry (phone_norm, phone_raw, perm_num, category, old_name, org_name, updated_at)
        VALUES (?, ?, ?, ?, ?, ?, ?)
        """,
        batch,
    )
    cur.execute(
        "INSERT INTO sync_logs (timestamp, action, details) VALUES (?, ?, ?)",
        (now, "SEED_REGISTRY", f"Seeded {len(batch)} unique phone numbers from master CSV"),
    )
    conn.commit()
    conn.close()
    return len(batch)


def format_registry_code(perm_num, category, config):
    """Build memorable series code like S1-00001, SK-00001, LS-00001."""
    use_category = config.get("use_category", True)
    prefix = category if use_category else (config.get("prefix") or "S1").strip()
    sep = config.get("separator", "-")
    digits = max(4, min(7, int(config.get("digits", 5))))
    start = int(config.get("start", 1))
    num = (perm_num - 1) + start
    return f"{prefix}{sep}{str(num).zfill(digits)}"


def update_contact_category(phone_norm, new_category):
    conn = get_conn()
    now = datetime.datetime.now().isoformat(timespec="seconds")
    conn.execute(
        "UPDATE registry SET category = ?, updated_at = ? WHERE phone_norm = ?",
        (new_category, now, phone_norm),
    )
    conn.execute(
        "INSERT INTO sync_logs (timestamp, action, details) VALUES (?, ?, ?)",
        (now, "UPDATE_CATEGORY", f"{phone_norm} -> {new_category}"),
    )
    conn.commit()
    conn.close()


def bulk_update_category(new_category, search_filter=""):
    conn = get_conn()
    now = datetime.datetime.now().isoformat(timespec="seconds")
    if search_filter.strip():
        like = f"%{search_filter.strip()}%"
        cur = conn.execute(
            "UPDATE registry SET category = ?, updated_at = ? WHERE old_name LIKE ? OR phone_raw LIKE ? OR org_name LIKE ?",
            (new_category, now, like, like, like),
        )
    else:
        cur = conn.execute("UPDATE registry SET category = ?, updated_at = ?", (new_category, now))
    count = cur.rowcount
    conn.execute(
        "INSERT INTO sync_logs (timestamp, action, details) VALUES (?, ?, ?)",
        (now, "BULK_CATEGORY", f"Updated {count} contacts to {new_category}"),
    )
    conn.commit()
    conn.close()
    return count


def log_event(action, details):
    conn = get_conn()
    now = datetime.datetime.now().isoformat(timespec="seconds")
    conn.execute(
        "INSERT INTO sync_logs (timestamp, action, details) VALUES (?, ?, ?)",
        (now, action, details),
    )
    conn.commit()
    conn.close()

import csv
import datetime
import http.server
import json
import os
import shutil
import socketserver
import urllib.parse
from pathlib import Path

import db
import google_sync

BASE_DIR = Path(__file__).resolve().parent
SOURCE_CSV = BASE_DIR / "contacts (2).csv"
BACKUP_DIR = BASE_DIR / "backup"
OUTPUT_DIR = BASE_DIR / "output"
MASTER_BACKUP = BACKUP_DIR / "contacts_master_backup.csv"
STATIC_DIR = BASE_DIR / "static"

PORT = 8765

SERIES_PRESETS = [
    {
        "id": "smart_s1",
        "name": "S1 / S2 / SK / V / LS (Smart Customer Series)",
        "example": "S1-00001  |  V-00002  |  LS-00003",
        "use_category": True,
        "prefix": "S1",
        "separator": "-",
        "digits": 5,
        "start": 1,
        "mode": "prefix_keep_name",
        "tag": "Best for 13K + Future",
        "description": "हर नंबर को एक परमानेंट नंबर + कस्टमर टैग (S1 रेगुलर, V वीआईपी, LS लॉस/सावधानी)",
    },
    {
        "id": "sk_series",
        "name": "SK-Series (Short & Memorable)",
        "example": "SK-00001",
        "use_category": False,
        "prefix": "SK",
        "separator": "-",
        "digits": 5,
        "start": 1,
        "mode": "prefix_keep_name",
        "tag": "Easy to Say",
        "description": "बोलने, पढ़ने और याद रखने में सबसे आसान शॉर्ट कोड (जैसे: SK-00105)",
    },
    {
        "id": "s2_series",
        "name": "S2-Series (Clean Short Code)",
        "example": "S2-00001",
        "use_category": False,
        "prefix": "S2",
        "separator": "-",
        "digits": 5,
        "start": 1,
        "mode": "prefix_keep_name",
        "tag": "Clean & Fast",
        "description": "दो अक्षर की साफ सीरीज — कस्टमर को बताने में आसान (जैसे: S2-00105)",
    },
    {
        "id": "c_series",
        "name": "C-Series (Customer ID)",
        "example": "C00001",
        "use_category": False,
        "prefix": "C",
        "separator": "",
        "digits": 5,
        "start": 1,
        "mode": "prefix_keep_name",
        "tag": "Ultra Short",
        "description": "सबसे छोटा कोड — बिना हाइफ़न के (जैसे: C00105)",
    },
]


def ensure_safe_backup():
    BACKUP_DIR.mkdir(parents=True, exist_ok=True)
    OUTPUT_DIR.mkdir(parents=True, exist_ok=True)
    if not SOURCE_CSV.exists():
        raise FileNotFoundError(f"Source file not found: {SOURCE_CSV}")
    if not MASTER_BACKUP.exists():
        shutil.copy2(SOURCE_CSV, MASTER_BACKUP)
    db.seed_registry_from_csv(MASTER_BACKUP)
    return MASTER_BACKUP


def get_init_data():
    ensure_safe_backup()
    conn = db.get_conn()
    total_unique = conn.execute("SELECT COUNT(*) FROM registry").fetchone()[0]
    cat_counts = {
        r["category"]: r["cnt"]
        for r in conn.execute("SELECT category, COUNT(*) AS cnt FROM registry GROUP BY category").fetchall()
    }
    accounts = [dict(r) for r in conn.execute("SELECT * FROM accounts ORDER BY account_id").fetchall()]
    logs = [dict(r) for r in conn.execute("SELECT * FROM sync_logs ORDER BY id DESC LIMIT 12").fetchall()]
    conn.close()

    # Ensure 4 device slots exist in UI view
    acc_map = {a["account_id"]: a for a in accounts}
    slots = []
    for i in range(1, 5):
        aid = f"acc_{i}"
        if aid in acc_map:
            slots.append({**acc_map[aid], "connected": True})
        else:
            slots.append({
                "account_id": aid,
                "label": f"Device {i}",
                "email": "",
                "last_synced": "",
                "contact_count": 0,
                "connected": False,
            })

    return {
        "stats": {
            "total_csv_rows": 24070,
            "unique_phones": total_unique,
            "category_counts": cat_counts,
            "has_credentials": google_sync.has_credentials(),
            "credentials_path": str(google_sync.CREDENTIALS_FILE),
            "backup_path": str(MASTER_BACKUP),
        },
        "presets": SERIES_PRESETS,
        "categories": db.CATEGORY_OPTIONS,
        "accounts": slots,
        "logs": logs,
    }


def query_registry_preview(config, limit=15, offset=0, search="", category_filter=""):
    conn = db.get_conn()
    where = []
    params = []
    if search.strip():
        like = f"%{search.strip()}%"
        where.append("(old_name LIKE ? OR phone_raw LIKE ? OR phone_norm LIKE ? OR org_name LIKE ?)")
        params.extend([like, like, like, like])
    if category_filter.strip():
        where.append("category = ?")
        params.append(category_filter.strip())

    where_sql = ("WHERE " + " AND ".join(where)) if where else ""
    total = conn.execute(f"SELECT COUNT(*) FROM registry {where_sql}", params).fetchone()[0]
    rows = conn.execute(
        f"SELECT * FROM registry {where_sql} ORDER BY perm_num ASC LIMIT ? OFFSET ?",
        [*params, limit, offset],
    ).fetchall()
    conn.close()

    mode = config.get("mode", "prefix_keep_name")
    joiner = config.get("joiner", " - ")
    items = []
    for r in rows:
        code = db.format_registry_code(r["perm_num"], r["category"], config)
        old_name = (r["old_name"] or "").strip() or "(नाम खाली)"
        if mode == "prefix_keep_name":
            new_name = f"{code}{joiner}{r['old_name']}" if (r["old_name"] or "").strip() else code
        elif mode == "suffix_keep_name":
            new_name = f"{r['old_name']} ({code})" if (r["old_name"] or "").strip() else code
        else:
            new_name = code

        items.append({
            "perm_num": r["perm_num"],
            "phone_norm": r["phone_norm"],
            "phone_raw": r["phone_raw"],
            "category": r["category"],
            "code": code,
            "old_name": old_name,
            "new_name": new_name,
            "org": r["org_name"] or "",
        })
    return {"total_matched": total, "items": items}


def export_csv_backup(config):
    """Export safe CSV using the permanent Master Registry (optional offline backup)."""
    ensure_safe_backup()
    conn = db.get_conn()
    reg_map = {
        r["phone_norm"]: dict(r)
        for r in conn.execute("SELECT phone_norm, perm_num, category FROM registry").fetchall()
    }
    conn.close()

    with open(MASTER_BACKUP, "r", encoding="utf-8-sig", newline="") as f:
        reader = csv.DictReader(f)
        headers = list(reader.fieldnames or [])
        rows = list(reader)

    mode = config.get("mode", "prefix_keep_name")
    joiner = config.get("joiner", " - ")
    transformed = []
    fallback_num = len(reg_map) + 1

    for row in rows:
        new_row = dict(row)
        p_norm = db.normalize_phone(row.get("Phone 1 - Value") or "")
        reg = reg_map.get(p_norm)
        if reg:
            code = db.format_registry_code(reg["perm_num"], reg["category"], config)
        else:
            code = db.format_registry_code(fallback_num, "S1", config)
            fallback_num += 1

        old_first = (row.get("First Name") or "").strip()
        if mode == "prefix_keep_name":
            new_row["First Name"] = f"{code}{joiner}{old_first}" if old_first else code
        elif mode == "suffix_keep_name":
            new_row["First Name"] = f"{old_first} ({code})" if old_first else code
        else:
            new_row["First Name"] = code
            new_row["Middle Name"] = ""
            new_row["Last Name"] = ""
        transformed.append(new_row)

    timestamp = datetime.datetime.now().strftime("%Y%m%d_%H%M%S")
    out_path = OUTPUT_DIR / f"contacts_registry_FULL_{timestamp}.csv"
    with open(out_path, "w", encoding="utf-8-sig", newline="") as f:
        writer = csv.DictWriter(f, fieldnames=headers, extrasaction="ignore")
        writer.writeheader()
        writer.writerows(transformed)

    return {"ok": True, "file": out_path.name, "count": len(transformed), "path": str(out_path)}


class AppHandler(http.server.BaseHTTPRequestHandler):
    def _send_json(self, data, status=200):
        body = json.dumps(data, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _read_json(self):
        length = int(self.headers.get("Content-Length", 0))
        raw = self.rfile.read(length) if length > 0 else b"{}"
        return json.loads(raw.decode("utf-8"))

    def do_GET(self):
        parsed = urllib.parse.urlparse(self.path)
        if parsed.path == "/" or parsed.path == "/index.html":
            content = (STATIC_DIR / "index.html").read_bytes()
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(content)))
            self.end_headers()
            self.wfile.write(content)
            return

        if parsed.path == "/api/init":
            self._send_json(get_init_data())
            return

        if parsed.path.startswith("/api/download/"):
            filename = os.path.basename(urllib.parse.unquote(parsed.path[len("/api/download/"):]))
            target = OUTPUT_DIR / filename
            if not target.exists():
                self.send_error(404, "Not found")
                return
            data = target.read_bytes()
            self.send_response(200)
            self.send_header("Content-Type", "text/csv; charset=utf-8")
            self.send_header("Content-Disposition", f'attachment; filename="{filename}"')
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
            return

        self.send_error(404, "Not found")

    def do_POST(self):
        parsed = urllib.parse.urlparse(self.path)
        try:
            payload = self._read_json()

            if parsed.path == "/api/preview":
                res = query_registry_preview(
                    payload.get("config", {}),
                    limit=int(payload.get("limit", 15)),
                    offset=int(payload.get("offset", 0)),
                    search=payload.get("search", ""),
                    category_filter=payload.get("category_filter", ""),
                )
                self._send_json(res)
                return

            if parsed.path == "/api/set-category":
                db.update_contact_category(payload["phone_norm"], payload["category"])
                self._send_json({"ok": True})
                return

            if parsed.path == "/api/bulk-category":
                cnt = db.bulk_update_category(payload["category"], payload.get("search", ""))
                self._send_json({"ok": True, "updated": cnt})
                return

            if parsed.path == "/api/export-csv":
                self._send_json(export_csv_backup(payload.get("config", {})))
                return

            if parsed.path == "/api/google/connect":
                res = google_sync.connect_account(payload["account_id"], payload.get("label", "Device"))
                self._send_json({"ok": True, "account": res})
                return

            if parsed.path == "/api/google/pull":
                cnt = google_sync.pull_account_contacts(payload["account_id"])
                self._send_json({"ok": True, "count": cnt})
                return

            if parsed.path == "/api/google/apply":
                res = google_sync.apply_series_live(
                    payload["account_id"],
                    payload.get("config", {}),
                    test_limit=int(payload.get("test_limit", 0)),
                )
                self._send_json({"ok": True, **res})
                return

            if parsed.path == "/api/google/revert":
                cnt = google_sync.revert_account_names(
                    payload["account_id"], limit=int(payload.get("limit", 0))
                )
                self._send_json({"ok": True, "reverted": cnt})
                return

            if parsed.path == "/api/google/compare":
                missing = google_sync.compare_accounts(payload["source_id"], payload["target_id"])
                self._send_json({"ok": True, "missing_count": len(missing), "sample": missing[:20]})
                return

            if parsed.path == "/api/google/transfer":
                cnt = google_sync.transfer_missing_contacts(
                    payload["source_id"],
                    payload["target_id"],
                    payload.get("config", {}),
                    limit=int(payload.get("limit", 50)),
                )
                self._send_json({"ok": True, "transferred": cnt})
                return

            self.send_error(404, "Not found")
        except Exception as e:
            self._send_json({"ok": False, "error": str(e)}, status=500)

    def log_message(self, format, *args):
        pass


class ReusableTCPServer(socketserver.ThreadingMixIn, socketserver.TCPServer):
    allow_reuse_address = True


if __name__ == "__main__":
    ensure_safe_backup()
    print(f"Contact Series & Multi-Device Sync Manager running at http://127.0.0.1:{PORT}")
    with ReusableTCPServer(("127.0.0.1", PORT), AppHandler) as httpd:
        httpd.serve_forever()

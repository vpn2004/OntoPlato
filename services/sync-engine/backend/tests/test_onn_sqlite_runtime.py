"""Unit tests for sync-engine ONN-Core SQLite runtime & PG dialect translation."""
from __future__ import annotations

import json
import os
import sqlite3
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
from unittest import mock

from app.onn_sqlite import (
    OnnSqliteRuntime,
    is_onn_sqlite_url,
    parse_onn_sqlite_url,
    translate_pg_to_sqlite,
)


def test_url_parsing_and_detection():
    assert is_onn_sqlite_url("onn-core://127.0.0.1:18083/datasync?token=abc")
    assert is_onn_sqlite_url("onn-sqlite://127.0.0.1:18083/datasync")
    assert is_onn_sqlite_url("sqlite:///:memory:")
    assert not is_onn_sqlite_url("postgresql://user:pass@localhost/db")

    parsed = parse_onn_sqlite_url("onn-core://127.0.0.1:18083/datasync?token=secret123")
    assert parsed == {
        "mode": "http",
        "base_url": "http://127.0.0.1:18083",
        "db_name": "datasync",
        "token": "secret123",
    }

    with mock.patch.dict(os.environ, {"ONN_CORE_GATEWAY_TOKEN": "env-token"}):
        parsed_env = parse_onn_sqlite_url("onn-sqlite://127.0.0.1:18083/datasync")
        assert parsed_env["token"] == "env-token"


def test_pg_to_sqlite_dialect_translation():
    sql = (
        "SELECT id::text, payload::jsonb FROM data_sync.release_batches "
        "WHERE name ILIKE %s AND created_at <= now() FOR UPDATE SKIP LOCKED"
    )
    translated = translate_pg_to_sqlite(sql)
    assert "::text" not in translated
    assert "::jsonb" not in translated
    assert "data_sync." not in translated
    assert "ILIKE" not in translated
    assert "LIKE ?" in translated
    assert "CURRENT_TIMESTAMP" in translated
    assert "FOR UPDATE" not in translated.upper()

    # String literals must remain untouched
    lit = translate_pg_to_sqlite("SELECT '%s::text now()' AS literal WHERE id = %s")
    assert "'%s::text now()'" in lit
    assert "WHERE id = ?" in lit


def test_local_sqlite_full_migrations_and_crud():
    runtime = OnnSqliteRuntime("sqlite:///:memory:")
    try:
        runtime.initialize()
        runtime.verify_schema()

        with runtime.connection() as conn:
            cur = conn.execute(
                """
                INSERT INTO publish_targets (
                    project_id, target_key, name, target_type, endpoint, auth_type,
                    created_at, updated_at
                ) VALUES (%s, %s, %s, %s, %s, %s, now(), now())
                """,
                (1, "onn-main", "ONN Target", "onn", "http://127.0.0.1:18083", "token"),
            )
            assert cur.lastrowid == 1
            row = conn.execute("SELECT name, target_type FROM publish_targets WHERE id = %s", (1,)).fetchone()
            assert row is not None
            assert row["name"] == "ONN Target"
            assert row[1] == "onn"
    finally:
        runtime.close()


def test_onn_http_protocol_roundtrip():
    """Exercise the real ONN-Core HTTP /api/v1/sql/* wire contract against an in-process server."""
    db = sqlite3.connect(":memory:", check_same_thread=False)
    lock = threading.Lock()

    def encode_cell(v):
        if v is None:
            return {"kind": "null"}
        if isinstance(v, bool):
            return {"kind": "int", "int": int(v)}
        if isinstance(v, int):
            return {"kind": "int", "int": v}
        if isinstance(v, float):
            return {"kind": "float", "float": v}
        return {"kind": "text", "text": str(v)}

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, format, *args):  # noqa: A002
            return

        def do_POST(self):  # noqa: N802
            length = int(self.headers.get("Content-Length", "0"))
            payload = json.loads(self.rfile.read(length).decode("utf-8"))
            with lock:
                if self.path == "/api/v1/sql/databases":
                    resp = {"db_name": payload["db_name"]}
                elif self.path == "/api/v1/sql/tx/begin":
                    resp = {"tx_id": "tx_test_1", "db_name": payload["db_name"]}
                elif self.path == "/api/v1/sql/tx/commit":
                    db.commit()
                    resp = {"committed": True}
                elif self.path == "/api/v1/sql/tx/rollback":
                    db.rollback()
                    resp = {"rolled_back": True}
                elif self.path in ("/api/v1/sql/query", "/api/v1/sql/exec"):
                    cur = db.cursor()
                    try:
                        cur.execute(payload["sql"], payload.get("params") or [])
                    except sqlite3.Error as exc:
                        err = json.dumps({"code": "SQL_ERROR", "error": str(exc)}).encode("utf-8")
                        self.send_response(400)
                        self.send_header("Content-Type", "application/json")
                        self.send_header("Content-Length", str(len(err)))
                        self.end_headers()
                        self.wfile.write(err)
                        return
                    if cur.description:
                        cols = [c[0] for c in cur.description]
                        rows = [[encode_cell(v) for v in r] for r in cur.fetchall()]
                    else:
                        cols, rows = [], []
                    resp = {
                        "columns": cols,
                        "rows": rows,
                        "rows_affected": max(cur.rowcount, 0),
                        "last_insert_rowid": cur.lastrowid or 0,
                    }
                else:
                    self.send_response(404)
                    self.end_headers()
                    return
            data = json.dumps(resp).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

    server = HTTPServer(("127.0.0.1", 0), Handler)
    port = server.server_address[1]
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        runtime = OnnSqliteRuntime(f"onn-core://127.0.0.1:{port}/datasync?token=test-tok")
        runtime.initialize()
        runtime.verify_schema()
    finally:
        server.shutdown()
        db.close()

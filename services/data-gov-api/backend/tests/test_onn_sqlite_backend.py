"""Unit tests for DataGov ONN-Core SQLite SQLAlchemy async/sync backend."""
from __future__ import annotations

import asyncio
import json
import sqlite3
import threading
from http.server import BaseHTTPRequestHandler, HTTPServer

from sqlalchemy import BigInteger, Column, Integer, String, select, text
from sqlalchemy.dialects.postgresql import ARRAY, JSONB
from sqlalchemy.orm import declarative_base

from app.onn_sqlite import (
    create_onn_async_engine,
    create_onn_sync_engine,
    is_onn_sqlite_url,
    parse_onn_sqlite_url,
    register_sqlite_type_compilers,
    translate_pg_to_sqlite,
)


def test_url_parsing_and_dialect():
    assert is_onn_sqlite_url("onn-core://127.0.0.1:18083/datagov?token=t1")
    assert is_onn_sqlite_url("sqlite:///:memory:")
    assert not is_onn_sqlite_url("postgresql+asyncpg://u:p@localhost/datagov")

    cfg = parse_onn_sqlite_url("onn-core://127.0.0.1:18083/datagov?token=t1")
    assert cfg == {
        "mode": "http",
        "base_url": "http://127.0.0.1:18083",
        "db_name": "datagov",
        "token": "t1",
    }

    sql = "SELECT id::text, meta::jsonb FROM public.projects WHERE name ILIKE 'a%' AND updated_at <= NOW() FOR UPDATE"
    out = translate_pg_to_sqlite(sql)
    assert "::text" not in out
    assert "::jsonb" not in out
    assert "public." not in out
    assert "LIKE 'a%'" in out
    assert "CURRENT_TIMESTAMP" in out
    assert "FOR UPDATE" not in out.upper()


def test_sqlalchemy_jsonb_array_and_async_roundtrip():
    register_sqlite_type_compilers()
    LocalBase = declarative_base()

    class SampleProject(LocalBase):
        __tablename__ = "sample_projects"
        id = Column(BigInteger, primary_key=True, autoincrement=True)
        name = Column(String(64), nullable=False)
        config = Column(JSONB, nullable=True)
        tags = Column(ARRAY(String), nullable=True)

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
                    resp = {"tx_id": "tx_1", "db_name": payload["db_name"]}
                elif self.path == "/api/v1/sql/tx/commit":
                    db.commit()
                    resp = {"committed": True}
                elif self.path == "/api/v1/sql/tx/rollback":
                    db.rollback()
                    resp = {"rolled_back": True}
                elif self.path in ("/api/v1/sql/query", "/api/v1/sql/exec"):
                    cur = db.cursor()
                    cur.execute(payload["sql"], payload.get("params") or [])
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
        url = f"onn-core://127.0.0.1:{port}/datagov?token=test"
        sync_engine = create_onn_sync_engine(url)
        with sync_engine.begin() as conn:
            LocalBase.metadata.create_all(conn)
        sync_engine.dispose()

        async def _verify_async():
            async_engine = create_onn_async_engine(url)
            try:
                async with async_engine.begin() as conn:
                    await conn.execute(
                        SampleProject.__table__.insert().values(
                            name="quality",
                            config={"platform_domain_id": "681613288650000"},
                            tags=["a", "b"],
                        )
                    )
                async with async_engine.connect() as conn:
                    row = (await conn.execute(select(SampleProject))).first()
                    assert row is not None
                    assert row.name == "quality"
                    assert row.config == {"platform_domain_id": "681613288650000"}
                    assert row.tags == ["a", "b"]
                    now_val = (await conn.execute(text("SELECT NOW()"))).scalar()
                    assert now_val is not None
                    cfg_val = (await conn.execute(text("SELECT set_config('statement_timeout', '5000', true)"))).scalar()
                    assert cfg_val == 1
            finally:
                await async_engine.dispose()

        asyncio.run(_verify_async())
    finally:
        server.shutdown()
        db.close()

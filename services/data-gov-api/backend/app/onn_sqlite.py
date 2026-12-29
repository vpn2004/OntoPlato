"""ONN-Core embedded SQLite adapter for DataGov (SQLAlchemy 2.0 async + sync).

Provides PEP-249 sync and aiosqlite-compatible async DBAPI adapters backed by
ONN-Core's managed SQLite RelationalService over HTTP (`/api/v1/sql/*`), plus
SQLAlchemy `@compiles` overrides so PostgreSQL-typed ORM models (`JSONB`,
`ARRAY`, `UUID`, `ChunkVector`) create and operate cleanly on SQLite.
"""
from __future__ import annotations

import asyncio
import base64
import datetime as _dt
import decimal as _decimal
import json
import logging
import os
import re
import sqlite3
import urllib.error
import urllib.request
import uuid as _uuid
from typing import Any
from urllib.parse import parse_qs, unquote, urlparse

from sqlalchemy import BigInteger, create_engine
from sqlalchemy.dialects.postgresql import ARRAY as PG_ARRAY
from sqlalchemy.dialects.postgresql import CIDR as PG_CIDR
from sqlalchemy.dialects.postgresql import INET as PG_INET
from sqlalchemy.dialects.postgresql import JSONB as PG_JSONB
from sqlalchemy.dialects.postgresql import UUID as PG_UUID
from sqlalchemy.ext.asyncio import AsyncEngine, create_async_engine
from sqlalchemy.ext.compiler import compiles
from sqlalchemy.pool import NullPool

logger = logging.getLogger("datagov.onn_sqlite")

_ONN_SCHEMES = ("onn-core://", "onn-sqlite://", "sqlite://", "sqlite+aiosqlite://")
_RETURNING_RE = re.compile(r"\breturning\b", re.IGNORECASE)
_COMPILES_REGISTERED = False


def is_onn_sqlite_url(url: str | None) -> bool:
    """Return True when DATABASE_URL targets ONN-Core SQLite or local SQLite."""
    text = str(url or "").strip().lower()
    return text.startswith(_ONN_SCHEMES)


def parse_onn_sqlite_url(url: str) -> dict[str, Any]:
    raw = str(url or "").strip()
    lower = raw.lower()
    for prefix in ("sqlite+aiosqlite://", "sqlite://"):
        if lower.startswith(prefix):
            path = raw[len(prefix) :]
            if path in ("/:memory:", ":memory:", ""):
                path = ":memory:"
            elif path.startswith("/") and not path.startswith("//"):
                path = path
            elif path.startswith("//"):
                path = path[1:]
            return {"mode": "local", "path": path, "db_name": "datagov"}

    rest = raw
    for prefix in ("onn-core://", "onn-sqlite://"):
        if lower.startswith(prefix):
            rest = raw[len(prefix) :]
            break
    if not rest.lower().startswith(("http://", "https://")):
        rest = "http://" + rest
    parsed = urlparse(rest)
    qs = parse_qs(parsed.query)
    db_name = unquote((parsed.path or "").lstrip("/").split("/")[0]).strip() or "datagov"
    token = (
        (qs.get("token", [""])[0] or "").strip()
        or os.getenv("ONN_CORE_GATEWAY_TOKEN", "").strip()
        or os.getenv("OMS_GATEWAY_TOKEN", "").strip()
    )
    base_url = f"{parsed.scheme}://{parsed.netloc}".rstrip("/")
    return {"mode": "http", "base_url": base_url, "db_name": db_name, "token": token}


def register_sqlite_type_compilers() -> None:
    """Register SQLAlchemy `@compiles` rules for PG column types on SQLite."""
    global _COMPILES_REGISTERED
    if _COMPILES_REGISTERED:
        return
    _COMPILES_REGISTERED = True

    @compiles(BigInteger, "sqlite")
    def _compile_bigint(element, compiler, **kw):  # noqa: ARG001
        # SQLite INTEGER is already signed 64-bit, and ONLY `INTEGER PRIMARY KEY`
        # aliases rowid for autoincrement (BIGINT PRIMARY KEY does NOT autoincrement).
        return "INTEGER"

    @compiles(PG_JSONB, "sqlite")
    def _compile_jsonb(element, compiler, **kw):  # noqa: ARG001
        return "TEXT"

    @compiles(PG_ARRAY, "sqlite")
    def _compile_array(element, compiler, **kw):  # noqa: ARG001
        return "TEXT"

    @compiles(PG_UUID, "sqlite")
    def _compile_uuid(element, compiler, **kw):  # noqa: ARG001
        return "TEXT"

    @compiles(PG_INET, "sqlite")
    def _compile_inet(element, compiler, **kw):  # noqa: ARG001
        return "TEXT"

    @compiles(PG_CIDR, "sqlite")
    def _compile_cidr(element, compiler, **kw):  # noqa: ARG001
        return "TEXT"

    # Also patch PG_JSONB / PG_ARRAY bind/result processors for SQLite so dict/list round-trip cleanly.
    _orig_jsonb_bind = PG_JSONB.bind_processor
    _orig_jsonb_result = PG_JSONB.result_processor

    def _sqlite_safe_jsonb_bind(self, dialect):
        if dialect.name == "sqlite":
            def process(value):
                if value is None or isinstance(value, str):
                    return value
                return json.dumps(value, ensure_ascii=False, default=str)
            return process
        return _orig_jsonb_bind(self, dialect)

    def _sqlite_safe_jsonb_result(self, dialect, coltype):
        if dialect.name == "sqlite":
            def process(value):
                if value is None or not isinstance(value, str):
                    return value
                try:
                    return json.loads(value)
                except Exception:
                    return value
            return process
        return _orig_jsonb_result(self, dialect, coltype)

    PG_JSONB.bind_processor = _sqlite_safe_jsonb_bind  # type: ignore[method-assign]
    PG_JSONB.result_processor = _sqlite_safe_jsonb_result  # type: ignore[method-assign]

    _orig_array_bind = PG_ARRAY.bind_processor
    _orig_array_result = PG_ARRAY.result_processor

    def _sqlite_safe_array_bind(self, dialect):
        if dialect.name == "sqlite":
            def process(value):
                if value is None or isinstance(value, str):
                    return value
                return json.dumps(list(value), ensure_ascii=False, default=str)
            return process
        return _orig_array_bind(self, dialect)

    def _sqlite_safe_array_result(self, dialect, coltype):
        if dialect.name == "sqlite":
            def process(value):
                if value is None or not isinstance(value, str):
                    return value
                try:
                    parsed = json.loads(value)
                    return parsed if isinstance(parsed, list) else value
                except Exception:
                    return value
            return process
        return _orig_array_result(self, dialect, coltype)

    PG_ARRAY.bind_processor = _sqlite_safe_array_bind  # type: ignore[method-assign]
    PG_ARRAY.result_processor = _sqlite_safe_array_result  # type: ignore[method-assign]

    # Register ChunkVector if available
    try:
        from app.models.knowledge_v2 import ChunkVector

        @compiles(ChunkVector, "sqlite")
        def _compile_chunk_vector(element, compiler, **kw):  # noqa: ARG001
            return "TEXT"
    except Exception:
        pass


def _split_sql_literals(sql_text: str) -> list[tuple[bool, str]]:
    parts: list[tuple[bool, str]] = []
    buf: list[str] = []
    in_single = False
    i = 0
    n = len(sql_text)
    while i < n:
        ch = sql_text[i]
        if ch == "'":
            if not in_single:
                if buf:
                    parts.append((False, "".join(buf)))
                    buf = []
                in_single = True
                buf.append(ch)
            else:
                buf.append(ch)
                if i + 1 < n and sql_text[i + 1] == "'":
                    buf.append("'")
                    i += 2
                    continue
                parts.append((True, "".join(buf)))
                buf = []
                in_single = False
        else:
            buf.append(ch)
        i += 1
    if buf:
        parts.append((in_single, "".join(buf)))
    return parts


def translate_pg_to_sqlite(sql_text: str) -> str:
    """Translate PostgreSQL SQL/DDL idioms into SQLite 3.54-compatible SQL."""
    parts = _split_sql_literals(sql_text)
    out: list[str] = []
    for is_lit, seg in parts:
        if is_lit:
            out.append(seg)
            continue
        s = seg
        s = re.sub(
            r"::\s*(?:double\s+precision|character\s+varying(?:\(\d+\))?|timestamp\s+with\s+time\s+zone|"
            r"timestamp\s+without\s+time\s+zone|[a-zA-Z_][a-zA-Z0-9_]*(?:\[\])?)",
            "",
            s,
            flags=re.IGNORECASE,
        )
        s = re.sub(r"\b(?:now|clock_timestamp|statement_timestamp|transaction_timestamp)\(\)", "CURRENT_TIMESTAMP", s, flags=re.IGNORECASE)
        s = re.sub(r"\bgreatest\s*\(", "MAX(", s, flags=re.IGNORECASE)
        s = re.sub(r"\bleast\s*\(", "MIN(", s, flags=re.IGNORECASE)
        s = re.sub(r"\bilike\b", "LIKE", s, flags=re.IGNORECASE)
        s = re.sub(r"\busing\s+(?:btree|gin|gist|hash|hnsw)\b", "", s, flags=re.IGNORECASE)
        s = re.sub(
            r"\bfor\s+(?:update|no\s+key\s+update|share|key\s+share)(?:\s+of\s+[a-zA-Z0-9_.,\s]+?)?(?:\s+(?:nowait|skip\s+locked))?\b",
            "",
            s,
            flags=re.IGNORECASE,
        )
        s = re.sub(r"\bpublic\.", "", s, flags=re.IGNORECASE)
        s = re.sub(r"\btimestamptz\b", "TEXT", s, flags=re.IGNORECASE)
        s = re.sub(r"\bjsonb\b", "TEXT", s, flags=re.IGNORECASE)
        out.append(s)
    return "".join(out).strip()


def encode_onn_param(value: Any) -> Any:
    if value is None or isinstance(value, (bool, int, float, str)):
        return value
    if isinstance(value, _decimal.Decimal):
        return float(value)
    if isinstance(value, (_dt.datetime, _dt.date)):
        return value.isoformat()
    if isinstance(value, _uuid.UUID):
        return str(value)
    if isinstance(value, (dict, list)):
        return json.dumps(value, ensure_ascii=False, default=str)
    if isinstance(value, (bytes, bytearray, memoryview)):
        return base64.b64encode(bytes(value)).decode("ascii")
    return str(value)


def decode_onn_cell(cell: Any) -> Any:
    if not isinstance(cell, dict):
        return cell
    kind = cell.get("kind")
    if kind == "null" or kind is None:
        return None
    if kind == "int":
        return 0 if cell.get("int") is None else cell.get("int")
    if kind == "float":
        return 0.0 if cell.get("float") is None else cell.get("float")
    if kind == "text":
        return "" if cell.get("text") is None else cell.get("text")
    if kind == "bool":
        return bool(cell.get("bool"))
    if kind == "bytes":
        raw = cell.get("bytes")
        return base64.b64decode(raw) if isinstance(raw, str) else b""
    return cell.get(kind)


class OnnHttpSqlClient:
    """Synchronous HTTP client for ONN-Core `/api/v1/sql/*` (proxy-bypassed)."""

    def __init__(self, base_url: str, db_name: str, token: str = "", timeout: float = 30.0):
        self.base_url = base_url.rstrip("/")
        self.db_name = db_name
        self.token = token
        self.timeout = timeout
        self._opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def _request(self, path: str, payload: dict[str, Any]) -> dict[str, Any]:
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        headers = {"Content-Type": "application/json"}
        if self.token:
            headers["X-OMS-Gateway-Token"] = self.token
        req = urllib.request.Request(
            f"{self.base_url}{path}",
            data=body,
            headers=headers,
            method="POST",
        )
        try:
            with self._opener.open(req, timeout=self.timeout) as resp:
                raw = resp.read().decode("utf-8")
                return json.loads(raw) if raw else {}
        except urllib.error.HTTPError as exc:
            err_body = exc.read().decode("utf-8", errors="replace")
            low = err_body.lower()
            if "unique constraint" in low or "foreign key constraint" in low or "not null constraint" in low:
                raise sqlite3.IntegrityError(err_body) from exc
            raise sqlite3.OperationalError(f"ONN-Core HTTP {exc.code} on {path}: {err_body}") from exc
        except urllib.error.URLError as exc:
            raise sqlite3.OperationalError(f"ONN-Core unreachable at {self.base_url}{path}: {exc}") from exc

    def ensure_database(self, description: str = "") -> None:
        try:
            self._request(
                "/api/v1/sql/databases",
                {"db_name": self.db_name, "description": description or f"OntoPlato DataGov DB {self.db_name}"},
            )
        except sqlite3.OperationalError as exc:
            low = str(exc).lower()
            if "already exists" in low or "409" in low:
                return
            raise

    def tx_begin(self) -> str:
        res = self._request("/api/v1/sql/tx/begin", {"db_name": self.db_name})
        return str(res.get("tx_id") or "")

    def tx_commit(self, tx_id: str) -> None:
        if tx_id:
            self._request("/api/v1/sql/tx/commit", {"db_name": self.db_name, "tx_id": tx_id})

    def tx_rollback(self, tx_id: str) -> None:
        if tx_id:
            try:
                self._request("/api/v1/sql/tx/rollback", {"db_name": self.db_name, "tx_id": tx_id})
            except Exception:
                pass

    def query(self, sql_text: str, params: list[Any], *, tx_id: str | None = None):
        payload: dict[str, Any] = {
            "db_name": self.db_name,
            "sql": sql_text,
            "params": [encode_onn_param(p) for p in params],
        }
        if tx_id:
            payload["tx_id"] = tx_id
        res = self._request("/api/v1/sql/query", payload)
        cols = [str(c) for c in (res.get("columns") or [])]
        rows = [tuple(decode_onn_cell(cell) for cell in row) for row in (res.get("rows") or [])]
        return cols, rows, int(res.get("rows_affected") or 0), int(res.get("last_insert_rowid") or 0)

    def exec(self, sql_text: str, params: list[Any], *, tx_id: str | None = None):
        payload: dict[str, Any] = {
            "db_name": self.db_name,
            "sql": sql_text,
            "params": [encode_onn_param(p) for p in params],
        }
        if tx_id:
            payload["tx_id"] = tx_id
        res = self._request("/api/v1/sql/exec", payload)
        return int(res.get("rows_affected") or 0), int(res.get("last_insert_rowid") or 0)


def _is_query_sql(sql_text: str) -> bool:
    low = sql_text.lstrip().lower()
    if low.startswith(("select", "with", "pragma", "explain")):
        return True
    return bool(_RETURNING_RE.search(sql_text))


class _OnnSyncCursor:
    def __init__(self, conn: _OnnSyncConnection):
        self._conn = conn
        self.description: list[tuple[Any, ...]] | None = None
        self.rowcount: int = -1
        self.lastrowid: int | None = None
        self.arraysize: int = 1
        self._rows: list[tuple[Any, ...]] = []

    def execute(self, operation: str, parameters: Any = None):
        translated = translate_pg_to_sqlite(operation)
        low = translated.lstrip().lower()
        if not low or low.startswith(("begin", "commit", "rollback", "savepoint", "release ", "set ")):
            self.description = None
            self.rowcount = 0
            self._rows = []
            return self
        if (
            "pg_advisory_" in low
            or "pg_try_advisory_" in low
            or "pg_get_serial_sequence(" in low
            or low.startswith("select setval(")
            or low.startswith("select set_config(")
        ):
            # Map PG advisory locks, session set_config, and serial sequence syncs to clean no-op scalar results on SQLite
            self.description = [("ok", None, None, None, None, None, None)]
            self._rows = [(1,)]
            self.rowcount = 1
            return self
        params = list(parameters) if parameters is not None else []
        if self._conn._http is not None:
            tx_id = self._conn._ensure_tx()
            if _is_query_sql(translated):
                cols, rows, affected, last_id = self._conn._http.query(translated, params, tx_id=tx_id)
                self.description = [(c, None, None, None, None, None, None) for c in cols]
                self._rows = rows
                self.rowcount = affected or len(rows)
                self.lastrowid = last_id or None
            else:
                affected, last_id = self._conn._http.exec(translated, params, tx_id=tx_id)
                self.description = None
                self._rows = []
                self.rowcount = affected
                self.lastrowid = last_id or None
            return self

        cur = self._conn._local.cursor()
        cur.execute(translated, [encode_onn_param(p) for p in params])
        self.description = cur.description
        self._rows = list(cur.fetchall()) if cur.description else []
        self.rowcount = cur.rowcount
        self.lastrowid = cur.lastrowid
        return self

    def executemany(self, operation: str, seq_of_parameters: Any):
        total = 0
        for params in seq_of_parameters:
            self.execute(operation, params)
            if self.rowcount > 0:
                total += self.rowcount
        self.rowcount = total
        return self

    def fetchone(self):
        return self._rows.pop(0) if self._rows else None

    def fetchmany(self, size: int | None = None):
        n = size if size is not None else self.arraysize
        batch = self._rows[:n]
        self._rows = self._rows[n:]
        return batch

    def fetchall(self):
        rows = self._rows
        self._rows = []
        return rows

    def close(self) -> None:
        self._rows = []


class _OnnSyncConnection:
    def __init__(self, cfg: dict[str, Any]):
        self._cfg = cfg
        self._http: OnnHttpSqlClient | None = None
        self._tx_id: str | None = None
        self._local: sqlite3.Connection | None = None
        self.isolation_level = None
        if cfg["mode"] == "http":
            self._http = OnnHttpSqlClient(cfg["base_url"], cfg["db_name"], cfg["token"])
            self._http.ensure_database(f"OntoPlato DataGov DB ({cfg['db_name']})")
        else:
            self._local = sqlite3.connect(cfg["path"], check_same_thread=False)
            self._local.execute("PRAGMA foreign_keys = OFF")

    def _ensure_tx(self) -> str | None:
        if self._http is not None and not self._tx_id:
            self._tx_id = self._http.tx_begin()
        return self._tx_id

    def cursor(self) -> _OnnSyncCursor:
        return _OnnSyncCursor(self)

    def create_function(self, *args, **kwargs):  # SQLAlchemy sqlite dialect hook
        if self._local is not None:
            return self._local.create_function(*args, **kwargs)
        return None

    def commit(self) -> None:
        if self._http is not None:
            if self._tx_id:
                tx = self._tx_id
                self._tx_id = None
                self._http.tx_commit(tx)
        elif self._local is not None:
            self._local.commit()

    def rollback(self) -> None:
        if self._http is not None:
            if self._tx_id:
                tx = self._tx_id
                self._tx_id = None
                self._http.tx_rollback(tx)
        elif self._local is not None:
            self._local.rollback()

    def close(self) -> None:
        if self._http is not None and self._tx_id:
            self.rollback()
        if self._local is not None:
            self._local.close()
            self._local = None


class _OnnAsyncCursor:
    def __init__(self, sync_cursor: _OnnSyncCursor):
        self._sync = sync_cursor

    @property
    def description(self):
        return self._sync.description

    @property
    def rowcount(self):
        return self._sync.rowcount

    @property
    def lastrowid(self):
        return self._sync.lastrowid

    @property
    def arraysize(self):
        return self._sync.arraysize

    @arraysize.setter
    def arraysize(self, value: int):
        self._sync.arraysize = value

    async def execute(self, operation: str, parameters: Any = None):
        await asyncio.to_thread(self._sync.execute, operation, parameters)
        return self

    async def executemany(self, operation: str, seq_of_parameters: Any):
        await asyncio.to_thread(self._sync.executemany, operation, seq_of_parameters)
        return self

    async def fetchone(self):
        return self._sync.fetchone()

    async def fetchmany(self, size: int | None = None):
        return self._sync.fetchmany(size)

    async def fetchall(self):
        return self._sync.fetchall()

    async def close(self):
        self._sync.close()


class _OnnAsyncConnection:
    def __init__(self, cfg: dict[str, Any]):
        self._cfg = cfg
        self._sync: _OnnSyncConnection | None = None
        self.isolation_level = None

    def __await__(self):
        return self._open().__await__()

    async def _open(self) -> _OnnAsyncConnection:
        self._sync = await asyncio.to_thread(_OnnSyncConnection, self._cfg)
        return self

    async def cursor(self) -> _OnnAsyncCursor:
        assert self._sync is not None
        return _OnnAsyncCursor(self._sync.cursor())

    async def create_function(self, *args, **kwargs):
        if self._sync is not None:
            return self._sync.create_function(*args, **kwargs)
        return None

    async def commit(self) -> None:
        if self._sync is not None:
            await asyncio.to_thread(self._sync.commit)

    async def rollback(self) -> None:
        if self._sync is not None:
            await asyncio.to_thread(self._sync.rollback)

    async def close(self) -> None:
        if self._sync is not None:
            await asyncio.to_thread(self._sync.close)
            self._sync = None

    def stop(self) -> None:
        if self._sync is not None:
            self._sync.close()
            self._sync = None


class _BaseDBAPI:
    paramstyle = "qmark"
    sqlite_version = sqlite3.sqlite_version
    sqlite_version_info = sqlite3.sqlite_version_info
    Error = sqlite3.Error
    DatabaseError = sqlite3.DatabaseError
    InterfaceError = sqlite3.InterfaceError
    OperationalError = sqlite3.OperationalError
    ProgrammingError = sqlite3.ProgrammingError
    IntegrityError = sqlite3.IntegrityError
    DataError = sqlite3.DataError
    NotSupportedError = sqlite3.NotSupportedError
    Warning = sqlite3.Warning


class OnnSyncSqliteDBAPI(_BaseDBAPI):
    """PEP-249 synchronous DBAPI module for SQLAlchemy `sqlite://`."""

    @staticmethod
    def connect(database: str = "", **kwargs: Any) -> _OnnSyncConnection:
        cfg = kwargs.get("onn_cfg") or parse_onn_sqlite_url(database or "sqlite:///:memory:")
        return _OnnSyncConnection(cfg)


class OnnAsyncSqliteDBAPI(_BaseDBAPI):
    """aiosqlite-compatible async DBAPI module for SQLAlchemy `sqlite+aiosqlite://`."""

    @staticmethod
    def connect(database: str = "", **kwargs: Any) -> _OnnAsyncConnection:
        cfg = kwargs.get("onn_cfg") or parse_onn_sqlite_url(database or "sqlite:///:memory:")
        return _OnnAsyncConnection(cfg)


def create_onn_async_engine(database_url: str, *, echo: bool = False) -> AsyncEngine:
    """Create a SQLAlchemy 2.0 AsyncEngine targeting ONN-Core SQLite."""
    from sqlalchemy.dialects.sqlite.aiosqlite import AsyncAdapt_aiosqlite_dbapi

    register_sqlite_type_compilers()
    cfg = parse_onn_sqlite_url(database_url)
    return create_async_engine(
        "sqlite+aiosqlite://",
        module=AsyncAdapt_aiosqlite_dbapi(OnnAsyncSqliteDBAPI, sqlite3),
        connect_args={"onn_cfg": cfg},
        poolclass=NullPool,
        echo=echo,
    )


def create_onn_sync_engine(database_url: str, *, echo: bool = False):
    """Create a SQLAlchemy 2.0 sync Engine targeting ONN-Core SQLite (for DDL/schema init)."""
    register_sqlite_type_compilers()
    cfg = parse_onn_sqlite_url(database_url)
    return create_engine(
        "sqlite://",
        module=OnnSyncSqliteDBAPI,
        connect_args={"onn_cfg": cfg},
        poolclass=NullPool,
        echo=echo,
    )

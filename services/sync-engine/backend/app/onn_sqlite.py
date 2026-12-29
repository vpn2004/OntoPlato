"""ONN-Core embedded SQLite runtime adapter for sync-engine.

Replaces PostgreSQL (psycopg) with ONN-Core's managed SQLite RelationalService
over HTTP (`/api/v1/sql/*`), while preserving the exact `PostgresRuntime` /
`ConnectionProxy` / `CursorProxy` contract used across sync-engine.
"""
from __future__ import annotations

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
from contextlib import contextmanager
from typing import Any, Iterator
from urllib.parse import parse_qs, unquote, urlparse

logger = logging.getLogger("db.onn_sqlite")

_ONN_SCHEMES = ("onn-core://", "onn-sqlite://", "sqlite://")
_RETURNING_RE = re.compile(r"\breturning\b", re.IGNORECASE)
_COPY_RE = re.compile(
    r"^\s*copy\s+([a-zA-Z_][a-zA-Z0-9_.\"]*)\s*\(([^)]+)\)\s+from\s+stdin",
    re.IGNORECASE | re.DOTALL,
)
_INSERT_TABLE_RE = re.compile(
    r"^\s*insert\s+(?:or\s+\w+\s+)?into\s+([a-zA-Z_][a-zA-Z0-9_]*)",
    re.IGNORECASE,
)


def is_onn_sqlite_url(url: str | None) -> bool:
    """Return True when the configured database URL targets ONN-Core SQLite."""
    text = str(url or "").strip().lower()
    return text.startswith(_ONN_SCHEMES)


def parse_onn_sqlite_url(url: str) -> dict[str, Any]:
    """Parse an ONN-Core SQLite URL into connection components.

    Supported forms:
      - ``onn-core://127.0.0.1:18083/datasync?token=...``
      - ``onn-sqlite://127.0.0.1:18083/datasync``
      - ``onn-core://https://host:port/datasync``
      - ``sqlite:///:memory:`` or ``sqlite:///path/to/file.db`` (local test mode)
    """
    raw = str(url or "").strip()
    lower = raw.lower()
    if lower.startswith("sqlite://"):
        path = raw[len("sqlite://") :]
        if path.startswith("/") and path != "/:memory:":
            path = path[1:] if path.startswith("//") else path
        if path == "/:memory:" or path == ":memory:":
            path = ":memory:"
        return {"mode": "local", "path": path, "db_name": "local"}

    rest = raw
    for prefix in ("onn-core://", "onn-sqlite://"):
        if lower.startswith(prefix):
            rest = raw[len(prefix) :]
            break

    if not rest.lower().startswith(("http://", "https://")):
        rest = "http://" + rest

    parsed = urlparse(rest)
    qs = parse_qs(parsed.query)
    db_name = unquote((parsed.path or "").lstrip("/").split("/")[0]).strip()
    if not db_name:
        raise ValueError(f"ONN-Core SQLite URL must specify a database name: {raw}")

    token = (
        (qs.get("token", [""])[0] or "").strip()
        or os.getenv("ONN_CORE_GATEWAY_TOKEN", "").strip()
        or os.getenv("OMS_GATEWAY_TOKEN", "").strip()
    )
    base_url = f"{parsed.scheme}://{parsed.netloc}".rstrip("/")
    return {
        "mode": "http",
        "base_url": base_url,
        "db_name": db_name,
        "token": token,
    }


def _split_sql_literals(sql_text: str) -> list[tuple[bool, str]]:
    """Split SQL into (is_literal, segment) chunks so regex rewrites skip strings."""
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
        # Parameter placeholders: %s -> ?
        s = re.sub(r"%s", "?", s)
        # PostgreSQL type casts: ::text, ::bigint, ::jsonb, ::double precision, etc.
        s = re.sub(
            r"::\s*(?:double\s+precision|character\s+varying(?:\(\d+\))?|timestamp\s+with\s+time\s+zone|"
            r"timestamp\s+without\s+time\s+zone|[a-zA-Z_][a-zA-Z0-9_]*(?:\[\])?)",
            "",
            s,
            flags=re.IGNORECASE,
        )
        # Serial primary keys
        s = re.sub(
            r"\b(?:bigserial|serial|smallserial)\s+primary\s+key\b",
            "INTEGER PRIMARY KEY AUTOINCREMENT",
            s,
            flags=re.IGNORECASE,
        )
        # PG types -> SQLite affinities
        s = re.sub(r"\btimestamptz\b", "TEXT", s, flags=re.IGNORECASE)
        s = re.sub(r"\btimestamp\s+with(?:out)?\s+time\s+zone\b", "TEXT", s, flags=re.IGNORECASE)
        s = re.sub(r"\bjsonb\b", "TEXT", s, flags=re.IGNORECASE)
        s = re.sub(r"\bbytea\b", "BLOB", s, flags=re.IGNORECASE)
        s = re.sub(r"\bdouble\s+precision\b", "REAL", s, flags=re.IGNORECASE)
        # PG functions & operators
        s = re.sub(r"\b(?:now|clock_timestamp|statement_timestamp|transaction_timestamp)\(\)", "CURRENT_TIMESTAMP", s, flags=re.IGNORECASE)
        s = re.sub(r"\bstrpos\s*\(", "instr(", s, flags=re.IGNORECASE)
        s = re.sub(r"\bilike\b", "LIKE", s, flags=re.IGNORECASE)
        # Index access method clauses
        s = re.sub(r"\busing\s+(?:btree|gin|gist|hash)\b", "", s, flags=re.IGNORECASE)
        # Row-level locking clauses unsupported in SQLite
        s = re.sub(
            r"\bfor\s+(?:update|no\s+key\s+update|share|key\s+share)(?:\s+of\s+[a-zA-Z0-9_.,\s]+?)?(?:\s+(?:nowait|skip\s+locked))?\b",
            "",
            s,
            flags=re.IGNORECASE,
        )
        # PG `COLLATE "C"` -> SQLite `COLLATE BINARY`
        s = re.sub(r'\bcollate\s+"C"', "COLLATE BINARY", s, flags=re.IGNORECASE)
        s = re.sub(r"\bcollate\s+C\b", "COLLATE BINARY", s, flags=re.IGNORECASE)
        # SQLite does not support `ADD COLUMN IF NOT EXISTS` / `DROP COLUMN IF EXISTS`
        s = re.sub(r"\badd\s+column\s+if\s+not\s+exists\b", "ADD COLUMN", s, flags=re.IGNORECASE)
        s = re.sub(r"\bdrop\s+column\s+if\s+exists\b", "DROP COLUMN", s, flags=re.IGNORECASE)
        # Quote `values` column name where used as an identifier (SQLite keyword)
        s = re.sub(
            r"(?<=[\s,(])values(?=\s+(?:TEXT|JSONB|JSON)\b)",
            '"values"',
            s,
            flags=re.IGNORECASE,
        )
        # Schema prefix stripping for data_sync. / public.
        s = re.sub(r"\b(?:data_sync|public)\.", "", s, flags=re.IGNORECASE)
        out.append(s)
    return "".join(out).strip()


def _is_noop_pg_statement(sql_text: str) -> bool:
    """Return True for PG session/schema/lock statements that are no-ops on SQLite."""
    low = " ".join(sql_text.strip().lower().split())
    if not low:
        return True
    if low.startswith(
        (
            "set search_path",
            "create schema",
            "drop schema",
            "select set_config(",
            "select pg_advisory",
            "comment on ",
        )
    ):
        return True
    # PG ALTER TABLE ... ALTER COLUMN / DROP CONSTRAINT / ADD CONSTRAINT (unsupported in SQLite)
    if low.startswith("alter table ") and (
        " alter column " in low or " drop constraint " in low or " add constraint " in low
    ):
        return True
    # PG-only JSONB / DISTINCT ON backfill queries in historical migrations (no-op on fresh SQLite DBs)
    if "jsonb_array_elements(" in low or "jsonb_typeof(" in low or "select distinct on (" in low:
        return True
    return False


def encode_onn_param(value: Any) -> Any:
    """Normalize a Python parameter value for ONN-Core HTTP JSON SQL API."""
    if value is None or isinstance(value, (bool, int, float, str)):
        return value
    if isinstance(value, _decimal.Decimal):
        return float(value)
    if isinstance(value, (_dt.datetime, _dt.date)):
        return value.isoformat()
    if isinstance(value, _uuid.UUID):
        return str(value)
    if isinstance(value, (dict, list)):
        return json.dumps(value, ensure_ascii=False)
    if isinstance(value, (bytes, bytearray, memoryview)):
        return base64.b64encode(bytes(value)).decode("ascii")
    return str(value)


def decode_onn_cell(cell: Any) -> Any:
    """Decode one typed cell returned by ONN-Core `/api/v1/sql/query`."""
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


class OnnSqlError(RuntimeError):
    """Error raised when ONN-Core SQL execution fails."""


class OnnIntegrityError(OnnSqlError):
    """Constraint violation raised by ONN-Core SQLite."""


class OnnHttpSqlClient:
    """Minimal synchronous HTTP client for ONN-Core `/api/v1/sql/*`."""

    def __init__(self, base_url: str, db_name: str, token: str = "", timeout: float = 30.0):
        self.base_url = base_url.rstrip("/")
        self.db_name = db_name
        self.token = token
        self.timeout = timeout
        # Always bypass system HTTP_PROXY for internal ONN-Core traffic.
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
                raise OnnIntegrityError(f"ONN-Core SQL integrity error ({exc.code}): {err_body}") from exc
            raise OnnSqlError(f"ONN-Core SQL HTTP {exc.code} on {path}: {err_body}") from exc
        except urllib.error.URLError as exc:
            raise OnnSqlError(f"ONN-Core SQL unreachable at {self.base_url}{path}: {exc}") from exc

    def ensure_database(self, description: str = "") -> None:
        try:
            self._request(
                "/api/v1/sql/databases",
                {"db_name": self.db_name, "description": description or f"OntoPlato managed DB {self.db_name}"},
            )
        except OnnSqlError as exc:
            low = str(exc).lower()
            if "already exists" in low or "409" in low:
                return
            raise

    def tx_begin(self) -> str:
        res = self._request("/api/v1/sql/tx/begin", {"db_name": self.db_name})
        tx_id = str(res.get("tx_id") or "").strip()
        if not tx_id:
            raise OnnSqlError(f"ONN-Core tx/begin did not return tx_id: {res}")
        return tx_id

    def tx_commit(self, tx_id: str) -> None:
        self._request("/api/v1/sql/tx/commit", {"db_name": self.db_name, "tx_id": tx_id})

    def tx_rollback(self, tx_id: str) -> None:
        try:
            self._request("/api/v1/sql/tx/rollback", {"db_name": self.db_name, "tx_id": tx_id})
        except Exception:
            logger.debug("Ignoring rollback error for tx_id=%s", tx_id, exc_info=True)

    def query(
        self, sql_text: str, params: tuple[Any, ...] | list[Any] = (), *, tx_id: str | None = None
    ) -> tuple[list[str], list[list[Any]], int, int]:
        payload: dict[str, Any] = {
            "db_name": self.db_name,
            "sql": sql_text,
            "params": [encode_onn_param(p) for p in params],
        }
        if tx_id:
            payload["tx_id"] = tx_id
        res = self._request("/api/v1/sql/query", payload)
        cols = [str(c) for c in (res.get("columns") or [])]
        rows = [[decode_onn_cell(cell) for cell in row] for row in (res.get("rows") or [])]
        return cols, rows, int(res.get("rows_affected") or 0), int(res.get("last_insert_rowid") or 0)

    def exec(
        self, sql_text: str, params: tuple[Any, ...] | list[Any] = (), *, tx_id: str | None = None
    ) -> tuple[int, int]:
        payload: dict[str, Any] = {
            "db_name": self.db_name,
            "sql": sql_text,
            "params": [encode_onn_param(p) for p in params],
        }
        if tx_id:
            payload["tx_id"] = tx_id
        res = self._request("/api/v1/sql/exec", payload)
        return int(res.get("rows_affected") or 0), int(res.get("last_insert_rowid") or 0)


class OnnCompatRow(dict):
    """Dict row that also supports integer positional indexing (matches CompatRow)."""

    def __getitem__(self, key):
        if isinstance(key, int):
            return list(self.values())[key]
        return super().__getitem__(key)


class OnnCursorProxy:
    def __init__(
        self,
        rows: list[OnnCompatRow],
        *,
        rowcount: int = 0,
        lastrowid: int | None = None,
        owner: OnnConnectionProxy | None = None,
    ):
        self._rows = list(rows)
        self.rowcount = rowcount
        self.lastrowid = lastrowid
        self._owner = owner

    def execute(self, statement: str, params: Any = None) -> OnnCursorProxy:
        if self._owner is None:
            raise RuntimeError("Detached cursor cannot execute statements")
        res = self._owner.execute(statement, params)
        self._rows = res._rows
        self.rowcount = res.rowcount
        self.lastrowid = res.lastrowid
        return self

    def fetchone(self):
        return self._rows.pop(0) if self._rows else None

    def fetchmany(self, size: int = 100):
        step = max(int(size or 100), 1)
        batch = self._rows[:step]
        self._rows = self._rows[step:]
        return batch

    def fetchall(self):
        rows = self._rows
        self._rows = []
        return rows

    def __enter__(self) -> OnnCursorProxy:
        return self

    def __exit__(self, exc_type, exc, tb) -> None:
        return None

    def __iter__(self):
        return iter(self.fetchall())


class OnnConnectionProxy:
    """ConnectionProxy backed by either ONN-Core HTTP SQL or local sqlite3."""

    def __init__(
        self,
        *,
        http_client: OnnHttpSqlClient | None = None,
        tx_id: str | None = None,
        local_conn: sqlite3.Connection | None = None,
    ):
        self._http = http_client
        self._tx_id = tx_id
        self._local = local_conn

    def cursor(self, **_kwargs: Any) -> OnnCursorProxy:
        return OnnCursorProxy([], owner=self)

    def _is_query(self, sql_text: str) -> bool:
        low = sql_text.lstrip().lower()
        if low.startswith(("select", "with", "pragma", "explain")):
            return True
        return bool(_RETURNING_RE.search(sql_text))

    def execute(self, statement: str, params: Any = None) -> OnnCursorProxy:
        translated = translate_pg_to_sqlite(statement)
        if _is_noop_pg_statement(translated):
            return OnnCursorProxy([], rowcount=0)
        bind = list(params) if params is not None else []
        # Auto-add RETURNING id on plain INSERT into auto-increment tables if absent
        is_query = self._is_query(translated)
        if self._http is not None:
            try:
                if is_query:
                    cols, raw_rows, affected, last_id = self._http.query(translated, bind, tx_id=self._tx_id)
                    compat = [OnnCompatRow(zip(cols, r)) for r in raw_rows]
                    if not last_id and compat and "id" in compat[0] and isinstance(compat[0]["id"], int):
                        last_id = compat[0]["id"]
                    return OnnCursorProxy(compat, rowcount=affected or len(compat), lastrowid=last_id or None)
                affected, last_id = self._http.exec(translated, bind, tx_id=self._tx_id)
                return OnnCursorProxy([], rowcount=affected, lastrowid=last_id or None)
            except OnnSqlError as exc:
                low = str(exc).lower()
                if "duplicate column name" in low or ("add column" in translated.lower() and "already exists" in low):
                    return OnnCursorProxy([], rowcount=0)
                raise

        assert self._local is not None
        cur = self._local.cursor()
        try:
            cur.execute(translated, [encode_onn_param(p) for p in bind])
        except sqlite3.OperationalError as exc:
            if "duplicate column name" in str(exc).lower():
                return OnnCursorProxy([], rowcount=0)
            raise
        except sqlite3.IntegrityError as exc:
            raise OnnIntegrityError(str(exc)) from exc
        if cur.description:
            cols = [col[0] for col in cur.description]
            compat = [OnnCompatRow(zip(cols, r)) for r in cur.fetchall()]
            last_id = cur.lastrowid
            if not last_id and compat and "id" in compat[0] and isinstance(compat[0]["id"], int):
                last_id = compat[0]["id"]
            return OnnCursorProxy(compat, rowcount=cur.rowcount if cur.rowcount >= 0 else len(compat), lastrowid=last_id)
        return OnnCursorProxy([], rowcount=max(cur.rowcount, 0), lastrowid=cur.lastrowid)

    def executemany(self, statement: str, params_seq: Any) -> OnnCursorProxy:
        total = 0
        last_id = None
        for params in params_seq:
            res = self.execute(statement, params)
            total += res.rowcount
            if res.lastrowid is not None:
                last_id = res.lastrowid
        return OnnCursorProxy([], rowcount=total, lastrowid=last_id)

    def stream_pages(self, statement: str, params: Any, size: int):
        rows = self.execute(statement, params).fetchall()
        step = max(int(size or 500), 1)
        for i in range(0, len(rows), step):
            yield rows[i : i + step]

    def copy_rows(self, statement: str, rows: Any) -> int:
        match = _COPY_RE.match(statement)
        if not match:
            raise ValueError(f"Unsupported COPY statement for ONN SQLite: {statement}")
        table = match.group(1).strip().strip('"').split(".")[-1]
        cols = [c.strip().strip('"') for c in match.group(2).split(",") if c.strip()]
        placeholders = ", ".join(["?"] * len(cols))
        col_list = ", ".join(cols)
        insert_sql = f"INSERT INTO {table} ({col_list}) VALUES ({placeholders})"
        copied = 0
        for row in rows:
            self.execute(insert_sql, list(row))
            copied += 1
        return copied


class OnnSqliteRuntime:
    """Drop-in replacement for `PostgresRuntime` backed by ONN-Core SQLite."""

    def __init__(self, database_url: str, *, schema: str = "data_sync", **_kwargs: Any):
        self.database_url = database_url
        self.schema = schema
        self._cfg = parse_onn_sqlite_url(database_url)
        self._http: OnnHttpSqlClient | None = None
        self._local_conn: sqlite3.Connection | None = None
        if self._cfg["mode"] == "http":
            self._http = OnnHttpSqlClient(
                self._cfg["base_url"],
                self._cfg["db_name"],
                self._cfg["token"],
            )
            self._http.ensure_database(f"OntoPlato sync-engine managed DB ({self._cfg['db_name']})")
        else:
            self._local_conn = sqlite3.connect(self._cfg["path"], check_same_thread=False)
            self._local_conn.execute("PRAGMA foreign_keys = ON")

    @contextmanager
    def connection(self) -> Iterator[OnnConnectionProxy]:
        if self._http is not None:
            tx_id = self._http.tx_begin()
            proxy = OnnConnectionProxy(http_client=self._http, tx_id=tx_id)
            try:
                yield proxy
                self._http.tx_commit(tx_id)
            except Exception:
                self._http.tx_rollback(tx_id)
                raise
        else:
            assert self._local_conn is not None
            proxy = OnnConnectionProxy(local_conn=self._local_conn)
            try:
                yield proxy
                self._local_conn.commit()
            except Exception:
                self._local_conn.rollback()
                raise

    def initialize(self) -> None:
        with self.connection() as conn:
            self._prepare_migration_table(conn)
            self._apply_pending_migrations(conn)
            self._assert_schema_current(conn)

    def verify_schema(self) -> None:
        with self.connection() as conn:
            self._assert_schema_current(conn)

    def _schema_tables(self, conn: OnnConnectionProxy) -> set[str]:
        rows = conn.execute(
            "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'"
        ).fetchall()
        return {str(row["name"]) for row in rows}

    def _prepare_migration_table(self, conn: OnnConnectionProxy) -> None:
        tables = self._schema_tables(conn)
        if "schema_migrations" in tables:
            return
        conn.execute(
            """
            CREATE TABLE IF NOT EXISTS schema_migrations (
              version TEXT PRIMARY KEY,
              applied_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
            )
            """
        )

    def _applied_versions(self, conn: OnnConnectionProxy) -> tuple[str, ...]:
        rows = conn.execute(
            "SELECT version FROM schema_migrations ORDER BY applied_at, version"
        ).fetchall()
        return tuple(str(row["version"]) for row in rows)

    def _apply_pending_migrations(self, conn: OnnConnectionProxy) -> None:
        from .migrations import MIGRATIONS

        applied_set = set(self._applied_versions(conn))
        pending = [m for m in MIGRATIONS if m.version not in applied_set]
        for migration in pending:
            for statement in migration.statements:
                conn.execute(statement)
            conn.execute(
                "INSERT INTO schema_migrations(version) VALUES (?)",
                (migration.version,),
            )

    def _schema_issues(self, conn: OnnConnectionProxy) -> list[str]:
        from .migrations import (
            CURRENT_MIGRATION_VERSION,
            EXPECTED_INDEX_COLUMNS,
            EXPECTED_TABLE_COLUMNS,
            MIGRATIONS,
        )

        issues: list[str] = []
        actual_tables = self._schema_tables(conn)
        expected_tables = set(EXPECTED_TABLE_COLUMNS)
        for table_name in sorted(expected_tables - actual_tables):
            issues.append(f"missing table: {table_name}")
        for table_name in sorted(actual_tables - expected_tables):
            issues.append(f"unmanaged table: {table_name}")

        for table_name, expected_columns in EXPECTED_TABLE_COLUMNS.items():
            if table_name not in actual_tables:
                continue
            info_rows = conn.execute(f'PRAGMA table_info("{table_name}")').fetchall()
            table_columns = {str(r["name"]) for r in info_rows}
            for col in sorted(expected_columns - table_columns):
                issues.append(f"missing column: {table_name}.{col}")
            for col in sorted(table_columns - expected_columns):
                issues.append(f"unmanaged column: {table_name}.{col}")

        actual_indexes: dict[str, tuple[str, tuple[str, ...]]] = {}
        for table_name in sorted(actual_tables):
            idx_rows = conn.execute(f'PRAGMA index_list("{table_name}")').fetchall()
            for idx in idx_rows:
                idx_name = str(idx["name"])
                if idx_name.startswith("sqlite_autoindex_"):
                    continue
                col_rows = conn.execute(f'PRAGMA index_info("{idx_name}")').fetchall()
                col_rows.sort(key=lambda r: int(r["seqno"]))
                cols = tuple(str(r["name"]) for r in col_rows if r["name"] is not None)
                actual_indexes[idx_name] = (table_name, cols)

        for index_name, expected_signature in EXPECTED_INDEX_COLUMNS.items():
            actual_signature = actual_indexes.get(index_name)
            if actual_signature != expected_signature:
                issues.append(
                    f"index mismatch: {index_name} expected={expected_signature} actual={actual_signature}"
                )

        applied_versions = self._applied_versions(conn) if "schema_migrations" in actual_tables else ()
        expected_versions = tuple(m.version for m in MIGRATIONS)
        if set(applied_versions) != set(expected_versions):
            issues.append(
                f"migration revision mismatch: database={list(applied_versions)}, code_head={CURRENT_MIGRATION_VERSION}"
            )
        return issues

    def _assert_schema_current(self, conn: OnnConnectionProxy) -> None:
        from .database import SchemaContractError

        issues = self._schema_issues(conn)
        if issues:
            raise SchemaContractError(
                "Data-sync ONN SQLite schema does not match the current contract:\n- "
                + "\n- ".join(issues)
            )

    def reset_schema(self) -> None:
        with self.connection() as conn:
            conn.execute("PRAGMA foreign_keys = OFF")
            for table in sorted(self._schema_tables(conn)):
                conn.execute(f'DROP TABLE IF EXISTS "{table}"')
            conn.execute("PRAGMA foreign_keys = ON")

    def drop_schema(self) -> None:
        self.reset_schema()

    def close(self) -> None:
        if self._local_conn is not None:
            self._local_conn.close()
            self._local_conn = None

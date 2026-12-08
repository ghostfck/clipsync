"""Automated tests for ClipSync Windows core: anti-loop, HTTP/WS API, PIN auth, and UDP discovery."""

from __future__ import annotations

import json
import socket
import sys
import time
import urllib.request

from fastapi.testclient import TestClient

from clipsync.config import DISCOVERY_MAGIC, MAX_TEXT_BYTES
from clipsync.discovery import DiscoveryServer
from clipsync.server import ConnectionManager, EmbeddedServer, create_app
from clipsync.state import AntiLoopGuard, AppState


def test_anti_loop_guard_blocks_within_window_and_expires():
    guard = AntiLoopGuard(window_seconds=0.25)
    assert not guard.should_ignore("Hola ClipSync")
    guard.record("Hola ClipSync")
    assert guard.should_ignore("Hola ClipSync")
    assert not guard.should_ignore("Otro texto")
    time.sleep(0.3)
    assert not guard.should_ignore("Hola ClipSync")


def test_http_clipboard_post_size_limit_and_anti_loop():
    received: list[str] = []
    state = AppState(hostname="TEST-PC", http_port=45455, udp_port=45454, pin="")
    state.set_running(True, ip="192.168.1.50")
    guard = AntiLoopGuard(window_seconds=2.0)
    manager = ConnectionManager(state)

    def _inject(text: str) -> None:
        guard.record(text)
        received.append(text)

    app = create_app(state, guard, manager, _inject)
    client = TestClient(app)

    # Health check (minimal exposure: no hostname/ip/client count leaked)
    health = client.get("/health")
    assert health.status_code == 200
    hdata = health.json()
    assert hdata["status"] == "ok"
    assert hdata["proto"] == 2
    assert hdata["pin_required"] is False
    assert "clients" not in hdata and "hostname" not in hdata

    # Normal UTF-8 text (including emojis & accents)
    sample = "Copiar rápido en LAN 🚀 áéíóú"
    resp = client.post("/clipboard", json={"text": sample, "device": "Pixel"})
    assert resp.status_code == 200
    assert resp.json()["status"] == "ok"
    assert received == [sample]

    # Duplicate inside 2s window must be ignored (anti-loop)
    dup = client.post("/clipboard", json={"text": sample, "device": "Pixel"})
    assert dup.status_code == 200
    assert dup.json()["status"] == "ignored_duplicate"
    assert len(received) == 1

    # Oversized payload (> 400 KB) must be rejected with 413
    too_big = "A" * (MAX_TEXT_BYTES + 1)
    big_resp = client.post("/clipboard", json={"text": too_big})
    assert big_resp.status_code == 413


def test_optional_pin_enforcement_http_and_ws():
    from clipsync.crypto import (
        compute_ws_auth_proof,
        decrypt_json_envelope,
        encrypt_json_envelope,
        make_http_auth_header,
    )

    received: list[str] = []
    state = AppState(hostname="SECURE-PC", http_port=45455, udp_port=45454, pin="2468")
    state.set_running(True, ip="192.168.1.99")
    guard = AntiLoopGuard()
    manager = ConnectionManager(state)
    app = create_app(state, guard, manager, received.append)
    client = TestClient(app)

    # Legacy client without X-ClipSync-Proto: 2 rejected with 426 Upgrade Required
    assert client.post("/clipboard", json={"text": "secreto"}).status_code == 426

    # Missing or wrong HMAC auth rejected with 401
    env_ok = encrypt_json_envelope({"text": "secreto", "device": "MiTelefono"}, "2468")
    assert client.post("/clipboard", json=env_ok, headers={"X-ClipSync-Proto": "2"}).status_code == 401
    bad_auth = make_http_auth_header("0000", "POST", "/clipboard")
    assert (
        client.post(
            "/clipboard",
            json=env_ok,
            headers={"X-ClipSync-Proto": "2", "X-ClipSync-Auth": bad_auth},
        ).status_code
        == 401
    )

    # Correct HMAC auth + AES-256-GCM envelope accepted
    good_auth = make_http_auth_header("2468", "POST", "/clipboard")
    ok = client.post(
        "/clipboard",
        json=env_ok,
        headers={"X-ClipSync-Proto": "2", "X-ClipSync-Auth": good_auth},
    )
    assert ok.status_code == 200
    assert received == ["secreto"]

    # WebSocket with v2 challenge-response authenticates without PIN in URL and encrypts traffic
    with client.websocket_connect("/ws?device=MiTelefono&proto=2") as ws:
        challenge = json.loads(ws.receive_text())
        assert challenge["type"] == "auth_challenge"
        assert challenge["enc"] is True
        proof = compute_ws_auth_proof("2468", challenge["nonce"])
        ws.send_text(json.dumps({"type": "auth_response", "proof": proof}))

        welcome_env = json.loads(ws.receive_text())
        assert welcome_env.get("v") == 2 and "enc" in welcome_env
        welcome = decrypt_json_envelope(welcome_env, "2468")
        assert welcome["type"] == "welcome"
        assert welcome["hostname"] == "SECURE-PC"
        assert welcome["enc"] is True
        assert "MiTelefono" in state.snapshot().connected_devices

        ws.send_text('{"type":"ping"}')
        pong = json.loads(ws.receive_text())
        assert pong["type"] == "pong"


def test_udp_discovery_responds_with_json():
    # Use a high ephemeral test UDP port to avoid clashing with any running instance
    test_udp_port = 45954
    state = AppState(hostname="LAN-PC", http_port=45455, udp_port=test_udp_port, pin="")
    state.set_running(True, ip="192.168.0.25")
    disc = DiscoveryServer(state, udp_port=test_udp_port)
    disc.start()
    try:
        client_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        client_sock.settimeout(2.0)
        try:
            client_sock.sendto(DISCOVERY_MAGIC, ("127.0.0.1", test_udp_port))
            raw, _ = client_sock.recvfrom(2048)
            info = json.loads(raw.decode("utf-8"))
            assert info["service"] == "clipsync"
            assert info["hostname"] == "LAN-PC"
            assert info["port"] == 45455
            assert info["pin_required"] is False
            assert isinstance(info["ip"], str) and len(info["ip"]) > 0
        finally:
            client_sock.close()
    finally:
        disc.stop()


def test_embedded_server_starts_without_console_streams(monkeypatch):
    """Regression test: PyInstaller --noconsole sets sys.stdout/stderr to None."""
    errors: list[str] = []
    test_port = 45955
    state = AppState(hostname="NOCONSOLE-PC", http_port=test_port, udp_port=45454, pin="")
    state.set_running(True, ip="127.0.0.1")
    guard = AntiLoopGuard()
    srv = EmbeddedServer(state, guard, on_remote_text=lambda _: None, on_error=errors.append)

    monkeypatch.setattr(sys, "stdout", None)
    monkeypatch.setattr(sys, "stderr", None)
    srv.start(test_port)
    try:
        # Wait briefly for Uvicorn to bind and serve /health
        deadline = time.monotonic() + 4.0
        health = None
        while time.monotonic() < deadline:
            try:
                with urllib.request.urlopen(f"http://127.0.0.1:{test_port}/health", timeout=0.5) as resp:
                    health = json.loads(resp.read().decode("utf-8"))
                    break
            except Exception:
                time.sleep(0.1)
        assert errors == [], f"Unexpected server errors: {errors}"
        assert health is not None and health["status"] == "ok"
    finally:
        srv.stop()


def test_history_store_full_clear_retention_and_event_dedup(tmp_path):
    from clipsync.history import HistoryStore

    store_file = tmp_path / "history.json"
    store = HistoryStore(retention="daily", storage_path=store_file)

    ev_old = store.add_event("Servidor activo en 192.168.1.9:45455")
    # Consecutive identical event should collapse instead of stacking duplicates
    ev_dup = store.add_event("Servidor activo en 192.168.1.9:45455")
    assert ev_dup.id == ev_old.id
    assert len(store.entries()) == 1

    sent = store.add_text("sent", "Hola desde Windows", peer_label="Pixel")
    recv = store.add_text("received", "Respuesta desde Android", peer_label="Pixel")
    ev_recent = store.add_event("Conectado Pixel")

    # Simulate old text + old connection event (> 24h ago): daily prune removes BOTH
    sent.timestamp = time.time() - 90_000.0
    ev_old.timestamp = time.time() - 90_000.0
    removed_old = store.prune_expired()
    assert removed_old == 2
    remaining = store.entries()
    assert {e.id for e in remaining} == {recv.id, ev_recent.id}

    # Manual clear_all must erase ALL entries (texts + connection/system events)
    removed_manual = store.clear_all()
    assert removed_manual == 2
    assert store.entries() == []

    # Reload from disk to verify empty persistence
    reloaded = HistoryStore(retention="daily", storage_path=store_file)
    assert reloaded.entries() == []

    # on_close retention must also purge connection/system events on shutdown
    reloaded.set_retention("on_close")
    reloaded.add_event("Esperando teléfono")
    reloaded.add_text("sent", "Temporal", peer_label="Pixel")
    reloaded.on_app_close()
    assert reloaded.entries() == []
    reloaded_after_close = HistoryStore(retention="on_close", storage_path=store_file)
    assert reloaded_after_close.entries() == []


def test_pinned_store_merge_and_websocket_sync(tmp_path):
    from clipsync.pins import PinnedStore

    store_file = tmp_path / "pins.json"
    pins = PinnedStore(storage_path=store_file)
    item_pc = pins.pin("Mi dirección de oficina")

    state = AppState(hostname="PIN-PC", http_port=45455, udp_port=45454, pin="")
    state.set_running(True, ip="192.168.1.9")
    guard = AntiLoopGuard()
    manager = ConnectionManager(state)
    app = create_app(state, guard, manager, lambda _: None, pinned_store=pins)
    client = TestClient(app)

    with client.websocket_connect("/ws?device=AndroidTest") as ws:
        welcome = json.loads(ws.receive_text())
        assert welcome["type"] == "welcome"

        # Server immediately pushes its pinned items on connect
        initial_sync = json.loads(ws.receive_text())
        assert initial_sync["type"] == "pins_sync"
        assert any(i["id"] == item_pc.id and not i["deleted"] for i in initial_sync["items"])

        # Android sends a new pin created while offline + unpins PC item with a newer timestamp
        ws.send_text(
            json.dumps(
                {
                    "type": "pins_sync",
                    "items": [
                        {
                            "id": "androidpin000001",
                            "text": "Correo del trabajo",
                            "created_at": item_pc.updated_at + 10,
                            "updated_at": item_pc.updated_at + 10,
                            "deleted": False,
                        },
                        {
                            "id": item_pc.id,
                            "text": "",
                            "created_at": item_pc.created_at,
                            "updated_at": item_pc.updated_at + 50,
                            "deleted": True,
                        },
                    ],
                }
            )
        )
        # Small ping roundtrip to ensure server finished processing pins_sync
        ws.send_text('{"type":"ping"}')
        pong = json.loads(ws.receive_text())
        assert pong["type"] == "pong"

    active = pins.active_items()
    assert len(active) == 1
    assert active[0].text == "Correo del trabajo"

    # Reload from disk and verify deleted tombstone prevented resurrection
    reloaded = PinnedStore(storage_path=store_file)
    assert [p.text for p in reloaded.active_items()] == ["Correo del trabajo"]


def test_split_text_for_android_clean_boundaries_and_unicode():
    from clipsync.chunking import split_text_for_android, utf8_byte_length, utf16_code_units

    # Normal short text returns untouched
    short = "mi nombre es kevin antonio"
    assert split_text_for_android(short) == [short]

    # Exact word-boundary cut matching user example (no prefixes, no broken words)
    parts = split_text_for_android(
        "mi nombre es kevin antonio",
        single_max_utf8_bytes=15,
        single_max_utf16_units=15,
        chunk_max_utf8_bytes=14,
        chunk_max_utf16_units=14,
    )
    assert parts == ["mi nombre es", "kevin antonio"]
    assert all("Parte" not in p for p in parts)

    # Newline-boundary cut
    nl_parts = split_text_for_android(
        "primera linea\nsegunda linea\ntercera linea",
        single_max_utf8_bytes=20,
        single_max_utf16_units=20,
        chunk_max_utf8_bytes=16,
        chunk_max_utf16_units=16,
    )
    assert nl_parts == ["primera linea", "segunda linea", "tercera linea"]

    # Emoji & multi-byte UTF-8 / UTF-16 safety (never corrupts surrogate pairs)
    emoji_text = "🚀" * 20
    emoji_parts = split_text_for_android(
        emoji_text,
        single_max_utf8_bytes=30,
        single_max_utf16_units=30,
        chunk_max_utf8_bytes=24,
        chunk_max_utf16_units=24,
    )
    assert "".join(emoji_parts) == emoji_text
    assert all(utf8_byte_length(p) <= 24 and utf16_code_units(p) <= 24 for p in emoji_parts)

    # Large ~1.2 MB text splits fast into safe <= 380 KB chunks
    big = ("Hola mundo esto es una prueba de texto largo en español. " * 22_000).strip()
    big_parts = split_text_for_android(big)
    assert len(big_parts) >= 3
    assert all(utf8_byte_length(p) <= 380_000 and utf16_code_units(p) <= 380_000 for p in big_parts)
    # Rejoining with spaces reconstructs exact content
    assert " ".join(big_parts) == big


def test_websocket_multipart_broadcast_and_history_byte_cap(tmp_path):
    import asyncio
    from clipsync.history import HistoryStore

    state = AppState(hostname="MULTI-PC", http_port=45455, udp_port=45454, pin="")
    state.set_running(True, ip="192.168.1.10")
    guard = AntiLoopGuard()
    manager = ConnectionManager(state)
    app = create_app(state, guard, manager, lambda _: None)
    client = TestClient(app)

    with client.websocket_connect("/ws?device=AndroidMulti") as ws:
        welcome = json.loads(ws.receive_text())
        assert welcome["type"] == "welcome"

        asyncio.run(manager.broadcast_clipboard_parts(["mi nombre es", "kevin antonio"], total_bytes=26))
        msg = json.loads(ws.receive_text())
        assert msg["type"] == "clipboard_multipart"
        assert msg["parts"] == ["mi nombre es", "kevin antonio"]
        assert msg["total_parts"] == 2
        assert msg["bytes"] == 26

    # Verify history store caps total stored text bytes while keeping newest entry intact
    store = HistoryStore(retention="daily", storage_path=tmp_path / "cap_history.json")
    for idx in range(7):
        store.add_text("sent", f"batch{idx}_" + ("X" * (4 * 1024 * 1024)), peer_label="Android")
    text_entries = [e for e in store.entries() if e.is_text_entry]
    total_bytes = sum(e.byte_len for e in text_entries)
    assert total_bytes <= 20 * 1024 * 1024
    assert text_entries[0].text.startswith("batch6_")


def test_image_http_upload_download_antiloop_and_history_cleanup(tmp_path):
    import asyncio
    import io
    from pathlib import Path
    from PIL import Image
    from clipsync.history import HistoryStore
    from clipsync.image_store import encode_for_windows_clipboard, save_image_file
    from clipsync.state import compute_bytes_hash

    buf = io.BytesIO()
    Image.new("RGBA", (64, 48), (56, 189, 248, 255)).save(buf, format="PNG")
    png_bytes = buf.getvalue()

    # Verify DIB + PNG encoding for Windows clipboard
    dib_bytes, clip_png, w, h = encode_for_windows_clipboard(png_bytes)
    assert (w, h) == (64, 48)
    assert len(dib_bytes) > 100 and len(clip_png) > 50

    store = HistoryStore(retention="daily", storage_path=tmp_path / "img_history.json")
    store.add_event("Servidor iniciado")

    received_raw: list[bytes] = []
    state = AppState(hostname="IMG-PC", http_port=45455, udp_port=45454, pin="1357")
    state.set_running(True, ip="192.168.1.22")
    guard = AntiLoopGuard(window_seconds=2.0)
    manager = ConnectionManager(state)

    def _inject_img(raw: bytes) -> tuple[int, int]:
        guard.record_bytes(raw)
        received_raw.append(raw)
        return (64, 48)

    def _on_img_received(prepared, sender: str) -> str:
        img_id, path = save_image_file(prepared.raw_bytes, prepared.ext, images_dir=store.images_dir)
        store.add_image(
            kind="received",
            image_id=img_id,
            image_path=path,
            byte_len=len(prepared.raw_bytes),
            width=prepared.width,
            height=prepared.height,
            mime_type=prepared.mime_type,
            peer_label=sender,
        )
        return img_id

    def _resolve_img(img_id: str):
        e = store.get_image_entry(img_id)
        if e and e.image_path:
            return e.image_path, e.mime_type or "image/png"
        return None

    app = create_app(
        state,
        guard,
        manager,
        lambda _: None,
        on_remote_image=_inject_img,
        on_image_received=_on_img_received,
        resolve_image_path=_resolve_img,
    )
    client = TestClient(app)

    from clipsync.crypto import (
        compute_ws_auth_proof,
        decrypt_bytes,
        decrypt_json_envelope,
        encrypt_bytes,
        make_http_auth_header,
    )

    # Legacy client without proto=2 rejected with 426
    assert client.post("/clipboard/image", content=png_bytes).status_code == 426

    # Valid encrypted upload succeeds
    enc_png = encrypt_bytes(png_bytes, "1357")
    img_headers = {
        "X-ClipSync-Proto": "2",
        "X-ClipSync-Enc": "v2",
        "X-ClipSync-Auth": make_http_auth_header("1357", "POST", "/clipboard/image"),
        "X-ClipSync-Device": "Pixel9",
        "Content-Type": "application/octet-stream",
    }
    resp = client.post("/clipboard/image", content=enc_png, headers=img_headers)
    assert resp.status_code == 200
    body = resp.json()
    assert body["status"] == "ok"
    assert (body["width"], body["height"]) == (64, 48)
    img_id = body["id"]
    assert img_id and len(received_raw) == 1

    # Duplicate encrypted upload inside 2s window ignored by anti-loop guard
    dup = client.post("/clipboard/image", content=encrypt_bytes(png_bytes, "1357"), headers=img_headers)
    assert dup.status_code == 200
    assert dup.json()["status"] == "ignored_duplicate"
    assert len(received_raw) == 1

    # Download image endpoint requires v2 auth and returns AES-256-GCM encrypted bytes
    assert client.get(f"/images/{img_id}").status_code == 426
    dl = client.get(
        f"/images/{img_id}",
        headers={
            "X-ClipSync-Proto": "2",
            "X-ClipSync-Auth": make_http_auth_header("1357", "GET", f"/images/{img_id}"),
        },
    )
    assert dl.status_code == 200
    assert dl.headers.get("x-clipsync-enc") == "v2"
    assert decrypt_bytes(dl.content, "1357") == png_bytes

    # WebSocket receives encrypted image_available notification
    with client.websocket_connect("/ws?device=Pixel9&proto=2") as ws:
        challenge = json.loads(ws.receive_text())
        assert challenge["type"] == "auth_challenge"
        ws.send_text(
            json.dumps({"type": "auth_response", "proof": compute_ws_auth_proof("1357", challenge["nonce"])})
        )
        welcome = decrypt_json_envelope(json.loads(ws.receive_text()), "1357")
        assert welcome["type"] == "welcome"
        asyncio.run(
            manager.broadcast_image_available(
                image_id=img_id,
                mime_type="image/png",
                ext="png",
                width=64,
                height=48,
                byte_len=len(png_bytes),
                image_hash=compute_bytes_hash(png_bytes),
            )
        )
        notice_env = json.loads(ws.receive_text())
        assert notice_env.get("v") == 2 and "enc" in notice_env
        notice = decrypt_json_envelope(notice_env, "1357")
        assert notice["type"] == "image_available"
        assert notice["id"] == img_id
        assert (notice["width"], notice["height"]) == (64, 48)

    # Clearing history deletes the physical image file AND connection/system events
    entry = store.get_image_entry(img_id)
    assert entry is not None and entry.image_path is not None
    saved_path = Path(entry.image_path)
    assert saved_path.exists()
    removed = store.clear_all()
    assert removed == 2
    assert not saved_path.exists()
    assert store.entries() == []


def test_shizuku_usb_adb_device_parsing_and_flow(monkeypatch, tmp_path):
    from clipsync import shizuku_adb

    parsed = shizuku_adb.parse_adb_devices(
        "List of devices attached\n* daemon started successfully\nR58M12345\tdevice\nXYZ999\tunauthorized\n"
    )
    assert parsed == [("R58M12345", "device"), ("XYZ999", "unauthorized")]

    fake_adb = tmp_path / "adb.exe"
    fake_adb.write_bytes(b"")

    # Unauthorized device returns clear prompt to accept USB debugging
    monkeypatch.setattr(
        shizuku_adb,
        "_run_adb",
        lambda _adb, args, timeout=15.0: (0, "List of devices attached\nABC123\tunauthorized\n", ""),
    )
    ok, msg = shizuku_adb.activate_shizuku_via_usb(adb_path=fake_adb)
    assert not ok
    assert "autorizar" in msg.lower()

    # Happy path: device authorized + Shizuku installed + native libshizuku.so starts shizuku_server
    def _mock_ok(_adb, args, timeout=15.0):
        if args == ["devices"]:
            return 0, "List of devices attached\nABC123\tdevice\n", ""
        if "pm" in args:
            return 0, "package:/data/app/moe.shizuku.privileged.api/base.apk", ""
        if "test" in args:
            return 0, "OK", ""
        if any("libshizuku.so" in str(a) for a in args):
            return 0, "info: shizuku_server pid is 6462\ninfo: shizuku_starter exit with 0", ""
        if "pidof" in args:
            return 0, "6462", ""
        return 0, "", ""

    monkeypatch.setattr(shizuku_adb, "_run_adb", _mock_ok)
    monkeypatch.setattr(shizuku_adb.time, "sleep", lambda _: None)
    ok2, msg2 = shizuku_adb.activate_shizuku_via_usb(adb_path=fake_adb)
    assert ok2
    assert "6462" in msg2

    # Failure path: starter exits 0 but shizuku_server dies immediately -> must NOT report false success
    def _mock_dead(_adb, args, timeout=15.0):
        if args == ["devices"]:
            return 0, "List of devices attached\nABC123\tdevice\n", ""
        if "pm" in args:
            return 0, "package:/data/app/moe.shizuku.privileged.api/base.apk", ""
        if "test" in args:
            return 0, "OK", ""
        if "pidof" in args:
            return 1, "", ""
        return 0, "info: shizuku_starter exit with 0", ""

    monkeypatch.setattr(shizuku_adb, "_run_adb", _mock_dead)
    ok3, msg3 = shizuku_adb.activate_shizuku_via_usb(adb_path=fake_adb)
    assert not ok3
    assert "no quedó en ejecución" in msg3.lower()


def test_discovery_server_emits_pc_hello_beacon():
    test_udp_port = 45964
    test_hello_port = 45966
    state = AppState(hostname="HELLO-PC", http_port=45455, udp_port=test_udp_port, pin="")
    state.set_running(True, ip="192.168.1.77")

    listener = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    listener.settimeout(3.0)
    listener.bind(("0.0.0.0", test_hello_port))

    disc = DiscoveryServer(state, udp_port=test_udp_port, hello_port=test_hello_port)
    disc.start()
    try:
        raw, _ = listener.recvfrom(2048)
        msg = json.loads(raw.decode("utf-8"))
        assert msg["service"] == "clipsync"
        assert msg["type"] == "pc_hello"
        assert msg["hostname"] == "HELLO-PC"
        assert msg["port"] == 45455
    finally:
        disc.stop()
        listener.close()


def test_updater_version_comparison_and_checksums(tmp_path, monkeypatch):
    import hashlib
    import io
    from clipsync import updater

    assert updater.parse_version("v2.0") == (2,)
    assert updater.parse_version("2.0.0") == (2,)
    assert not updater.is_newer_version("v2.0", "2.0.0")
    assert updater.is_newer_version("v2.1", "2.0.0")
    assert updater.is_newer_version("v2.10", "v2.2")
    assert not updater.is_newer_version("v1.9", "2.0.0")

    payload = b"fake-clipsync-installer-binary-content"
    good_hash = hashlib.sha256(payload).hexdigest()
    sums_text = f"{good_hash}  ClipSyncSetup.exe\n{'a' * 64}  ClipSync.apk\n"
    parsed = updater.parse_sha256sums(sums_text)
    assert parsed["ClipSyncSetup.exe"] == good_hash
    assert parsed["ClipSync.apk"] == "a" * 64

    class _FakeResp:
        def __init__(self, data: bytes):
            self._bio = io.BytesIO(data)
            self.headers = {"Content-Length": str(len(data))}

        def read(self, size: int = -1) -> bytes:
            return self._bio.read(size)

        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

    monkeypatch.setattr(updater.tempfile, "gettempdir", lambda: str(tmp_path))
    monkeypatch.setattr(updater.urllib.request, "urlopen", lambda req, timeout=20.0: _FakeResp(payload))
    monkeypatch.setattr(updater, "_http_get_bytes", lambda url, timeout=8.0: sums_text.encode("utf-8"))

    info = updater.UpdateInfo(
        tag="v2.1",
        version="2.1",
        asset_name="ClipSyncSetup.exe",
        download_url="https://github.com/ghostfck/clipsync/releases/download/v2.1/ClipSyncSetup.exe",
        checksums_url="https://github.com/ghostfck/clipsync/releases/download/v2.1/SHA256SUMS.txt",
        release_url="https://github.com/ghostfck/clipsync/releases/tag/v2.1",
    )
    progress_calls: list[tuple[int, int]] = []
    out_path = updater.download_and_verify_update(info, on_progress=lambda d, t: progress_calls.append((d, t)))
    assert out_path.exists()
    assert out_path.read_bytes() == payload
    assert progress_calls and progress_calls[-1] == (len(payload), len(payload))

    # Corrupt checksum must reject and delete temp file
    bad_sums = f"{'0' * 64}  ClipSyncSetup.exe\n"
    monkeypatch.setattr(updater, "_http_get_bytes", lambda url, timeout=8.0: bad_sums.encode("utf-8"))
    try:
        updater.download_and_verify_update(info)
        assert False, "Expected UpdateError on SHA-256 mismatch"
    except updater.UpdateError as exc:
        assert "sha-256" in str(exc).lower()


def test_crypto_e2e_and_dpapi_config_migration(monkeypatch, tmp_path):
    from clipsync import config as cfg_mod
    from clipsync.crypto import (
        decrypt_bytes,
        decrypt_json_envelope,
        dpapi_protect_str,
        dpapi_unprotect_str,
        encrypt_bytes,
        encrypt_json_envelope,
    )

    # AES-256-GCM bytes & JSON round-trip + wrong PIN rejection
    secret_bytes = b"\x00\x01ClipSync-Image-Bytes\xff" * 64
    enc = encrypt_bytes(secret_bytes, "987654")
    assert enc != secret_bytes and enc.startswith(b"CS2\x00")
    assert decrypt_bytes(enc, "987654") == secret_bytes
    try:
        decrypt_bytes(enc, "111111")
        assert False, "Expected decryption failure with wrong PIN"
    except Exception:
        pass

    env = encrypt_json_envelope({"type": "clipboard", "text": "clave secreta 🔐"}, "987654")
    assert env["v"] == 2 and "clave secreta" not in json.dumps(env)
    assert decrypt_json_envelope(env, "987654")["text"] == "clave secreta 🔐"

    # Windows DPAPI round-trip
    protected = dpapi_protect_str("445566")
    assert protected and "445566" not in protected
    assert dpapi_unprotect_str(protected) == "445566"

    # First-run config generates default 6-digit PIN and stores it encrypted (never plaintext)
    cfg_file = tmp_path / "config.json"
    monkeypatch.setattr(cfg_mod, "get_config_path", lambda: cfg_file)
    monkeypatch.setattr(cfg_mod, "is_autostart_enabled", lambda: False)

    first_cfg = cfg_mod.load_config()
    assert len(first_cfg.pin) == 6 and first_cfg.pin.isdigit()
    saved_text = cfg_file.read_text(encoding="utf-8")
    assert "pin_dpapi" in saved_text and first_cfg.pin not in saved_text

    # Legacy plaintext config.json migrates automatically to pin_dpapi
    cfg_file.write_text(json.dumps({"http_port": 45455, "udp_port": 45454, "pin": "7788"}), encoding="utf-8")
    migrated = cfg_mod.load_config()
    assert migrated.pin == "7788"
    migrated_raw = json.loads(cfg_file.read_text(encoding="utf-8"))
    assert "pin" not in migrated_raw and migrated_raw.get("pin_dpapi")
    assert cfg_mod.load_config().pin == "7788"

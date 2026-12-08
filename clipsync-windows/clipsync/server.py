"""Embedded FastAPI + Uvicorn HTTP and WebSocket LAN server."""

from __future__ import annotations

import asyncio
import json
import secrets
import socket
import threading
import time
import uuid
from pathlib import Path
from typing import Callable

import uvicorn
from fastapi import FastAPI, Header, HTTPException, Query, Request, Response, WebSocket, WebSocketDisconnect
from fastapi.responses import FileResponse

from .config import MAX_IMAGE_BYTES, MAX_TEXT_BYTES
from .crypto import (
    PROTOCOL_VERSION,
    decrypt_bytes,
    decrypt_json_envelope,
    encrypt_bytes,
    encrypt_json_envelope,
    verify_http_auth_header,
    verify_ws_auth_proof,
)
from .image_store import PreparedImage, prepare_image_bytes
from .pins import PinnedStore
from .state import AntiLoopGuard, AppState, compute_bytes_hash, compute_text_hash


class ConnectionManager:
    """Tracks active WebSocket clients and handles thread-safe broadcasts."""

    def __init__(self, state: AppState) -> None:
        self._state = state
        self._connections: dict[str, tuple[WebSocket, bool]] = {}
        self._loop: asyncio.AbstractEventLoop | None = None

    def set_loop(self, loop: asyncio.AbstractEventLoop) -> None:
        self._loop = loop

    def encode_message(self, payload: dict, encrypted: bool) -> str:
        if encrypted:
            pin = self._state.snapshot().pin
            if pin:
                return json.dumps(encrypt_json_envelope(payload, pin), ensure_ascii=False)
        return json.dumps(payload, ensure_ascii=False)

    def register_accepted(self, ws: WebSocket, device_label: str, encrypted: bool = False) -> str:
        client_id = uuid.uuid4().hex[:8]
        self._connections[client_id] = (ws, encrypted)
        self._state.register_client(client_id, device_label)
        return client_id

    async def connect(self, ws: WebSocket, device_label: str, encrypted: bool = False) -> str:
        await ws.accept()
        return self.register_accepted(ws, device_label, encrypted=encrypted)

    def disconnect(self, client_id: str) -> None:
        if client_id in self._connections:
            del self._connections[client_id]
        self._state.unregister_client(client_id)

    async def _broadcast_dict(self, payload: dict, exclude_client_id: str | None = None) -> int:
        dead: list[str] = []
        sent = 0
        for cid, (ws, encrypted) in list(self._connections.items()):
            if cid == exclude_client_id:
                continue
            try:
                await ws.send_text(self.encode_message(payload, encrypted))
                sent += 1
            except Exception:
                dead.append(cid)
        for cid in dead:
            self.disconnect(cid)
        return sent

    async def broadcast_clipboard(self, text: str, exclude_client_id: str | None = None) -> int:
        return await self._broadcast_dict(
            {
                "type": "clipboard",
                "text": text,
                "hash": compute_text_hash(text),
                "bytes": len(text.encode("utf-8")),
                "ts": time.time(),
            },
            exclude_client_id=exclude_client_id,
        )

    def broadcast_from_thread(self, text: str) -> None:
        loop = self._loop
        if loop is None or loop.is_closed():
            return
        asyncio.run_coroutine_threadsafe(self.broadcast_clipboard(text), loop)

    async def broadcast_clipboard_parts(
        self,
        parts: list[str],
        total_bytes: int,
        exclude_client_id: str | None = None,
    ) -> int:
        return await self._broadcast_dict(
            {
                "type": "clipboard_multipart",
                "parts": parts,
                "total_parts": len(parts),
                "bytes": total_bytes,
                "ts": time.time(),
            },
            exclude_client_id=exclude_client_id,
        )

    def broadcast_parts_from_thread(self, parts: list[str], total_bytes: int) -> None:
        loop = self._loop
        if loop is None or loop.is_closed():
            return
        asyncio.run_coroutine_threadsafe(self.broadcast_clipboard_parts(parts, total_bytes), loop)

    async def broadcast_pins(self, items: list[dict], exclude_client_id: str | None = None) -> int:
        return await self._broadcast_dict(
            {"type": "pins_sync", "items": items},
            exclude_client_id=exclude_client_id,
        )

    def broadcast_pins_from_thread(self, items: list[dict]) -> None:
        loop = self._loop
        if loop is None or loop.is_closed():
            return
        asyncio.run_coroutine_threadsafe(self.broadcast_pins(items), loop)

    async def broadcast_image_available(
        self,
        image_id: str,
        mime_type: str,
        ext: str,
        width: int,
        height: int,
        byte_len: int,
        image_hash: str,
        exclude_client_id: str | None = None,
    ) -> int:
        return await self._broadcast_dict(
            {
                "type": "image_available",
                "id": image_id,
                "mime": mime_type,
                "ext": ext,
                "width": width,
                "height": height,
                "bytes": byte_len,
                "hash": image_hash,
                "ts": time.time(),
            },
            exclude_client_id=exclude_client_id,
        )

    def broadcast_image_from_thread(
        self,
        image_id: str,
        mime_type: str,
        ext: str,
        width: int,
        height: int,
        byte_len: int,
        image_hash: str,
    ) -> None:
        loop = self._loop
        if loop is None or loop.is_closed():
            return
        asyncio.run_coroutine_threadsafe(
            self.broadcast_image_available(image_id, mime_type, ext, width, height, byte_len, image_hash),
            loop,
        )


def create_app(
    state: AppState,
    guard: AntiLoopGuard,
    manager: ConnectionManager,
    on_remote_text: Callable[[str], None],
    on_text_received: Callable[[str, str], None] | None = None,
    pinned_store: PinnedStore | None = None,
    on_remote_image: Callable[[bytes], tuple[int, int]] | None = None,
    on_image_received: Callable[[PreparedImage, str], str | None] | None = None,
    resolve_image_path: Callable[[str], tuple[str, str] | None] | None = None,
) -> FastAPI:
    app = FastAPI(title="ClipSync LAN Server", version="2.2.0", docs_url=None, redoc_url=None)

    def _require_http_auth(
        method: str,
        path: str,
        x_clipsync_proto: str | None,
        x_clipsync_auth: str | None,
    ) -> tuple[str, bool]:
        expected = state.snapshot().pin
        if not expected:
            return "", False
        if (x_clipsync_proto or "").strip() != str(PROTOCOL_VERSION):
            raise HTTPException(
                status_code=426,
                detail="Versión incompatible: actualiza ClipSync a v2.2 para conectar con cifrado LAN.",
            )
        if not verify_http_auth_header(x_clipsync_auth, expected, method, path):
            raise HTTPException(status_code=401, detail="PIN incorrecto o faltante.")
        return expected, True

    @app.get("/health")
    async def health() -> dict:
        snap = state.snapshot()
        return {
            "status": "ok",
            "proto": PROTOCOL_VERSION,
            "pin_required": bool(snap.pin),
        }

    @app.post("/clipboard")
    async def post_clipboard(
        request: Request,
        x_clipsync_proto: str | None = Header(default=None),
        x_clipsync_auth: str | None = Header(default=None),
    ) -> dict:
        expected_pin, encrypted = _require_http_auth("POST", "/clipboard", x_clipsync_proto, x_clipsync_auth)

        try:
            raw_body = await request.json()
        except Exception as exc:
            raise HTTPException(status_code=400, detail="Cuerpo JSON inválido.") from exc

        if encrypted:
            try:
                body = decrypt_json_envelope(raw_body, expected_pin)
            except Exception as exc:
                raise HTTPException(status_code=401, detail="No se pudo descifrar el mensaje (PIN incorrecto).") from exc
        else:
            if not isinstance(raw_body, dict):
                raise HTTPException(status_code=400, detail="Cuerpo JSON inválido.")
            body = raw_body

        text = str(body.get("text", ""))
        if not text:
            raise HTTPException(status_code=400, detail="El texto está vacío.")

        encoded = text.encode("utf-8")
        if len(encoded) > MAX_TEXT_BYTES:
            raise HTTPException(
                status_code=413,
                detail=f"El texto supera el límite permitido de {MAX_TEXT_BYTES // 1024} KB.",
            )

        if guard.should_ignore(text):
            return {"status": "ignored_duplicate", "bytes": len(encoded)}

        try:
            on_remote_text(text)
        except Exception as exc:
            raise HTTPException(status_code=500, detail=f"Error al escribir en el portapapeles: {exc}") from exc

        sender = str(body.get("device") or "").strip() or "Android"
        if on_text_received:
            on_text_received(text, sender)
        state.flash_syncing(f"Texto recibido desde {sender} ({len(encoded)} bytes).")
        return {"status": "ok", "bytes": len(encoded), "hash": compute_text_hash(text)}

    @app.post("/clipboard/image")
    async def post_clipboard_image(
        request: Request,
        x_clipsync_proto: str | None = Header(default=None),
        x_clipsync_auth: str | None = Header(default=None),
        x_clipsync_enc: str | None = Header(default=None),
        x_clipsync_device: str | None = Header(default=None),
    ) -> dict:
        expected_pin, encrypted = _require_http_auth("POST", "/clipboard/image", x_clipsync_proto, x_clipsync_auth)

        raw = await request.body()
        if not raw:
            raise HTTPException(status_code=400, detail="La imagen está vacía.")
        max_wire_bytes = MAX_IMAGE_BYTES + (64 if encrypted else 0)
        if len(raw) > max_wire_bytes:
            raise HTTPException(
                status_code=413,
                detail=f"La imagen supera el límite máximo de {MAX_IMAGE_BYTES // (1024 * 1024)} MB.",
            )

        if encrypted:
            if (x_clipsync_enc or "").strip().lower() != "v2":
                raise HTTPException(status_code=426, detail="Se requiere cifrado v2 para enviar imágenes.")
            try:
                raw = decrypt_bytes(raw, expected_pin)
            except Exception as exc:
                raise HTTPException(status_code=401, detail="No se pudo descifrar la imagen (PIN incorrecto).") from exc
            if len(raw) > MAX_IMAGE_BYTES:
                raise HTTPException(
                    status_code=413,
                    detail=f"La imagen supera el límite máximo de {MAX_IMAGE_BYTES // (1024 * 1024)} MB.",
                )

        if guard.should_ignore_bytes(raw):
            return {"status": "ignored_duplicate", "bytes": len(raw)}

        try:
            prepared = prepare_image_bytes(raw, max_bytes=MAX_IMAGE_BYTES)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc

        if on_remote_image is not None:
            try:
                on_remote_image(prepared.raw_bytes)
            except Exception as exc:
                raise HTTPException(
                    status_code=500,
                    detail=f"Error al escribir la imagen en el portapapeles: {exc}",
                ) from exc

        sender = (x_clipsync_device or "").strip() or "Android"
        image_id = None
        if on_image_received is not None:
            image_id = on_image_received(prepared, sender)

        kb = len(prepared.raw_bytes) / 1024
        state.flash_syncing(
            f"Imagen recibida desde {sender} ({prepared.width}×{prepared.height} · {kb:.0f} KB)."
        )
        return {
            "status": "ok",
            "id": image_id,
            "bytes": len(prepared.raw_bytes),
            "width": prepared.width,
            "height": prepared.height,
            "hash": compute_bytes_hash(prepared.raw_bytes),
        }

    @app.get("/images/{image_id}")
    async def get_image(
        image_id: str,
        x_clipsync_proto: str | None = Header(default=None),
        x_clipsync_auth: str | None = Header(default=None),
    ) -> Response:
        expected_pin, encrypted = _require_http_auth("GET", f"/images/{image_id}", x_clipsync_proto, x_clipsync_auth)
        if not image_id.isalnum() or len(image_id) > 32:
            raise HTTPException(status_code=400, detail="ID de imagen inválido.")
        if resolve_image_path is None:
            raise HTTPException(status_code=404, detail="Imagen no disponible.")
        resolved = resolve_image_path(image_id)
        if resolved is None:
            raise HTTPException(status_code=404, detail="Imagen no encontrada.")
        file_path, mime_type = resolved
        if encrypted:
            raw_bytes = Path(file_path).read_bytes()
            enc_bytes = encrypt_bytes(raw_bytes, expected_pin)
            return Response(
                content=enc_bytes,
                media_type="application/octet-stream",
                headers={"X-ClipSync-Enc": "v2"},
            )
        return FileResponse(path=file_path, media_type=mime_type)

    @app.post("/pins/sync")
    async def sync_pins_http(
        request: Request,
        x_clipsync_proto: str | None = Header(default=None),
        x_clipsync_auth: str | None = Header(default=None),
    ) -> dict:
        expected_pin, encrypted = _require_http_auth("POST", "/pins/sync", x_clipsync_proto, x_clipsync_auth)
        try:
            raw_body = await request.json()
        except Exception as exc:
            raise HTTPException(status_code=400, detail="Cuerpo JSON inválido.") from exc

        if encrypted:
            try:
                body = decrypt_json_envelope(raw_body, expected_pin)
            except Exception as exc:
                raise HTTPException(status_code=401, detail="No se pudo descifrar pines (PIN incorrecto).") from exc
        else:
            if not isinstance(raw_body, dict):
                raise HTTPException(status_code=400, detail="Cuerpo JSON inválido.")
            body = raw_body

        items = body.get("items")
        if not isinstance(items, list):
            raise HTTPException(status_code=400, detail="Lista de pines inválida.")

        if pinned_store is None:
            result = {"status": "ok", "items": []}
            return encrypt_json_envelope(result, expected_pin) if encrypted else result

        local_changed, _ = pinned_store.merge_remote(items)
        merged = pinned_store.all_wire_records()
        if local_changed:
            await manager.broadcast_pins(merged)
        result = {"status": "ok", "items": merged}
        return encrypt_json_envelope(result, expected_pin) if encrypted else result

    @app.websocket("/ws")
    async def websocket_endpoint(
        ws: WebSocket,
        device: str | None = Query(default=None),
        proto: int | None = Query(default=None),
    ) -> None:
        header_proto = ws.headers.get("x-clipsync-proto")
        client_proto = proto
        if client_proto is None and header_proto and header_proto.strip().isdigit():
            client_proto = int(header_proto.strip())

        expected_pin = state.snapshot().pin
        encrypted = False

        if expected_pin:
            if client_proto != PROTOCOL_VERSION:
                await ws.close(code=4002, reason="Actualiza ClipSync a v2.2")
                return
            await ws.accept()
            nonce_hex = secrets.token_hex(16)
            await ws.send_text(
                json.dumps(
                    {
                        "type": "auth_challenge",
                        "proto": PROTOCOL_VERSION,
                        "nonce": nonce_hex,
                        "enc": True,
                    },
                    ensure_ascii=False,
                )
            )
            try:
                raw_auth = await asyncio.wait_for(ws.receive_text(), timeout=5.0)
                auth_msg = json.loads(raw_auth)
            except Exception:
                await ws.close(code=4001, reason="PIN incorrecto")
                return

            if (
                not isinstance(auth_msg, dict)
                or auth_msg.get("type") != "auth_response"
                or not verify_ws_auth_proof(expected_pin, nonce_hex, auth_msg.get("proof"))
            ):
                await ws.close(code=4001, reason="PIN incorrecto")
                return
            encrypted = True
        else:
            await ws.accept()

        client_ip = ws.client.host if ws.client else "Red local"
        label = (device or "").strip() or f"Android ({client_ip})"
        client_id = manager.register_accepted(ws, label, encrypted=encrypted)

        snap = state.snapshot()
        await ws.send_text(
            manager.encode_message(
                {
                    "type": "welcome",
                    "proto": PROTOCOL_VERSION,
                    "enc": encrypted,
                    "hostname": snap.hostname,
                    "ip": snap.local_ip,
                    "port": snap.http_port,
                },
                encrypted=encrypted,
            )
        )
        if pinned_store is not None:
            await ws.send_text(
                manager.encode_message(
                    {"type": "pins_sync", "items": pinned_store.all_wire_records()},
                    encrypted=encrypted,
                )
            )

        async def _heartbeat() -> None:
            while True:
                await asyncio.sleep(25)
                await ws.send_text('{"type":"ping"}')

        hb_task = asyncio.create_task(_heartbeat())
        try:
            while True:
                raw = await ws.receive_text()
                try:
                    msg = json.loads(raw)
                except json.JSONDecodeError:
                    continue
                if not isinstance(msg, dict):
                    continue

                if msg.get("v") == PROTOCOL_VERSION and "enc" in msg:
                    active_pin = state.snapshot().pin
                    if not active_pin:
                        continue
                    try:
                        msg = decrypt_json_envelope(msg, active_pin)
                    except Exception:
                        await ws.close(code=4001, reason="PIN incorrecto")
                        break
                elif encrypted and msg.get("type") not in ("ping", "pong"):
                    # Do not accept plaintext data frames on an encrypted session
                    continue

                mtype = msg.get("type")
                if mtype == "ping":
                    await ws.send_text('{"type":"pong"}')
                elif mtype == "pong":
                    continue
                elif mtype == "clipboard":
                    text = str(msg.get("text", ""))
                    if not text:
                        continue
                    encoded = text.encode("utf-8")
                    if len(encoded) > MAX_TEXT_BYTES:
                        await ws.send_text(
                            manager.encode_message(
                                {"type": "error", "message": "El texto supera el límite de 400 KB."},
                                encrypted=encrypted,
                            )
                        )
                        continue
                    if not guard.should_ignore(text):
                        on_remote_text(text)
                        if on_text_received:
                            on_text_received(text, label)
                        state.flash_syncing(f"Texto recibido desde {label} ({len(encoded)} bytes).")
                elif mtype == "pins_sync" and pinned_store is not None:
                    raw_items = msg.get("items")
                    if isinstance(raw_items, list):
                        local_changed, remote_needs_update = pinned_store.merge_remote(raw_items)
                        merged = pinned_store.all_wire_records()
                        if local_changed:
                            await manager.broadcast_pins(merged, exclude_client_id=client_id)
                        if remote_needs_update:
                            await ws.send_text(
                                manager.encode_message(
                                    {"type": "pins_sync", "items": merged},
                                    encrypted=encrypted,
                                )
                            )
        except WebSocketDisconnect:
            pass
        except Exception:
            pass
        finally:
            hb_task.cancel()
            manager.disconnect(client_id)

    return app


class EmbeddedServer:
    """Runs FastAPI inside Uvicorn on a background daemon thread with clean startup/shutdown."""

    def __init__(
        self,
        state: AppState,
        guard: AntiLoopGuard,
        on_remote_text: Callable[[str], None],
        on_error: Callable[[str], None] | None = None,
        on_text_received: Callable[[str, str], None] | None = None,
        pinned_store: PinnedStore | None = None,
        on_remote_image: Callable[[bytes], tuple[int, int]] | None = None,
        on_image_received: Callable[[PreparedImage, str], str | None] | None = None,
        resolve_image_path: Callable[[str], tuple[str, str] | None] | None = None,
    ) -> None:
        self._state = state
        self._guard = guard
        self._on_remote_text = on_remote_text
        self._on_error = on_error
        self.manager = ConnectionManager(state)
        self.app = create_app(
            state,
            guard,
            self.manager,
            on_remote_text,
            on_text_received=on_text_received,
            pinned_store=pinned_store,
            on_remote_image=on_remote_image,
            on_image_received=on_image_received,
            resolve_image_path=resolve_image_path,
        )
        self._server: uvicorn.Server | None = None
        self._thread: threading.Thread | None = None

    def _ensure_port_free(self, port: int) -> None:
        probe = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        try:
            probe.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            probe.bind(("0.0.0.0", port))
        except OSError as exc:
            msg = f"El puerto TCP {port} ya está ocupado por otro programa. Ciérralo o cambia el puerto."
            if self._on_error:
                self._on_error(msg)
            raise RuntimeError(msg) from exc
        finally:
            probe.close()

    def start(self, port: int) -> None:
        if self._thread and self._thread.is_alive():
            return
        self._ensure_port_free(port)

        config = uvicorn.Config(
            self.app,
            host="0.0.0.0",
            port=port,
            log_level="warning",
            access_log=False,
            log_config=None,
            use_colors=False,
            ws_max_size=16 * 1024 * 1024,
        )
        self._server = uvicorn.Server(config)
        self._thread = threading.Thread(target=self._run, name="ClipSync-HTTP", daemon=True)
        self._thread.start()

    def _run(self) -> None:
        loop = asyncio.new_event_loop()
        asyncio.set_event_loop(loop)
        self.manager.set_loop(loop)
        try:
            assert self._server is not None
            loop.run_until_complete(self._server.serve())
        except OSError as exc:
            if self._on_error:
                self._on_error(f"Error de red en el servidor local: {exc}")
        except Exception as exc:
            if self._on_error:
                self._on_error(f"El servidor se detuvo inesperadamente: {exc}")
        finally:
            loop.close()

    def stop(self) -> None:
        if self._server is not None:
            self._server.should_exit = True
        if self._thread and self._thread.is_alive():
            self._thread.join(timeout=3.0)
        self._thread = None
        self._server = None

    def broadcast_text(self, text: str) -> None:
        self.manager.broadcast_from_thread(text)

    def broadcast_parts(self, parts: list[str], total_bytes: int) -> None:
        self.manager.broadcast_parts_from_thread(parts, total_bytes)

    def broadcast_pins(self, items: list[dict]) -> None:
        self.manager.broadcast_pins_from_thread(items)

    def broadcast_image(
        self,
        image_id: str,
        mime_type: str,
        ext: str,
        width: int,
        height: int,
        byte_len: int,
        image_hash: str,
    ) -> None:
        self.manager.broadcast_image_from_thread(
            image_id, mime_type, ext, width, height, byte_len, image_hash
        )

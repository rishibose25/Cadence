"""Metadata-only Listen Together WebSocket relay (Stage 6).

Relays ONLY control/clock state (room_id, track_id, is_playing, position_ms, playback_rate).
Strict `extra="forbid"` rejects audio bytes, stream URLs, cookies, and auth headers.
"""

from __future__ import annotations

import json
import time
from dataclasses import dataclass, field
from typing import Literal

from fastapi import APIRouter, Query, WebSocket, WebSocketDisconnect
from pydantic import BaseModel, ConfigDict, Field, ValidationError

MAX_ROOM_PEERS = 16


class SyncControlFrame(BaseModel):
    model_config = ConfigDict(extra="forbid")

    room_id: str = Field(min_length=4, max_length=64)
    sender_client_id: str = Field(min_length=1, max_length=64)
    sequence: int = Field(ge=0)
    host_epoch_ms: int = Field(gt=0)
    track_id: str = Field(min_length=1, max_length=128)
    is_playing: bool
    position_ms: int = Field(ge=0)
    playback_rate: Literal[0.98, 0.99, 1.0, 1.01, 1.02] = 1.0


class ClockSyncPing(BaseModel):
    model_config = ConfigDict(extra="forbid")

    kind: Literal["ping"]
    client_sent_epoch_ms: int = Field(gt=0)


class ClockSyncPong(BaseModel):
    model_config = ConfigDict(extra="forbid")

    kind: Literal["pong"] = "pong"
    client_sent_epoch_ms: int
    server_received_epoch_ms: int
    server_sent_epoch_ms: int


@dataclass
class _SyncRoom:
    peers: dict[str, WebSocket] = field(default_factory=dict)
    latest_frame: dict | None = None


class SyncRoomHub:
    def __init__(self, max_peers: int = MAX_ROOM_PEERS) -> None:
        self._max_peers = max_peers
        self._rooms: dict[str, _SyncRoom] = {}

    def can_join(self, room_id: str, client_id: str) -> bool:
        room = self._rooms.get(room_id)
        if room is None:
            return True
        return client_id in room.peers or len(room.peers) < self._max_peers

    async def join(self, room_id: str, client_id: str, ws: WebSocket) -> dict | None:
        room = self._rooms.setdefault(room_id, _SyncRoom())
        room.peers[client_id] = ws
        return room.latest_frame

    def leave(self, room_id: str, client_id: str) -> None:
        room = self._rooms.get(room_id)
        if room is None:
            return
        room.peers.pop(client_id, None)
        if not room.peers:
            self._rooms.pop(room_id, None)

    async def broadcast(self, room_id: str, sender_id: str, frame: SyncControlFrame) -> None:
        room = self._rooms.get(room_id)
        if room is None:
            return
        payload = frame.model_dump()
        room.latest_frame = payload
        encoded = json.dumps(payload)
        dead_peers: list[str] = []
        for peer_id, ws in list(room.peers.items()):
            if peer_id == sender_id:
                continue
            try:
                await ws.send_text(encoded)
            except Exception:
                dead_peers.append(peer_id)
        for peer_id in dead_peers:
            room.peers.pop(peer_id, None)


router = APIRouter(prefix="/v1/sync", tags=["listen together sync"])
_hub = SyncRoomHub()


@router.websocket("/rooms/{room_id}")
async def sync_room_socket(
    websocket: WebSocket,
    room_id: str,
    client_id: str = Query(..., min_length=1, max_length=64),
) -> None:
    if len(room_id) < 4 or len(room_id) > 64 or not _hub.can_join(room_id, client_id):
        await websocket.close(code=1008, reason="room_full_or_invalid")
        return

    await websocket.accept()
    latest = await _hub.join(room_id, client_id, websocket)
    if latest is not None:
        await websocket.send_text(json.dumps(latest))

    try:
        while True:
            raw = await websocket.receive_text()
            recv_ms = int(time.time() * 1000)
            try:
                data = json.loads(raw)
            except json.JSONDecodeError:
                await websocket.close(code=1003, reason="invalid_json")
                return

            if isinstance(data, dict) and data.get("kind") == "ping":
                try:
                    ping = ClockSyncPing.model_validate(data)
                except ValidationError:
                    await websocket.close(code=1003, reason="invalid_ping")
                    return
                pong = ClockSyncPong(
                    client_sent_epoch_ms=ping.client_sent_epoch_ms,
                    server_received_epoch_ms=recv_ms,
                    server_sent_epoch_ms=int(time.time() * 1000),
                )
                await websocket.send_text(pong.model_dump_json())
                continue

            try:
                frame = SyncControlFrame.model_validate(data)
            except ValidationError:
                await websocket.close(code=1003, reason="forbidden_payload")
                return

            if frame.room_id != room_id or frame.sender_client_id != client_id:
                await websocket.close(code=1008, reason="sender_mismatch")
                return

            await _hub.broadcast(room_id, client_id, frame)
    except WebSocketDisconnect:
        pass
    finally:
        _hub.leave(room_id, client_id)

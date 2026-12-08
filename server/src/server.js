const http = require("http");
const crypto = require("crypto");
const express = require("express");
const { WebSocketServer, WebSocket } = require("ws");

const RELAY_TYPES = new Set([
  "offer",
  "answer",
  "ice-candidate",
  "share-state",
  "draw-stroke",
  "tap-pulse",
  "clear-drawings",
  "chat-note",
  "relay-mode",
]);

function generateRoomCode(rooms) {
  for (let attempt = 0; attempt < 50; attempt += 1) {
    const code = String(crypto.randomInt(100000, 1000000));
    if (!rooms.has(code)) {
      return code;
    }
  }
  throw new Error("Unable to allocate unique room code");
}

function safeSend(ws, payload) {
  if (ws && ws.readyState === WebSocket.OPEN) {
    ws.send(JSON.stringify(payload));
  }
}

function createSignalingServer(options = {}) {
  const heartbeatIntervalMs = options.heartbeatIntervalMs ?? 25000;
  const app = express();
  const rooms = new Map(); // roomCode -> Map<peerId, { ws, name }>
  const startedAt = Date.now();

  app.get("/health", (_req, res) => {
    res.json({
      ok: true,
      rooms: rooms.size,
      uptimeSeconds: Math.floor((Date.now() - startedAt) / 1000),
    });
  });

  app.get("/", (_req, res) => {
    res.type("html").send(`<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width,initial-scale=1" />
  <title>TogetherScreen Signaling Server</title>
  <style>
    body { font-family: system-ui, sans-serif; background: #0f172a; color: #f8fafc; display: grid; place-items: center; min-height: 100vh; margin: 0; }
    .card { background: #1e293b; padding: 2rem; border-radius: 16px; max-width: 460px; box-shadow: 0 20px 45px rgba(0,0,0,.35); }
    h1 { margin-top: 0; font-size: 1.4rem; color: #38bdf8; }
    code { background: #0f172a; padding: 0.2rem 0.45rem; border-radius: 6px; }
    .ok { color: #4ade80; font-weight: 600; }
  </style>
</head>
<body>
  <div class="card">
    <h1>TogetherScreen Signaling Server</h1>
    <p class="ok">Status: Running (${rooms.size} active rooms)</p>
    <p>Enter this server URL in the <strong>TogetherScreen</strong> Android app Settings using <code>ws://</code> (local) or <code>wss://</code> (internet/HTTPS).</p>
    <p>Health check: <code>/health</code></p>
  </div>
</body>
</html>`);
  });

  const server = http.createServer(app);
  const wss = new WebSocketServer({ server });

  function removePeerFromRoom(ws) {
    const { roomCode, peerId } = ws.meta || {};
    if (!roomCode || !peerId) return;

    const room = rooms.get(roomCode);
    if (!room) {
      ws.meta.roomCode = null;
      return;
    }

    room.delete(peerId);
    ws.meta.roomCode = null;

    if (room.size === 0) {
      rooms.delete(roomCode);
      return;
    }

    for (const peer of room.values()) {
      safeSend(peer.ws, {
        type: "peer-left",
        roomCode,
        peerId,
      });
    }
  }

  wss.on("connection", (ws) => {
    const peerId = crypto.randomUUID();
    ws.isAlive = true;
    ws.meta = { peerId, roomCode: null, name: "Partner" };

    ws.on("pong", () => {
      ws.isAlive = true;
    });

    ws.on("message", (raw, isBinary) => {
      if (isBinary) {
        const { roomCode } = ws.meta;
        if (!roomCode) return;
        const room = rooms.get(roomCode);
        if (!room) return;

        for (const [otherId, peer] of room.entries()) {
          if (otherId !== peerId && peer.ws.readyState === WebSocket.OPEN) {
            peer.ws.send(raw, { binary: true });
          }
        }
        return;
      }

      let msg;
      try {
        msg = JSON.parse(raw.toString("utf8"));
      } catch {
        safeSend(ws, {
          type: "error",
          code: "INVALID_JSON",
          message: "Invalid message format.",
        });
        return;
      }

      if (!msg || typeof msg.type !== "string") {
        safeSend(ws, {
          type: "error",
          code: "INVALID_MESSAGE",
          message: "Message must include a type.",
        });
        return;
      }

      if (msg.type === "ping") {
        safeSend(ws, { type: "pong", ts: Date.now() });
        return;
      }

      if (msg.type === "create-room") {
        removePeerFromRoom(ws);
        const name = typeof msg.name === "string" && msg.name.trim() ? msg.name.trim().slice(0, 32) : "Host";
        const roomCode = generateRoomCode(rooms);
        const room = new Map();
        room.set(peerId, { ws, name });
        rooms.set(roomCode, room);
        ws.meta.roomCode = roomCode;
        ws.meta.name = name;

        safeSend(ws, {
          type: "room-created",
          roomCode,
          peerId,
        });
        return;
      }

      if (msg.type === "join-room") {
        const roomCode = String(msg.roomCode || "").trim();
        if (!/^\d{6}$/.test(roomCode)) {
          safeSend(ws, {
            type: "error",
            code: "INVALID_CODE",
            message: "Please enter a valid 6-digit room code.",
          });
          return;
        }

        const room = rooms.get(roomCode);
        if (!room) {
          safeSend(ws, {
            type: "error",
            code: "ROOM_NOT_FOUND",
            message: "Room not found. Ask your partner to create a room first.",
          });
          return;
        }

        if (room.size >= 2 && !room.has(peerId)) {
          safeSend(ws, {
            type: "error",
            code: "ROOM_FULL",
            message: "This room already has 2 people connected.",
          });
          return;
        }

        removePeerFromRoom(ws);
        const name = typeof msg.name === "string" && msg.name.trim() ? msg.name.trim().slice(0, 32) : "Partner";
        const existingPeers = Array.from(room.entries()).map(([id, peer]) => ({
          id,
          name: peer.name,
          ws: peer.ws,
        }));

        room.set(peerId, { ws, name });
        ws.meta.roomCode = roomCode;
        ws.meta.name = name;

        const partner = existingPeers[0];
        safeSend(ws, {
          type: "room-joined",
          roomCode,
          peerId,
          peerCount: room.size,
          partnerName: partner ? partner.name : null,
        });

        if (partner) {
          safeSend(partner.ws, {
            type: "peer-joined",
            roomCode,
            peerId,
            partnerName: name,
          });
        }
        return;
      }

      if (msg.type === "leave-room") {
        removePeerFromRoom(ws);
        safeSend(ws, { type: "left-room" });
        return;
      }

      if (RELAY_TYPES.has(msg.type)) {
        const { roomCode } = ws.meta;
        if (!roomCode) {
          safeSend(ws, {
            type: "error",
            code: "NOT_IN_ROOM",
            message: "You must join a room first.",
          });
          return;
        }

        const room = rooms.get(roomCode);
        if (!room) return;

        for (const [otherId, peer] of room.entries()) {
          if (otherId !== peerId) {
            safeSend(peer.ws, {
              ...msg,
              from: peerId,
            });
          }
        }
        return;
      }

      safeSend(ws, {
        type: "error",
        code: "UNKNOWN_TYPE",
        message: `Unsupported message type: ${msg.type}`,
      });
    });

    ws.on("close", () => {
      removePeerFromRoom(ws);
    });
  });

  const heartbeat = setInterval(() => {
    for (const ws of wss.clients) {
      if (!ws.isAlive) {
        ws.terminate();
        continue;
      }
      ws.isAlive = false;
      ws.ping();
    }
  }, heartbeatIntervalMs);

  wss.on("close", () => {
    clearInterval(heartbeat);
  });

  function close() {
    clearInterval(heartbeat);
    return new Promise((resolve) => {
      for (const ws of wss.clients) {
        ws.terminate();
      }
      wss.close(() => {
        server.close(() => resolve());
      });
    });
  }

  return { app, server, wss, rooms, close };
}

if (require.main === module) {
  const port = Number(process.env.PORT || 8080);
  const { server } = createSignalingServer();
  server.listen(port, "0.0.0.0", () => {
    console.log(`TogetherScreen signaling server listening on http://0.0.0.0:${port}`);
  });
}

module.exports = { createSignalingServer };

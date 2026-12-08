const test = require("node:test");
const assert = require("node:assert/strict");
const { WebSocket } = require("ws");
const { createSignalingServer } = require("../src/server");

function connectClient(port) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(`ws://127.0.0.1:${port}`);
    const queue = [];
    const waiters = [];

    ws.on("message", (raw, isBinary) => {
      if (isBinary) return;
      const parsed = JSON.parse(raw.toString("utf8"));
      if (waiters.length > 0) {
        const next = waiters.shift();
        next(parsed);
      } else {
        queue.push(parsed);
      }
    });

    ws.nextMessage = () => {
      if (queue.length > 0) {
        return Promise.resolve(queue.shift());
      }
      return new Promise((res) => waiters.push(res));
    };

    ws.once("open", () => resolve(ws));
    ws.once("error", reject);
  });
}

test("create room, join with 6-digit code, relay signaling & teaching events, and enforce 2-peer limit", async () => {
  const ctx = createSignalingServer({ heartbeatIntervalMs: 60000 });
  await new Promise((resolve) => ctx.server.listen(0, "127.0.0.1", resolve));
  const { port } = ctx.server.address();

  const husband = await connectClient(port);
  const wife = await connectClient(port);
  const intruder = await connectClient(port);

  try {
    // Health endpoint check
    const healthRes = await fetch(`http://127.0.0.1:${port}/health`);
    assert.equal(healthRes.status, 200);
    const healthJson = await healthRes.json();
    assert.equal(healthJson.ok, true);

    // 1. Create room
    husband.send(JSON.stringify({ type: "create-room", name: "Husband" }));
    const created = await husband.nextMessage();
    assert.equal(created.type, "room-created");
    assert.match(created.roomCode, /^\d{6}$/);

    // 2. Join room
    wife.send(JSON.stringify({ type: "join-room", roomCode: created.roomCode, name: "Wife" }));
    const joined = await wife.nextMessage();
    const peerJoined = await husband.nextMessage();

    assert.equal(joined.type, "room-joined");
    assert.equal(joined.roomCode, created.roomCode);
    assert.equal(joined.partnerName, "Husband");
    assert.equal(peerJoined.type, "peer-joined");
    assert.equal(peerJoined.partnerName, "Wife");

    // 3. Third peer rejected
    intruder.send(JSON.stringify({ type: "join-room", roomCode: created.roomCode }));
    const fullErr = await intruder.nextMessage();
    assert.equal(fullErr.type, "error");
    assert.equal(fullErr.code, "ROOM_FULL");

    // 4. Relay offer + tap-pulse
    husband.send(JSON.stringify({ type: "offer", sdp: "fake-sdp" }));
    const relayedOffer = await wife.nextMessage();
    assert.equal(relayedOffer.type, "offer");
    assert.equal(relayedOffer.sdp, "fake-sdp");
    assert.equal(relayedOffer.from, created.peerId);

    wife.send(JSON.stringify({ type: "tap-pulse", x: 0.5, y: 0.25 }));
    const relayedTap = await husband.nextMessage();
    assert.equal(relayedTap.type, "tap-pulse");
    assert.equal(relayedTap.x, 0.5);
    assert.equal(relayedTap.y, 0.25);

    // 5. Disconnect notifies partner
    wife.close();
    const leftMsg = await husband.nextMessage();
    assert.equal(leftMsg.type, "peer-left");
  } finally {
    husband.close();
    wife.close();
    intruder.close();
    await ctx.close();
  }
});

test("invalid room code returns friendly error", async () => {
  const ctx = createSignalingServer({ heartbeatIntervalMs: 60000 });
  await new Promise((resolve) => ctx.server.listen(0, "127.0.0.1", resolve));
  const { port } = ctx.server.address();
  const client = await connectClient(port);

  try {
    client.send(JSON.stringify({ type: "join-room", roomCode: "999999" }));
    const err = await client.nextMessage();
    assert.equal(err.type, "error");
    assert.equal(err.code, "ROOM_NOT_FOUND");
  } finally {
    client.close();
    await ctx.close();
  }
});

test("relays binary media frames between room peers in cloud relay mode", async () => {
  const ctx = createSignalingServer({ heartbeatIntervalMs: 60000 });
  await new Promise((resolve) => ctx.server.listen(0, "127.0.0.1", resolve));
  const { port } = ctx.server.address();

  const peerA = await connectClient(port);
  const peerB = await connectClient(port);

  try {
    peerA.send(JSON.stringify({ type: "create-room" }));
    const created = await peerA.nextMessage();

    peerB.send(JSON.stringify({ type: "join-room", roomCode: created.roomCode }));
    await peerB.nextMessage();
    await peerA.nextMessage();

    const receivedBinary = new Promise((resolve) => {
      peerB.once("message", (data, isBinary) => {
        resolve({ data: Buffer.from(data), isBinary });
      });
    });

    const samplePayload = Buffer.from([0x01, 0x00, 0xff, 0xd8, 0xff, 0xd9]);
    peerA.send(samplePayload, { binary: true });

    const res = await receivedBinary;
    assert.equal(res.isBinary, true);
    assert.deepEqual(res.data, samplePayload);
  } finally {
    peerA.close();
    peerB.close();
    await ctx.close();
  }
});

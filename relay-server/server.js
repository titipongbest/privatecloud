const http = require("http");
const crypto = require("crypto");
const { WebSocketServer } = require("ws");

const PORT = Number(process.env.PORT || 8787);
const FRAME_REQ_CHUNK = 0x01;
const FRAME_RES_CHUNK = 0x02;
const MAX_WS_BUFFER = 4 * 1024 * 1024;

/** @type {Map<string, import('ws').WebSocket & { isAlive?: boolean }>} */
const hosts = new Map();

/** @type {Map<string, { res: http.ServerResponse, headersSent: boolean, roomId: string }>} */
const pendingRequests = new Map();

function safeDecode(value) {
  try {
    return decodeURIComponent(value);
  } catch (_) {
    return null;
  }
}

const server = http.createServer((req, res) => {
  const urlObj = new URL(req.url || "/", `http://${req.headers.host || "localhost"}`);

  if (urlObj.pathname === "/" || urlObj.pathname === "/health") {
    res.writeHead(200, { "Content-Type": "application/json; charset=utf-8" });
    res.end(
      JSON.stringify({
        ok: true,
        service: "PocketCloud Relay",
        connectedHosts: hosts.size,
      })
    );
    return;
  }

  // Proxy requests matching /r/<roomId>/<rest-of-path>
  const match = urlObj.pathname.match(/^\/r\/([^/]+)(\/.*)?$/);
  if (!match) {
    res.writeHead(404, { "Content-Type": "application/json" });
    res.end(JSON.stringify({ ok: false, message: "Not found" }));
    return;
  }

  const roomId = safeDecode(match[1]);
  if (!roomId) {
    res.writeHead(400, { "Content-Type": "application/json" });
    res.end(JSON.stringify({ ok: false, message: "Invalid room ID" }));
    return;
  }

  const forwardedPath = match[2] || "/";
  const query = urlObj.search ? urlObj.search.slice(1) : "";

  const hostWs = hosts.get(roomId);
  if (!hostWs || hostWs.readyState !== 1) {
    res.writeHead(503, { "Content-Type": "application/json; charset=utf-8" });
    res.end(
      JSON.stringify({
        ok: false,
        message: "เครื่อง PocketCloud Server ห้องนี้ออฟไลน์อยู่",
      })
    );
    return;
  }

  const reqId = crypto.randomUUID().replace(/-/g, "").slice(0, 16);
  const idBytes = Buffer.from(reqId, "utf8");
  const headers = {};
  for (const [k, v] of Object.entries(req.headers)) {
    if (v === undefined) continue;
    headers[k.toLowerCase()] = Array.isArray(v) ? v.join(", ") : String(v);
  }

  pendingRequests.set(reqId, { res, headersSent: false, roomId });

  hostWs.send(
    JSON.stringify({
      type: "req_start",
      id: reqId,
      method: req.method || "GET",
      path: forwardedPath,
      query,
      headers,
    })
  );

  let drainTimer = null;
  req.on("data", (chunk) => {
    if (hostWs.readyState !== 1) return;
    const frame = Buffer.allocUnsafe(2 + idBytes.length + chunk.length);
    frame[0] = FRAME_REQ_CHUNK;
    frame[1] = idBytes.length;
    idBytes.copy(frame, 2);
    chunk.copy(frame, 2 + idBytes.length);
    hostWs.send(frame);

    if (hostWs.bufferedAmount > MAX_WS_BUFFER && !req.isPaused()) {
      req.pause();
      if (!drainTimer) {
        drainTimer = setInterval(() => {
          if (hostWs.readyState !== 1 || hostWs.bufferedAmount < MAX_WS_BUFFER / 2) {
            clearInterval(drainTimer);
            drainTimer = null;
            if (!req.destroyed) req.resume();
          }
        }, 25);
      }
    }
  });

  req.on("end", () => {
    if (drainTimer) {
      clearInterval(drainTimer);
      drainTimer = null;
    }
    if (hostWs.readyState === 1) {
      hostWs.send(JSON.stringify({ type: "req_end", id: reqId }));
    }
  });

  req.on("error", () => {
    if (drainTimer) {
      clearInterval(drainTimer);
      drainTimer = null;
    }
    if (pendingRequests.delete(reqId) && hostWs.readyState === 1) {
      hostWs.send(JSON.stringify({ type: "req_cancel", id: reqId }));
    }
  });

  res.on("close", () => {
    if (drainTimer) {
      clearInterval(drainTimer);
      drainTimer = null;
    }
    const entry = pendingRequests.get(reqId);
    if (entry && !res.writableEnded) {
      pendingRequests.delete(reqId);
      if (hostWs.readyState === 1) {
        hostWs.send(JSON.stringify({ type: "req_cancel", id: reqId }));
      }
    }
  });
});

// Disable Node 22 default 5-minute requestTimeout so large 4G/5G uploads never cut off
server.requestTimeout = 0;
server.headersTimeout = 30000;

const wss = new WebSocketServer({ noServer: true });

const heartbeatInterval = setInterval(() => {
  for (const [roomId, ws] of hosts.entries()) {
    if (ws.isAlive === false) {
      hosts.delete(roomId);
      try {
        ws.terminate();
      } catch (_) {}
      continue;
    }
    ws.isAlive = false;
    try {
      ws.ping();
    } catch (_) {}
  }
}, 25000);
heartbeatInterval.unref();

server.on("upgrade", (req, socket, head) => {
  const urlObj = new URL(req.url || "/", `http://${req.headers.host || "localhost"}`);
  const match = urlObj.pathname.match(/^\/host\/([^/]+)$/);
  if (!match) {
    socket.write("HTTP/1.1 404 Not Found\r\n\r\n");
    socket.destroy();
    return;
  }

  const roomId = safeDecode(match[1]);
  if (!roomId) {
    socket.write("HTTP/1.1 400 Bad Request\r\n\r\n");
    socket.destroy();
    return;
  }

  wss.handleUpgrade(req, socket, head, (ws) => {
    const previous = hosts.get(roomId);
    if (previous && previous !== ws) {
      try {
        previous.close(1000, "Replaced by newer connection");
      } catch (_) {}
    }
    ws.isAlive = true;
    ws.on("pong", () => {
      ws.isAlive = true;
    });
    ws.on("error", () => {});

    hosts.set(roomId, ws);
    console.log(`[Relay] Host connected: room=${roomId} (total=${hosts.size})`);

    ws.on("message", (data, isBinary) => {
      ws.isAlive = true;
      if (isBinary) {
        const buf = Buffer.isBuffer(data) ? data : Buffer.from(data);
        if (buf.length < 3 || buf[0] !== FRAME_RES_CHUNK) return;
        const idLen = buf[1];
        if (buf.length < 2 + idLen) return;
        const id = buf.subarray(2, 2 + idLen).toString("utf8");
        const entry = pendingRequests.get(id);
        if (!entry) return;
        const payload = buf.subarray(2 + idLen);
        if (payload.length > 0 && !entry.res.writableEnded) {
          entry.res.write(payload);
        }
        return;
      }

      let msg;
      try {
        msg = JSON.parse(data.toString("utf8"));
      } catch (_) {
        return;
      }

      if (msg.type === "pong") return;

      const entry = pendingRequests.get(msg.id);
      if (!entry) return;

      if (msg.type === "res_start") {
        if (!entry.headersSent) {
          entry.headersSent = true;
          entry.res.writeHead(msg.status || 200, msg.headers || {});
        }
      } else if (msg.type === "res_end") {
        pendingRequests.delete(msg.id);
        if (!entry.res.writableEnded) {
          entry.res.end();
        }
      } else if (msg.type === "res_error") {
        pendingRequests.delete(msg.id);
        if (!entry.headersSent) {
          entry.res.writeHead(502, { "Content-Type": "application/json" });
        }
        if (!entry.res.writableEnded) {
          entry.res.end(JSON.stringify({ ok: false, message: msg.message || "Relay error" }));
        }
      }
    });

    ws.on("close", () => {
      if (hosts.get(roomId) === ws) {
        hosts.delete(roomId);
      }
      console.log(`[Relay] Host disconnected: room=${roomId} (total=${hosts.size})`);
      for (const [reqId, entry] of pendingRequests.entries()) {
        if (entry.roomId === roomId) {
          pendingRequests.delete(reqId);
          if (!entry.headersSent) {
            entry.res.writeHead(502, { "Content-Type": "application/json" });
          }
          if (!entry.res.writableEnded) {
            entry.res.end(JSON.stringify({ ok: false, message: "Host disconnected" }));
          }
        }
      }
    });
  });
});

server.listen(PORT, "0.0.0.0", () => {
  console.log(`PocketCloud Relay listening on http://0.0.0.0:${PORT}`);
});

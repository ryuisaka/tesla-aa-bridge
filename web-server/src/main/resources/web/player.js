(function () {
  "use strict";

  const PACKET_INIT = 0x01;
  const PACKET_MEDIA = 0x02;
  const DRIFT_INTERVAL_MS = 200;
  const TRIM_INTERVAL_MS = 5000;
  const MAX_LAG_SEC = 0.25;
  const TARGET_LAG_SEC = 0.05;
  const TRIM_MIN_CURRENT_TIME_SEC = 10;
  const TRIM_KEEP_BEHIND_SEC = 5;

  const video = document.getElementById("aa-video");
  const overlay = document.getElementById("status-overlay");
  const statusDetail = document.getElementById("status-detail");
  const controlsToggle = document.getElementById("controls-toggle");
  const controlsBar = document.getElementById("controls-bar");
  const keyframeBtn = document.getElementById("btn-keyframe");

  const bridge = {
    width: 1280,
    height: 720,
    ws: null,
    sendBinary: function (buffer) {
      if (this.ws && this.ws.readyState === WebSocket.OPEN) {
        this.ws.send(buffer);
      }
    },
    sendJson: function (obj) {
      if (this.ws && this.ws.readyState === WebSocket.OPEN) {
        this.ws.send(JSON.stringify(obj));
      }
    }
  };
  window.TeslaAABridge = bridge;

  let mediaSource = null;
  let sourceBuffer = null;
  let activeCodec = null;
  let appendQueue = [];
  let pendingInit = null;
  let reconnectDelayMs = 1000;
  let reconnectTimer = null;
  let hasReceivedFrame = false;

  function setOverlay(visible, text) {
    if (text) {
      statusDetail.textContent = text;
    }
    if (visible) {
      overlay.classList.remove("hidden");
    } else {
      overlay.classList.add("hidden");
    }
  }

  function resetMediaSource(codec) {
    activeCodec = codec || activeCodec || "avc1.42E01F";
    appendQueue = [];
    sourceBuffer = null;
    hasReceivedFrame = false;

    if (!("MediaSource" in window)) {
      setOverlay(true, "Browser does not support MediaSource Extensions (MSE)");
      return;
    }

    if (video.src) {
      URL.revokeObjectURL(video.src);
    }

    const ms = new MediaSource();
    mediaSource = ms;
    video.src = URL.createObjectURL(ms);

    ms.addEventListener("sourceopen", function () {
      if (mediaSource !== ms) return;
      const mime = 'video/mp4; codecs="' + activeCodec + '"';
      if (!MediaSource.isTypeSupported(mime)) {
        setOverlay(true, "Unsupported H.264 MIME: " + mime);
        return;
      }
      try {
        sourceBuffer = ms.addSourceBuffer(mime);
        sourceBuffer.mode = "segments";
        sourceBuffer.addEventListener("updateend", flushQueue);
        sourceBuffer.addEventListener("error", function () {
          appendQueue = [];
        });
        if (pendingInit) {
          enqueueSegment(pendingInit, true);
          pendingInit = null;
        }
        flushQueue();
      } catch (err) {
        setOverlay(true, "MSE init error: " + err.message);
      }
    });
  }

  function enqueueSegment(bytes, isInit) {
    if (isInit) {
      // If an init segment arrives while no sourceBuffer exists yet, stash it.
      if (!sourceBuffer) {
        pendingInit = bytes;
        return;
      }
      appendQueue.unshift(bytes);
    } else {
      // Bound queue growth so memory and latency never snowball on MCU2.
      if (appendQueue.length > 6) {
        appendQueue.splice(0, appendQueue.length - 2);
        bridge.sendJson({ type: "request_keyframe" });
      }
      appendQueue.push(bytes);
    }
    flushQueue();
  }

  function flushQueue() {
    if (!sourceBuffer || sourceBuffer.updating || appendQueue.length === 0) return;
    if (!mediaSource || mediaSource.readyState !== "open") return;

    const next = appendQueue.shift();
    try {
      sourceBuffer.appendBuffer(next);
      if (!hasReceivedFrame) {
        hasReceivedFrame = true;
        setOverlay(false, "");
        const playPromise = video.play();
        if (playPromise && typeof playPromise.catch === "function") {
          playPromise.catch(function () {});
        }
      }
    } catch (err) {
      if (err && err.name === "QuotaExceededError") {
        trimBuffer(true);
        appendQueue.unshift(next);
      } else {
        resetMediaSource(activeCodec);
        bridge.sendJson({ type: "request_keyframe" });
      }
    }
  }

  function trimBuffer(aggressive) {
    if (!sourceBuffer || sourceBuffer.updating) return;
    if (video.buffered.length === 0) return;
    const minTime = aggressive ? 2 : TRIM_MIN_CURRENT_TIME_SEC;
    if (video.currentTime < minTime) return;
    const keepBehind = aggressive ? 1 : TRIM_KEEP_BEHIND_SEC;
    const removeEnd = video.currentTime - keepBehind;
    if (removeEnd > 0) {
      try {
        sourceBuffer.remove(0, removeEnd);
      } catch (_) {}
    }
  }

  setInterval(function () {
    if (video.buffered.length === 0) return;
    const end = video.buffered.end(video.buffered.length - 1);
    const lag = end - video.currentTime;
    if (lag > MAX_LAG_SEC) {
      video.currentTime = end - TARGET_LAG_SEC;
    }
  }, DRIFT_INTERVAL_MS);

  setInterval(function () {
    trimBuffer(false);
  }, TRIM_INTERVAL_MS);

  function handleJsonMessage(text) {
    let msg;
    try {
      msg = JSON.parse(text);
    } catch (_) {
      return;
    }
    if (msg.type === "config") {
      bridge.width = msg.width || bridge.width;
      bridge.height = msg.height || bridge.height;
      if (msg.codec && msg.codec !== activeCodec) {
        resetMediaSource(msg.codec);
      } else if (!sourceBuffer) {
        resetMediaSource(msg.codec || activeCodec);
      }
    } else if (msg.type === "status") {
      if (!msg.aaConnected) {
        setOverlay(true, "Waiting for Android Auto (" + (msg.state || "IDLE") + ")");
      } else if (!hasReceivedFrame) {
        setOverlay(true, "Android Auto connected — waiting for video keyframe...");
      }
    }
  }

  function handleBinaryMessage(buffer) {
    const view = new Uint8Array(buffer);
    if (view.length < 2) return;
    const packetType = view[0];
    const payload = view.slice(1);

    if (packetType === PACKET_INIT) {
      if (!activeCodec) {
        activeCodec = "avc1.42E01F";
      }
      if (!sourceBuffer) {
        pendingInit = payload;
        resetMediaSource(activeCodec);
      } else {
        enqueueSegment(payload, true);
      }
    } else if (packetType === PACKET_MEDIA) {
      enqueueSegment(payload, false);
    }
  }

  function connect() {
    if (reconnectTimer) {
      clearTimeout(reconnectTimer);
      reconnectTimer = null;
    }

    const scheme = window.location.protocol === "https:" ? "wss://" : "ws://";
    const wsUrl = scheme + window.location.host + "/ws";
    const ws = new WebSocket(wsUrl);
    ws.binaryType = "arraybuffer";
    bridge.ws = ws;

    ws.addEventListener("open", function () {
      reconnectDelayMs = 1000;
      setOverlay(true, "Connected — awaiting H.264 stream...");
    });

    ws.addEventListener("message", function (event) {
      if (typeof event.data === "string") {
        handleJsonMessage(event.data);
      } else if (event.data instanceof ArrayBuffer) {
        handleBinaryMessage(event.data);
      }
    });

    const scheduleReconnect = function () {
      if (bridge.ws === ws) {
        bridge.ws = null;
      }
      activeCodec = null;
      pendingInit = null;
      sourceBuffer = null;
      appendQueue = [];
      hasReceivedFrame = false;
      setOverlay(true, "Disconnected — reconnecting in " + (reconnectDelayMs / 1000) + "s...");
      reconnectTimer = setTimeout(connect, reconnectDelayMs);
      reconnectDelayMs = Math.min(reconnectDelayMs + 1000, 3000);
    };

    ws.addEventListener("close", scheduleReconnect);
    ws.addEventListener("error", function () {
      try {
        ws.close();
      } catch (_) {}
    });
  }

  controlsToggle.addEventListener("click", function () {
    controlsBar.classList.toggle("collapsed");
  });

  controlsBar.querySelectorAll("button[data-key]").forEach(function (btn) {
    btn.addEventListener("click", function () {
      bridge.sendJson({ type: "key", keycode: btn.getAttribute("data-key") });
    });
  });

  keyframeBtn.addEventListener("click", function () {
    bridge.sendJson({ type: "request_keyframe" });
  });

  connect();
})();

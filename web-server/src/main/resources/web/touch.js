(function () {
  "use strict";

  const PACKET_TOUCH = 0x10;
  const ACTION_DOWN = 0;
  const ACTION_MOVE = 1;
  const ACTION_UP = 2;
  const ACTION_CANCEL = 3;
  const TOUCH_SLOP_PX = 8;
  const MOVE_THROTTLE_MS = 16;
  const MAX_POINTERS = 10;

  const video = document.getElementById("aa-video");
  const pointers = new Map(); // pointerId -> { slot, startX, startY, moved, lastMoveMs }
  const usedSlots = new Set();
  let seqCounter = 0;

  function allocSlot() {
    for (let i = 0; i < MAX_POINTERS; i++) {
      if (!usedSlots.has(i)) {
        usedSlots.add(i);
        return i;
      }
    }
    return -1;
  }

  function freeSlot(slot) {
    usedSlots.delete(slot);
  }

  function getContentRect() {
    const rect = video.getBoundingClientRect();
    const bridge = window.TeslaAABridge || { width: 1280, height: 720 };
    const vw = video.videoWidth || bridge.width || 1280;
    const vh = video.videoHeight || bridge.height || 720;

    if (rect.width <= 0 || rect.height <= 0 || vw <= 0 || vh <= 0) {
      return null;
    }

    const videoAspect = vw / vh;
    const elemAspect = rect.width / rect.height;

    let renderW, renderH, offsetX, offsetY;
    if (elemAspect > videoAspect) {
      renderH = rect.height;
      renderW = renderH * videoAspect;
      offsetX = (rect.width - renderW) / 2;
      offsetY = 0;
    } else {
      renderW = rect.width;
      renderH = renderW / videoAspect;
      offsetX = 0;
      offsetY = (rect.height - renderH) / 2;
    }

    return {
      left: rect.left + offsetX,
      top: rect.top + offsetY,
      width: renderW,
      height: renderH,
      streamWidth: bridge.width || vw,
      streamHeight: bridge.height || vh
    };
  }

  function mapCoords(clientX, clientY) {
    const content = getContentRect();
    if (!content) return null;

    const normX = Math.max(0, Math.min(1, (clientX - content.left) / content.width));
    const normY = Math.max(0, Math.min(1, (clientY - content.top) / content.height));
    const x = Math.round(normX * (content.streamWidth - 1));
    const y = Math.round(normY * (content.streamHeight - 1));
    return { x: x, y: y };
  }

  function sendTouch(action, slot, x, y) {
    const bridge = window.TeslaAABridge;
    if (!bridge || typeof bridge.sendBinary !== "function") return;

    const buf = new ArrayBuffer(10);
    const view = new DataView(buf);
    seqCounter = (seqCounter + 1) & 0xFFFF;
    view.setUint8(0, PACKET_TOUCH);
    view.setUint8(1, action);
    view.setUint8(2, slot);
    view.setUint8(3, 0);
    view.setUint16(4, x, false);
    view.setUint16(6, y, false);
    view.setUint16(8, seqCounter, false);
    bridge.sendBinary(buf);
  }

  video.addEventListener("pointerdown", function (ev) {
    if (ev.button !== 0 && ev.pointerType === "mouse") return;
    ev.preventDefault();
    const slot = allocSlot();
    if (slot < 0) return;
    const coords = mapCoords(ev.clientX, ev.clientY);
    if (!coords) {
      freeSlot(slot);
      return;
    }
    try {
      video.setPointerCapture(ev.pointerId);
    } catch (_) {}
    pointers.set(ev.pointerId, {
      slot: slot,
      startX: ev.clientX,
      startY: ev.clientY,
      moved: false,
      lastMoveMs: 0
    });
    sendTouch(ACTION_DOWN, slot, coords.x, coords.y);
  });

  video.addEventListener("pointermove", function (ev) {
    const entry = pointers.get(ev.pointerId);
    if (!entry) return;
    ev.preventDefault();

    if (!entry.moved) {
      const dx = ev.clientX - entry.startX;
      const dy = ev.clientY - entry.startY;
      if (Math.hypot(dx, dy) < TOUCH_SLOP_PX) {
        return;
      }
      entry.moved = true;
    }

    const now = performance.now();
    if (now - entry.lastMoveMs < MOVE_THROTTLE_MS) {
      return;
    }
    entry.lastMoveMs = now;

    const coords = mapCoords(ev.clientX, ev.clientY);
    if (!coords) return;
    sendTouch(ACTION_MOVE, entry.slot, coords.x, coords.y);
  });

  function finishPointer(ev, action) {
    const entry = pointers.get(ev.pointerId);
    if (!entry) return;
    ev.preventDefault();
    const coords = mapCoords(ev.clientX, ev.clientY) || { x: 0, y: 0 };
    sendTouch(action, entry.slot, coords.x, coords.y);
    pointers.delete(ev.pointerId);
    freeSlot(entry.slot);
    try {
      video.releasePointerCapture(ev.pointerId);
    } catch (_) {}
  }

  video.addEventListener("pointerup", function (ev) {
    finishPointer(ev, ACTION_UP);
  });

  video.addEventListener("pointercancel", function (ev) {
    finishPointer(ev, ACTION_CANCEL);
  });
})();

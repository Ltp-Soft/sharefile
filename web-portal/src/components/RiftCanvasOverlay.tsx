import React, { useEffect, useRef, useState } from 'react';

interface RiftCanvasOverlayProps {
  triggerId: number;
  anchor?: { x: number; y: number } | null;
  durationMs?: number;
  onComplete?: () => void;
}

const COLS = 8;
const ROWS = 4;
const TOTAL_FRAMES = 32;

let cachedAlphaSheet: HTMLCanvasElement | null = null;
let loadingPromise: Promise<HTMLCanvasElement> | null = null;

function loadAndKeySpriteSheet(): Promise<HTMLCanvasElement> {
  if (cachedAlphaSheet) return Promise.resolve(cachedAlphaSheet);
  if (loadingPromise) return loadingPromise;

  loadingPromise = new Promise((resolve, reject) => {
    const img = new Image();
    img.crossOrigin = 'anonymous';
    img.onload = () => {
      const offscreen = document.createElement('canvas');
      offscreen.width = img.naturalWidth;
      offscreen.height = img.naturalHeight;
      const ctx = offscreen.getContext('2d');
      if (!ctx) {
        reject(new Error('2D context unavailable'));
        return;
      }
      ctx.drawImage(img, 0, 0);
      const imageData = ctx.getImageData(0, 0, offscreen.width, offscreen.height);
      const data = imageData.data;

      const cellW = Math.floor(offscreen.width / COLS);
      const cellH = Math.floor(offscreen.height / ROWS);
      // Frame 31 (col=7, row=3) bottom-right watermark cleanup bounds
      const wmX0 = 7 * cellW + Math.floor(cellW * 0.45);
      const wmY0 = 3 * cellH + Math.floor(cellH * 0.45);

      for (let y = 0; y < offscreen.height; y += 1) {
        for (let x = 0; x < offscreen.width; x += 1) {
          const i = (y * offscreen.width + x) * 4;
          if (x >= wmX0 && y >= wmY0) {
            data[i + 3] = 0;
            continue;
          }
          const r = data[i];
          const g = data[i + 1];
          const b = data[i + 2];
          const maxRgb = Math.max(r, g, b);
          if (maxRgb < 12) {
            data[i + 3] = 0;
          } else if (maxRgb < 35) {
            const alpha = Math.round(((maxRgb - 12) / 23) * 255);
            data[i + 3] = Math.min(data[i + 3], alpha);
          }
        }
      }

      ctx.putImageData(imageData, 0, 0);
      cachedAlphaSheet = offscreen;
      resolve(offscreen);
    };
    img.onerror = () => reject(new Error('Failed to load witch_rift_spritesheet.png'));
    img.src = '/witch_rift_spritesheet.png';
  });

  return loadingPromise;
}

export const RiftCanvasOverlay: React.FC<RiftCanvasOverlayProps> = ({
  triggerId,
  anchor,
  durationMs = 1100,
  onComplete,
}) => {
  const canvasRef = useRef<HTMLCanvasElement | null>(null);
  const [visible, setVisible] = useState(false);

  // Pre-warm alpha-keyed sprite sheet on mount
  useEffect(() => {
    loadAndKeySpriteSheet().catch(() => {});
  }, []);

  useEffect(() => {
    if (triggerId <= 0) return;

    let rafId = 0;
    let cancelled = false;

    loadAndKeySpriteSheet()
      .then((sheet) => {
        if (cancelled) return;
        setVisible(true);

        const canvas = canvasRef.current;
        if (!canvas) return;
        const dpr = Math.min(window.devicePixelRatio || 1, 2);
        const vw = window.innerWidth;
        const vh = window.innerHeight;
        canvas.width = vw * dpr;
        canvas.height = vh * dpr;

        const ctx = canvas.getContext('2d');
        if (!ctx) return;
        ctx.scale(dpr, dpr);

        const cellW = sheet.width / COLS;
        const cellH = sheet.height / ROWS;
        const destW = Math.min(360, Math.max(280, vw * 0.34));
        const destH = destW * (cellH / cellW);

        const targetX = anchor?.x ?? vw / 2;
        const targetY = anchor?.y ?? vh / 2;
        // Align folder contact point (~76% X, ~58% Y inside sprite frame) over drop coordinates
        const drawX = Math.max(8, Math.min(vw - destW - 8, targetX - destW * 0.76));
        const drawY = Math.max(8, Math.min(vh - destH - 8, targetY - destH * 0.58));

        const startTime = performance.now();

        const renderFrame = (now: number) => {
          if (cancelled) return;
          const progress = Math.min(1, (now - startTime) / durationMs);
          const frameIndex = Math.min(TOTAL_FRAMES - 1, Math.floor(progress * TOTAL_FRAMES));
          const col = frameIndex % COLS;
          const row = Math.floor(frameIndex / COLS);

          ctx.clearRect(0, 0, vw, vh);
          ctx.drawImage(
            sheet,
            col * cellW,
            row * cellH,
            cellW,
            cellH,
            drawX,
            drawY,
            destW,
            destH
          );

          if (progress < 1) {
            rafId = requestAnimationFrame(renderFrame);
          } else {
            ctx.clearRect(0, 0, vw, vh);
            setVisible(false);
            onComplete?.();
          }
        };

        rafId = requestAnimationFrame(renderFrame);
      })
      .catch(() => {
        setVisible(false);
      });

    return () => {
      cancelled = true;
      if (rafId) cancelAnimationFrame(rafId);
    };
  }, [triggerId, anchor, durationMs, onComplete]);

  return (
    <canvas
      ref={canvasRef}
      className={`pointer-events-none fixed inset-0 z-50 h-screen w-screen transition-opacity duration-75 ${
        visible ? 'opacity-100' : 'opacity-0'
      }`}
    />
  );
};

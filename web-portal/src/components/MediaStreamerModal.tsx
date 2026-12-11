import React, { useEffect, useState } from 'react';
import { Download, ExternalLink, Loader2, X } from 'lucide-react';
import type { SessionConfig, VoidFile } from '../lib/api';
import { fetchStreamUrl, formatBytes } from '../lib/api';

interface MediaStreamerModalProps {
  file: VoidFile | null;
  session: SessionConfig;
  onClose: () => void;
}

export const MediaStreamerModal: React.FC<MediaStreamerModalProps> = ({
  file,
  session,
  onClose,
}) => {
  const [signedUrl, setSignedUrl] = useState<string | null>(null);
  const [textContent, setTextContent] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!file) return;
    let cancelled = false;
    setLoading(true);
    setError(null);
    setTextContent(null);
    setSignedUrl(null);

    fetchStreamUrl(session, file.id, false)
      .then(async (res) => {
        if (cancelled) return;
        setSignedUrl(res.url);
        if (
          file.mime_type.startsWith('text/') ||
          file.original_name.endsWith('.url') ||
          file.original_name.endsWith('.txt') ||
          file.original_name.endsWith('.md') ||
          file.original_name.endsWith('.json')
        ) {
          if (file.note_text) {
            setTextContent(file.note_text);
          } else if (file.size_bytes <= 512 * 1024) {
            const txtRes = await fetch(res.url);
            if (!cancelled && txtRes.ok) {
              setTextContent(await txtRes.text());
            }
          }
        }
      })
      .catch((err) => {
        if (!cancelled) setError(err instanceof Error ? err.message : String(err));
      })
      .finally(() => {
        if (!cancelled) setLoading(false);
      });

    return () => {
      cancelled = true;
    };
  }, [file, session]);

  if (!file) return null;

  const isVideo = file.mime_type.startsWith('video/');
  const isAudio = file.mime_type.startsWith('audio/');
  const isImage = file.mime_type.startsWith('image/');
  const isPdf = file.mime_type === 'application/pdf' || file.original_name.toLowerCase().endsWith('.pdf');

  return (
    <div
      className="fixed inset-0 z-40 flex items-center justify-center bg-black/80 p-4 backdrop-blur-md"
      onClick={onClose}
    >
      <div
        className="relative flex max-h-[90vh] w-full max-w-4xl flex-col overflow-hidden rounded-2xl border border-violet-500/30 bg-[#0D0D18] shadow-2xl shadow-violet-950/50"
        onClick={(e) => e.stopPropagation()}
      >
        <div className="flex items-center justify-between border-b border-white/10 px-5 py-3.5">
          <div className="min-w-0">
            <h3 className="truncate text-sm font-semibold text-white">{file.original_name}</h3>
            <p className="text-xs text-slate-400">
              {file.mime_type} · {formatBytes(file.size_bytes)} · HTTP Range Zero-Download Stream (1h Signed URL)
            </p>
          </div>
          <div className="flex items-center gap-2">
            {signedUrl && (
              <a
                href={`${signedUrl}${signedUrl.includes('?') ? '&' : '?'}dl=1`}
                target="_blank"
                rel="noreferrer"
                className="inline-flex items-center gap-1.5 rounded-lg border border-violet-400/30 bg-violet-500/15 px-3 py-1.5 text-xs font-medium text-violet-200 hover:bg-violet-500/25"
              >
                <Download className="h-3.5 w-3.5" />
                Tải về
              </a>
            )}
            <button
              onClick={onClose}
              className="rounded-lg p-1.5 text-slate-400 hover:bg-white/10 hover:text-white"
              aria-label="Đóng"
            >
              <X className="h-5 w-5" />
            </button>
          </div>
        </div>

        <div className="flex flex-1 items-center justify-center overflow-auto bg-[#06060B] p-4">
          {loading && (
            <div className="flex items-center gap-2 py-16 text-sm text-violet-300">
              <Loader2 className="h-5 w-5 animate-spin" />
              Đang cấp Signed Stream URL...
            </div>
          )}
          {error && <div className="py-12 text-sm text-rose-400">{error}</div>}
          {!loading && !error && signedUrl && (
            <>
              {isVideo && (
                <video
                  src={signedUrl}
                  controls
                  autoPlay
                  playsInline
                  className="max-h-[72vh] w-full rounded-xl bg-black"
                />
              )}
              {isAudio && (
                <div className="w-full max-w-lg rounded-xl border border-white/10 bg-white/5 p-6">
                  <audio src={signedUrl} controls autoPlay className="w-full" />
                </div>
              )}
              {isImage && (
                <img
                  src={signedUrl}
                  alt={file.original_name}
                  className="max-h-[72vh] max-w-full rounded-xl object-contain"
                />
              )}
              {isPdf && (
                <iframe
                  src={signedUrl}
                  title={file.original_name}
                  className="h-[72vh] w-full rounded-xl border border-white/10 bg-white"
                />
              )}
              {!isVideo && !isAudio && !isImage && !isPdf && textContent !== null && (
                <div className="w-full rounded-xl border border-white/10 bg-[#0B0B14] p-4">
                  <pre className="whitespace-pre-wrap break-all font-mono text-xs text-slate-200">
                    {textContent}
                  </pre>
                  {/^https?:\/\//i.test(textContent.trim()) && (
                    <a
                      href={textContent.trim()}
                      target="_blank"
                      rel="noreferrer"
                      className="mt-3 inline-flex items-center gap-1.5 rounded-lg bg-cyan-500/20 px-3 py-1.5 text-xs font-medium text-cyan-300 hover:bg-cyan-500/30"
                    >
                      <ExternalLink className="h-3.5 w-3.5" />
                      Mở liên kết
                    </a>
                  )}
                </div>
              )}
              {!isVideo && !isAudio && !isImage && !isPdf && textContent === null && (
                <div className="py-12 text-center">
                  <p className="mb-3 text-sm text-slate-300">
                    Định dạng <code>{file.mime_type}</code> không xem trực tiếp trên trình duyệt.
                  </p>
                  <a
                    href={`${signedUrl}${signedUrl.includes('?') ? '&' : '?'}dl=1`}
                    target="_blank"
                    rel="noreferrer"
                    className="inline-flex items-center gap-2 rounded-xl bg-violet-600 px-4 py-2 text-sm font-medium text-white hover:bg-violet-500"
                  >
                    <Download className="h-4 w-4" />
                    Tải tệp ({formatBytes(file.size_bytes)})
                  </a>
                </div>
              )}
            </>
          )}
        </div>
      </div>
    </div>
  );
};

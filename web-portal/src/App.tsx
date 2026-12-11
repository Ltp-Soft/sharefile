import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  Check,
  Clock,
  Copy,
  Download,
  FileCode2,
  FileImage,
  FileText,
  Film,
  HardDrive,
  Laptop,
  Link2,
  LogOut,
  Music,
  Play,
  Plus,
  RefreshCw,
  Shield,
  Smartphone,
  Sparkles,
  Trash2,
  UploadCloud,
  Wifi,
  WifiOff,
  Globe,
} from 'lucide-react';
import {
  clearSession,
  deleteFile,
  fetchDevices,
  fetchFiles,
  fetchStreamUrl,
  formatBytes,
  loadSession,
  normalizeBaseUrl,
  registerDevice,
  removeDevice,
  updateDeviceActive,
  uploadFileMultipart,
  uploadQuickText,
  type SessionConfig,
  type UploadProgress,
  type VoidDevice,
  type VoidFile,
} from './lib/api';
import { RiftCanvasOverlay } from './components/RiftCanvasOverlay';
import { MediaStreamerModal } from './components/MediaStreamerModal';
import { DownloadsHub, type BeforeInstallPromptEvent } from './components/DownloadsHub';

function isInstallerPath(pathname: string): boolean {
  return pathname.startsWith('/downloads') || pathname.startsWith('/install');
}

type ActiveTab = 'vault' | 'devices' | 'downloads';

interface ActiveUpload {
  id: string;
  fileName: string;
  progress: UploadProgress;
  abort: AbortController;
}

function getFileIcon(mime: string, name: string) {
  if (mime.startsWith('video/')) return <Film className="h-5 w-5 text-cyan-300" />;
  if (mime.startsWith('audio/')) return <Music className="h-5 w-5 text-fuchsia-300" />;
  if (mime.startsWith('image/')) return <FileImage className="h-5 w-5 text-violet-300" />;
  if (mime.startsWith('text/') || name.endsWith('.url') || name.endsWith('.md')) {
    return <FileText className="h-5 w-5 text-amber-300" />;
  }
  return <FileCode2 className="h-5 w-5 text-slate-300" />;
}

function formatExpiry(expiresAt: number): string {
  const diffMs = expiresAt - Date.now();
  if (diffMs <= 0) return 'Sắp xóa';
  const hours = Math.floor(diffMs / (1000 * 60 * 60));
  const days = Math.floor(hours / 24);
  if (days >= 1) return `Còn ${days}d ${hours % 24}h`;
  return `Còn ${hours}h`;
}

export default function App() {
  const [session, setSession] = useState<SessionConfig | null>(() => loadSession());
  const [tab, setTab] = useState<ActiveTab>(() =>
    isInstallerPath(window.location.pathname) ? 'downloads' : 'vault'
  );
  const [installPrompt, setInstallPrompt] = useState<BeforeInstallPromptEvent | null>(null);

  // Login form state
  const [serverUrl, setServerUrl] = useState(() => window.location.origin);
  const [pin, setPin] = useState('');
  const [deviceName, setDeviceName] = useState('WEB-PORTAL');
  const [authError, setAuthError] = useState<string | null>(null);
  const [authLoading, setAuthLoading] = useState(false);

  // Vault state
  const [files, setFiles] = useState<VoidFile[]>([]);
  const [activePcs, setActivePcs] = useState<VoidDevice[]>([]);
  const [allDevices, setAllDevices] = useState<VoidDevice[]>([]);
  const [loadingFeed, setLoadingFeed] = useState(false);
  const [wsConnected, setWsConnected] = useState(false);
  const [dragOver, setDragOver] = useState(false);
  const [uploads, setUploads] = useState<ActiveUpload[]>([]);
  const [previewFile, setPreviewFile] = useState<VoidFile | null>(null);
  const [copiedId, setCopiedId] = useState<string | null>(null);

  // Quick Note / Link modal
  const [noteOpen, setNoteOpen] = useState(false);
  const [noteTitle, setNoteTitle] = useState('');
  const [noteBody, setNoteBody] = useState('');

  // Dimensional Rift sprite animation trigger
  const [riftTrigger, setRiftTrigger] = useState(0);
  const [riftAnchor, setRiftAnchor] = useState<{ x: number; y: number } | null>(null);

  const fileInputRef = useRef<HTMLInputElement | null>(null);

  const triggerRift = useCallback((x?: number, y?: number) => {
    setRiftAnchor(
      x !== undefined && y !== undefined
        ? { x, y }
        : { x: window.innerWidth / 2, y: window.innerHeight * 0.38 }
    );
    setRiftTrigger((n) => n + 1);
  }, []);

  const switchTab = (next: ActiveTab) => {
    setTab(next);
    const nextPath = next === 'downloads' ? '/install' : '/';
    if (window.location.pathname !== nextPath) {
      window.history.pushState({}, '', nextPath);
    }
  };

  useEffect(() => {
    const onPop = () => {
      setTab(isInstallerPath(window.location.pathname) ? 'downloads' : 'vault');
    };
    window.addEventListener('popstate', onPop);
    return () => window.removeEventListener('popstate', onPop);
  }, []);

  useEffect(() => {
    const onBeforeInstall = (e: Event) => {
      e.preventDefault();
      setInstallPrompt(e as BeforeInstallPromptEvent);
    };
    window.addEventListener('beforeinstallprompt', onBeforeInstall);
    return () => window.removeEventListener('beforeinstallprompt', onBeforeInstall);
  }, []);

  const handleTriggerPwaInstall = useCallback(async () => {
    if (!installPrompt) return;
    await installPrompt.prompt();
    const choice = await installPrompt.userChoice;
    if (choice.outcome === 'accepted') {
      setInstallPrompt(null);
    }
  }, [installPrompt]);

  const refreshData = useCallback(async () => {
    if (!session) return;
    setLoadingFeed(true);
    try {
      const [filesData, devData] = await Promise.all([
        fetchFiles(session),
        fetchDevices(session),
      ]);
      setFiles(filesData.files);
      setActivePcs(filesData.activePcs);
      setAllDevices(devData.devices);
    } catch (err) {
      const msg = err instanceof Error ? err.message : '';
      if (msg.includes('401') || msg.toLowerCase().includes('token')) {
        clearSession();
        setSession(null);
      }
    } finally {
      setLoadingFeed(false);
    }
  }, [session]);

  useEffect(() => {
    if (!session) return;
    refreshData();
  }, [session, refreshData]);

  // Process PWA Web Share Target payload (?shared=1) cached by sw.js
  useEffect(() => {
    if (!session) return;
    const params = new URLSearchParams(window.location.search);
    if (params.get('shared') !== '1' || !('caches' in window)) return;

    (async () => {
      try {
        const cache = await caches.open('void-share-target-v1');
        const metaResp = await cache.match('/__void_share_meta.json');
        if (!metaResp) return;
        const meta = (await metaResp.json()) as {
          title?: string;
          text?: string;
          url?: string;
          fileCount?: number;
        };

        const sharedFiles: File[] = [];
        for (let i = 0; i < (meta.fileCount || 0); i += 1) {
          const resp = await cache.match(`/__void_share_file_${i}`);
          if (resp) {
            const blob = await resp.blob();
            const rawName = resp.headers.get('X-Void-Filename');
            const fileName = rawName ? decodeURIComponent(rawName) : `shared-${Date.now()}-${i}`;
            sharedFiles.push(new File([blob], fileName, { type: blob.type || 'application/octet-stream' }));
          }
        }

        if (sharedFiles.length > 0) {
          triggerRift();
          for (const f of sharedFiles) {
            await uploadFileMultipart(session, f);
          }
        } else {
          const combined = [meta.title, meta.url, meta.text].filter(Boolean).join('\n').trim();
          if (combined) {
            triggerRift();
            const isUrl = /^https?:\/\//i.test(combined);
            await uploadQuickText(
              session,
              isUrl ? `pwa-link-${Date.now()}.url` : `pwa-note-${Date.now()}.txt`,
              combined
            );
          }
        }

        const keys = await cache.keys();
        await Promise.all(keys.map((k) => cache.delete(k)));
        window.history.replaceState({}, '', '/');
        refreshData();
      } catch (err) {
        console.error('Failed consuming PWA share target:', err);
      }
    })();
  }, [session, refreshData, triggerRift]);

  // Real-time WebSocket feed subscription
  useEffect(() => {
    if (!session) return;
    let ws: WebSocket | null = null;
    let retryTimer: number | null = null;
    let closedByUser = false;

    const connect = () => {
      const wsBase = session.serverUrl.replace(/^http/, 'ws');
      ws = new WebSocket(`${wsBase}/api/events?token=${encodeURIComponent(session.token)}`);
      ws.onopen = () => setWsConnected(true);
      ws.onmessage = () => {
        refreshData();
      };
      ws.onclose = () => {
        setWsConnected(false);
        if (!closedByUser) {
          retryTimer = window.setTimeout(connect, 5000);
        }
      };
      ws.onerror = () => {
        ws?.close();
      };
    };

    connect();
    return () => {
      closedByUser = true;
      if (retryTimer) clearTimeout(retryTimer);
      ws?.close();
    };
  }, [session, refreshData]);

  const handleUploadFiles = useCallback(
    async (fileList: FileList | File[], dropPoint?: { x: number; y: number }) => {
      if (!session) return;
      const items = Array.from(fileList);
      if (items.length === 0) return;

      triggerRift(dropPoint?.x, dropPoint?.y);

      for (const file of items) {
        const uploadId = `${Date.now()}-${Math.random().toString(36).slice(2, 7)}`;
        const abort = new AbortController();
        setUploads((prev) => [
          ...prev,
          {
            id: uploadId,
            fileName: file.name,
            abort,
            progress: {
              loadedBytes: 0,
              totalBytes: file.size,
              partIndex: 0,
              totalParts: Math.max(1, Math.ceil(Math.max(1, file.size) / (10 * 1024 * 1024))),
              speedBytesPerSec: 0,
            },
          },
        ]);

        try {
          await uploadFileMultipart(
            session,
            file,
            (progress) => {
              setUploads((prev) =>
                prev.map((u) => (u.id === uploadId ? { ...u, progress } : u))
              );
            },
            abort.signal
          );
          await refreshData();
        } catch (err) {
          console.error('Upload failed:', err);
        } finally {
          setUploads((prev) => prev.filter((u) => u.id !== uploadId));
        }
      }
    },
    [session, refreshData, triggerRift]
  );

  // Global Ctrl+V clipboard paste support (images & text/links)
  useEffect(() => {
    if (!session || tab !== 'vault') return;
    const onPaste = async (e: ClipboardEvent) => {
      if (noteOpen) return;
      const items = e.clipboardData?.items;
      if (!items) return;
      const filesToUpload: File[] = [];
      for (const item of Array.from(items)) {
        if (item.kind === 'file') {
          const f = item.getAsFile();
          if (f) filesToUpload.push(f);
        }
      }
      if (filesToUpload.length > 0) {
        e.preventDefault();
        handleUploadFiles(filesToUpload);
        return;
      }
      const pastedText = e.clipboardData?.getData('text/plain')?.trim();
      if (pastedText && /^https?:\/\//i.test(pastedText)) {
        e.preventDefault();
        triggerRift();
        await uploadQuickText(session, `clipboard-link-${Date.now()}.url`, pastedText);
        refreshData();
      }
    };
    window.addEventListener('paste', onPaste);
    return () => window.removeEventListener('paste', onPaste);
  }, [session, tab, noteOpen, handleUploadFiles, refreshData, triggerRift]);

  const handleLogin = async (e: React.FormEvent) => {
    e.preventDefault();
    setAuthError(null);
    setAuthLoading(true);
    try {
      const nextSession = await registerDevice({
        serverUrl,
        pin,
        name: deviceName || 'WEB-PORTAL',
        deviceType: 'web',
      });
      setSession(nextSession);
      setPin('');
      triggerRift();
    } catch (err) {
      setAuthError(err instanceof Error ? err.message : 'Đăng nhập thất bại');
    } finally {
      setAuthLoading(false);
    }
  };

  const handleSendNote = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!session || !noteBody.trim()) return;
    const isUrl = /^https?:\/\//i.test(noteBody.trim());
    const name =
      noteTitle.trim() ||
      (isUrl ? `link-${Date.now()}.url` : `note-${Date.now()}.txt`);
    triggerRift();
    await uploadQuickText(session, name, noteBody.trim());
    setNoteTitle('');
    setNoteBody('');
    setNoteOpen(false);
    refreshData();
  };

  const handleCopyStreamLink = async (file: VoidFile) => {
    if (!session) return;
    const res = await fetchStreamUrl(session, file.id, false);
    await navigator.clipboard?.writeText(res.url);
    setCopiedId(file.id);
    setTimeout(() => setCopiedId(null), 2000);
  };

  const totalBytes = useMemo(
    () => files.reduce((acc, f) => acc + (f.size_bytes || 0), 0),
    [files]
  );

  const displayOrigin = normalizeBaseUrl(session?.serverUrl || serverUrl);

  return (
    <div className="min-h-screen text-slate-100">
      <RiftCanvasOverlay triggerId={riftTrigger} anchor={riftAnchor} />
      {session && (
        <MediaStreamerModal
          file={previewFile}
          session={session}
          onClose={() => setPreviewFile(null)}
        />
      )}

      {/* Top Navigation */}
      <header className="sticky top-0 z-30 border-b border-white/10 bg-[#07070D]/80 backdrop-blur-xl">
        <div className="mx-auto flex max-w-6xl flex-wrap items-center justify-between gap-3 px-4 py-3">
          <div className="flex items-center gap-3">
            <div className="flex h-9 w-9 items-center justify-center rounded-xl bg-gradient-to-br from-violet-600 to-cyan-500 shadow-lg shadow-violet-900/40">
              <Sparkles className="h-5 w-5 text-white" />
            </div>
            <div>
              <h1 className="text-sm font-bold tracking-wide text-white">VOID DROPZONE</h1>
              <p className="text-[11px] text-slate-400">
                Zero-Storage R2 Relay · Multi-PC Sync
              </p>
            </div>
          </div>

          <nav className="flex items-center gap-1.5 rounded-xl border border-white/10 bg-white/5 p-1">
            <button
              onClick={() => switchTab('vault')}
              className={`rounded-lg px-3 py-1.5 text-xs font-medium transition ${
                tab === 'vault'
                  ? 'bg-violet-600 text-white shadow'
                  : 'text-slate-300 hover:text-white'
              }`}
            >
              Cloud Vault
            </button>
            <button
              onClick={() => switchTab('devices')}
              className={`rounded-lg px-3 py-1.5 text-xs font-medium transition ${
                tab === 'devices'
                  ? 'bg-violet-600 text-white shadow'
                  : 'text-slate-300 hover:text-white'
              }`}
            >
              Thiết bị ({allDevices.length})
            </button>
            <button
              onClick={() => switchTab('downloads')}
              className={`rounded-lg px-3 py-1.5 text-xs font-medium transition ${
                tab === 'downloads'
                  ? 'bg-cyan-600 text-white shadow'
                  : 'text-slate-300 hover:text-white'
              }`}
            >
              Cài đặt / Tải App
            </button>
          </nav>

          <div className="flex items-center gap-2">
            {installPrompt && (
              <button
                onClick={handleTriggerPwaInstall}
                className="inline-flex items-center gap-1.5 rounded-lg bg-emerald-600/90 px-2.5 py-1.5 text-xs font-semibold text-white hover:bg-emerald-500"
              >
                <Download className="h-3.5 w-3.5" />
                Cài Web App
              </button>
            )}
            <button
              onClick={() => triggerRift()}
              className="hidden items-center gap-1.5 rounded-lg border border-violet-500/30 bg-violet-500/10 px-2.5 py-1.5 text-xs font-medium text-violet-200 hover:bg-violet-500/20 sm:inline-flex"
              title="Xem thử hiệu ứng 32-Frame Dimensional Rift"
            >
              <Sparkles className="h-3.5 w-3.5" />
              Test Rift
            </button>
            {session && (
              <>
                <span
                  className={`inline-flex items-center gap-1 rounded-full px-2.5 py-1 text-[11px] font-medium ${
                    wsConnected
                      ? 'bg-emerald-500/15 text-emerald-300'
                      : 'bg-slate-500/20 text-slate-400'
                  }`}
                >
                  {wsConnected ? <Wifi className="h-3 w-3" /> : <WifiOff className="h-3 w-3" />}
                  {wsConnected ? 'Live' : 'Polling'}
                </span>
                <button
                  onClick={() => {
                    clearSession();
                    setSession(null);
                  }}
                  className="inline-flex items-center gap-1 rounded-lg border border-white/10 bg-white/5 px-2.5 py-1.5 text-xs text-slate-300 hover:bg-white/10"
                >
                  <LogOut className="h-3.5 w-3.5" />
                  Thoát
                </button>
              </>
            )}
          </div>
        </div>
      </header>

      <main className="mx-auto max-w-6xl px-4 py-6">
        {tab === 'downloads' ? (
          <DownloadsHub
            serverOrigin={displayOrigin}
            installPrompt={installPrompt}
            onTriggerPwaInstall={handleTriggerPwaInstall}
          />
        ) : !session ? (
          /* Auth Gate */
          <div className="mx-auto mt-8 max-w-md rounded-2xl border border-violet-500/25 bg-[#0D0D18]/90 p-6 shadow-2xl shadow-violet-950/40 backdrop-blur-xl">
            <div className="mb-5 flex items-center gap-3">
              <div className="flex h-11 w-11 items-center justify-center rounded-xl bg-violet-600/20 text-violet-300 ring-1 ring-violet-500/40">
                <Shield className="h-5 w-5" />
              </div>
              <div>
                <h2 className="text-lg font-bold text-white">Kết nối Void Dropzone</h2>
                <p className="text-xs text-slate-400">
                  Nhập ACCESS_SECRET PIN để cấp JWT thiết bị
                </p>
              </div>
            </div>

            <form onSubmit={handleLogin} className="space-y-4">
              <div>
                <label className="mb-1 block text-xs font-medium text-slate-300">
                  Server API URL
                </label>
                <input
                  type="url"
                  value={serverUrl}
                  onChange={(e) => setServerUrl(e.target.value)}
                  className="w-full rounded-xl border border-white/10 bg-black/40 px-3.5 py-2.5 text-sm text-white outline-none focus:border-violet-500"
                  required
                />
              </div>

              <div>
                <label className="mb-1 block text-xs font-medium text-slate-300">
                  Tên thiết bị
                </label>
                <input
                  type="text"
                  value={deviceName}
                  onChange={(e) => setDeviceName(e.target.value)}
                  placeholder="WEB-PORTAL"
                  className="w-full rounded-xl border border-white/10 bg-black/40 px-3.5 py-2.5 text-sm text-white outline-none focus:border-violet-500"
                />
              </div>

              <div>
                <label className="mb-1 block text-xs font-medium text-slate-300">
                  Access PIN (ACCESS_SECRET)
                </label>
                <input
                  type="password"
                  value={pin}
                  onChange={(e) => setPin(e.target.value)}
                  placeholder="Nhập mã PIN bí mật..."
                  className="w-full rounded-xl border border-white/10 bg-black/40 px-3.5 py-2.5 text-sm text-white outline-none focus:border-violet-500"
                  required
                />
              </div>

              {authError && (
                <div className="rounded-xl border border-rose-500/30 bg-rose-500/10 px-3.5 py-2 text-xs text-rose-300">
                  {authError}
                </div>
              )}

              <button
                type="submit"
                disabled={authLoading}
                className="w-full rounded-xl bg-gradient-to-r from-violet-600 to-indigo-600 py-2.5 text-sm font-semibold text-white shadow-lg shadow-violet-900/40 hover:from-violet-500 hover:to-indigo-500 disabled:opacity-60"
              >
                {authLoading ? 'Đang xác thực...' : 'Mở khóa Void Vault'}
              </button>
            </form>
          </div>
        ) : tab === 'devices' ? (
          /* Devices Manager */
          <div className="space-y-4">
            <div className="flex items-center justify-between">
              <div>
                <h2 className="text-lg font-bold text-white">Thiết bị đã đăng ký</h2>
                <p className="text-xs text-slate-400">
                  Quy tắc Smart Cleanup: File chỉ tự xóa khỏi R2 khi tất cả PC đang Active ({activePcs.length} PC) đều đã xác nhận tải về.
                </p>
              </div>
              <button
                onClick={refreshData}
                className="inline-flex items-center gap-1.5 rounded-xl border border-white/10 bg-white/5 px-3 py-2 text-xs text-slate-200 hover:bg-white/10"
              >
                <RefreshCw className={`h-3.5 w-3.5 ${loadingFeed ? 'animate-spin' : ''}`} />
                Làm mới
              </button>
            </div>

            <div className="grid gap-3 md:grid-cols-2">
              {allDevices.map((dev) => {
                const Icon =
                  dev.device_type === 'pc'
                    ? Laptop
                    : dev.device_type === 'android'
                    ? Smartphone
                    : Globe;
                return (
                  <div
                    key={dev.id}
                    className="flex items-center justify-between rounded-2xl border border-white/10 bg-[#0D0D18]/85 p-4"
                  >
                    <div className="flex items-center gap-3">
                      <div className="flex h-10 w-10 items-center justify-center rounded-xl bg-violet-500/15 text-violet-300">
                        <Icon className="h-5 w-5" />
                      </div>
                      <div>
                        <div className="flex items-center gap-2">
                          <span className="text-sm font-semibold text-white">{dev.name}</span>
                          <span className="rounded bg-white/10 px-1.5 py-0.5 text-[10px] uppercase text-slate-300">
                            {dev.device_type}
                          </span>
                        </div>
                        <p className="text-[11px] text-slate-400">
                          ID: {dev.id} · Seen {new Date(dev.last_seen).toLocaleString()}
                        </p>
                      </div>
                    </div>

                    <div className="flex items-center gap-2">
                      {dev.device_type === 'pc' && (
                        <button
                          onClick={async () => {
                            await updateDeviceActive(session, dev.id, !dev.is_active);
                            refreshData();
                          }}
                          className={`rounded-lg px-2.5 py-1 text-xs font-medium ${
                            dev.is_active
                              ? 'bg-emerald-500/20 text-emerald-300'
                              : 'bg-slate-700/40 text-slate-400'
                          }`}
                        >
                          {dev.is_active ? 'Active PC' : 'Paused'}
                        </button>
                      )}
                      <button
                        onClick={async () => {
                          await removeDevice(session, dev.id);
                          refreshData();
                        }}
                        className="rounded-lg p-1.5 text-slate-400 hover:bg-rose-500/15 hover:text-rose-300"
                        title="Xóa thiết bị"
                      >
                        <Trash2 className="h-4 w-4" />
                      </button>
                    </div>
                  </div>
                );
              })}
            </div>
          </div>
        ) : (
          /* Main Cloud Vault Feed */
          <div className="space-y-6">
            {/* Dropzone */}
            <div
              onDragOver={(e) => {
                e.preventDefault();
                setDragOver(true);
              }}
              onDragLeave={() => setDragOver(false)}
              onDrop={(e) => {
                e.preventDefault();
                setDragOver(false);
                if (e.dataTransfer.files.length > 0) {
                  handleUploadFiles(e.dataTransfer.files, { x: e.clientX, y: e.clientY });
                }
              }}
              className={`relative rounded-2xl border-2 border-dashed p-8 text-center transition ${
                dragOver
                  ? 'border-cyan-400 bg-violet-600/15 shadow-2xl shadow-violet-900/40'
                  : 'border-violet-500/30 bg-[#0D0D18]/75 hover:border-violet-400/50'
              }`}
            >
              <input
                ref={fileInputRef}
                type="file"
                multiple
                className="hidden"
                onChange={(e) => {
                  if (e.target.files) handleUploadFiles(e.target.files);
                  e.target.value = '';
                }}
              />
              <div className="mx-auto flex h-14 w-14 items-center justify-center rounded-2xl bg-violet-600/20 text-violet-300 ring-1 ring-violet-400/30">
                <UploadCloud className="h-7 w-7" />
              </div>
              <h2 className="mt-3 text-base font-semibold text-white">
                Kéo thả tệp vào Void Dropzone hoặc dán ảnh / link (<kbd className="rounded bg-white/10 px-1.5 py-0.5 text-xs">Ctrl+V</kbd>)
              </h2>
              <p className="mt-1 text-xs text-slate-400">
                Chia nhỏ 10MB Multipart lên Cloudflare R2 (hỗ trợ đa GB) · Tự dọn sau khi {activePcs.length || 0} PC Active tải xong hoặc tối đa 7 ngày
              </p>
              <div className="mt-4 flex flex-wrap items-center justify-center gap-3">
                <button
                  onClick={() => fileInputRef.current?.click()}
                  className="inline-flex items-center gap-2 rounded-xl bg-violet-600 px-4 py-2 text-xs font-semibold text-white hover:bg-violet-500"
                >
                  <Plus className="h-4 w-4" />
                  Chọn tệp tải lên
                </button>
                <button
                  onClick={() => setNoteOpen(true)}
                  className="inline-flex items-center gap-2 rounded-xl border border-cyan-400/30 bg-cyan-500/10 px-4 py-2 text-xs font-semibold text-cyan-200 hover:bg-cyan-500/20"
                >
                  <Link2 className="h-4 w-4" />
                  Gửi Link / Ghi chú nhanh
                </button>
              </div>
            </div>

            {/* Active Multipart Uploads */}
            {uploads.length > 0 && (
              <div className="space-y-2">
                {uploads.map((u) => {
                  const pct =
                    u.progress.totalBytes > 0
                      ? Math.min(100, Math.round((u.progress.loadedBytes / u.progress.totalBytes) * 100))
                      : 0;
                  return (
                    <div
                      key={u.id}
                      className="rounded-xl border border-violet-500/30 bg-[#0D0D18] p-3.5"
                    >
                      <div className="flex items-center justify-between text-xs">
                        <span className="truncate font-medium text-white">{u.fileName}</span>
                        <div className="flex items-center gap-3 text-slate-300">
                          <span>
                            Part {u.progress.partIndex}/{u.progress.totalParts} ·{' '}
                            {formatBytes(u.progress.speedBytesPerSec)}/s · {pct}%
                          </span>
                          <button
                            onClick={() => u.abort.abort()}
                            className="text-rose-400 hover:text-rose-300"
                          >
                            Hủy
                          </button>
                        </div>
                      </div>
                      <div className="mt-2 h-1.5 w-full overflow-hidden rounded-full bg-white/10">
                        <div
                          className="h-full rounded-full bg-gradient-to-r from-violet-500 to-cyan-400 transition-all"
                          style={{ width: `${pct}%` }}
                        />
                      </div>
                    </div>
                  );
                })}
              </div>
            )}

            {/* Stats & Refresh Bar */}
            <div className="flex flex-wrap items-center justify-between gap-3">
              <div className="flex flex-wrap items-center gap-4 text-xs text-slate-400">
                <span className="inline-flex items-center gap-1.5">
                  <HardDrive className="h-4 w-4 text-violet-400" />
                  {files.length} tệp đang giữ ({formatBytes(totalBytes)})
                </span>
                <span className="inline-flex items-center gap-1.5">
                  <Laptop className="h-4 w-4 text-cyan-400" />
                  Active PCs: {activePcs.map((p) => p.name).join(', ') || 'Chưa có PC đăng ký'}
                </span>
              </div>
              <button
                onClick={refreshData}
                className="inline-flex items-center gap-1.5 rounded-xl border border-white/10 bg-white/5 px-3 py-1.5 text-xs text-slate-200 hover:bg-white/10"
              >
                <RefreshCw className={`h-3.5 w-3.5 ${loadingFeed ? 'animate-spin' : ''}`} />
                Làm mới Feed
              </button>
            </div>

            {/* File Feed */}
            {files.length === 0 ? (
              <div className="rounded-2xl border border-white/10 bg-[#0D0D18]/60 py-14 text-center text-sm text-slate-400">
                Kho trung chuyển đang trống — mọi tệp đã được đồng bộ sạch sẽ!
              </div>
            ) : (
              <div className="grid gap-3">
                {files.map((file) => {
                  const syncedDeviceIds = new Set(file.receipts.map((r) => r.device_id));
                  return (
                    <div
                      key={file.id}
                      className="flex flex-col justify-between gap-4 rounded-2xl border border-white/10 bg-[#0D0D18]/85 p-4 transition hover:border-violet-500/35 sm:flex-row sm:items-center"
                    >
                      <div className="flex min-w-0 items-start gap-3">
                        <div className="mt-0.5 flex h-10 w-10 shrink-0 items-center justify-center rounded-xl bg-white/5 ring-1 ring-white/10">
                          {getFileIcon(file.mime_type, file.original_name)}
                        </div>
                        <div className="min-w-0">
                          <h3 className="truncate text-sm font-semibold text-white">
                            {file.original_name}
                          </h3>
                          <div className="mt-0.5 flex flex-wrap items-center gap-2 text-[11px] text-slate-400">
                            <span>{formatBytes(file.size_bytes)}</span>
                            <span>·</span>
                            <span>Từ: {file.origin_device}</span>
                            <span>·</span>
                            <span className="inline-flex items-center gap-1 text-amber-300/90">
                              <Clock className="h-3 w-3" />
                              {formatExpiry(file.expires_at)}
                            </span>
                          </div>

                          {/* Multi-PC Sync Receipt Pills */}
                          {activePcs.length > 0 && (
                            <div className="mt-2 flex flex-wrap gap-1.5">
                              {activePcs.map((pc) => {
                                const done = syncedDeviceIds.has(pc.id);
                                return (
                                  <span
                                    key={pc.id}
                                    className={`inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-[10px] font-medium ${
                                      done
                                        ? 'bg-emerald-500/15 text-emerald-300'
                                        : 'bg-white/5 text-slate-400'
                                    }`}
                                  >
                                    {done ? <Check className="h-2.5 w-2.5" /> : <Clock className="h-2.5 w-2.5" />}
                                    {pc.name}
                                  </span>
                                );
                              })}
                            </div>
                          )}
                        </div>
                      </div>

                      <div className="flex shrink-0 flex-wrap items-center gap-2">
                        <button
                          onClick={() => setPreviewFile(file)}
                          className="inline-flex items-center gap-1.5 rounded-xl bg-violet-600/20 px-3 py-1.5 text-xs font-medium text-violet-200 ring-1 ring-violet-500/30 hover:bg-violet-600/30"
                        >
                          <Play className="h-3.5 w-3.5" />
                          Stream / Xem
                        </button>
                        <button
                          onClick={() => handleCopyStreamLink(file)}
                          className="inline-flex items-center gap-1.5 rounded-xl border border-white/10 bg-white/5 px-3 py-1.5 text-xs text-slate-200 hover:bg-white/10"
                          title="Sao chép link stream 1 giờ"
                        >
                          {copiedId === file.id ? (
                            <Check className="h-3.5 w-3.5 text-emerald-400" />
                          ) : (
                            <Copy className="h-3.5 w-3.5" />
                          )}
                          Link 1h
                        </button>
                        <a
                          href={`${file.stream_url}${file.stream_url.includes('?') ? '&' : '?'}dl=1`}
                          target="_blank"
                          rel="noreferrer"
                          className="inline-flex items-center gap-1.5 rounded-xl border border-white/10 bg-white/5 px-3 py-1.5 text-xs text-slate-200 hover:bg-white/10"
                        >
                          <Download className="h-3.5 w-3.5" />
                        </a>
                        <button
                          onClick={async () => {
                            await deleteFile(session, file.id);
                            refreshData();
                          }}
                          className="rounded-xl p-1.5 text-slate-400 hover:bg-rose-500/15 hover:text-rose-300"
                          title="Xóa ngay khỏi R2"
                        >
                          <Trash2 className="h-4 w-4" />
                        </button>
                      </div>
                    </div>
                  );
                })}
              </div>
            )}
          </div>
        )}
      </main>

      {/* Quick Link / Note Modal */}
      {noteOpen && (
        <div
          className="fixed inset-0 z-40 flex items-center justify-center bg-black/75 p-4 backdrop-blur-sm"
          onClick={() => setNoteOpen(false)}
        >
          <form
            onSubmit={handleSendNote}
            onClick={(e) => e.stopPropagation()}
            className="w-full max-w-md space-y-4 rounded-2xl border border-violet-500/30 bg-[#0D0D18] p-5 shadow-2xl"
          >
            <h3 className="text-base font-bold text-white">Gửi Link hoặc Ghi chú lên Void</h3>
            <input
              type="text"
              value={noteTitle}
              onChange={(e) => setNoteTitle(e.target.value)}
              placeholder="Tên tệp (tùy chọn, VD: zalo-link.url)"
              className="w-full rounded-xl border border-white/10 bg-black/40 px-3.5 py-2 text-sm text-white outline-none focus:border-violet-500"
            />
            <textarea
              rows={4}
              value={noteBody}
              onChange={(e) => setNoteBody(e.target.value)}
              placeholder="Dán URL hoặc văn bản cần đồng bộ sang PC/Điện thoại..."
              className="w-full rounded-xl border border-white/10 bg-black/40 px-3.5 py-2 text-sm text-white outline-none focus:border-violet-500"
              required
            />
            <div className="flex justify-end gap-2">
              <button
                type="button"
                onClick={() => setNoteOpen(false)}
                className="rounded-xl border border-white/10 px-4 py-2 text-xs text-slate-300 hover:bg-white/5"
              >
                Hủy
              </button>
              <button
                type="submit"
                className="rounded-xl bg-violet-600 px-4 py-2 text-xs font-semibold text-white hover:bg-violet-500"
              >
                Đẩy vào Void
              </button>
            </div>
          </form>
        </div>
      )}
    </div>
  );
}

import React, { useEffect, useState } from 'react';
import {
  CheckCircle2,
  Copy,
  Download,
  ExternalLink,
  Laptop,
  ShieldAlert,
  Smartphone,
  Sparkles,
  Terminal,
} from 'lucide-react';
import { formatBytes } from '../lib/api';
import { WebAdbInstaller } from './WebAdbInstaller';

interface ReleaseBinaryInfo {
  tagName: string;
  name: string;
  size: number;
  publishedAt: string;
  downloadUrl: string;
  githubUrl?: string;
}

interface ReleasesApiResponse {
  ok: boolean;
  apk: ReleaseBinaryInfo | null;
  exe: ReleaseBinaryInfo | null;
}

export interface BeforeInstallPromptEvent extends Event {
  prompt: () => Promise<void>;
  userChoice: Promise<{ outcome: 'accepted' | 'dismissed'; platform: string }>;
}

interface DownloadsHubProps {
  serverOrigin: string;
  installPrompt: BeforeInstallPromptEvent | null;
  onTriggerPwaInstall: () => Promise<void>;
}

const REPO_URL = 'https://github.com/Ltp-Soft/sharefile';
const RELEASES_URL = `${REPO_URL}/releases`;

export const DownloadsHub: React.FC<DownloadsHubProps> = ({
  serverOrigin,
  installPrompt,
  onTriggerPwaInstall,
}) => {
  const [apkInfo, setApkInfo] = useState<ReleaseBinaryInfo | null>(null);
  const [exeInfo, setExeInfo] = useState<ReleaseBinaryInfo | null>(null);
  const [copied, setCopied] = useState(false);

  useEffect(() => {
    fetch('/api/releases/latest')
      .then((r) => (r.ok ? r.json() : null))
      .then((data: ReleasesApiResponse | null) => {
        if (data?.ok) {
          setApkInfo(data.apk);
          setExeInfo(data.exe);
        }
      })
      .catch(() => {
        fetch('https://api.github.com/repos/Ltp-Soft/sharefile/releases?per_page=15')
          .then((r) => (r.ok ? r.json() : []))
          .then((rels: Array<{ tag_name: string; published_at: string; assets: Array<{ name: string; size: number; browser_download_url: string }> }>) => {
            if (!Array.isArray(rels)) return;
            for (const rel of rels) {
              const a = rel.assets?.find((x) => x.name.toLowerCase().endsWith('.apk'));
              if (a && !apkInfo) {
                setApkInfo({
                  tagName: rel.tag_name,
                  name: a.name,
                  size: a.size,
                  publishedAt: rel.published_at,
                  downloadUrl: '/api/releases/VoidDrop.apk',
                  githubUrl: a.browser_download_url,
                });
              }
              const e = rel.assets?.find((x) => x.name.toLowerCase().endsWith('.exe'));
              if (e && !exeInfo) {
                setExeInfo({
                  tagName: rel.tag_name,
                  name: e.name,
                  size: e.size,
                  publishedAt: rel.published_at,
                  downloadUrl: '/api/releases/VoidSync-Setup.exe',
                  githubUrl: e.browser_download_url,
                });
              }
            }
          })
          .catch(() => {});
      });
  }, []);

  const copyServerUrl = () => {
    navigator.clipboard?.writeText(serverOrigin);
    setCopied(true);
    setTimeout(() => setCopied(false), 1800);
  };

  const apkDirectUrl = `${serverOrigin}/api/releases/VoidDrop.apk`;
  const exeDirectUrl = `${serverOrigin}/api/releases/VoidSync-Setup.exe`;

  return (
    <div className="mx-auto max-w-5xl space-y-6">
      {/* Header Banner */}
      <div className="rounded-2xl border border-violet-500/25 bg-[#0D0D18]/80 p-6 backdrop-blur-xl">
        <div className="flex flex-wrap items-center justify-between gap-4">
          <div>
            <span className="inline-flex items-center gap-1.5 rounded-full border border-cyan-400/30 bg-cyan-500/10 px-3 py-1 text-xs font-medium text-cyan-300">
              Trình Cài Đặt Trực Tiếp · Same-Origin Release Proxy
            </span>
            <h2 className="mt-2 text-2xl font-bold text-white">
              Cài Đặt Void Dropzone Lên Điện Thoại &amp; PC
            </h2>
            <p className="mt-1 text-sm text-slate-400">
              Chọn cài đặt APK trực tiếp qua WebUSB (vượt lỗi 108/chặn nguồn lạ), cài Web App PWA 1 chạm trên Android, hoặc tải file cài đặt ký số Release chính thức ngay từ <code>{serverOrigin}</code>.
            </p>
          </div>
          <a
            href={RELEASES_URL}
            target="_blank"
            rel="noreferrer"
            className="inline-flex items-center gap-2 rounded-xl border border-white/15 bg-white/5 px-4 py-2 text-xs font-medium text-slate-200 hover:bg-white/10"
          >
            <ExternalLink className="h-4 w-4" />
            GitHub Releases
          </a>
        </div>

        <div className="mt-4 flex flex-wrap items-center justify-between gap-3 rounded-xl border border-violet-500/20 bg-black/40 px-4 py-3">
          <div className="flex items-center gap-2 text-xs text-slate-300">
            <Terminal className="h-4 w-4 text-violet-400" />
            <span>Server Endpoint:</span>
            <code className="rounded bg-violet-950/60 px-2 py-0.5 text-violet-200">
              {serverOrigin}
            </code>
            <span className="text-slate-500">· PIN:</span>
            <code className="rounded bg-white/10 px-2 py-0.5 text-cyan-200">VOID-2026</code>
          </div>
          <button
            onClick={copyServerUrl}
            className="inline-flex items-center gap-1.5 rounded-lg border border-white/10 bg-white/5 px-3 py-1 text-xs text-slate-200 hover:bg-white/10"
          >
            {copied ? <CheckCircle2 className="h-3.5 w-3.5 text-emerald-400" /> : <Copy className="h-3.5 w-3.5" />}
            {copied ? 'Đã sao chép' : 'Copy Server URL'}
          </button>
        </div>
      </div>

      {/* Mode 1: WebUSB Direct APK Installer */}
      <WebAdbInstaller
        apkDownloadUrl={apkDirectUrl}
        apkFallbackUrl={apkInfo?.githubUrl}
      />

      {/* Mode 2: 1-Tap Installable PWA */}
      <div className="rounded-2xl border border-violet-500/30 bg-[#110D1D]/85 p-6 shadow-xl">
        <div className="flex flex-wrap items-center justify-between gap-4">
          <div className="flex items-start gap-3">
            <div className="flex h-12 w-12 shrink-0 items-center justify-center rounded-xl bg-violet-600/20 text-violet-300 ring-1 ring-violet-400/40">
              <Sparkles className="h-6 w-6" />
            </div>
            <div>
              <span className="inline-flex rounded-full bg-violet-500/15 px-2.5 py-0.5 text-[11px] font-semibold text-violet-300">
                0% Bị Chặn · Không Cần APK · Có Share Sheet Từ Zalo/Messenger
              </span>
              <h3 className="mt-1 text-lg font-bold text-white">
                Cài App Web Trực Tiếp Trên Điện Thoại (PWA + Share Target)
              </h3>
              <p className="mt-1 text-xs text-slate-300">
                Cài thẳng từ Chrome Android thành app toàn màn hình ngoài màn hình chính, hỗ trợ <strong>Chia sẻ (Share) → VoidDrop</strong> từ Zalo/Messenger/Thư viện ảnh mà không bao giờ gặp lỗi 108 hay Play Protect.
              </p>
            </div>
          </div>

          {installPrompt ? (
            <button
              onClick={onTriggerPwaInstall}
              className="inline-flex items-center gap-2 rounded-xl bg-violet-600 px-5 py-2.5 text-xs font-semibold text-white shadow-lg shadow-violet-900/50 hover:bg-violet-500"
            >
              <Download className="h-4 w-4" />
              Cài App Web Ngay (1 Chạm)
            </button>
          ) : (
            <span className="rounded-xl border border-white/10 bg-white/5 px-3.5 py-2 text-xs text-slate-300">
              Trên Chrome Android: bấm menu <strong>⋮ → Cài đặt ứng dụng / Thêm vào màn hình chính</strong>
            </span>
          )}
        </div>
      </div>

      {/* Mode 3: Direct Same-Origin Release-Signed APK & Windows EXE */}
      <div className="grid gap-6 md:grid-cols-2">
        {/* Android Native App */}
        <div className="flex flex-col justify-between rounded-2xl border border-white/10 bg-[#0D0D18]/85 p-6 shadow-xl">
          <div>
            <div className="flex items-center gap-3">
              <div className="flex h-12 w-12 items-center justify-center rounded-xl bg-cyan-500/15 text-cyan-300 ring-1 ring-cyan-400/40">
                <Smartphone className="h-6 w-6" />
              </div>
              <div>
                <h3 className="text-lg font-bold text-white">VoidDrop.apk (Release-Signed)</h3>
                <p className="text-xs text-slate-400">
                  Ký số v1+v2+v3 &amp; Zipalign · Same-origin <code>application/vnd.android.package-archive</code>
                </p>
              </div>
            </div>
            <ul className="mt-4 space-y-2 text-xs text-slate-300">
              <li>• Đã tắt cờ debug/testOnly để tương thích tối đa trình cài đặt Android.</li>
              <li>• Bong bóng nổi <strong>Dimensional Rift Orb</strong>, Double-Tap chụp Snip &amp; Long-Press stream H.264.</li>
              <li>• Bắt link Zalo / Messenger / Telegram &amp; hiệu ứng <strong>60FPS 32-Frame Witch Rift</strong>.</li>
            </ul>
          </div>
          <div className="mt-6 flex items-center justify-between gap-3 border-t border-white/10 pt-4">
            <span className="text-xs text-slate-400">
              {apkInfo ? `${apkInfo.tagName} · ${formatBytes(apkInfo.size)}` : 'Đang kiểm tra bản mới nhất...'}
            </span>
            <a
              href={apkDirectUrl}
              className="inline-flex items-center gap-2 rounded-xl bg-cyan-600 px-4 py-2.5 text-xs font-semibold text-white shadow-lg shadow-cyan-900/40 hover:bg-cyan-500"
            >
              <Download className="h-4 w-4" />
              Tải &amp; Cài VoidDrop.apk
            </a>
          </div>
        </div>

        {/* Windows PC Client */}
        <div className="flex flex-col justify-between rounded-2xl border border-white/10 bg-[#0D0D18]/85 p-6 shadow-xl">
          <div>
            <div className="flex items-center gap-3">
              <div className="flex h-12 w-12 items-center justify-center rounded-xl bg-violet-600/20 text-violet-300 ring-1 ring-violet-500/40">
                <Laptop className="h-6 w-6" />
              </div>
              <div>
                <h3 className="text-lg font-bold text-white">VoidSync-Setup.exe</h3>
                <p className="text-xs text-slate-400">Windows 10 / 11 (x64) · Tauri + Rust</p>
              </div>
            </div>
            <ul className="mt-4 space-y-2 text-xs text-slate-300">
              <li>• Chạy ngầm System Tray, đồng bộ mỗi 15 giây về thư mục Sandbox (VD: <code>D:\VoidDropzone</code>).</li>
              <li>• Streaming 10MB chunks đa luồng, không tràn RAM với file nhiều GB.</li>
              <li>• Tích hợp menu chuột phải Explorer: <strong>“Send to Void Dropzone”</strong>.</li>
            </ul>
          </div>
          <div className="mt-6 flex items-center justify-between gap-3 border-t border-white/10 pt-4">
            <span className="text-xs text-slate-400">
              {exeInfo ? `${exeInfo.tagName} · ${formatBytes(exeInfo.size)}` : 'Đang kiểm tra bản mới nhất...'}
            </span>
            <a
              href={exeDirectUrl}
              className="inline-flex items-center gap-2 rounded-xl bg-violet-600 px-4 py-2.5 text-xs font-semibold text-white shadow-lg shadow-violet-900/40 hover:bg-violet-500"
            >
              <Download className="h-4 w-4" />
              Tải VoidSync.exe
            </a>
          </div>
        </div>
      </div>

      {/* Concise Error 108 Checklist */}
      <div className="rounded-2xl border border-amber-500/20 bg-amber-950/15 p-5 text-xs text-slate-300">
        <div className="flex items-center gap-2 font-semibold text-amber-300">
          <ShieldAlert className="h-4 w-4" />
          Nếu điện thoại vẫn báo Lỗi 108 khi mở file APK trực tiếp (không dùng WebUSB):
        </div>
        <ol className="mt-2 list-decimal space-y-1 pl-5 text-slate-300">
          <li><strong>Gỡ hoàn toàn bản VoidDrop cũ</strong> (nếu trước đó đã cài bản Debug) vì khác chữ ký số sẽ gây lỗi xung đột gói.</li>
          <li>Vào <strong>CH Play → Ảnh đại diện → Play Protect → Bánh răng → Tắt tạm "Quét ứng dụng bằng Play Protect"</strong> (hoặc tắt <em>Trình chặn tự động / Auto Blocker</em> trên Samsung).</li>
          <li>Vào <strong>Cài đặt → Ứng dụng → Hiển thị ứng dụng hệ thống → Trình cài đặt gói (Package Installer) → Lưu trữ → Xóa Cache &amp; Data</strong>, hoặc dùng <strong>WebUSB Installer</strong> ở trên để vượt qua hoàn toàn.</li>
        </ol>
      </div>
    </div>
  );
};

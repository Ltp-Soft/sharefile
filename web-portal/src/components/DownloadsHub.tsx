import React, { useEffect, useState } from 'react';
import {
  CheckCircle2,
  Copy,
  Download,
  ExternalLink,
  Laptop,
  Smartphone,
  Terminal,
} from 'lucide-react';
import { formatBytes } from '../lib/api';

interface GitHubAsset {
  name: string;
  size: number;
  browser_download_url: string;
  updated_at: string;
}

interface GitHubRelease {
  tag_name: string;
  name: string;
  published_at: string;
  html_url: string;
  assets: GitHubAsset[];
}

interface ResolvedAsset {
  tagName: string;
  htmlUrl: string;
  asset: GitHubAsset;
}

const REPO_URL = 'https://github.com/Ltp-Soft/sharefile';
const RELEASES_URL = `${REPO_URL}/releases`;

function findNewestAsset(releases: GitHubRelease[], ext: string): ResolvedAsset | null {
  for (const rel of releases) {
    const match = (rel.assets || []).find((a) => a.name.toLowerCase().endsWith(ext));
    if (match) {
      return { tagName: rel.tag_name, htmlUrl: rel.html_url, asset: match };
    }
  }
  return null;
}

export const DownloadsHub: React.FC<{ serverOrigin: string }> = ({ serverOrigin }) => {
  const [releases, setReleases] = useState<GitHubRelease[]>([]);
  const [copied, setCopied] = useState(false);

  useEffect(() => {
    fetch('https://api.github.com/repos/Ltp-Soft/sharefile/releases?per_page=15')
      .then((r) => (r.ok ? r.json() : []))
      .then((data: GitHubRelease[]) => {
        if (Array.isArray(data)) setReleases(data);
      })
      .catch(() => {});
  }, []);

  const exeInfo = findNewestAsset(releases, '.exe');
  const apkInfo = findNewestAsset(releases, '.apk');

  const copyServerUrl = () => {
    navigator.clipboard?.writeText(serverOrigin);
    setCopied(true);
    setTimeout(() => setCopied(false), 1800);
  };

  return (
    <div className="mx-auto max-w-5xl space-y-6">
      <div className="rounded-2xl border border-violet-500/25 bg-[#0D0D18]/80 p-6 backdrop-blur-xl">
        <div className="flex flex-wrap items-center justify-between gap-4">
          <div>
            <span className="inline-flex items-center gap-1.5 rounded-full border border-cyan-400/30 bg-cyan-500/10 px-3 py-1 text-xs font-medium text-cyan-300">
              Official Client Binaries · GitHub Actions CI
            </span>
            <h2 className="mt-2 text-2xl font-bold text-white">
              Void Dropzone Download Hub
            </h2>
            <p className="mt-1 text-sm text-slate-400">
              Cài đặt ứng dụng đồng bộ nền cho PC Windows (Home &amp; Office) và Android Native Power App để truyền tệp không lưu tạm trên điện thoại.
            </p>
          </div>
          <a
            href={RELEASES_URL}
            target="_blank"
            rel="noreferrer"
            className="inline-flex items-center gap-2 rounded-xl border border-white/15 bg-white/5 px-4 py-2 text-xs font-medium text-slate-200 hover:bg-white/10"
          >
            <ExternalLink className="h-4 w-4" />
            {releases[0] ? `Mới nhất: ${releases[0].tag_name}` : 'GitHub Releases'}
          </a>
        </div>

        <div className="mt-4 flex flex-wrap items-center justify-between gap-3 rounded-xl border border-violet-500/20 bg-black/40 px-4 py-3">
          <div className="flex items-center gap-2 text-xs text-slate-300">
            <Terminal className="h-4 w-4 text-violet-400" />
            <span>Server Endpoint khi cài đặt app:</span>
            <code className="rounded bg-violet-950/60 px-2 py-0.5 text-violet-200">
              {serverOrigin}
            </code>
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

      <div className="grid gap-6 md:grid-cols-2">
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
              <li>• Chạy ngầm System Tray, tự động đồng bộ mỗi 15 giây về thư mục Sandbox (VD: <code>D:\VoidDropzone</code>).</li>
              <li>• Streaming 10MB chunks đa luồng, không tràn RAM với file nhiều GB.</li>
              <li>• Tích hợp menu chuột phải Windows Explorer: <strong>“Send to Void Dropzone”</strong>.</li>
              <li>• Smart Cleanup: R2 tự xóa file ngay khi cả PC-HOME và PC-OFFICE đã nhận đủ.</li>
            </ul>
          </div>
          <div className="mt-6 flex items-center justify-between gap-3 border-t border-white/10 pt-4">
            <span className="text-xs text-slate-400">
              {exeInfo
                ? `${exeInfo.tagName} · ${formatBytes(exeInfo.asset.size)}`
                : 'Đang đồng bộ từ GitHub Releases...'}
            </span>
            <a
              href={exeInfo?.asset.browser_download_url || RELEASES_URL}
              target="_blank"
              rel="noreferrer"
              className="inline-flex items-center gap-2 rounded-xl bg-violet-600 px-4 py-2.5 text-xs font-semibold text-white shadow-lg shadow-violet-900/40 hover:bg-violet-500"
            >
              <Download className="h-4 w-4" />
              Tải VoidSync.exe
            </a>
          </div>
        </div>

        {/* Android Native App */}
        <div className="flex flex-col justify-between rounded-2xl border border-white/10 bg-[#0D0D18]/85 p-6 shadow-xl">
          <div>
            <div className="flex items-center gap-3">
              <div className="flex h-12 w-12 items-center justify-center rounded-xl bg-cyan-500/15 text-cyan-300 ring-1 ring-cyan-400/40">
                <Smartphone className="h-6 w-6" />
              </div>
              <div>
                <h3 className="text-lg font-bold text-white">VoidDrop.apk</h3>
                <p className="text-xs text-slate-400">Android 8.0+ (Kotlin + Jetpack Compose)</p>
              </div>
            </div>
            <ul className="mt-4 space-y-2 text-xs text-slate-300">
              <li>• Bong bóng nổi <strong>Dimensional Rift Orb</strong> bám cạnh màn hình &amp; Share Target trực tiếp.</li>
              <li>• <strong>Double-Tap:</strong> Chụp màn hình WebP đẩy thẳng lên R2 (0 byte lưu vào bộ nhớ máy).</li>
              <li>• <strong>Long-Press:</strong> Quay màn hình H.264 stream trực tiếp 5MB buffer lên R2 Multipart.</li>
              <li>• Tự bắt link từ Zalo / Messenger / Telegram &amp; hiệu ứng <strong>60FPS 32-Frame Witch Rift</strong>.</li>
            </ul>
          </div>
          <div className="mt-6 flex items-center justify-between gap-3 border-t border-white/10 pt-4">
            <span className="text-xs text-slate-400">
              {apkInfo
                ? `${apkInfo.tagName} · ${formatBytes(apkInfo.asset.size)}`
                : 'Đang đồng bộ từ GitHub Releases...'}
            </span>
            <a
              href={apkInfo?.asset.browser_download_url || RELEASES_URL}
              target="_blank"
              rel="noreferrer"
              className="inline-flex items-center gap-2 rounded-xl bg-cyan-600 px-4 py-2.5 text-xs font-semibold text-white shadow-lg shadow-cyan-900/40 hover:bg-cyan-500"
            >
              <Download className="h-4 w-4" />
              Tải VoidDrop.apk
            </a>
          </div>
        </div>
      </div>
    </div>
  );
};

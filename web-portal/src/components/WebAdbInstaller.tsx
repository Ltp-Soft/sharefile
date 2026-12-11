import React, { useRef, useState } from 'react';
import { Adb, AdbDaemonTransport } from '@yume-chan/adb';
import AdbWebCredentialStore from '@yume-chan/adb-credential-web';
import { AdbDaemonWebUsbDeviceManager } from '@yume-chan/adb-daemon-webusb';
import {
  ReadableStream as AdbReadableStream,
  type MaybeConsumable,
} from '@yume-chan/stream-extra';
import {
  AlertTriangle,
  CheckCircle2,
  FileUp,
  Loader2,
  Terminal,
  Usb,
} from 'lucide-react';

interface WebAdbInstallerProps {
  apkDownloadUrl: string;
  apkFallbackUrl?: string;
}

const PUSH_CHUNK_SIZE = 256 * 1024;

export const WebAdbInstaller: React.FC<WebAdbInstallerProps> = ({
  apkDownloadUrl,
  apkFallbackUrl,
}) => {
  const webUsbSupported = Boolean(AdbDaemonWebUsbDeviceManager.BROWSER);
  const [busy, setBusy] = useState(false);
  const [progressPct, setProgressPct] = useState(0);
  const [stageLabel, setStageLabel] = useState('');
  const [status, setStatus] = useState<'idle' | 'success' | 'error'>('idle');
  const [logs, setLogs] = useState<string[]>([]);
  const localApkRef = useRef<HTMLInputElement | null>(null);

  const appendLog = (line: string) => {
    const ts = new Date().toLocaleTimeString();
    setLogs((prev) => [...prev, `[${ts}] ${line}`]);
  };

  async function fetchApkBytesWithProgress(url: string): Promise<Uint8Array> {
    const res = await fetch(url);
    if (!res.ok) {
      throw new Error(`Không tải được APK (${res.status})`);
    }
    const total = Number(res.headers.get('Content-Length') || 0);
    if (!res.body) {
      return new Uint8Array(await res.arrayBuffer());
    }
    const reader = res.body.getReader();
    const chunks: Uint8Array[] = [];
    let received = 0;
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      if (value) {
        chunks.push(value);
        received += value.byteLength;
        if (total > 0) {
          setProgressPct(Math.min(45, Math.round((received / total) * 45)));
        }
      }
    }
    const merged = new Uint8Array(received);
    let offset = 0;
    for (const c of chunks) {
      merged.set(c, offset);
      offset += c.byteLength;
    }
    return merged;
  }

  async function runWebUsbInstall(localFile?: File) {
    const manager = AdbDaemonWebUsbDeviceManager.BROWSER;
    if (!manager) {
      setStatus('error');
      appendLog('Trình duyệt hiện tại chưa hỗ trợ WebUSB. Hãy mở trên Chrome hoặc Edge.');
      return;
    }

    setBusy(true);
    setStatus('idle');
    setProgressPct(0);
    setLogs([]);

    let adb: Adb | null = null;
    const remotePath = '/data/local/tmp/VoidDrop.apk';

    try {
      setStageLabel('1/4 Chọn điện thoại qua USB...');
      appendLog('Đang mở hộp thoại chọn thiết bị USB (WebUSB)...');
      const device = await manager.requestDevice();
      if (!device) {
        appendLog('Đã hủy chọn thiết bị USB.');
        setBusy(false);
        return;
      }
      appendLog(`Đã chọn thiết bị: ${device.name || device.serial}`);

      setStageLabel('2/4 Xác thực ADB (Chú ý màn hình điện thoại)...');
      appendLog('Đang kết nối ADB... Nếu điện thoại hiện "Allow USB debugging", hãy bấm Allow/Cho phép.');
      const connection = await device.connect();
      const credentialStore = new AdbWebCredentialStore('VoidDrop Web Installer');
      const transport = await AdbDaemonTransport.authenticate({
        serial: device.serial,
        connection,
        credentialStore,
      });
      adb = new Adb(transport);
      appendLog(`Kết nối ADB thành công (${adb.serial})!`);

      let apkBytes: Uint8Array;
      if (localFile) {
        setStageLabel(`3/4 Đọc file ${localFile.name}...`);
        apkBytes = new Uint8Array(await localFile.arrayBuffer());
        setProgressPct(45);
        appendLog(`Đã nạp ${localFile.name} (${(apkBytes.byteLength / (1024 * 1024)).toFixed(2)} MB)`);
      } else {
        setStageLabel('3/4 Đang tải VoidDrop.apk (Release-Signed)...');
        appendLog(`Đang tải APK từ ${apkDownloadUrl}...`);
        try {
          apkBytes = await fetchApkBytesWithProgress(apkDownloadUrl);
        } catch (err) {
          if (apkFallbackUrl) {
            appendLog(`Thử link dự phòng ${apkFallbackUrl}...`);
            apkBytes = await fetchApkBytesWithProgress(apkFallbackUrl);
          } else {
            throw err;
          }
        }
        appendLog(`Đã tải xong APK (${(apkBytes.byteLength / (1024 * 1024)).toFixed(2)} MB).`);
      }

      // Push APK to /data/local/tmp/VoidDrop.apk
      setStageLabel('3/4 Đang đẩy VoidDrop.apk sang điện thoại...');
      appendLog(`Đang truyền gói cài đặt vào ${remotePath}...`);
      const sync = await adb.sync();
      let offset = 0;
      const totalBytes = apkBytes.byteLength;
      const readable = new AdbReadableStream<MaybeConsumable<Uint8Array>>({
        pull(controller) {
          if (offset >= totalBytes) {
            controller.close();
            return;
          }
          const nextEnd = Math.min(totalBytes, offset + PUSH_CHUNK_SIZE);
          const slice = apkBytes.subarray(offset, nextEnd);
          offset = nextEnd;
          setProgressPct(45 + Math.round((offset / totalBytes) * 40));
          controller.enqueue(slice);
        },
      });
      await sync.write({
        filename: remotePath,
        file: readable,
      });
      await sync.dispose();
      appendLog('Đã đẩy xong tệp APK sang bộ nhớ tạm ADB.');

      // Install via pm install (bypasses Error 108 / Play Protect / Package Installer)
      setStageLabel('4/4 Đang cài đặt trực tiếp vào Android (pm install)...');
      setProgressPct(90);
      appendLog('Đang chạy: pm install -r -g /data/local/tmp/VoidDrop.apk ...');
      const cmd = `pm install -r -g ${remotePath}`;
      const output = adb.subprocess.shellProtocol
        ? await (async () => {
            const res = await adb!.subprocess.shellProtocol!.spawnWaitText(cmd);
            return `${res.stdout}\n${res.stderr}`.trim();
          })()
        : (await adb.subprocess.noneProtocol.spawnWaitText(cmd)).trim();

      appendLog(`Kết quả Android PM: ${output || '(no output)'}`);
      await adb.rm(remotePath).catch(() => {});

      if (output.toLowerCase().includes('success')) {
        setProgressPct(100);
        setStatus('success');
        setStageLabel('Cài đặt VoidDrop.apk thành công!');
        appendLog('HOÀN TẤT! Mở ứng dụng VoidDrop trên điện thoại (URL: https://void.ltp-soft.com, PIN: VOID-2026).');
      } else {
        throw new Error(output || 'pm install không trả về Success');
      }
    } catch (err) {
      setStatus('error');
      const msg = err instanceof Error ? err.message : String(err);
      setStageLabel('Cài đặt thất bại');
      appendLog(`LỖI: ${msg}`);
    } finally {
      await adb?.close().catch(() => {});
      setBusy(false);
    }
  }

  return (
    <div className="rounded-2xl border border-emerald-500/30 bg-[#0A1314]/90 p-6 shadow-xl">
      <div className="flex flex-wrap items-start justify-between gap-4">
        <div className="flex items-start gap-3">
          <div className="flex h-12 w-12 shrink-0 items-center justify-center rounded-xl bg-emerald-500/20 text-emerald-300 ring-1 ring-emerald-400/40">
            <Usb className="h-6 w-6" />
          </div>
          <div>
            <span className="inline-flex items-center gap-1.5 rounded-full bg-emerald-500/15 px-2.5 py-0.5 text-[11px] font-semibold text-emerald-300">
              Khuyên dùng · Vượt Lỗi 108 &amp; Play Protect 100%
            </span>
            <h3 className="mt-1 text-lg font-bold text-white">
              Trình Cài Đặt APK Trực Tiếp Qua WebUSB (Không qua Trình cài đặt gói)
            </h3>
            <p className="mt-1 text-xs text-slate-300">
              Mở trang này trên <strong>Chrome / Edge (máy tính Windows/Mac hoặc Android khác qua cáp OTG)</strong>, cắm cáp USB vào điện thoại, bật <em>Gỡ lỗi USB (USB Debugging)</em> rồi bấm cài đặt — trình duyệt sẽ nạp trực tiếp gói APK vào hệ thống Android.
            </p>
          </div>
        </div>
      </div>

      {!webUsbSupported && (
        <div className="mt-4 flex items-center gap-2 rounded-xl border border-amber-500/30 bg-amber-500/10 px-4 py-3 text-xs text-amber-200">
          <AlertTriangle className="h-4 w-4 shrink-0" />
          <span>
            Trình duyệt hiện tại không bật WebUSB (Safari/Firefox hoặc trình duyệt nhúng). Hãy mở bằng <strong>Google Chrome</strong> hoặc <strong>Microsoft Edge</strong> trên PC để dùng tính năng cài trực tiếp qua USB.
          </span>
        </div>
      )}

      <div className="mt-4 flex flex-wrap items-center gap-3">
        <button
          disabled={busy || !webUsbSupported}
          onClick={() => runWebUsbInstall()}
          className="inline-flex items-center gap-2 rounded-xl bg-emerald-600 px-5 py-2.5 text-xs font-semibold text-white shadow-lg shadow-emerald-950/50 hover:bg-emerald-500 disabled:cursor-not-allowed disabled:opacity-50"
        >
          {busy ? <Loader2 className="h-4 w-4 animate-spin" /> : <Usb className="h-4 w-4" />}
          {busy ? stageLabel || 'Đang cài đặt...' : 'Cắm Cáp USB & Cài Trực Tiếp VoidDrop.apk'}
        </button>

        <input
          ref={localApkRef}
          type="file"
          accept=".apk"
          className="hidden"
          onChange={(e) => {
            const file = e.target.files?.[0];
            if (file) runWebUsbInstall(file);
            e.target.value = '';
          }}
        />
        <button
          disabled={busy || !webUsbSupported}
          onClick={() => localApkRef.current?.click()}
          className="inline-flex items-center gap-2 rounded-xl border border-white/15 bg-white/5 px-4 py-2.5 text-xs font-medium text-slate-200 hover:bg-white/10 disabled:opacity-50"
        >
          <FileUp className="h-4 w-4" />
          Hoặc chọn file .apk trên máy để cài
        </button>
      </div>

      {(busy || progressPct > 0) && (
        <div className="mt-4 space-y-1.5">
          <div className="flex justify-between text-[11px] text-slate-300">
            <span>{stageLabel}</span>
            <span>{progressPct}%</span>
          </div>
          <div className="h-2 w-full overflow-hidden rounded-full bg-white/10">
            <div
              className="h-full rounded-full bg-gradient-to-r from-emerald-500 to-cyan-400 transition-all"
              style={{ width: `${progressPct}%` }}
            />
          </div>
        </div>
      )}

      {status === 'success' && (
        <div className="mt-4 flex items-center gap-2 rounded-xl border border-emerald-500/40 bg-emerald-500/15 px-4 py-3 text-xs text-emerald-200">
          <CheckCircle2 className="h-4 w-4 shrink-0" />
          <span>Đã cài đặt xong VoidDrop lên điện thoại! Bạn có thể rút cáp USB và mở app ngay.</span>
        </div>
      )}

      {logs.length > 0 && (
        <div className="mt-4 rounded-xl border border-white/10 bg-black/60 p-3">
          <div className="mb-1.5 flex items-center gap-1.5 text-[11px] font-semibold text-slate-400">
            <Terminal className="h-3.5 w-3.5" />
            WebADB Installer Console
          </div>
          <pre className="max-h-40 overflow-y-auto whitespace-pre-wrap font-mono text-[11px] leading-relaxed text-slate-300">
            {logs.join('\n')}
          </pre>
        </div>
      )}
    </div>
  );
};

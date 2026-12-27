import { app, ipcMain, net, shell, type BrowserWindow } from 'electron';
import { spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { createWriteStream, existsSync, mkdirSync, readdirSync, rmSync } from 'node:fs';
import { chmod, copyFile, rename, rm } from 'node:fs/promises';
import { once } from 'node:events';
import { join } from 'node:path';
import { openExternally } from './windows';
import { DESKTOP_TAG_PREFIX, LATEST_RELEASE_API, RELEASES_PAGE, pickDesktopRelease, readRelease, UPDATE_REPO, type AvailableUpdate, type InstallKind } from './updateRelease';

/**
 * Software updates, as the Android app does them (AppUpdateChecker): the
 * latest desktop release (tag desktop-v…) of Geven2442/BitChordPlus is checked shortly after launch
 * and every few hours while the app stays open, and the page asks the user
 * (app/src/shell/UpdateDialog.tsx). The installer for this machine is
 * downloaded into the app's own folder, checked against the size and SHA-256
 * GitHub published for it, and run:
 *
 * - Windows: the NSIS installer, silently, as an update; it closes the app,
 *   installs over it and starts it again.
 * - macOS: the DMG is opened and the app quits, so the new one can be dragged
 *   over it.
 * - Linux AppImage: the file replaces the running AppImage and the app restarts.
 * - Linux .deb: handed to the system's package installer.
 */

export type UpdateDownload =
  | { state: 'idle' }
  | { state: 'downloading'; fraction: number | null }
  | { state: 'ready' }
  | { state: 'failed'; message: string };

export interface UpdateSnapshot {
  currentVersion: string;
  available: AvailableUpdate | null;
  download: UpdateDownload;
  /** What Install does here, so the dialog can say so. */
  installKind: InstallKind;
}

type FromPage = (event: { sender: Electron.WebContents; senderFrame?: Electron.WebFrameMain | null }) => boolean;

const FIRST_CHECK_DELAY_MS = 10_000;
const CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000;
const PROGRESS_INTERVAL_MS = 150;
const CHECK_TIMEOUT_MS = 20_000;

const installKind: InstallKind =
  process.platform === 'win32' ? 'nsis' : process.platform === 'darwin' ? 'dmg' : process.env.APPIMAGE ? 'appimage' : 'deb';

let available: AvailableUpdate | null = null;
let download: UpdateDownload = { state: 'idle' };
let readyFile: string | null = null;
let abort: AbortController | null = null;
let checking: Promise<boolean> | null = null;
let push: (snapshot: UpdateSnapshot) => void = () => {};

const updatesDir = () => join(app.getPath('userData'), 'updates');

function snapshot(): UpdateSnapshot {
  return { currentVersion: app.getVersion(), available, download, installKind };
}

/** The running version's own release notes, for the version number's "What's new" popup. */
export interface VersionNotes {
  version: string;
  notes: string | null;
  releaseUrl: string | null;
}

let notesCache: { version: string; at: number; value: VersionNotes } | null = null;
const NOTES_TTL_MS = 10 * 60 * 1000;

async function versionNotes(): Promise<VersionNotes | null> {
  const version = app.getVersion();
  if (notesCache && notesCache.version === version && Date.now() - notesCache.at < NOTES_TTL_MS) return notesCache.value;
  try {
    // BitChord+：手機版也在同一個 repository 發行（v1.12 是舊的手機版），所以直接讀
    // 這個版本的電腦版標籤，不能只比對數字。
    const response = await net.fetch(`https://api.github.com/repos/${UPDATE_REPO}/releases/tags/${DESKTOP_TAG_PREFIX}${version}`, {
      headers: { Accept: 'application/vnd.github+json', 'X-GitHub-Api-Version': '2022-11-28' },
      cache: 'no-store',
    });
    if (!response.ok) return null;
    const release = (await response.json()) as Record<string, unknown> | null;
    if (!release || typeof release !== 'object') return null;
    const value: VersionNotes = {
      version,
      notes: typeof release.body === 'string' && release.body.trim() ? release.body : null,
      releaseUrl: typeof release.html_url === 'string' ? release.html_url : null,
    };
    notesCache = { version, at: Date.now(), value };
    return value;
  } catch {
    // Offline or rate-limited: the popup says there is nothing to show and offers the releases page.
    return null;
  }
}

function setDownload(next: UpdateDownload): void {
  download = next;
  push(snapshot());
}

/** Asks GitHub for the latest release; a failed check changes nothing and the next one tries again. Resolves to whether GitHub answered. */
export function checkForUpdate(): Promise<boolean> {
  checking ??= (async () => {
    try {
      const response = await net.fetch(LATEST_RELEASE_API, {
        headers: { Accept: 'application/vnd.github+json', 'X-GitHub-Api-Version': '2022-11-28' },
        cache: 'no-store',
        signal: AbortSignal.timeout(CHECK_TIMEOUT_MS),
      });
      if (!response.ok) return false;
      const next = readRelease(pickDesktopRelease(await response.json()), app.getVersion(), installKind, process.arch);
      if (next?.version === available?.version && next?.asset?.url === available?.asset?.url) return true;
      // A newer release than the one being downloaded, or none at all any more.
      if (download.state !== 'idle') cancelDownload();
      readyFile = null;
      available = next;
      download = { state: 'idle' };
      push(snapshot());
      return true;
    } catch {
      // Offline or rate-limited: try again at the next check.
      return false;
    } finally {
      checking = null;
    }
  })();
  return checking;
}

/** Leftovers from an earlier session: a finished installer is only ever offered by the session that downloaded it. */
function clearUpdatesDir(): void {
  const dir = updatesDir();
  if (!existsSync(dir)) return;
  for (const name of readdirSync(dir)) rmSync(join(dir, name), { force: true, recursive: true });
}

async function startDownload(): Promise<void> {
  const update = available;
  const asset = update?.asset;
  if (!update || !asset || download.state === 'downloading') return;
  if (download.state === 'ready' && readyFile && existsSync(readyFile)) return;

  const controller = new AbortController();
  abort = controller;
  const dir = updatesDir();
  mkdirSync(dir, { recursive: true });
  const target = join(dir, asset.name);
  const partial = `${target}.part`;
  setDownload({ state: 'downloading', fraction: 0 });

  const out = createWriteStream(partial);
  try {
    const response = await net.fetch(asset.url, { signal: controller.signal, cache: 'no-store' });
    if (!response.ok || !response.body) throw new Error(`下載失敗：HTTP ${response.status}`);
    const total = asset.size ?? (Number(response.headers.get('content-length')) || null);
    const hash = createHash('sha256');
    const reader = response.body.getReader();
    let written = 0;
    let lastReport = 0;
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      hash.update(value);
      written += value.byteLength;
      if (!out.write(value)) await once(out, 'drain');
      const now = Date.now();
      if (total && now - lastReport >= PROGRESS_INTERVAL_MS) {
        lastReport = now;
        setDownload({ state: 'downloading', fraction: Math.min(written / total, 1) });
      }
    }
    await new Promise<void>((resolve, reject) => out.end((error?: Error | null) => (error ? reject(error) : resolve())));
    if (asset.size !== null && written !== asset.size) throw new Error('下載不完整，請再試一次。');
    if (asset.sha256 && hash.digest('hex') !== asset.sha256) throw new Error('下載的檔案未通過 SHA-256 檢查。');
    await rm(target, { force: true });
    await rename(partial, target);
    if (available !== update) return;
    readyFile = target;
    setDownload({ state: 'ready' });
  } catch (error) {
    out.destroy();
    await rm(partial, { force: true }).catch(() => {});
    if (available !== update) return;
    if (controller.signal.aborted) setDownload({ state: 'idle' });
    else setDownload({ state: 'failed', message: error instanceof Error ? error.message : '下載失敗' });
  } finally {
    if (abort === controller) abort = null;
  }
}

function cancelDownload(): void {
  abort?.abort();
  abort = null;
  if (download.state === 'downloading') setDownload({ state: 'idle' });
}

/** Runs the downloaded installer for this kind of install. Returns false if there is nothing to install. */
async function install(): Promise<boolean> {
  const file = readyFile;
  if (download.state !== 'ready' || !file || !existsSync(file)) return false;
  // A development run isn't installed anywhere: show the file instead of installing over the real app.
  if (!app.isPackaged) {
    shell.showItemInFolder(file);
    return true;
  }
  switch (installKind) {
    case 'nsis':
      // What electron-updater passes: install silently as an update, then start the app again.
      spawn(file, ['--updated', '/S', '--force-run'], { detached: true, stdio: 'ignore' }).unref();
      app.quit();
      return true;
    case 'dmg': {
      const error = await shell.openPath(file);
      if (error) throw new Error(error);
      app.quit();
      return true;
    }
    case 'appimage': {
      const current = process.env.APPIMAGE;
      if (!current) return false;
      const staged = `${current}.update`;
      await copyFile(file, staged);
      await chmod(staged, 0o755);
      await rename(staged, current);
      app.relaunch({ execPath: current, args: process.argv.slice(1) });
      app.quit();
      return true;
    }
    case 'deb': {
      const error = await shell.openPath(file);
      if (error) throw new Error(error);
      return true;
    }
  }
}

/** The page's door to updates (preload.ts's `bitchordDesktop.updates`), and the checks themselves. */
export function serveUpdates(window: () => BrowserWindow | null, fromPage: FromPage): void {
  push = (value) => {
    const contents = window()?.webContents;
    if (contents && !contents.isDestroyed()) contents.send('bitchord-update:event', value);
  };

  ipcMain.handle('bitchord-update:snapshot', (event) => (fromPage(event) ? snapshot() : null));
  ipcMain.handle('bitchord-update:check', async (event) => {
    if (!fromPage(event)) return null;
    // Null tells Settings the check failed, rather than that nothing is newer.
    return (await checkForUpdate()) ? snapshot() : null;
  });
  ipcMain.handle('bitchord-update:download', (event) => {
    if (fromPage(event)) void startDownload();
  });
  ipcMain.handle('bitchord-update:cancel', (event) => {
    if (fromPage(event)) cancelDownload();
  });
  ipcMain.handle('bitchord-update:install', async (event) => {
    if (!fromPage(event)) return false;
    try {
      return await install();
    } catch (error) {
      setDownload({ state: 'failed', message: error instanceof Error ? error.message : '無法啟動安裝程式' });
      return false;
    }
  });
  ipcMain.handle('bitchord-update:open-release', (event) => {
    if (fromPage(event)) openExternally(available?.releaseUrl ?? RELEASES_PAGE);
  });
  ipcMain.handle('bitchord-update:notes', (event) => (fromPage(event) ? versionNotes() : null));

  try {
    clearUpdatesDir();
  } catch {
    // A file still held open; it's replaced by the next download.
  }
  setTimeout(() => void checkForUpdate(), FIRST_CHECK_DELAY_MS);
  setInterval(() => void checkForUpdate(), CHECK_INTERVAL_MS).unref();
}

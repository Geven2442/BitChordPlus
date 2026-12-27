// @vitest-environment happy-dom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { UpdateSnapshot } from '@/desktop';

const updates = vi.hoisted(() => ({
  snapshot: vi.fn(),
  check: vi.fn(),
  download: vi.fn(),
  cancel: vi.fn(),
  install: vi.fn(),
  openRelease: vi.fn(),
  onChange: vi.fn(() => () => {}),
}));
vi.mock('@/desktop', () => ({ desktop: { platform: 'win32', updates, openExternal: vi.fn() } }));

const { SoftwareUpdateHost } = await import('./UpdateDialog');
const { SoftwareUpdateRow } = await import('./SoftwareUpdateRow');
const { resetSoftwareUpdateForTests } = await import('./softwareUpdate');

(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;

const snapshot = (version: string | null): UpdateSnapshot => ({
  currentVersion: '1.12.3',
  installKind: 'nsis',
  download: { state: 'idle' },
  available: version
    ? { version, releaseUrl: 'https://example.com', notes: null, asset: { name: 'a.exe', url: 'https://example.com/a.exe', size: 1, sha256: null } }
    : null,
});

let host: HTMLDivElement;
let root: Root;
beforeEach(async () => {
  resetSoftwareUpdateForTests();
  updates.snapshot.mockResolvedValue(snapshot(null));
  updates.check.mockReset();
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  await act(async () =>
    root.render(
      <>
        <SoftwareUpdateRow />
        <SoftwareUpdateHost />
      </>,
    ),
  );
});
afterEach(() => {
  act(() => root.unmount());
  host.remove();
});

const status = () => host.querySelector('[role=status]')!.textContent;
const dialog = () => document.querySelector('[role=alertdialog]');
const button = (label: string) => [...document.querySelectorAll('button')].find((b) => b.textContent === label);
const click = (label: string) => act(async () => button(label)!.click());

describe('Settings › Software Update', () => {
  it('says the version, then that it is the latest once checked', async () => {
    expect(status()).toBe('Current version 1.12.3');
    let answer!: (s: UpdateSnapshot) => void;
    updates.check.mockReturnValue(new Promise((r) => (answer = r)));
    await click('Check for updates');
    expect(status()).toBe('Checking for updates…');
    expect(button('Check for updates')!.disabled).toBe(true);
    await act(async () => answer(snapshot(null)));
    expect(status()).toBe('You’re on the latest version');
    expect(dialog()).toBeNull();
  });

  it('opens the update popup for a newer version, and again after Remind Me Later', async () => {
    updates.check.mockResolvedValue(snapshot('1.12.4'));
    await click('Check for updates');
    expect(dialog()?.textContent).toContain('1.12.4');
    await click('Remind Me Later');
    expect(dialog()).toBeNull();
    expect(status()).toBe('Version 1.12.4 is available');
    await click('Update');
    expect(dialog()).not.toBeNull();
  });

  it('never calls a failed check up to date', async () => {
    updates.check.mockResolvedValueOnce(null).mockRejectedValueOnce(new Error('ipc'));
    await click('Check for updates');
    expect(status()).toContain('Couldn’t check for updates');
    await click('Check for updates');
    expect(status()).toContain('Couldn’t check for updates');
    updates.check.mockResolvedValue(snapshot(null));
    await click('Check for updates');
    expect(status()).toBe('You’re on the latest version');
  });
});

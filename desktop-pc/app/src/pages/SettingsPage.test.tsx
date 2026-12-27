// @vitest-environment happy-dom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { MemoryRouter } from 'react-router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

const { mockOpenExternal, mockDesktop } = vi.hoisted(() => {
  const openExternal = vi.fn();
  const desktop = {
    platform: 'win32',
    openExternal: (...args: unknown[]) => openExternal(...args),
  };
  return { mockOpenExternal: openExternal, mockDesktop: desktop };
});

vi.mock('@/desktop', () => ({
  desktop: mockDesktop,
}));

vi.mock('@/shell/softwareUpdate', () => ({
  useSoftwareUpdate: () => ({ currentVersion: '1.11.0' }),
}));

vi.mock('@/config', async (original) => {
  const real = await original<typeof import('@/config')>();
  return { config: { ...real.config, desktop: true } };
});

vi.mock('@/addons/store', () => ({
  ensureAddonsLoaded: vi.fn().mockResolvedValue(undefined),
  useAddons: (selector: (s: { sources: unknown[]; loaded: boolean }) => unknown) =>
    selector({ sources: [], loaded: true }),
}));

vi.mock('@/party/useParty', () => ({
  useParty: () => ({ code: null }),
}));

import SettingsPage from './SettingsPage';

(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;

let host: HTMLDivElement;
let root: Root;

beforeEach(() => {
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  mockOpenExternal.mockClear();
});

afterEach(() => {
  act(() => root.unmount());
  host.remove();
  vi.restoreAllMocks();
});

describe('SettingsPage colophon', () => {
  it('renders BitChord Desktop with its version in the footer, and hides it during search', () => {
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    act(() => {
      root.render(
        <QueryClientProvider client={queryClient}>
          <MemoryRouter>
            <SettingsPage />
          </MemoryRouter>
        </QueryClientProvider>,
      );
    });

    const footer = host.querySelector('footer');
    expect(footer).not.toBeNull();
    expect(footer!.textContent).toContain('BitChord Desktop v1.11.0');
    expect(footer!.textContent).toContain('GitHub');
    expect(footer!.textContent).toContain('Developer');
    expect(footer!.textContent).toContain('Discord');
    expect(footer!.textContent).toContain('Website');
    expect(footer!.textContent).toContain('~YouTube Music & Listen Together Backend');

    const githubLink = Array.from(footer!.querySelectorAll('a')).find((a) => a.textContent === 'GitHub')!;
    act(() => githubLink.click());
    expect(mockOpenExternal).toHaveBeenCalledWith('https://github.com/TeamBitChord/BitChord-PC');

    const devLink = Array.from(footer!.querySelectorAll('a')).find((a) => a.textContent === 'Developer')!;
    act(() => devLink.click());
    expect(mockOpenExternal).toHaveBeenCalledWith('https://github.com/TeamBitChord/BitChord-PC/graphs/contributors');

    const input = host.querySelector('input[aria-label="Search settings"]') as HTMLInputElement;
    act(() => {
      const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!;
      setter.call(input, 'downloads');
      input.dispatchEvent(new Event('input', { bubbles: true }));
    });
    expect(host.querySelector('footer')).toBeNull();
  });
});

describe('Settings search', () => {
  const rowsFor = (text: string) => {
    act(() => {
      root.render(
        <QueryClientProvider client={new QueryClient()}>
          <MemoryRouter>
            <SettingsPage />
          </MemoryRouter>
        </QueryClientProvider>,
      );
    });
    const input = host.querySelector('input[aria-label="Search settings"]') as HTMLInputElement;
    act(() => {
      Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(input, text);
      input.dispatchEvent(new Event('input', { bubbles: true }));
    });
    return [...host.querySelectorAll('section a')].map((a) => a.getAttribute('href')!.replace('/settings/', ''));
  };

  it.each([
    ['外觀', ['appearance']],
    ['主題', ['appearance']],
    ['歌詞來源', ['appearance']],
    ['淡入淡出', ['playback']],
    ['卡拉OK', ['playback']],
    ['下載', ['downloads']],
    ['系統匣', ['desktop']],
    ['附加元件', ['addons']],
    ['連接手機', ['connect']],
    ['帳號', ['account']],
    ['appearance', ['appearance']],
    ['Bit-Perfect', ['playback']],
    ['bit perfect', ['playback']],
  ])('finds %s', (text, rows) => {
    expect(rowsFor(text)).toEqual(rows);
  });

  it('shows everything for a blank search and says so when nothing matches', () => {
    expect(rowsFor('  ')).toHaveLength(9);
    expect(rowsFor('沒有這個設定')).toEqual([]);
    expect(host.textContent).toContain('No settings match “沒有這個設定”');
  });
});

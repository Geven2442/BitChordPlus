// @vitest-environment happy-dom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { MemoryRouter } from 'react-router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

vi.mock('@/addons/store', () => ({
  ensureAddonsLoaded: vi.fn().mockResolvedValue(undefined),
  useAddons: (selector: (s: { playFromAddons: boolean; sources: unknown[] }) => unknown) =>
    selector({ playFromAddons: false, sources: [] }),
}));

vi.mock('@/data/music/queries', () => ({
  useSignedIn: () => false,
  useLikeStatus: () => ({ data: undefined, isPending: false }),
  useSetLiked: () => ({ mutate: vi.fn(), isPending: false }),
  useSetDisliked: () => ({ mutate: vi.fn(), isPending: false }),
  useRemoveFromPlaylist: () => ({ mutate: vi.fn(), isPending: false }),
  useRemoveFromHistory: () => ({ mutate: vi.fn(), isPending: false }),
  usePlaylistOptions: () => ({ data: [], isPending: false, isError: false }),
  useAddToPlaylist: () => ({ mutate: vi.fn(), isPending: false }),
}));

import type { MusicItem } from '@/data/music/types';
import { usePlayer } from '@/state/player';
import { TrackLockup } from './Lockups';

(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;

const song = (id: string, title: string) =>
  ({
    kind: 'song',
    id,
    title,
    subtitle: 'RESCENE',
    artists: [{ name: 'RESCENE', id: 'UC1' }],
    thumbnail: null,
    explicit: false,
    wide: false,
    durationSec: 180,
  }) as unknown as MusicItem;

let host: HTMLDivElement;
let root: Root;

beforeEach(() => {
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  act(() => {
    root.render(
      <QueryClientProvider client={new QueryClient()}>
        <MemoryRouter>
          <TrackLockup item={song('a', 'With')} />
          <TrackLockup item={song('b', 'LOVE ATTACK')} />
        </MemoryRouter>
      </QueryClientProvider>,
    );
  });
});

afterEach(() => {
  act(() => root.unmount());
  document.body.innerHTML = '';
  vi.restoreAllMocks();
});

const menus = () => [...document.querySelectorAll<HTMLElement>('[role="menu"]')];
const rightClick = (el: Element, clientX: number, clientY: number) => {
  const event = new MouseEvent('contextmenu', { bubbles: true, cancelable: true, clientX, clientY });
  act(() => void el.dispatchEvent(event));
  return event;
};
const textIn = (text: string) => [...host.querySelectorAll('a, button')].find((el) => el.textContent === text)!;

describe('right-click on a song', () => {
  it('opens the song menu at the pointer, from the artist name as well', () => {
    const event = rightClick(textIn('RESCENE'), 120, 90);
    expect(event.defaultPrevented).toBe(true);
    expect(menus()).toHaveLength(1);
    expect(menus()[0]!.getAttribute('aria-label')).toBe('With');
    expect(menus()[0]!.style.left).toBe('120px');
    expect(menus()[0]!.style.top).toBe('90px');
    expect(menus()[0]!.textContent).toContain('Play next');
  });

  it('acts on the song under the pointer and plays nothing by itself', () => {
    const playNext = vi.fn();
    const before = usePlayer.getState();
    usePlayer.setState({ playNext });
    rightClick(textIn('LOVE ATTACK'), 10, 10);
    expect(usePlayer.getState().queue).toBe(before.queue);
    const item = [...menus()[0]!.querySelectorAll('button')].find((b) => b.textContent === 'Play next')!;
    act(() => item.click());
    expect(playNext).toHaveBeenCalledTimes(1);
    expect(playNext.mock.calls[0]![0][0].videoId).toBe('b');
    usePlayer.setState({ playNext: before.playNext });
  });

  it('moves to a second right-click instead of opening twice', () => {
    rightClick(textIn('With'), 10, 10);
    rightClick(textIn('With'), 40, 50);
    expect(menus()).toHaveLength(1);
    expect(menus()[0]!.style.left).toBe('40px');
  });

  it('leaves the ⋯ button opening its own menu', () => {
    act(() => host.querySelector<HTMLButtonElement>('button[aria-haspopup="menu"]')!.click());
    expect(menus()).toHaveLength(1);
    expect(menus()[0]!.style.left).toBe('');
  });
});

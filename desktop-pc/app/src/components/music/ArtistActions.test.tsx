// @vitest-environment happy-dom
import { QueryClientProvider } from '@tanstack/react-query';
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

const api = vi.hoisted(() => ({ fetchArtist: vi.fn(), fetchArtistSongs: vi.fn(), setSubscribed: vi.fn() }));
vi.mock('@/data/music/api', () => new Proxy(api, { has: () => true, get: (t, k) => (k === 'then' ? undefined : ((t as Record<string | symbol, unknown>)[k] ??= vi.fn())) }));
const auth = vi.hoisted(() => ({ signedIn: true }));
vi.mock('@/extension/useYtAuth', () => ({ useYtAuth: () => ({ state: 'ready', auth }), ytAuthSnapshot: () => auth }));
vi.mock('@/extension/useExtension', () => ({ extensionQueryKey: ['extension'], useExtension: () => ({ state: 'present', extension: { info: { capabilities: ['yt'] } } }) }));

import { artistQuery, useArtist } from '@/data/music/queries';
import type { ArtistPage, Track } from '@/data/music/types';
import { queryClient } from '@/lib/queryClient';
import { usePlayer } from '@/state/player';
import { ArtistActions } from './ArtistActions';
import { playList } from './play';

(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;

const track = (n: number): Track => ({
  videoId: `v${n}`, title: `Song ${n}`, artists: [{ id: 'UC1', name: 'BABYMONSTER' }], album: null, durationSec: 180, explicit: false, thumbnail: null, index: null, plays: null,
});
const all = Array.from({ length: 40 }, (_, i) => track(i));
const artist: ArtistPage = {
  id: 'UC1', name: 'BABYMONSTER', description: null, heroImage: null, audience: null, topSongs: all.slice(0, 5), topSongsSeeAll: null, shelves: [],
  subscription: { channelId: 'UCreal', subscribed: false },
};
const source = { title: 'BABYMONSTER: Top Songs', type: 'artist' as const, id: 'UC1' };

let host: HTMLDivElement;
let root: Root;
let answer: (songs: Track[]) => void;

function Page() {
  const { data } = useArtist('UC1');
  return data ? <ArtistActions artist={data} source={source} /> : null;
}
beforeEach(async () => {
  auth.signedIn = true;
  vi.clearAllMocks();
  queryClient.clear();
  queryClient.setQueryData(artistQuery('UC1').queryKey, artist);
  api.fetchArtistSongs.mockReturnValue(new Promise<Track[]>((r) => (answer = r)));
  usePlayer.setState({ queue: [], index: -1, nowPlaying: null, status: 'idle', shuffle: false, repeat: 'off', autoplay: false });
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  await act(async () => root.render(<QueryClientProvider client={queryClient}><Page /></QueryClientProvider>));
});
afterEach(() => {
  act(() => root.unmount());
  host.remove();
});

const button = (label: string) => host.querySelector<HTMLButtonElement>(`button[aria-label="${label}"]`)!;
const click = (label: string) => act(async () => (button(label).click(), await new Promise((r) => setTimeout(r, 5))));
const queued = () => usePlayer.getState().queue.map((e) => e.track.videoId);
const settle = (songs: Track[]) => act(async () => (answer(songs), await new Promise((r) => setTimeout(r, 5))));

describe('artist header buttons', () => {
  it('plays at once, then every song in order, with a shuffle left on turned off', async () => {
    usePlayer.setState({ shuffle: true });
    await click('Play BABYMONSTER');
    expect(usePlayer.getState().shuffle).toBe(false);
    expect(queued()).toEqual(['v0', 'v1', 'v2', 'v3', 'v4']);
    await settle(all);
    expect(queued()).toEqual(all.map((t) => t.videoId));
    expect(usePlayer.getState().queue.every((e) => e.tier === 'context')).toBe(true);
  });

  it('shuffles every song, each once', async () => {
    await click('Shuffle');
    expect(usePlayer.getState().shuffle).toBe(true);
    await settle(all);
    expect([...queued()].sort()).toEqual(all.map((t) => t.videoId).sort());
  });

  it('carries on from a song picked in Top Songs', async () => {
    act(() => playList(artist.topSongs, 2, { source }));
    await settle(all);
    expect(usePlayer.getState().queue[usePlayer.getState().index]!.track.videoId).toBe('v2');
    expect(queued().slice(-35)).toEqual(all.slice(5).map((t) => t.videoId));
  });

  it('adds nothing once something else is playing', async () => {
    await click('Play BABYMONSTER');
    act(() => playList([track(90)], 0, { source: { title: 'Album', type: 'album', id: 'MPREb_1' } }));
    await settle(all);
    expect(queued()).toEqual(['v90']);
  });

  it('subscribes at once and puts it back when YouTube refuses', async () => {
    api.setSubscribed.mockResolvedValueOnce(undefined);
    await click('Subscribe');
    expect(api.setSubscribed).toHaveBeenCalledWith('UCreal', true);
    expect(button('Unsubscribe').getAttribute('aria-pressed')).toBe('true');
    api.setSubscribed.mockRejectedValueOnce(new Error('no'));
    await click('Unsubscribe');
    expect(api.setSubscribed).toHaveBeenLastCalledWith('UCreal', false);
    expect(button('Unsubscribe').getAttribute('aria-pressed')).toBe('true');
  });

  it('dims Subscribe for a guest', async () => {
    auth.signedIn = false;
    await act(async () => root.render(<QueryClientProvider client={queryClient}><Page key="guest" /></QueryClientProvider>));
    expect(button('Subscribe').disabled).toBe(true);
    expect(button('Shuffle').disabled).toBe(false);
  });
});

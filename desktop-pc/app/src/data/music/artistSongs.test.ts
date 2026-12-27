import { beforeEach, describe, expect, it, vi } from 'vitest';

const client = vi.hoisted(() => ({ music: { search: vi.fn(), getPlaylist: vi.fn() }, actions: { execute: vi.fn() } }));
vi.mock('@/playback/youtube/innertube', () => ({
  getInnertube: async () => client,
  getMusicClient: async () => client,
  getSignedInnertube: async () => client,
}));
// Rows are handed over ready-made: what's tested is which are kept and in what order.
vi.mock('./mappers', async (original) => ({
  ...(await original<typeof import('./mappers')>()),
  mapPlaylistTracks: (rows: unknown[]) => rows,
  mapPlaylist: (id: string, p: { items: unknown[] }) => ({ id, tracks: p.items }),
}));

import { fetchArtistSongs, setSubscribed } from './api';
import type { ArtistPage, Track } from './types';

const song = (videoId: string, title: string, artist = 'BABYMONSTER', id: string | null = 'UC1', extra: Partial<Track> = {}): Track => ({
  videoId, title, artists: [{ name: artist, id }], album: null, durationSec: 180, explicit: false, thumbnail: null, index: null, plays: null, ...extra,
});
const page = (over: Partial<ArtistPage> = {}): ArtistPage => ({
  id: 'UC1', name: 'BABYMONSTER', description: null, heroImage: null, audience: null,
  topSongs: [song('a', 'SHEESH')], topSongsSeeAll: { browseId: 'VLall', params: null }, shelves: [], ...over,
});
const results = (rows: Track[], next?: unknown) => ({
  songs: { contents: rows }, contents: { contents: rows }, has_continuation: !!next, getContinuation: async () => next,
});
const ids = (tracks: Track[]) => tracks.map((t) => t.videoId);

beforeEach(() => {
  vi.clearAllMocks();
  client.music.getPlaylist.mockResolvedValue({
    items: [song('a', 'SHEESH'), song('b', 'DRIP')],
    has_continuation: true,
    getContinuation: async () => ({ items: [song('c', 'WILD')], has_continuation: false }),
  });
  client.music.search.mockResolvedValue(results([]));
});

describe('fetchArtistSongs', () => {
  it('reads every page of the list in order, then what search adds', async () => {
    client.music.search.mockResolvedValue(
      results([song('b2', 'DRIP'), song('d', 'Ghost', 'babymonster', null), song('x', 'Other', 'Somebody', 'UC9')],
        results([song('v', 'Live', 'BABYMONSTER', 'UC1', { video: true }), song('e', 'Stuck In The Middle')])),
    );
    expect(ids(await fetchArtistSongs(page()))).toEqual(['a', 'b', 'c', 'd', 'e']);
  });

  it('keeps the list when search fails, and the page’s own songs when there is no list', async () => {
    client.music.search.mockRejectedValue(new Error('offline'));
    expect(ids(await fetchArtistSongs(page()))).toEqual(['a', 'b', 'c']);
    expect(ids(await fetchArtistSongs(page({ topSongsSeeAll: null })))).toEqual(['a']);
  });

  it('fails, to be tried again, rather than pass a cut-short list off as whole', async () => {
    client.music.getPlaylist.mockResolvedValue({ items: [song('a', 'SHEESH')], has_continuation: true, getContinuation: async () => Promise.reject(new Error('HTTP 500')) });
    await expect(fetchArtistSongs(page())).rejects.toThrow('HTTP 500');
  });
});

describe('setSubscribed', () => {
  it('writes to the channel, and treats an error body as a refusal', async () => {
    client.actions.execute.mockResolvedValue({ data: {} });
    await setSubscribed('UC1', true);
    expect(client.actions.execute).toHaveBeenLastCalledWith('/subscription/subscribe', { channelIds: ['UC1'], client: 'YTMUSIC' });
    await setSubscribed('UC1', false);
    expect(client.actions.execute.mock.lastCall![0]).toBe('/subscription/unsubscribe');
    client.actions.execute.mockResolvedValue({ data: { error: { code: 403 } } });
    await expect(setSubscribed('UC1', true)).rejects.toThrow();
  });
});

import { artistSongsQuery, drainPlaylist, playlistCachedTracks } from '@/data/music/queries';
import type { ArtistRef, MusicItem, Track } from '@/data/music/types';
import type { QueueSource } from '@/playback/queue/timeline';
import { queryClient } from '@/lib/queryClient';
import { withoutRecordings } from '@/playback/queue/builder';
import { usePlayer } from '@/state/player';

let playlistFillToken = 0;

function isQueueHoldingSource(source: QueueSource): boolean {
  const { queue, index } = usePlayer.getState();
  if (index < 0) return false;
  return queue.slice(index).some((e) => e.tier === 'context' && e.source?.type === source.type && e.source?.id === source.id);
}

function keepPlaylistQueueFilled(context: ListContext, tracks: Track[], ordered: boolean): void {
  const { source } = context;
  if (source.type !== 'playlist' || !source.id || source.id.startsWith('spotify:')) return;
  const cached = playlistCachedTracks(source.id);
  // Skip when playing a search-filtered subset so unrequested tracks don't inject into the filtered queue.
  if (!cached.length || tracks.length < cached.length) return;
  // Skip when the list is sorted: the later pages come in the playlist's own order and would
  // land after the sorted part unsorted. (Shuffle reorders the queue anyway, so it's exempt.)
  if (ordered && cached.some((t, i) => tracks[i]?.videoId !== t.videoId)) return;

  const playlistId = source.id;
  const token = ++playlistFillToken;
  let fedCount = cached.length;
  void drainPlaylist(playlistId, {
    shouldContinue: () => token === playlistFillToken && isQueueHoldingSource(source),
    onUpdate: (allTracks) => {
      if (token !== playlistFillToken || allTracks.length <= fedCount) return;
      const fresh = allTracks.slice(fedCount);
      fedCount = allTracks.length;
      usePlayer.getState().appendContextTracks(prepareTracks(fresh, context), source);
    },
  });
}

/**
 * An artist starts from the few songs their page opens with; the rest of theirs
 * is read behind it and goes in after, in order, as on the phone (ArtistSongs.kt).
 * Dropped once something else is played.
 */
function keepArtistQueueFilled(context: ListContext, started: Track[]): void {
  const { source } = context;
  if (source.type !== 'artist' || !source.id) return;
  const token = ++playlistFillToken;
  queryClient
    .fetchQuery(artistSongsQuery(source.id))
    .then((all) => {
      if (token !== playlistFillToken || !isQueueHoldingSource(source)) return;
      const rest = withoutRecordings(all, started).filter((t) => !t.unavailable);
      usePlayer.getState().appendContextTracks(prepareTracks(rest, context), source);
    })
    .catch(() => {
      // The songs already queued still play; the next Play reads the list again.
    });
}

/** A shelf or search item as a queue track. */
export function toTrack(item: Track | MusicItem, fallbackArtwork?: string | null): Track {
  if ('videoId' in item) return item.thumbnail || !fallbackArtwork ? item : { ...item, thumbnail: fallbackArtwork };
  return {
    videoId: item.id,
    title: item.title,
    artists: item.artists,
    album: item.album,
    durationSec: item.durationSec,
    explicit: item.explicit,
    thumbnail: item.thumbnail ?? fallbackArtwork ?? null,
    index: null,
    plays: null,
    video: item.kind === 'video' || item.wide,
  };
}

/** One song on its own (Search, Home, a shelf): the queue is that song, then AutoPlay. */
export function playTrack(item: Track | MusicItem, fallbackArtwork?: string | null, source?: QueueSource) {
  const track = toTrack(item, fallbackArtwork);
  usePlayer.getState().playTrack(track, source ?? { title: track.title, type: 'other' });
}

export interface ListContext {
  source: QueueSource;
  /** Album artwork, for tracks that have none of their own. */
  fallbackArtwork?: string | null | undefined;
  /** The album's artists, for tracks credited to nobody. */
  fallbackArtists?: ArtistRef[] | undefined;
}

export function prepareTrack(
  t: Track,
  { fallbackArtwork, fallbackArtists, source }: Partial<Pick<ListContext, 'fallbackArtwork' | 'fallbackArtists' | 'source'>>,
): Track {
  let track = toTrack(t, fallbackArtwork);
  if (!track.artists.length && fallbackArtists?.length) {
    track = { ...track, artists: fallbackArtists };
  }
  if (!track.album && source?.type === 'album' && source.id) {
    track = { ...track, album: { id: source.id, name: source.title } };
  }
  return track;
}

export function prepareTracks(
  tracks: Track[],
  context: Partial<Pick<ListContext, 'fallbackArtwork' | 'fallbackArtists' | 'source'>>,
): Track[] {
  return tracks.map((t) => prepareTrack(t, context));
}

/** An album, playlist or list of songs, from [startIndex]: the list becomes the queue's context. */
export function playList(tracks: Track[], startIndex: number, context: ListContext) {
  usePlayer.getState().playTracks(prepareTracks(tracks, context), startIndex, context.source);
  keepPlaylistQueueFilled(context, tracks, true);
  keepArtistQueueFilled(context, tracks);
}

/** Play on an artist: their songs in order, so a shuffle left on goes off first (the phone's onPlay). */
export function playInOrder(tracks: Track[], context: ListContext) {
  if (!tracks.length) return;
  const player = usePlayer.getState();
  if (player.shuffle) player.toggleShuffle();
  playList(tracks, 0, context);
}

/** The header's Shuffle: shuffle on, and the list from a random track (avoiding repeating the playing track). */
export function shuffleList(tracks: Track[], context: ListContext) {
  if (!tracks.length) return;
  const player = usePlayer.getState();
  if (!player.shuffle) player.toggleShuffle();
  const playingId = player.nowPlaying?.videoId ?? null;
  const otherIndices =
    tracks.length > 1 && playingId
      ? tracks.map((t, i) => (t.videoId !== playingId ? i : -1)).filter((i) => i >= 0)
      : [];
  const startIndex = otherIndices.length
    ? otherIndices[Math.floor(Math.random() * otherIndices.length)]!
    : Math.floor(Math.random() * tracks.length);
  player.playTracks(prepareTracks(tracks, context), startIndex, context.source);
  keepPlaylistQueueFilled(context, tracks, false);
  keepArtistQueueFilled(context, tracks);
}

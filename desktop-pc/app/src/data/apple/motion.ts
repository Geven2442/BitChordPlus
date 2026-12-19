/**
 * Apple Music's motion artwork, read and matched (no network here, so it can
 * be tested on its own). A port of the phone's AppleMusicCanvas.kt: the
 * animated sleeves Apple shows on album pages, `editorialVideo` on the
 * catalogue API. A free-text search returns a plausible wrong album for almost
 * any query, so hits are scored rather than trusted: the artist is a gate,
 * compilations and playlists are dropped, and anything under the bar is
 * skipped even when it's the only hit. A wrong clip is worse than none.
 */

import { obj, str, type Json } from './artistPage';

/** An HLS playlist: the square rendition first, the next one as the retry. */
export interface AppleMotion {
  url: string;
  fallbackUrl: string | null;
}

export type MotionQuality = 'auto' | 'high' | 'low';
export type ConnectionTier = 'high' | 'medium' | 'low';

export interface NetworkConnectionLike {
  saveData?: boolean;
  effectiveType?: string;
  downlink?: number;
  type?: string;
}

export interface MotionLevelLike {
  width?: number;
  height?: number;
  bitrate?: number;
}

/** Classifies connection speed into high / medium / low for Auto artwork quality. */
export function connectionSpeedTier(conn: NetworkConnectionLike | null | undefined): ConnectionTier {
  if (!conn) return 'high';
  if (conn.saveData) return 'low';
  if (conn.effectiveType === 'slow-2g' || conn.effectiveType === '2g') return 'low';
  if (typeof conn.downlink === 'number' && Number.isFinite(conn.downlink) && conn.downlink > 0) {
    if (conn.downlink < 1.5) return 'low';
    if (conn.downlink < 5) return 'medium';
    return 'high';
  }
  if (conn.effectiveType === '3g') return 'medium';
  return 'high';
}

/** Returns HLS level indices sorted from lowest quality (index 0) to highest quality (last). */
export function rankedLevelIndices(levels: readonly MotionLevelLike[]): number[] {
  return levels
    .map((level, index) => ({
      index,
      pixels: (level.width ?? 0) * (level.height ?? 0),
      bitrate: level.bitrate ?? 0,
    }))
    .sort((a, b) => a.pixels - b.pixels || a.bitrate - b.bitrate)
    .map((entry) => entry.index);
}

/**
 * Resolves HLS rendition selection for a requested animated artwork quality:
 * - `high`: locks to the highest rendition and falls back downward if unavailable.
 * - `low`: locks to the lowest rendition.
 * - `auto`: starts at highest when connection speed is high; adapts down for slower connections.
 */
export function resolveMotionLevelPlan(
  levels: readonly MotionLevelLike[],
  quality: MotionQuality,
  tier: ConnectionTier,
): { startLevel: number; lockedLevel: number; autoLevelCapping: number; ordered: number[] } {
  const ordered = rankedLevelIndices(levels);
  if (ordered.length === 0) {
    return { startLevel: -1, lockedLevel: -1, autoLevelCapping: -1, ordered };
  }
  const low = ordered[0]!;
  const mid = ordered[Math.floor((ordered.length - 1) / 2)]!;
  const high = ordered[ordered.length - 1]!;

  if (quality === 'high') {
    return { startLevel: high, lockedLevel: high, autoLevelCapping: -1, ordered };
  }
  if (quality === 'low') {
    return { startLevel: low, lockedLevel: low, autoLevelCapping: low, ordered };
  }
  if (tier === 'high') {
    return { startLevel: high, lockedLevel: -1, autoLevelCapping: -1, ordered };
  }
  if (tier === 'medium') {
    return { startLevel: mid, lockedLevel: -1, autoLevelCapping: mid, ordered };
  }
  return { startLevel: low, lockedLevel: low, autoLevelCapping: low, ordered };
}

export type MotionLayout = 'cover' | 'apple-hero';

export interface MotionPlacement {
  naturalAspect: number;
  objectFit: 'contain' | 'cover';
  objectPosition: string;
  preserveCenteredBox: boolean;
}

/**
 * Computes aspect-preserving sizing and focal positioning for animated artwork.
 * - Uses `contain` when natural and container aspect ratios match closely.
 * - Uses artwork-specific focal positioning when cropping is needed.
 * - Preserves an un-stretched centered box when square/portrait motion renders inside a wide artist hero.
 */
export function resolveMotionPlacement({
  videoWidth,
  videoHeight,
  containerWidth,
  containerHeight,
  layout = 'cover',
  focalPoint,
}: {
  videoWidth: number;
  videoHeight: number;
  containerWidth: number;
  containerHeight: number;
  layout?: MotionLayout;
  focalPoint?: string;
}): MotionPlacement | null {
  if (videoWidth <= 0 || videoHeight <= 0) return null;
  const naturalAspect = videoWidth / videoHeight;
  const containerAspect = containerWidth > 0 && containerHeight > 0 ? containerWidth / containerHeight : naturalAspect;

  if (layout === 'apple-hero') {
    if (naturalAspect < 1.35) {
      return {
        naturalAspect,
        objectFit: 'contain',
        objectPosition: focalPoint ?? '50% 20%',
        preserveCenteredBox: true,
      };
    }
    const aspectDelta = Math.abs(naturalAspect - containerAspect);
    return {
      naturalAspect,
      objectFit: aspectDelta <= 0.04 ? 'contain' : 'cover',
      objectPosition: focalPoint ?? (containerAspect > naturalAspect ? '50% 22%' : '50% 50%'),
      preserveCenteredBox: false,
    };
  }

  const aspectDelta = Math.abs(naturalAspect - containerAspect);
  if (aspectDelta <= 0.06) {
    return {
      naturalAspect,
      objectFit: 'contain',
      objectPosition: focalPoint ?? '50% 50%',
      preserveCenteredBox: false,
    };
  }
  return {
    naturalAspect,
    objectFit: 'cover',
    objectPosition: focalPoint ?? (naturalAspect < containerAspect ? '50% 24%' : '50% 50%'),
    preserveCenteredBox: false,
  };
}

/**
 * The floor a hit has to clear. An exact artist and an exact title alone reach
 * 25, so this only admits a result that matched on both, or one that matched
 * the artist plus a fuzzy title and the right album.
 */
export const MIN_SCORE = 12;

const EDITION_WORDS = ['deluxe', 'expanded', 'remastered', 'remix', 'version', 'edit', 'mix', 'bonus'];

/**
 * Editorial playlists and radio mixes have motion artwork of their own, and
 * Apple returns them alongside albums. Theirs belongs to the playlist, not the
 * track.
 */
const COMPILATION_MARKERS = ['playlist', 'set list', 'essentials', 'dj mix', 'mixed', 'apple music', "today's hits", 'session'];

export function isCompilation(name: string): boolean {
  const lower = name.toLowerCase();
  return COMPILATION_MARKERS.some((m) => lower.includes(m));
}

/**
 * Case, accents and punctuation all differ between YouTube Music and Apple for
 * the same release; fold all three away before comparing (normalizeForMatch).
 */
export function normalizeForMatch(text: string): string {
  return text
    .normalize('NFD')
    .replace(/\p{M}+/gu, '')
    .toLowerCase()
    .replace(/[^\p{L}\p{N}\s]/gu, ' ')
    .replace(/\s+/g, ' ')
    .trim();
}

/**
 * Folding for clip matching that keeps every script's letters and folds full/half width (NFKC),
 * like the phone's canvasKey. An empty key never matches anything.
 */
export function canvasKey(text: string): string {
  return text
    .normalize('NFKC')
    .normalize('NFD')
    .replace(/\p{M}+/gu, '')
    .normalize('NFC')
    .toLowerCase()
    .replace(/[^\p{L}\p{N}\s]/gu, ' ')
    .replace(/\s+/g, ' ')
    .trim();
}

/** Apple names every EP "<name> - EP" and every single "<name> - Single"; other stores leave the label off. */
const RELEASE_TYPE_SUFFIX = /(?:\s*[-\u2013\u2014]\s*|\s*[(\[]\s*)(?:ep|single|lp|mini album)\s*[)\]]?\s*$/i;
export const withoutReleaseType = (text: string): string => text.trim().replace(RELEASE_TYPE_SUFFIX, '');

/** A trailing edition tag taken off: "(Deluxe)", "(Taylor's Version)", "[Expanded]" ... */
const EDITION_SUFFIX =
  /\s*[(\[\-\u2013\u2014]\s*(?:[^()[\]]*\b(?:version|deluxe|edition|remaster(?:ed)?|expanded|anniversary|bonus|special|explicit|clean|mono|stereo)\b[^()[\]]*)\s*[)\]]?\s*$/i;
export const withoutEdition = (text: string): string => text.trim().replace(EDITION_SUFFIX, '').trim() || text;

/** Equal canvas keys, or equal Latin-only keys when one side is written in Latin letters only. */
export function sameName(a: string, b: string): boolean {
  const ka = canvasKey(a);
  const kb = canvasKey(b);
  if (!ka || !kb) return false;
  if (ka === kb) return true;
  const la = normalizeForMatch(a);
  const lb = normalizeForMatch(b);
  return (ka === la || kb === lb) && la !== '' && la === lb;
}

export const sameRelease = (a: string, b: string): boolean => sameName(withoutReleaseType(a), withoutReleaseType(b));

const ARTIST_SEPARATORS = /(?:\s*,\s*|\s*&\s*|\s+×\s+|\s+x\s+|\bfeat\.?\b|\bft\.?\b|\bfeaturing\b|\bwith\b)/i;

/** One credit line into its artists: every service picks its own separator (splitArtists). */
export function splitArtists(raw: string): string[] {
  return raw.split(ARTIST_SEPARATORS).map(canvasKey).filter(Boolean);
}

/**
 * Whether a found clip belongs to what was asked (CanvasArtwork.matches): title
 * and artists exact once folded; the album only when both sides know it.
 */
export function matches(
  found: { title: string | null; artist: string | null; album: string | null },
  wantTitle: string,
  wantArtist: string,
  wantAlbum: string | null,
): boolean {
  // A store often adds an edition tag the other side lacks, so a title differing only by one is the same song.
  const titleOk =
    found.title === null ||
    !wantTitle.trim() ||
    sameName(found.title, wantTitle) ||
    sameName(withoutEdition(found.title), withoutEdition(wantTitle));
  const wanted = splitArtists(wantArtist);
  const ours = splitArtists(found.artist ?? '');
  const artistOk =
    found.artist === null ||
    !wantArtist.trim() ||
    (wanted.length > 0 && ours.length > 0 && wanted.every((w) => ours.some((o) => sameName(o, w))));
  // Apple's "<name> - EP" / "- Single" against the plain name, and edition tags, must not turn a clip away.
  const albumOk =
    !found.album?.trim() ||
    !wantAlbum?.trim() ||
    sameRelease(found.album, wantAlbum) ||
    sameRelease(withoutEdition(found.album), withoutEdition(wantAlbum));
  return titleOk && artistOk && albumOk;
}

/**
 * How well a search hit lines up with what's wanted, or null to reject it.
 * Artist is a gate rather than a score: a clip credited to someone else is
 * never the right one, however well the title reads.
 */
export function score(hit: Json, title: string, artist: string, album: string | null, albumIsSelf = false): number | null {
  const attributes = obj(hit.attributes);
  if (!attributes) return null;
  const hitName = str(attributes.name);
  const hitArtist = str(attributes.artistName);
  // An album result has no `albumName` of its own: it is the album.
  const hitAlbum = albumIsSelf ? hitName : str(attributes.albumName);

  if (isCompilation(hitName) || isCompilation(hitAlbum)) return null;

  const wanted = splitArtists(artist);
  const credited = splitArtists(hitArtist);
  if (!wanted.length || !credited.length) return null;
  if (!wanted.every((want) => credited.some((c) => sameName(c, want)))) return null;

  let total = 10;
  const wantTitle = canvasKey(albumIsSelf ? withoutReleaseType(title) : title);
  const hitTitle = canvasKey(albumIsSelf ? withoutReleaseType(hitName) : hitName);
  const sameTitle = albumIsSelf ? sameRelease(hitName, title) : sameName(hitName, title);
  if (sameTitle) total += 15;
  // Never on an empty key: '' is contained in everything.
  else if (wantTitle && hitTitle && (hitTitle.includes(wantTitle) || wantTitle.includes(hitTitle))) total += 7;
  // Same artist, different song: exactly the mismatch that has to be kept out.
  else total -= 10;

  if (album && hitAlbum) {
    const wantAlbum = canvasKey(withoutReleaseType(album));
    const gotAlbum = canvasKey(withoutReleaseType(hitAlbum));
    if (sameRelease(hitAlbum, album)) total += 20;
    else if (wantAlbum && gotAlbum && (gotAlbum.includes(wantAlbum) || wantAlbum.includes(gotAlbum))) total += 10;
  }

  // A "(Deluxe)" or "(Remastered)" on one side only is a different master, and often a different clip.
  for (const word of EDITION_WORDS) {
    const inWanted = title.toLowerCase().includes(word);
    const inHit = hitName.toLowerCase().includes(word);
    if (inWanted && inHit) total += 5;
    else if (inHit) total -= 3;
  }
  return total;
}

/** [hits] that clear the bar, best first. */
export function ranked(hits: Json[], title: string, artist: string, album: string | null, albumIsSelf = false): Json[] {
  return hits
    .map((hit) => ({ hit, score: score(hit, title, artist, album, albumIsSelf) }))
    .filter((r): r is { hit: Json; score: number } => r.score !== null && r.score >= MIN_SCORE)
    .sort((a, b) => b.score - a.score)
    .map((r) => r.hit);
}

/**
 * The square rendition first: it fills a square sleeve without cropping. The
 * tall one is the same clip framed for a phone and only worth having as the
 * retry.
 */
export function motionUrls(video: unknown): AppleMotion | null {
  const v = obj(video);
  if (!v) return null;
  const link = (key: string): string | null => {
    const asset = obj(v[key]);
    return (asset && (str(asset.video) || str(asset.videoUrl) || str(asset.hlsUrl) || str(asset.url))) || null;
  };
  const square = link('motionDetailSquare') ?? link('motionSquareVideo1x1');
  const raw = link('motionDetailRaw');
  const tall = link('motionDetailTall') ?? link('motionTallVideo3x4');
  const url = square ?? raw ?? tall;
  if (!url) return null;
  return { url, fallbackUrl: [square, raw, tall].find((u) => u && u !== url) ?? null };
}

/** The album a song hit sits on: its relationship, else the id at the end of its web URL. */
export function albumIdOf(song: Json): string | null {
  const related = obj((obj(obj(song.relationships)?.albums)?.data as Json[] | undefined)?.[0]);
  const id = str(related?.id);
  if (id) return id.startsWith('pl.') ? null : id;
  const url = str(obj(song.attributes)?.url);
  const tail = url.split('/album/')[1]?.split('?')[0]?.split('/').pop() ?? '';
  return /^\d+$/.test(tail) ? tail : null;
}

/** The search term: everything known, so an artist alone doesn't pull in their whole discography. */
export function songTerm(title: string, artist: string, album: string | null): string {
  let term = title.toLowerCase().includes(artist.toLowerCase()) ? '' : `${artist} `;
  term += title;
  if (album && !title.toLowerCase().includes(album.toLowerCase())) term += ` ${album}`;
  return term;
}

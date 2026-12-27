import type { CSSProperties } from 'react';
import { PlayIcon, ShuffleIcon, StarFilledIcon, StarIcon } from '@/components/icons/Transport';
import { useSetSubscribed, useSignedIn } from '@/data/music/queries';
import type { ArtistPage } from '@/data/music/types';
import type { QueueSource } from '@/playback/queue/timeline';
import { toast } from '@/state/toast';
import { playInOrder, shuffleList } from './play';

/** Shuffle and Subscribe either side of Play: a light veil with a hairline edge, the phone's CircleIconButton. */
const sideButton =
  'grid size-11 flex-none place-items-center rounded-full bg-[color-mix(in_srgb,var(--systemPrimary)_12%,transparent)] text-primary ring-1 ring-[color-mix(in_srgb,var(--systemPrimary)_16%,transparent)] transition-[background-color,scale] duration-150 [backdrop-filter:blur(20px)] enabled:hover:scale-[1.04] enabled:hover:bg-[color-mix(in_srgb,var(--systemPrimary)_20%,transparent)] disabled:opacity-40';

/**
 * The artist header's buttons, the phone's artist ActionRow: Shuffle, Play and
 * Subscribe. Play is every song of theirs in order and Shuffle all of them
 * mixed: both start from the songs on the page and read the rest in behind.
 */
export function ArtistActions({ artist, source, playStyle }: { artist: ArtistPage; source: QueueSource; playStyle?: CSSProperties }) {
  const signedIn = useSignedIn();
  const setSubscribed = useSetSubscribed(artist.id);
  const subscription = signedIn ? (artist.subscription ?? null) : null;
  const subscribed = subscription?.subscribed ?? false;
  const subscribeLabel = subscribed ? 'Unsubscribe' : 'Subscribe';
  const empty = !artist.topSongs.length;

  return (
    <div className="mt-2.5 flex items-center justify-center gap-5">
      <button type="button" className={sideButton} aria-label="Shuffle" title="Shuffle" disabled={empty} onClick={() => shuffleList(artist.topSongs, { source })}>
        <ShuffleIcon size={30} />
      </button>
      <button
        type="button"
        // The 56px key-colour play button.
        className="grid size-14 place-items-center rounded-full bg-(--play-fill,var(--keyColorBG)) text-(--play-glyph,#fff) shadow-[0_2px_6px_-4px_#0006,inset_0_0_2px_#ffffff1a] disabled:opacity-40 enabled:hover:scale-[1.04]"
        style={playStyle}
        aria-label={`Play ${artist.name}`}
        disabled={empty}
        onClick={() => playInOrder(artist.topSongs, { source })}
      >
        <PlayIcon size={26} />
      </button>
      {/* Dimmed rather than dropped for a guest, so the row keeps its shape, as on the phone. */}
      <button
        type="button"
        className={sideButton}
        aria-label={subscribeLabel}
        aria-pressed={subscribed}
        title={signedIn ? subscribeLabel : 'Sign in to subscribe'}
        disabled={!subscription || setSubscribed.isPending}
        onClick={() =>
          subscription &&
          setSubscribed.mutate(
            { channelId: subscription.channelId, subscribed: !subscribed },
            { onError: () => toast('Couldn’t update your subscription') },
          )
        }
      >
        {subscribed ? <StarFilledIcon size={20} /> : <StarIcon size={20} />}
      </button>
    </div>
  );
}

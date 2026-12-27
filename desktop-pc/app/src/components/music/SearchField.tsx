import { History, Search, X } from 'lucide-react';
import { useCallback, useEffect, useId, useRef, useState } from 'react';
import { useNavigate } from 'react-router';
import { useSuggestions } from '@/data/music/queries';
import type { MusicItem } from '@/data/music/types';
import { searchHistoryKey, useSearchHistory } from '@/state/searchHistory';
import { Artwork } from './Artwork';
import { hrefFor } from './links';
import { playTrack, toTrack } from './play';
import { TrackMenu, trackMenuArea } from './TrackMenu';

type Option = { kind: 'query'; text: string; typed: string; rest: string } | { kind: 'item'; item: MusicItem };

/**
 * The centred search field and its suggestions (report §6): a pill field, and
 * a glass dropdown of completions, then artist, album and song suggestions.
 * While the field is empty the dropdown holds the recent searches instead.
 * Arrow keys move through it; Enter picks; Delete forgets a recent search; Escape closes.
 */
export function SearchField({ initial, onSearch }: { initial: string; onSearch: (query: string) => void }) {
  const [value, setValue] = useState(initial);
  const [open, setOpen] = useState(false);
  const [active, setActive] = useState(-1);
  const input = useRef<HTMLInputElement>(null);
  const listId = useId();
  const navigate = useNavigate();
  const suggestions = useSuggestions(open ? value : '');
  // A suggestion's track menu takes focus when it opens (Menu focuses its
  // first item), which would otherwise read as the field blurring and close
  // the dropdown under the open menu. While a menu is open the blur close is
  // held off; when the menu closes, its pick is done, so the dropdown
  // closes with it.
  const menuOpen = useRef(false);
  const onMenuOpenChange = useCallback((isOpen: boolean) => {
    const wasOpen = menuOpen.current;
    menuOpen.current = isOpen;
    if (!isOpen && wasOpen) setOpen(false);
  }, []);

  useEffect(() => setValue(initial), [initial]);

  const history = useSearchHistory();
  const recent = value.trim().length === 0;
  const options: Option[] = recent
    ? history.entries.map((e) => (e.kind === 'query' ? { kind: 'query', text: e.text, typed: e.text, rest: '' } : e))
    : [
        ...(suggestions.data?.queries ?? []).map((q) => ({ kind: 'query' as const, ...q })),
        ...(suggestions.data?.items ?? []).map((item) => ({ kind: 'item' as const, item })),
      ];
  const showList = open && options.length > 0;

  const search = (text: string) => {
    history.record({ kind: 'query', text });
    onSearch(text);
  };
  const forget = (option: Option) => {
    history.remove(searchHistoryKey(option));
    setActive(-1);
  };

  const pick = (option: Option | undefined) => {
    if (menuOpen.current) return;
    setOpen(false);
    setActive(-1);
    if (!option) return search(value.trim());
    if (option.kind === 'query') {
      setValue(option.text);
      return search(option.text);
    }
    // A recent item opened again keeps its place, as on the phone.
    if (!recent) history.record(option);
    const href = hrefFor(option.item);
    if (href) navigate(href);
    else playTrack(option.item);
  };

  return (
    <div className="relative w-[min(492px,100%)]">
      <form
        className="relative flex items-center"
        role="search"
        onSubmit={(e) => {
          e.preventDefault();
          pick(showList && active >= 0 ? options[active] : undefined);
        }}
      >
        <Search size={15} strokeWidth={2.4} className="pointer-events-none absolute left-2.5 text-secondary" aria-hidden="true" />
        <input
          ref={input}
          className="h-[38px] w-full rounded-pill border border-search-border bg-page pt-1.5 pr-[30px] pb-[5px] pl-7 type-body text-primary placeholder:text-tertiary [&::-webkit-search-cancel-button]:hidden"
          type="search"
          value={value}
          placeholder="Artists, Songs, Lyrics, and More"
          aria-label="Search"
          role="combobox"
          aria-expanded={showList}
          aria-controls={listId}
          aria-activedescendant={active >= 0 ? `${listId}-${active}` : undefined}
          autoComplete="off"
          spellCheck={false}
          onChange={(e) => {
            setValue(e.target.value);
            setOpen(true);
            setActive(-1);
          }}
          onFocus={() => setOpen(true)}
          // Still focused after a search or Escape: a click brings the recent searches back.
          onClick={() => recent && setOpen(true)}
          onBlur={() => setTimeout(() => { if (!menuOpen.current) setOpen(false); }, 120)}
          onKeyDown={(e) => {
            if (e.key === 'ArrowDown') {
              e.preventDefault();
              setOpen(true);
              setActive((i) => Math.min(i + 1, options.length - 1));
            } else if (e.key === 'ArrowUp') {
              e.preventDefault();
              setActive((i) => Math.max(i - 1, -1));
            } else if (e.key === 'Delete' && recent && showList && options[active]) {
              e.preventDefault();
              forget(options[active]);
            } else if (e.key === 'Escape') {
              setOpen(false);
              setActive(-1);
            }
          }}
        />
        {value && (
          <button
            type="button"
            className="absolute right-[9px] grid size-4 place-items-center rounded-full bg-tertiary text-page"
            aria-label="Clear"
            // Keeps the field focused, so its blur doesn't close the recent searches this opens.
            onMouseDown={(e) => e.preventDefault()}
            onClick={() => {
              setValue('');
              setActive(-1);
              setOpen(true);
              input.current?.focus();
            }}
          >
            <X size={12} strokeWidth={3} />
          </button>
        )}
      </form>
      {showList && (
        // The dropdown: 302px of glass, 3px under the field.
        <ul
          id={listId}
          className="absolute top-[calc(100%+3px)] left-0 z-(--z-contextual-menus) max-h-[min(700px,70vh)] w-[302px] overflow-y-auto rounded-[9px] border border-[#00000033] bg-thick-material py-1.5 shadow-[inset_0_0_0_1px_#ffffff33,0_8px_40px_#0000008c] [backdrop-filter:blur(60px)_saturate(2.2)]"
          role="listbox"
          aria-label={recent ? 'Recent Searches' : undefined}
        >
          {recent && (
            <li role="presentation" className="flex items-center justify-between px-2.5 pt-0.5 pb-1.5" onMouseDown={(e) => e.preventDefault()}>
              <span className="type-callout-emphasized text-secondary">Recent Searches</span>
              <button type="button" className="rounded-[4px] px-1 type-callout text-key hover:underline" onClick={history.clear}>
                Clear All
              </button>
            </li>
          )}
          {options.map((option, i) => {
            const item = option.kind === 'item' ? option.item : null;
            const playable = item !== null && (item.kind === 'song' || item.kind === 'video');
            return (
            <li
              key={option.kind === 'query' ? `q-${option.text}` : `i-${option.item.id}`}
              id={`${listId}-${i}`}
              role="option"
              aria-selected={i === active}
              className={option.kind === 'query' ? `${hint} ${recent ? hintForgetCols : hintCols}` : `${lockup} ${playable || recent ? lockupMenuCols : lockupCols}`}
              data-active={i === active || undefined}
              {...trackMenuArea}
              onMouseDown={(e) => e.preventDefault()}
              onMouseEnter={() => setActive(i)}
              onClick={() => pick(option)}
            >
              {option.kind === 'query' ? (
                <>
                  {recent ? (
                    <History size={13} strokeWidth={2.4} aria-hidden="true" />
                  ) : (
                    <Search size={13} strokeWidth={2.4} aria-hidden="true" />
                  )}
                  {/* The words searched for are the listener's own: never translated. */}
                  <span className="truncate" data-no-translate={recent || undefined}>
                    <span className="text-primary group-data-active/option:text-white">{option.typed}</span>
                    <span>{option.rest}</span>
                  </span>
                </>
              ) : (
                <>
                  <div className="w-[46px]">
                    <Artwork
                      src={option.item.thumbnail}
                      displayWidth={46}
                      aspect={option.item.wide ? 16 / 9 : 1}
                      radius={option.item.kind === 'artist' ? '50%' : 'var(--radius-artwork-small)'}
                    />
                  </div>
                  <div className="flex min-w-0 flex-col">
                    <span className="truncate type-body" data-no-translate={recent || undefined}>{option.item.title}</span>
                    <span className="mt-px truncate type-callout text-secondary group-data-active/option:text-white">{option.item.subtitle || kindLabel(option.item.kind)}</span>
                  </div>
                  <div className="flex items-center">
                    {playable && item && (
                      <TrackMenu track={toTrack(item)} onOpenChange={onMenuOpenChange} className={`${rowButton} size-7`} />
                    )}
                    {recent && <ForgetButton onClick={() => forget(option)} className="size-7" />}
                  </div>
                </>
              )}
              {recent && option.kind === 'query' && <ForgetButton onClick={() => forget(option)} className="size-5" />}
            </li>
            );
          })}
        </ul>
      )}
    </div>
  );
}

/** Takes one recent search out of the list, which stays open. */
function ForgetButton({ onClick, className }: { onClick: () => void; className: string }) {
  return (
    <button
      type="button"
      tabIndex={-1}
      aria-label="Remove from recent searches"
      title="Remove from recent searches"
      className={`${rowButton} ${className}`}
      onClick={(e) => {
        e.stopPropagation();
        onClick();
      }}
    >
      <X size={13} strokeWidth={2.4} />
    </button>
  );
}

// A row's own button, shown while the row is hovered or selected.
const rowButton =
  'grid place-items-center rounded-full text-secondary opacity-0 transition-opacity duration-100 ease-in group-hover/option:opacity-100 group-data-active/option:text-white group-data-active/option:opacity-100 focus-visible:opacity-100 hover:bg-quinary group-data-active/option:hover:bg-white/20 data-open:opacity-100';
// A suggestion row; hover or keyboard selection paints it in the key colour, white text.
const optionRow = 'group/option mx-1.5 cursor-default rounded-[3px] data-active:bg-key-bg data-active:text-white';
const hint = `${optionRow} grid items-center p-1 type-body text-secondary`;
const hintCols = 'grid-cols-[16px_minmax(0,1fr)]';
const hintForgetCols = 'grid-cols-[20px_minmax(0,1fr)_auto]';
const lockup = `${optionRow} mt-1.5 grid items-center gap-x-2.5 p-1.5`;
const lockupCols = 'grid-cols-[46px_minmax(0,1fr)]';
const lockupMenuCols = 'grid-cols-[46px_minmax(0,1fr)_auto]';

function kindLabel(kind: MusicItem['kind']): string {
  return { song: 'Song', video: 'Video', album: 'Album', playlist: 'Playlist', 'spotify-playlist': 'Spotify Playlist', artist: 'Artist', episode: 'Episode', podcast: 'Podcast', unknown: '' }[kind];
}

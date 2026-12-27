// @vitest-environment happy-dom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { MemoryRouter, useLocation } from 'react-router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

const suggested = vi.hoisted(() => ({ data: undefined as unknown }));
vi.mock('@/data/music/queries', () => ({ useSuggestions: () => suggested }));
vi.mock('./TrackMenu', () => ({ TrackMenu: () => null, trackMenuArea: {} }));
vi.mock('./play', () => ({ playTrack: vi.fn(), toTrack: (item: unknown) => item }));

import type { MusicItem } from '@/data/music/types';
import { MAX_SEARCH_HISTORY, useSearchHistory } from '@/state/searchHistory';
import { playTrack } from './play';
import { SearchField } from './SearchField';

(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;

const item = (kind: string, id: string, title: string) =>
  ({ kind, id, title, subtitle: '', artists: [], album: null, thumbnail: null, explicit: false, wide: false, durationSec: null }) as unknown as MusicItem;

let host: HTMLDivElement;
let root: Root;
let path = '';
const onSearch = vi.fn();
const Path = () => ((path = useLocation().pathname), null);

beforeEach(() => {
  localStorage.clear();
  useSearchHistory.setState({ entries: [] });
  suggested.data = undefined;
  vi.clearAllMocks();
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  act(() =>
    root.render(
      <MemoryRouter>
        <SearchField initial="" onSearch={onSearch} />
        <Path />
      </MemoryRouter>,
    ),
  );
});
afterEach(() => {
  act(() => root.unmount());
  document.body.innerHTML = '';
});

const field = () => host.querySelector('input')!;
const rows = () => [...host.querySelectorAll<HTMLElement>('[role="option"]')];
const names = () => rows().map((r) => r.querySelector('[data-no-translate]')?.textContent);
const type = (text: string) =>
  act(() => {
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(field(), text);
    field().dispatchEvent(new Event('input', { bubbles: true }));
  });
const submit = () => act(() => void host.querySelector('form')!.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true })));
const key = (name: string) => act(() => void field().dispatchEvent(new KeyboardEvent('keydown', { key: name, bubbles: true, cancelable: true })));
const search = (text: string) => (type(text), submit());
const openField = () => (type(''), act(() => field().click()));

describe('recent searches', () => {
  it('shows nothing before the first search', () => {
    openField();
    expect(host.querySelector('[role="listbox"]')).toBeNull();
    submit();
    expect(useSearchHistory.getState().entries).toEqual([]);
  });

  it('lists what was searched for, latest first and once each, and searches it again', () => {
    search('ASA');
    search('周杰倫');
    search(' asa ');
    openField();
    expect(names()).toEqual(['asa', '周杰倫']);
    act(() => rows()[1]!.click());
    expect(onSearch).toHaveBeenLastCalledWith('周杰倫');
    openField();
    expect(names()).toEqual(['周杰倫', 'asa']);
  });

  it('remembers an artist or song picked under the field, and opens or plays it', () => {
    suggested.data = { queries: [], items: [item('artist', 'UC1', 'BABYMONSTER'), item('song', 'v1', 'WILD')] };
    type('b');
    act(() => rows()[0]!.click());
    type('w');
    act(() => rows()[1]!.click());
    openField();
    expect(names()).toEqual(['WILD', 'BABYMONSTER']);
    act(() => rows()[1]!.click());
    expect(path).toBe('/artist/UC1');
    openField();
    expect(names()).toEqual(['WILD', 'BABYMONSTER']);
    vi.mocked(playTrack).mockClear();
    act(() => rows()[0]!.click());
    expect(playTrack).toHaveBeenCalledTimes(1);
  });

  it('forgets one row without searching it, by its button or Delete, and all of them at once', () => {
    ['a', 'b', 'c', 'd'].forEach(search);
    openField();
    onSearch.mockClear();
    act(() => rows()[0]!.querySelector('button')!.click());
    expect(names()).toEqual(['c', 'b', 'a']);
    key('ArrowDown');
    key('Delete');
    expect(names()).toEqual(['b', 'a']);
    expect(onSearch).not.toHaveBeenCalled();
    act(() => [...host.querySelectorAll('button')].find((b) => b.textContent === 'Clear All')!.click());
    expect(host.querySelector('[role="listbox"]')).toBeNull();
  });

  it('picks nothing from a list that Escape has closed', () => {
    search('a');
    openField();
    key('ArrowDown');
    key('Escape');
    onSearch.mockClear();
    submit();
    expect(onSearch).toHaveBeenLastCalledWith('');
    key('ArrowDown');
    submit();
    expect(onSearch).toHaveBeenLastCalledWith('a');
  });

  it('opens from the clear button, and stays open past the blur delay', async () => {
    search('a');
    act(() => field().focus());
    const down = new MouseEvent('mousedown', { bubbles: true, cancelable: true });
    const clear = host.querySelector<HTMLButtonElement>('button[aria-label="Clear"]') ?? (type('x'), host.querySelector<HTMLButtonElement>('button[aria-label="Clear"]')!);
    act(() => void clear.dispatchEvent(down));
    expect(down.defaultPrevented).toBe(true);
    act(() => clear.click());
    await act(() => new Promise((r) => setTimeout(r, 160)));
    expect(names()).toEqual(['a']);
  });

  it('keeps the latest 20, on disk', () => {
    for (let i = 0; i < 25; i++) search(`s${i}`);
    const saved = JSON.parse(localStorage.getItem('bitchord:search-history')!).state.entries;
    expect(saved).toHaveLength(MAX_SEARCH_HISTORY);
    expect(saved[0]).toEqual({ kind: 'query', text: 's24' });
  });
});

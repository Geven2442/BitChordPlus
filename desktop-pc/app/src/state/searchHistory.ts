import { create } from 'zustand';
import { persist } from 'zustand/middleware';
import type { MusicItem } from '@/data/music/types';

/** What was searched for: the words themselves, or an artist, album, song or playlist picked under the field. */
export type SearchHistoryEntry = { kind: 'query'; text: string } | { kind: 'item'; item: MusicItem };

/** As many as the phone keeps (SearchHistory.kt). */
export const MAX_SEARCH_HISTORY = 20;

/** One row per search: the same words in another case, or the same item, are the same entry. */
export function searchHistoryKey(entry: SearchHistoryEntry): string {
  return entry.kind === 'query' ? `q:${entry.text.trim().toLowerCase()}` : `i:${entry.item.id}`;
}

interface SearchHistoryState {
  /** Most recent first. */
  entries: SearchHistoryEntry[];
  record: (entry: SearchHistoryEntry) => void;
  remove: (key: string) => void;
  clear: () => void;
}

/** Recent searches, kept on this computer only, as the phone keeps its own. */
export const useSearchHistory = create<SearchHistoryState>()(
  persist(
    (set) => ({
      entries: [],
      record: (entry) => {
        const clean: SearchHistoryEntry = entry.kind === 'query' ? { kind: 'query', text: entry.text.trim() } : entry;
        if (clean.kind === 'query' && !clean.text) return;
        const key = searchHistoryKey(clean);
        set((s) => ({
          entries: [clean, ...s.entries.filter((e) => searchHistoryKey(e) !== key)].slice(0, MAX_SEARCH_HISTORY),
        }));
      },
      remove: (key) => set((s) => ({ entries: s.entries.filter((e) => searchHistoryKey(e) !== key) })),
      clear: () => set({ entries: [] }),
    }),
    { name: 'bitchord:search-history', version: 1, partialize: (s) => ({ entries: s.entries }) },
  ),
);

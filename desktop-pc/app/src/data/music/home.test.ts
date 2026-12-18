import { describe, expect, it, vi } from 'vitest';

const artistEndpoint = {
  browseEndpoint: {
    browseId: 'UCabc',
    browseEndpointContextSupportedConfigs: { browseEndpointContextMusicConfig: { pageType: 'MUSIC_PAGE_TYPE_ARTIST' } },
  },
};

const shelf = (title: string) => ({
  musicCarouselShelfRenderer: {
    header: { musicCarouselShelfBasicHeaderRenderer: { title: { runs: [{ text: title }] } } },
    contents: [
      {
        musicTwoRowItemRenderer: {
          title: { runs: [{ text: `${title} artist`, navigationEndpoint: artistEndpoint }] },
          navigationEndpoint: artistEndpoint,
          thumbnailRenderer: { musicThumbnailRenderer: { thumbnail: { thumbnails: [{ url: 'https://example.com/a.jpg', width: 60, height: 60 }] } } },
        },
      },
    ],
  },
});

describe('fetchHome', () => {
  it('keeps the shelves it knows and skips ones YouTube.js has no class for', async () => {
    const { Parser } = await import('youtubei.js/web');
    const raw = {
      contents: {
        singleColumnBrowseResultsRenderer: {
          tabs: [
            {
              tabRenderer: {
                selected: true,
                content: {
                  sectionListRenderer: {
                    contents: [shelf('First'), { musicGridCarouselShelfViewModel: { contentId: 'x' } }, shelf('Second')],
                  },
                },
              },
            },
          ],
        },
      },
    };
    const parsed = Parser.parseResponse(raw as never);
    const execute = vi.fn().mockResolvedValue(parsed);
    vi.doMock('@/playback/youtube/innertube', () => ({
      getMusicClient: async () => ({ actions: { execute } }),
      getInnertube: async () => ({}),
      getSignedInnertube: async () => ({}),
    }));
    const { fetchHome } = await import('./api');
    const page = await fetchHome();
    expect(execute).toHaveBeenCalledWith('/browse', expect.objectContaining({ browseId: 'FEmusic_home', parse: true }));
    expect(page.data.map((s) => s.title)).toEqual(['First', 'Second']);
  });
});

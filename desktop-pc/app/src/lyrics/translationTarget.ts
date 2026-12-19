/**
 * am-lyrics asks Google Translate for English only (`tl=en` is hard-coded in the
 * library), so the lyrics panel's translate button always produced English. This
 * points those requests at Traditional Chinese instead, unless the interface was
 * switched back to English (localStorage bitchord.lang = 'en').
 */
const TRANSLATE_ENDPOINT = 'https://translate.googleapis.com/translate_a/single';
const TARGET = 'zh-TW';

let installed = false;

export function translationTargetUrl(url: string, english: boolean): string {
  if (english || !url.startsWith(TRANSLATE_ENDPOINT)) return url;
  try {
    const parsed = new URL(url);
    if (parsed.searchParams.get('tl') !== 'en') return url;
    parsed.searchParams.set('tl', TARGET);
    return parsed.toString();
  } catch {
    return url;
  }
}

export function installTranslationTarget(): void {
  if (installed || typeof window === 'undefined' || typeof window.fetch !== 'function') return;
  installed = true;
  const original = window.fetch.bind(window);
  window.fetch = (input: RequestInfo | URL, init?: RequestInit) => {
    const url = typeof input === 'string' ? input : input instanceof URL ? input.href : input.url;
    if (!url.startsWith(TRANSLATE_ENDPOINT)) return original(input, init);
    let english = false;
    try {
      english = localStorage.getItem('bitchord.lang') === 'en';
    } catch {
      // storage unavailable: keep the default
    }
    const next = translationTargetUrl(url, english);
    return next === url ? original(input, init) : original(next, init);
  };
}

import { describe, expect, it } from 'vitest';
import { translationTargetUrl } from './translationTarget';

const URL_EN = 'https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=en&dt=t&q=hello';

describe('translationTargetUrl', () => {
  it('points the English request at Traditional Chinese', () => {
    expect(new URL(translationTargetUrl(URL_EN, false)).searchParams.get('tl')).toBe('zh-TW');
  });
  it('leaves it alone when the interface is English', () => {
    expect(translationTargetUrl(URL_EN, true)).toBe(URL_EN);
  });
  it('leaves other hosts and other targets alone', () => {
    expect(translationTargetUrl('https://example.com/?tl=en', false)).toBe('https://example.com/?tl=en');
    const ja = URL_EN.replace('tl=en', 'tl=ja');
    expect(translationTargetUrl(ja, false)).toBe(ja);
  });
});

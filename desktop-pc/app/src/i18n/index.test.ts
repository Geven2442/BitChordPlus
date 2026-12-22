// @vitest-environment happy-dom
import { describe, expect, it } from 'vitest';
import { startLocalization } from './index';

const tick = () => new Promise((r) => setTimeout(r, 20));

describe('繁體中文介面', () => {
  it('翻譯文字、屬性、品牌名與樣板，並能跟上 React 的更新', async () => {
    document.body.innerHTML = `<div id="a">Shuffle</div><button id="b" aria-label="Play Hello">x</button><p id="c"><span>x</span></p><i id="d">Open BitChord on it, on this network</i><em id="e">Downloaded “Song”</em>`;
    startLocalization();
    await tick();
    expect(document.getElementById('a')!.textContent).toBe('隨機播放');
    expect(document.getElementById('b')!.getAttribute('aria-label')).toBe('播放 Hello');
    expect(document.getElementById('d')!.textContent).toContain('BitChord');
    expect(document.getElementById('e')!.textContent).toBe('已下載「Song」');

    // 兩個文字節點（React 的 {n} + 文字）合併比對，更新數字後仍然正確
    const p = document.getElementById('c')!;
    p.textContent = '';
    p.append(document.createTextNode('3'), document.createTextNode(' of 10 remaining'));
    await tick();
    expect(p.textContent).toBe('剩餘 3 / 10');
    (p.firstChild as Text).data = '4';
    await tick();
    expect(p.textContent).toBe('剩餘 4 / 10');
  });

  it('翻譯 1.12 新增的版本號與歌單搜尋文字', async () => {
    document.body.innerHTML = '<button id="v"></button><input id="s" placeholder="Find in playlist">';
    const v = document.getElementById('v')!;
    v.append(document.createTextNode('BitChord Desktop v'), document.createTextNode('1.12.0'));
    startLocalization();
    await tick();
    expect(v.textContent).toContain('v1.12.0');
    expect(v.textContent).toContain('BitChord+');
    expect(document.getElementById('s')!.getAttribute('placeholder')).toBe('在播放清單中尋找');
  });
});

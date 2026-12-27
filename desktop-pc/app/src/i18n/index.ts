import dictionary from './zh-TW.json';

/**
 * BitChord+ 繁體中文介面。
 *
 * 官方版沒有多國語系機制，所有文字都直接寫在元件裡。為了之後合併官方更新時
 * 不產生大量衝突，這裡不去改各個元件，而是在畫面上以「字典」即時翻譯：
 * 文字節點與 title / aria-label / placeholder / alt 屬性只要和字典完全相符
 * （含 {0} 這類變數樣板）就會被換成中文，沒收錄的文字維持原文。
 * 同時把顯示用的品牌名 BitChord 換成 BitChord+。
 */

const ATTRS = ['title', 'aria-label', 'placeholder', 'alt'] as const;
const SKIP = new Set(['SCRIPT', 'STYLE', 'TEXTAREA', 'INPUT', 'CODE', 'PRE']);

const exact = new Map<string, string>();
const patterns: Array<{ re: RegExp; out: string }> = [];

const norm = (s: string) => s.replace(/\s+/g, ' ').trim();

for (const [key, value] of Object.entries(dictionary as Record<string, string>)) {
  if (/\{\d+\}/.test(key)) {
    const source = norm(key)
      .split(/(\{\d+\})/)
      .map((part) => (/^\{\d+\}$/.test(part) ? '(.*?)' : part.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')))
      .join('');
    // 變數依出現順序對應 $1, $2…，翻譯裡的 {n} 以「原文第 n 個變數」為準。
    const order = [...norm(key).matchAll(/\{(\d+)\}/g)].map((m) => Number(m[1]));
    const out = value.replace(/\{(\d+)\}/g, (_, n) => `\u0000${order.indexOf(Number(n)) + 1}\u0000`);
    patterns.push({ re: new RegExp(`^${source}$`), out });
  } else {
    exact.set(norm(key), value);
  }
}

// 顯示用的品牌名。資料夾路徑（Music/BitChord）與「擴充功能」仍是官方原名，不替換。
const BRAND = /(?<![\w/+.-])BitChord(?![\w+/-])(?!\s*(?:extension|Extension|擴充))/g;
const brand = (s: string) => s.replace(BRAND, 'BitChord+');

function translate(original: string): string {
  const lead = original.match(/^\s*/)![0];
  const trail = original.match(/\s*$/)![0];
  const core = norm(original);
  if (!core) return original;
  let hit = exact.get(core);
  if (hit === undefined) {
    for (const { re, out } of patterns) {
      const m = re.exec(core);
      if (m) {
        hit = out.replace(/\u0000(\d+)\u0000/g, (_, n) => m[Number(n)] ?? '');
        break;
      }
    }
  }
  return lead + brand(hit ?? core) + trail;
}

/** [text] 在畫面上顯示的中文，給需要比對畫面文字的地方用（例如搜尋設定）；沒收錄就是原文。 */
export const localized = (text: string): string => translate(text);

/** node → 我們寫進去的內容與當時的原文。React 之後若覆寫了內容，就視為新的原文。 */
const textMemo = new WeakMap<Text, { orig: string; out: string }>();
const attrMemo = new WeakMap<Element, Map<string, { orig: string; out: string }>>();

function originalOf(node: Text): string {
  const memo = textMemo.get(node);
  return memo && memo.out === node.data ? memo.orig : node.data;
}

function setText(node: Text, orig: string, out: string): void {
  if (node.data !== out) node.data = out;
  textMemo.set(node, { orig, out });
}

function translateElementText(el: Element): void {
  if (SKIP.has(el.tagName) || (el as HTMLElement).isContentEditable || el.closest('[data-no-translate]')) return;
  const kids = Array.from(el.childNodes);
  const texts = kids.filter((n): n is Text => n.nodeType === Node.TEXT_NODE);
  if (!texts.length) return;
  const onlyText = kids.every((n) => n.nodeType === Node.TEXT_NODE || n.nodeType === Node.COMMENT_NODE);
  if (onlyText && texts.length > 1) {
    const origs = texts.map(originalOf);
    const joined = origs.join('');
    const out = translate(joined);
    if (norm(out) !== norm(joined) || out !== joined) {
      // 譯文放在第一個節點，其餘清空；原文都記在 memo 裡，React 更新時才還原得回來。
      texts.forEach((t, i) => setText(t, origs[i] ?? '', i === 0 ? out : ''));
      return;
    }
  }
  for (const t of texts) {
    const orig = originalOf(t);
    setText(t, orig, translate(orig));
  }
}

function translateAttrs(el: Element): void {
  for (const name of ATTRS) {
    const value = el.getAttribute(name);
    if (value === null) continue;
    let memos = attrMemo.get(el);
    const memo = memos?.get(name);
    const orig = memo && memo.out === value ? memo.orig : value;
    const out = translate(orig);
    if (value !== out) el.setAttribute(name, out);
    if (!memos) attrMemo.set(el, (memos = new Map()));
    memos.set(name, { orig, out });
  }
}

function walk(root: Node): void {
  if (root.nodeType === Node.TEXT_NODE) {
    const parent = root.parentElement;
    if (parent) translateElementText(parent);
    return;
  }
  if (root.nodeType !== Node.ELEMENT_NODE) return;
  // SKIP 的標籤只跳過文字內容；輸入框的 placeholder 等屬性仍要翻譯。
  const el = root as Element;
  translateElementText(el);
  translateAttrs(el);
  el.querySelectorAll('*').forEach((child) => {
    translateElementText(child);
    translateAttrs(child);
  });
}

let scheduled = false;
const pending = new Set<Node>();

function flush(): void {
  scheduled = false;
  const nodes = [...pending];
  pending.clear();
  for (const node of nodes) if (node.isConnected) walk(node);
  const title = document.title;
  const next = brand(translate(title));
  if (title !== next) document.title = next;
}

/** 啟動介面翻譯。在 localStorage 設定 bitchord.lang = 'en' 可改回英文原文。 */
export function startLocalization(): void {
  try {
    if (localStorage.getItem('bitchord.lang') === 'en') return;
  } catch {
    // 沒有 localStorage 時一律翻譯。
  }
  document.documentElement.lang = 'zh-TW';
  const observer = new MutationObserver((records) => {
    for (const record of records) {
      if (record.type === 'childList') record.addedNodes.forEach((n) => pending.add(n));
      else if (record.type === 'characterData') pending.add(record.target);
      else if (record.type === 'attributes') pending.add(record.target);
    }
    if (!scheduled) {
      scheduled = true;
      queueMicrotask(flush);
    }
  });
  observer.observe(document.documentElement, {
    subtree: true,
    childList: true,
    characterData: true,
    attributes: true,
    attributeFilter: [...ATTRS],
  });
  pending.add(document.body);
  flush();
}

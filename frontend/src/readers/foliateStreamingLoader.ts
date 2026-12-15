import type { EpubInfoResponse } from '@/api/types';

export interface EbookTheme {
  id: string;
  name: string;
  bg: string;
  fg: string;
  link: string;
  muted: string;
  dark: boolean;
}

export const EBOOK_THEMES: EbookTheme[] = [
  { id: 'paper', name: 'Papier chaud', bg: '#FAF9F6', fg: '#1A1916', link: '#047857', muted: '#57534A', dark: false },
  { id: 'white', name: 'Blanc pur', bg: '#FFFFFF', fg: '#111827', link: '#1D4ED8', muted: '#4B5563', dark: false },
  { id: 'cream', name: 'Crème', bg: '#FBF5E6', fg: '#2C251B', link: '#9A3412', muted: '#6B5D4D', dark: false },
  { id: 'sepia', name: 'Sépia classique', bg: '#F4ECD8', fg: '#3A2E1F', link: '#854D0E', muted: '#715E46', dark: false },
  { id: 'sage', name: 'Sauge douce', bg: '#EEF4EE', fg: '#1B2A1E', link: '#047857', muted: '#4C6250', dark: false },
  { id: 'sky', name: 'Brume bleue', bg: '#F0F4F8', fg: '#162436', link: '#1D4ED8', muted: '#4A5F78', dark: false },
  { id: 'solarized-light', name: 'Solarized Clair', bg: '#FDF6E3', fg: '#586E75', link: '#268BD2', muted: '#839496', dark: false },
  { id: 'slate', name: 'Ardoise sombre', bg: '#16181D', fg: '#E6E4DF', link: '#34D399', muted: '#9A978F', dark: true },
  { id: 'charcoal', name: 'Charbon', bg: '#1E1F22', fg: '#DCDAD5', link: '#60A5FA', muted: '#8E8C86', dark: true },
  { id: 'nord', name: 'Nord', bg: '#2E3440', fg: '#ECEFF4', link: '#88C0D0', muted: '#A5B1C2', dark: true },
  { id: 'sepia-dark', name: 'Nuit sépia', bg: '#231E18', fg: '#E4D8C4', link: '#F59E0B', muted: '#A99982', dark: true },
  { id: 'solarized-dark', name: 'Solarized Sombre', bg: '#002B36', fg: '#93A1A1', link: '#2AA198', muted: '#657B83', dark: true },
  { id: 'amoled', name: 'AMOLED Noir pur', bg: '#000000', fg: '#E5E5E0', link: '#10B981', muted: '#8A8A84', dark: true },
];

export interface EbookReaderPrefs {
  themeId: string;
  flow: 'paginated' | 'scrolled';
  maxColumns: number;
  fontFamily: string;
  fontSizePx: number;
  lineHeight: number;
  marginPx: number;
  textAlign: 'auto' | 'justify' | 'left';
}

export const DEFAULT_EBOOK_PREFS: EbookReaderPrefs = {
  themeId: 'paper',
  flow: 'paginated',
  maxColumns: 2,
  fontFamily: 'serif',
  fontSizePx: 18,
  lineHeight: 1.65,
  marginPx: 48,
  textAlign: 'auto',
};

export function normalizeArchivePath(raw: string): string {
  const cleaned = raw.replace(/\\/g, '/').replace(/^\/+/, '');
  const parts: string[] = [];
  for (const seg of cleaned.split('/')) {
    if (!seg || seg === '.') continue;
    if (seg === '..') parts.pop();
    else parts.push(seg);
  }
  return parts.join('/');
}

/**
 * Resource-by-resource EPUB loader for Foliate.js (ADR-06):
 * fetches only requested archive entries via /api/v1/reader/epub/{fileId}/file/*
 * without ever downloading the full EPUB file into memory.
 */
export function createStreamingEpubLoader(fileId: string, info: EpubInfoResponse) {
  const knownEntries = new Set(info.entries.map((e) => normalizeArchivePath(e)));
  const entryCache = new Map<string, Promise<{ bytes: Uint8Array; type: string } | null>>();
  const decoder = new TextDecoder();

  function entryUrl(name: string): string {
    const clean = normalizeArchivePath(name);
    const encoded = clean.split('/').map(encodeURIComponent).join('/');
    return `/api/v1/reader/epub/${encodeURIComponent(fileId)}/file/${encoded}`;
  }

  async function fetchBytes(name: string): Promise<{ bytes: Uint8Array; type: string } | null> {
    const clean = normalizeArchivePath(name);
    if (clean !== 'META-INF/container.xml' && knownEntries.size > 0 && !knownEntries.has(clean)) {
      return null;
    }
    const existing = entryCache.get(clean);
    if (existing) return existing;

    const promise = (async () => {
      const res = await fetch(entryUrl(clean), { credentials: 'include' });
      if (!res.ok) return null;
      const buf = await res.arrayBuffer();
      return { bytes: new Uint8Array(buf), type: res.headers.get('content-type') || 'application/octet-stream' };
    })();
    entryCache.set(clean, promise);
    return promise;
  }

  return {
    entries: info.entries.map((filename) => ({ filename })),
    loadText: async (name: string): Promise<string | null> => {
      const data = await fetchBytes(name);
      return data ? decoder.decode(data.bytes) : null;
    },
    loadBlob: async (name: string, type?: string): Promise<Blob | null> => {
      const data = await fetchBytes(name);
      return data ? new Blob([data.bytes as unknown as BlobPart], { type: type || data.type }) : null;
    },
    getSize: (name: string): number => (knownEntries.has(normalizeArchivePath(name)) ? 1024 : 0),
  };
}

export function buildFoliateUserCss(
  prefs: EbookReaderPrefs,
  customFonts: Array<{ id: string; familyName: string }> = [],
): string {
  const theme = EBOOK_THEMES.find((t) => t.id === prefs.themeId) ?? EBOOK_THEMES[0]!;
  const fontFaceRules = customFonts
    .map(
      (f) =>
        `@font-face { font-family: "${f.familyName}"; src: url("/api/v1/fonts/${encodeURIComponent(f.id)}/file"); font-display: swap; }`,
    )
    .join('\n');

  const fontStack =
    prefs.fontFamily === 'atkinson'
      ? '"Atkinson Hyperlegible", sans-serif'
      : prefs.fontFamily === 'sans'
        ? 'ui-sans-serif, system-ui, sans-serif'
        : prefs.fontFamily === 'serif'
          ? 'Georgia, "Iowan Old Style", "Palatino Linotype", serif'
          : `"${prefs.fontFamily}", Georgia, serif`;

  const alignCss = prefs.textAlign === 'auto' ? '' : `text-align: ${prefs.textAlign} !important;`;

  return `
${fontFaceRules}
html, body {
  background: ${theme.bg} !important;
  color: ${theme.fg} !important;
  font-family: ${fontStack} !important;
  font-size: ${prefs.fontSizePx}px !important;
  line-height: ${prefs.lineHeight} !important;
}
a, a:link, a:visited { color: ${theme.link} !important; }
p, li, blockquote { ${alignCss} line-height: ${prefs.lineHeight} !important; }
img, svg { max-width: 100% !important; height: auto !important; }
`;
}

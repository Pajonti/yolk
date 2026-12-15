import { describe, it, expect, vi } from 'vitest';
import {
  buildFoliateUserCss,
  createStreamingEpubLoader,
  DEFAULT_EBOOK_PREFS,
  EBOOK_THEMES,
  normalizeArchivePath,
} from '@/readers/foliateStreamingLoader';
import { buildComicSpreads, findSpreadIndexForPage } from '@/readers/comicLayout';
import type { ComicPageInfo, EpubInfoResponse } from '@/api/types';

describe('Phase 1 Web Readers logic (Foliate streaming loader & CBX spread/RTL engine)', () => {
  it('provides 13 curated reading themes and injects custom @font-face rules', () => {
    expect(EBOOK_THEMES).toHaveLength(13);
    expect(EBOOK_THEMES.some((t) => t.id === 'amoled' && t.bg === '#000000')).toBe(true);
    expect(EBOOK_THEMES.some((t) => t.id === 'sepia')).toBe(true);

    const css = buildFoliateUserCss(
      { ...DEFAULT_EBOOK_PREFS, themeId: 'amoled', fontFamily: 'Literata', fontSizePx: 20 },
      [{ id: 'font-1', familyName: 'Literata' }],
    );
    expect(css).toContain('@font-face { font-family: "Literata"; src: url("/api/v1/fonts/font-1/file")');
    expect(css).toContain('background: #000000 !important');
    expect(css).toContain('font-size: 20px !important');
  });

  it('normalizes archive paths and streams EPUB resources lazily with cache deduplication', async () => {
    expect(normalizeArchivePath('/OEBPS/chapters/../ch1.xhtml')).toBe('OEBPS/ch1.xhtml');

    const fetchMock = vi.fn().mockResolvedValue(new Response('<p>Hello EPUB</p>', { status: 200 }));
    vi.stubGlobal('fetch', fetchMock);

    const info: EpubInfoResponse = {
      fileId: 'f-epub-1',
      workId: 'w-1',
      fileName: 'book.epub',
      fileType: 'EPUB',
      opfPath: 'OEBPS/content.opf',
      opfDir: 'OEBPS/',
      fixedLayout: false,
      pageProgressionDirection: 'ltr',
      manifest: [],
      spine: [],
      entries: ['META-INF/container.xml', 'OEBPS/content.opf', 'OEBPS/ch1.xhtml'],
    };

    const loader = createStreamingEpubLoader('f-epub-1', info);
    const t1 = await loader.loadText('OEBPS/ch1.xhtml');
    const t2 = await loader.loadText('/OEBPS/ch1.xhtml');
    expect(t1).toBe('<p>Hello EPUB</p>');
    expect(t2).toBe('<p>Hello EPUB</p>');
    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(await loader.loadText('OEBPS/missing.xhtml')).toBeNull();

    vi.unstubAllGlobals();
  });

  it('groups CBX double spreads while isolating cover & panoramic pages and reversing RTL Manga', () => {
    const pages: ComicPageInfo[] = [
      { index: 0, name: 'cover.png', width: 800, height: 1200, panoramic: false, mimeType: 'image/png' },
      { index: 1, name: 'p01.png', width: 800, height: 1200, panoramic: false, mimeType: 'image/png' },
      { index: 2, name: 'p02.png', width: 800, height: 1200, panoramic: false, mimeType: 'image/png' },
      { index: 3, name: 'spread.png', width: 1800, height: 1200, panoramic: true, mimeType: 'image/png' },
      { index: 4, name: 'p04.png', width: 800, height: 1200, panoramic: false, mimeType: 'image/png' },
      { index: 5, name: 'p05.png', width: 800, height: 1200, panoramic: false, mimeType: 'image/png' },
    ];

    // LTR Double Page
    const ltr = buildComicSpreads(pages, true, false, true);
    expect(ltr.map((s) => s.pages.map((p) => p.index))).toEqual([[0], [1, 2], [3], [4, 5]]);
    expect(findSpreadIndexForPage(ltr, 3)).toBe(2);

    // RTL Manga Double Page (each 2-page spread displays higher page index on left!)
    const rtl = buildComicSpreads(pages, true, true, true);
    expect(rtl.map((s) => s.pages.map((p) => p.index))).toEqual([[0], [2, 1], [3], [5, 4]]);
  });
});

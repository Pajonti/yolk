import type { ComicPageInfo } from '@/api/types';

export type ComicFitMode = 'FIT_PAGE' | 'FIT_WIDTH' | 'FIT_HEIGHT' | 'ACTUAL_SIZE' | 'AUTO';
export type ComicScrollMode = 'PAGINATED' | 'INFINITE' | 'LONG_STRIP';
export type ComicBackdrop = 'black' | 'gray' | 'white';

export interface ComicSpread {
  index: number;
  pages: ComicPageInfo[];
}

/**
 * Computes paginated spreads for CBZ/CBR/CB7/CBT pages:
 * - In single-page mode: 1 page per spread.
 * - In double-page mode: pairs consecutive portrait pages while isolating page 0 (cover, optional)
 *   and isolating panoramic pages (width > height * 1.25) on their own spread!
 * - In RTL Manga mode: reverses visual left-to-right display order inside each 2-page spread.
 */
export function buildComicSpreads(
  pages: ComicPageInfo[],
  doublePage: boolean,
  rtl: boolean,
  isolateCover = true,
): ComicSpread[] {
  if (pages.length === 0) return [];
  if (!doublePage) {
    return pages.map((p, index) => ({ index, pages: [p] }));
  }

  const spreads: ComicSpread[] = [];
  let i = 0;

  if (isolateCover && pages[0]) {
    spreads.push({ index: 0, pages: [pages[0]] });
    i = 1;
  }

  while (i < pages.length) {
    const first = pages[i]!;
    if (first.panoramic || i + 1 >= pages.length) {
      spreads.push({ index: spreads.length, pages: [first] });
      i += 1;
      continue;
    }
    const second = pages[i + 1]!;
    if (second.panoramic) {
      spreads.push({ index: spreads.length, pages: [first] });
      i += 1;
      continue;
    }
    spreads.push({
      index: spreads.length,
      pages: rtl ? [second, first] : [first, second],
    });
    i += 2;
  }

  return spreads;
}

export function findSpreadIndexForPage(spreads: ComicSpread[], pageIndex: number): number {
  const found = spreads.findIndex((s) => s.pages.some((p) => p.index === pageIndex));
  return found >= 0 ? found : 0;
}

export function backdropColor(bg: ComicBackdrop): string {
  switch (bg) {
    case 'white':
      return '#F8F7F4';
    case 'gray':
      return '#26282E';
    default:
      return '#050507';
  }
}

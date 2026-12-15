import { describe, expect, it } from 'vitest';
import {
  ACCENT_PALETTES,
  SURFACE_PALETTES,
  buildDynamicFaviconDataUri,
  contrastRatio,
  type AccentName,
  type SurfaceMode,
} from './palettes';

const SURFACES: SurfaceMode[] = ['light', 'dark', 'oled'];
const ACCENTS: AccentName[] = ['emerald', 'blue', 'violet', 'amber'];
const WCAG_AA_NORMAL_TEXT = 4.5;

describe('WCAG AA color contrast audit across all theme surfaces & accent palettes', () => {
  for (const surface of SURFACES) {
    const s = SURFACE_PALETTES[surface];

    it(`surface "${surface}" maintains >= 4.5:1 contrast for primary, muted and semantic text`, () => {
      expect(contrastRatio(s.fg, s.bg)).toBeGreaterThanOrEqual(WCAG_AA_NORMAL_TEXT);
      expect(contrastRatio(s.fg, s.surface)).toBeGreaterThanOrEqual(WCAG_AA_NORMAL_TEXT);
      expect(contrastRatio(s.fg, s.surfaceSubtle)).toBeGreaterThanOrEqual(WCAG_AA_NORMAL_TEXT);
      expect(contrastRatio(s.fgMuted, s.bg)).toBeGreaterThanOrEqual(WCAG_AA_NORMAL_TEXT);
      expect(contrastRatio(s.fgMuted, s.surface)).toBeGreaterThanOrEqual(WCAG_AA_NORMAL_TEXT);
      expect(contrastRatio(s.fgMuted, s.surfaceSubtle)).toBeGreaterThanOrEqual(WCAG_AA_NORMAL_TEXT);

      expect(contrastRatio(s.dangerText, s.dangerBg)).toBeGreaterThanOrEqual(WCAG_AA_NORMAL_TEXT);
      expect(contrastRatio(s.warningText, s.warningBg)).toBeGreaterThanOrEqual(WCAG_AA_NORMAL_TEXT);
      expect(contrastRatio(s.successText, s.successBg)).toBeGreaterThanOrEqual(WCAG_AA_NORMAL_TEXT);
    });

    for (const accent of ACCENTS) {
      it(`surface "${surface}" × accent "${accent}" passes >= 4.5:1 on buttons, text and tinted pills`, () => {
        const a = ACCENT_PALETTES[surface][accent];
        // Solid button text on accent background
        expect(contrastRatio(a.accentFg, a.accent)).toBeGreaterThanOrEqual(WCAG_AA_NORMAL_TEXT);
        expect(contrastRatio(a.accentFg, a.accentHover)).toBeGreaterThanOrEqual(WCAG_AA_NORMAL_TEXT);
        // Accent text on canvas, surface, sidebar, and tinted badges
        expect(contrastRatio(a.accentText, s.bg)).toBeGreaterThanOrEqual(WCAG_AA_NORMAL_TEXT);
        expect(contrastRatio(a.accentText, s.surface)).toBeGreaterThanOrEqual(WCAG_AA_NORMAL_TEXT);
        expect(contrastRatio(a.accentText, s.surfaceSubtle)).toBeGreaterThanOrEqual(WCAG_AA_NORMAL_TEXT);
        expect(contrastRatio(a.accentText, a.accentTint)).toBeGreaterThanOrEqual(WCAG_AA_NORMAL_TEXT);
      });
    }
  }

  it('builds a valid SVG data URI for the dynamic favicon', () => {
    const uri = buildDynamicFaviconDataUri('#047857');
    expect(uri.startsWith('data:image/svg+xml,')).toBe(true);
    expect(decodeURIComponent(uri)).toContain('fill="#047857"');
  });
});

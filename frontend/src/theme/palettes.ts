export type ThemeMode = 'light' | 'dark' | 'system';
export type SurfaceMode = 'light' | 'dark' | 'oled';
export type AccentName = 'emerald' | 'blue' | 'violet' | 'amber';
export type UiFont = 'default' | 'atkinson';

export interface SurfacePalette {
  bg: string;
  surface: string;
  surfaceSubtle: string;
  fg: string;
  fgMuted: string;
  border: string;
  dangerText: string;
  dangerBg: string;
  warningText: string;
  warningBg: string;
  successText: string;
  successBg: string;
}

export interface AccentPalette {
  accent: string;
  accentHover: string;
  accentFg: string;
  accentText: string;
  accentTint: string;
}

export const SURFACE_PALETTES: Record<SurfaceMode, SurfacePalette> = {
  light: {
    bg: '#FAF9F6',
    surface: '#FFFFFF',
    surfaceSubtle: '#F2EFE9',
    fg: '#1A1916',
    fgMuted: '#57534A',
    border: '#E3DED4',
    dangerText: '#B91C1C',
    dangerBg: '#FEF2F2',
    warningText: '#92400E',
    warningBg: '#FFFBEB',
    successText: '#047857',
    successBg: '#ECFDF5',
  },
  dark: {
    bg: '#121316',
    surface: '#191B20',
    surfaceSubtle: '#15171B',
    fg: '#F4F3EF',
    fgMuted: '#A3A09A',
    border: '#2A2D35',
    dangerText: '#F87171',
    dangerBg: '#2B1618',
    warningText: '#FBBF24',
    warningBg: '#2A200E',
    successText: '#34D399',
    successBg: '#0E281F',
  },
  oled: {
    bg: '#000000',
    surface: '#0A0B0D',
    surfaceSubtle: '#050507',
    fg: '#F5F5F4',
    fgMuted: '#A8A8A3',
    border: '#222429',
    dangerText: '#F87171',
    dangerBg: '#241113',
    warningText: '#FBBF24',
    warningBg: '#241B0A',
    successText: '#34D399',
    successBg: '#0A221A',
  },
};

export const ACCENT_PALETTES: Record<SurfaceMode, Record<AccentName, AccentPalette>> = {
  light: {
    emerald: {
      accent: '#047857',
      accentHover: '#065F46',
      accentFg: '#FFFFFF',
      accentText: '#047857',
      accentTint: '#ECFDF5',
    },
    blue: {
      accent: '#1D4ED8',
      accentHover: '#1E40AF',
      accentFg: '#FFFFFF',
      accentText: '#1D4ED8',
      accentTint: '#EFF6FF',
    },
    violet: {
      accent: '#6D28D9',
      accentHover: '#5B21B6',
      accentFg: '#FFFFFF',
      accentText: '#6D28D9',
      accentTint: '#F5F3FF',
    },
    amber: {
      accent: '#B45309',
      accentHover: '#92400E',
      accentFg: '#FFFFFF',
      accentText: '#92400E',
      accentTint: '#FFFBEB',
    },
  },
  dark: {
    emerald: {
      accent: '#10B981',
      accentHover: '#34D399',
      accentFg: '#041B11',
      accentText: '#34D399',
      accentTint: '#0B3527',
    },
    blue: {
      accent: '#60A5FA',
      accentHover: '#93C5FD',
      accentFg: '#08162C',
      accentText: '#60A5FA',
      accentTint: '#152A54',
    },
    violet: {
      accent: '#A78BFA',
      accentHover: '#C4B5FD',
      accentFg: '#170B33',
      accentText: '#C4B5FD',
      accentTint: '#2E1A5C',
    },
    amber: {
      accent: '#F59E0B',
      accentHover: '#FBBF24',
      accentFg: '#1C1202',
      accentText: '#FBBF24',
      accentTint: '#3B2608',
    },
  },
  oled: {
    emerald: {
      accent: '#10B981',
      accentHover: '#34D399',
      accentFg: '#041B11',
      accentText: '#34D399',
      accentTint: '#082A1F',
    },
    blue: {
      accent: '#60A5FA',
      accentHover: '#93C5FD',
      accentFg: '#08162C',
      accentText: '#60A5FA',
      accentTint: '#102143',
    },
    violet: {
      accent: '#A78BFA',
      accentHover: '#C4B5FD',
      accentFg: '#170B33',
      accentText: '#C4B5FD',
      accentTint: '#24134B',
    },
    amber: {
      accent: '#F59E0B',
      accentHover: '#FBBF24',
      accentFg: '#1C1202',
      accentText: '#FBBF24',
      accentTint: '#311F06',
    },
  },
};

export const ACCENT_SWATCHES: Record<AccentName, { labelKey: string; hex: string }> = {
  emerald: { labelKey: 'theme.accents.emerald', hex: '#059669' },
  blue: { labelKey: 'theme.accents.blue', hex: '#2563EB' },
  violet: { labelKey: 'theme.accents.violet', hex: '#7C3AED' },
  amber: { labelKey: 'theme.accents.amber', hex: '#D97706' },
};

function channelLuminance(c8: number): number {
  const s = c8 / 255;
  return s <= 0.04045 ? s / 12.92 : Math.pow((s + 0.055) / 1.055, 2.4);
}

export function relativeLuminance(hex: string): number {
  const clean = hex.replace('#', '');
  const r = parseInt(clean.slice(0, 2), 16);
  const g = parseInt(clean.slice(2, 4), 16);
  const b = parseInt(clean.slice(4, 6), 16);
  return 0.2126 * channelLuminance(r) + 0.7152 * channelLuminance(g) + 0.0722 * channelLuminance(b);
}

export function contrastRatio(fgHex: string, bgHex: string): number {
  const l1 = relativeLuminance(fgHex);
  const l2 = relativeLuminance(bgHex);
  const lighter = Math.max(l1, l2);
  const darker = Math.min(l1, l2);
  return (lighter + 0.05) / (darker + 0.05);
}

export function buildDynamicFaviconDataUri(accentHex: string): string {
  const svg = `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64" fill="none"><rect width="64" height="64" rx="16" fill="${accentHex}"/><circle cx="32" cy="34" r="15" fill="#FAF9F6"/><circle cx="32" cy="34" r="8" fill="#F59E0B"/></svg>`;
  return `data:image/svg+xml,${encodeURIComponent(svg)}`;
}

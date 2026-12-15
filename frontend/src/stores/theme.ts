import { computed, ref } from 'vue';
import { defineStore } from 'pinia';
import {
  ACCENT_PALETTES,
  buildDynamicFaviconDataUri,
  type AccentName,
  type SurfaceMode,
  type ThemeMode,
  type UiFont,
} from '@/theme/palettes';
import { setAppLocale, type SupportedLocale } from '@/i18n';

const STORAGE_KEY = 'yolk.theme.v1';

interface StoredThemePrefs {
  theme: ThemeMode;
  oledDark: boolean;
  accent: AccentName;
  uiFont: UiFont;
  locale: SupportedLocale;
}

function readStored(): Partial<StoredThemePrefs> {
  if (typeof localStorage === 'undefined' || typeof localStorage.getItem !== 'function') {
    return {};
  }
  try {
    const raw = localStorage.getItem(STORAGE_KEY);
    return raw ? (JSON.parse(raw) as Partial<StoredThemePrefs>) : {};
  } catch {
    return {};
  }
}

export const useThemeStore = defineStore('theme', () => {
  const initial = readStored();
  const theme = ref<ThemeMode>(
    initial.theme === 'light' || initial.theme === 'dark' || initial.theme === 'system'
      ? initial.theme
      : 'system',
  );
  const oledDark = ref<boolean>(Boolean(initial.oledDark));
  const accent = ref<AccentName>(
    initial.accent === 'emerald' ||
      initial.accent === 'blue' ||
      initial.accent === 'violet' ||
      initial.accent === 'amber'
      ? initial.accent
      : 'emerald',
  );
  const uiFont = ref<UiFont>(initial.uiFont === 'atkinson' ? 'atkinson' : 'default');
  const locale = ref<SupportedLocale>(initial.locale === 'en' ? 'en' : 'fr');
  const systemPrefersDark = ref<boolean>(
    typeof window !== 'undefined' &&
      typeof window.matchMedia === 'function' &&
      window.matchMedia('(prefers-color-scheme: dark)').matches,
  );

  const resolvedSurface = computed<SurfaceMode>(() => {
    const isDark = theme.value === 'dark' || (theme.value === 'system' && systemPrefersDark.value);
    if (!isDark) {
      return 'light';
    }
    return oledDark.value ? 'oled' : 'dark';
  });

  function persistAndApply(): void {
    const prefs: StoredThemePrefs = {
      theme: theme.value,
      oledDark: oledDark.value,
      accent: accent.value,
      uiFont: uiFont.value,
      locale: locale.value,
    };
    if (typeof localStorage !== 'undefined' && typeof localStorage.setItem === 'function') {
      try {
        localStorage.setItem(STORAGE_KEY, JSON.stringify(prefs));
      } catch {
        // Ignore storage quota errors
      }
    }
    if (typeof document !== 'undefined') {
      const root = document.documentElement;
      const surface = resolvedSurface.value;
      root.setAttribute('data-theme', surface);
      root.setAttribute('data-accent', accent.value);
      root.setAttribute('data-font', uiFont.value);
      root.classList.toggle('dark', surface !== 'light');

      const accentHex = ACCENT_PALETTES[surface][accent.value].accent;
      const favicon = document.getElementById('yolk-favicon') as HTMLLinkElement | null;
      if (favicon) {
        favicon.href = buildDynamicFaviconDataUri(accentHex);
      }
      const themeMeta = document.querySelector('meta[name="theme-color"]');
      if (themeMeta) {
        themeMeta.setAttribute('content', accentHex);
      }
    }
  }

  let mediaListenerAttached = false;
  function init(): void {
    if (
      !mediaListenerAttached &&
      typeof window !== 'undefined' &&
      typeof window.matchMedia === 'function'
    ) {
      const mql = window.matchMedia('(prefers-color-scheme: dark)');
      const handler = (event: MediaQueryListEvent) => {
        systemPrefersDark.value = event.matches;
        persistAndApply();
      };
      mql.addEventListener('change', handler);
      mediaListenerAttached = true;
    }
    void setAppLocale(locale.value);
    persistAndApply();
  }

  function applyFromUser(user: {
    theme?: string;
    oledDark?: boolean;
    themeAccent?: string;
    uiFont?: string;
    locale?: string;
  }): void {
    if (user.theme === 'light' || user.theme === 'dark' || user.theme === 'system') {
      theme.value = user.theme;
    }
    if (typeof user.oledDark === 'boolean') {
      oledDark.value = user.oledDark;
    }
    if (
      user.themeAccent === 'emerald' ||
      user.themeAccent === 'blue' ||
      user.themeAccent === 'violet' ||
      user.themeAccent === 'amber'
    ) {
      accent.value = user.themeAccent;
    }
    if (user.uiFont === 'default' || user.uiFont === 'atkinson') {
      uiFont.value = user.uiFont;
    }
    if (user.locale === 'fr' || user.locale === 'en') {
      locale.value = user.locale;
      void setAppLocale(user.locale);
    }
    persistAndApply();
  }

  function setTheme(next: ThemeMode): void {
    theme.value = next;
    persistAndApply();
  }

  function setOledDark(next: boolean): void {
    oledDark.value = next;
    persistAndApply();
  }

  function setAccent(next: AccentName): void {
    accent.value = next;
    persistAndApply();
  }

  function setUiFont(next: UiFont): void {
    uiFont.value = next;
    persistAndApply();
  }

  async function setLocale(next: SupportedLocale): Promise<void> {
    locale.value = next;
    await setAppLocale(next);
    persistAndApply();
  }

  return {
    theme,
    oledDark,
    accent,
    uiFont,
    locale,
    resolvedSurface,
    init,
    applyFromUser,
    setTheme,
    setOledDark,
    setAccent,
    setUiFont,
    setLocale,
  };
});

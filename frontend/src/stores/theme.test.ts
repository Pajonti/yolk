import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { createPinia, setActivePinia } from 'pinia';
import { useThemeStore } from './theme';

function createMemoryStorage(): Storage {
  const map = new Map<string, string>();
  return {
    get length() {
      return map.size;
    },
    clear: () => map.clear(),
    getItem: (key: string) => map.get(key) ?? null,
    key: (index: number) => Array.from(map.keys())[index] ?? null,
    removeItem: (key: string) => {
      map.delete(key);
    },
    setItem: (key: string, value: string) => {
      map.set(key, String(value));
    },
  };
}

describe('theme store & anti-FOUC bootstrap script', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    vi.stubGlobal('localStorage', createMemoryStorage());
    document.documentElement.removeAttribute('data-theme');
    document.documentElement.removeAttribute('data-accent');
    document.documentElement.removeAttribute('data-font');
    document.documentElement.classList.remove('dark');
    document.head.innerHTML =
      '<link id="yolk-favicon" rel="icon" href="/favicon.svg" /><meta name="theme-color" content="#047857" />';
  });

  it('applies OLED dark mode, amber accent, Atkinson font and dynamic SVG favicon', () => {
    const store = useThemeStore();
    store.setTheme('dark');
    store.setOledDark(true);
    store.setAccent('amber');
    store.setUiFont('atkinson');

    expect(store.resolvedSurface).toBe('oled');
    expect(document.documentElement.getAttribute('data-theme')).toBe('oled');
    expect(document.documentElement.getAttribute('data-accent')).toBe('amber');
    expect(document.documentElement.getAttribute('data-font')).toBe('atkinson');
    expect(document.documentElement.classList.contains('dark')).toBe(true);

    const favicon = document.getElementById('yolk-favicon') as HTMLLinkElement;
    expect(favicon.href).toContain('data:image/svg+xml');
    expect(decodeURIComponent(favicon.href)).toContain('#F59E0B');
  });

  it('anti-FOUC public/theme-bootstrap.js hydrates DOM attributes before Vue mounts', () => {
    localStorage.setItem(
      'yolk.theme.v1',
      JSON.stringify({
        theme: 'dark',
        oledDark: true,
        accent: 'violet',
        uiFont: 'atkinson',
        locale: 'en',
      }),
    );

    const scriptPath = resolve(process.cwd(), 'public/theme-bootstrap.js');
    const code = readFileSync(scriptPath, 'utf8');
    // Execute pre-paint bootstrap script
    new Function(code)();

    expect(document.documentElement.getAttribute('data-theme')).toBe('oled');
    expect(document.documentElement.getAttribute('data-accent')).toBe('violet');
    expect(document.documentElement.getAttribute('data-font')).toBe('atkinson');
    expect(document.documentElement.getAttribute('lang')).toBe('en');
  });
});

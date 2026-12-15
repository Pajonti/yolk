import { createI18n } from 'vue-i18n';
import fr from './locales/fr.json';

export type SupportedLocale = 'fr' | 'en';
type MessageSchema = typeof fr;

export const i18n = createI18n<[MessageSchema], SupportedLocale, false>({
  legacy: false,
  locale: 'fr',
  fallbackLocale: 'fr',
  messages: {
    fr,
  } as Record<SupportedLocale, MessageSchema>,
});

const loadedLocales = new Set<SupportedLocale>(['fr']);

export async function setAppLocale(locale: SupportedLocale): Promise<void> {
  if (!loadedLocales.has(locale) && locale === 'en') {
    const module = await import('./locales/en.json');
    i18n.global.setLocaleMessage('en', module.default);
    loadedLocales.add('en');
  }
  i18n.global.locale.value = locale;
  if (typeof document !== 'undefined') {
    document.documentElement.setAttribute('lang', locale);
  }
}

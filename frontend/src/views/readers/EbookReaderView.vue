<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { useI18n } from 'vue-i18n';
import {
  ArrowLeft,
  ChevronLeft,
  ChevronRight,
  List,
  Search,
  Settings2,
  Bookmark,
  NotebookPen,
  HelpCircle,
  Upload,
  Highlighter,
  Trash2,
  Headphones,
} from 'lucide-vue-next';
import YDialog from '@/components/ui/YDialog.vue';
import YButton from '@/components/ui/YButton.vue';
import { apiRequest } from '@/api/client';
import { useToastStore } from '@/stores/toast';
import { useAudioPlayerStore } from '@/stores/audioPlayer';
import {
  buildFoliateUserCss,
  createStreamingEpubLoader,
  DEFAULT_EBOOK_PREFS,
  EBOOK_THEMES,
  type EbookReaderPrefs,
} from '@/readers/foliateStreamingLoader';
import type { CustomFontView, EpubInfoResponse, NotebookEntryView, WorkProgressView } from '@/api/types';

interface FoliateViewElement extends HTMLElement {
  open: (book: unknown) => Promise<void>;
  init: (opts?: { lastLocation?: string; showTextStart?: boolean }) => Promise<void>;
  goLeft: () => Promise<void>;
  goRight: () => Promise<void>;
  goTo: (target: string) => Promise<void>;
  goToFraction: (frac: number) => Promise<void>;
  search: (opts: { query: string }) => AsyncGenerator<{ label?: string; subitems?: Array<{ cfi: string; excerpt: { pre: string; match: string; post: string } }> }>;
  addAnnotation: (ann: { value: string }, remove?: boolean) => Promise<void>;
  close: () => void;
  book?: { toc?: Array<{ label: string; href: string; subitems?: unknown[] }>; metadata?: { title?: string } };
  renderer?: {
    setAttribute: (name: string, val: string) => void;
    setStyles?: (css: string) => void;
    getContents?: () => Array<{ doc?: Document; index?: number }>;
  };
  getCFI?: (index: number, range: Range) => string;
}

const { t } = useI18n();
const route = useRoute();
const router = useRouter();
const toast = useToastStore();
const audioPlayer = useAudioPlayerStore();

const fileId = computed(() => String(route.params.fileId ?? ''));
const workId = ref(route.query.workId ? String(route.query.workId) : '');
const initialCfi = computed(() => (route.query.cfi ? String(route.query.cfi) : ''));

const mountContainer = ref<HTMLElement | null>(null);
const loading = ref(true);
const loadError = ref('');
const bookTitle = ref('Lecteur E-book');
const toc = ref<Array<{ label: string; href: string }>>([]);
const currentCfi = ref('');
const currentChapter = ref('');
const progressPct = ref(0);

const activePanel = ref<'none' | 'toc' | 'search' | 'settings' | 'notebook'>('none');
const shortcutsOpen = ref(false);
const prefsScope = ref<'GLOBAL' | 'WORK'>('GLOBAL');
const prefs = ref<EbookReaderPrefs>({ ...DEFAULT_EBOOK_PREFS });
const customFonts = ref<CustomFontView[]>([]);
const notebookEntries = ref<NotebookEntryView[]>([]);

// Intra-book search
const searchQuery = ref('');
const searching = ref(false);
const searchGroups = ref<Array<{ label: string; items: Array<{ cfi: string; pre: string; match: string; post: string }> }>>([]);

// Quick highlight / note composer
const pendingSelection = ref<{ cfi: string; text: string } | null>(null);
const highlightColor = ref('amber');
const highlightStyle = ref('highlight');
const noteDraft = ref('');

let viewEl: FoliateViewElement | null = null;
let wakeLock: { release: () => Promise<void> } | null = null;
let sessionStartedAt = Date.now();
let syncTimer: ReturnType<typeof setTimeout> | null = null;

const currentTheme = computed(() => EBOOK_THEMES.find((x) => x.id === prefs.value.themeId) ?? EBOOK_THEMES[0]!);

function applyRendererStyles(): void {
  if (!viewEl?.renderer) return;
  viewEl.renderer.setAttribute('flow', prefs.value.flow);
  viewEl.renderer.setAttribute('max-column-count', String(prefs.value.maxColumns));
  viewEl.renderer.setAttribute('gap', `${Math.round(prefs.value.marginPx / 2)}%`);
  viewEl.renderer.setAttribute('max-inline-size', `${Math.max(520, 960 - prefs.value.marginPx * 3)}px`);
  viewEl.renderer.setStyles?.(buildFoliateUserCss(prefs.value, customFonts.value));
}

async function persistPrefs(): Promise<void> {
  applyRendererStyles();
  await apiRequest('/api/v1/reader-preferences', {
    method: 'PUT',
    body: {
      readerKind: 'EBOOK',
      scopeType: prefsScope.value,
      workId: prefsScope.value === 'WORK' ? workId.value : null,
      prefsJson: JSON.stringify(prefs.value),
    },
  }).catch(() => {});
}

watch(prefs, () => void persistPrefs(), { deep: true });

function scheduleProgressSync(cfi: string, pct: number): void {
  if (syncTimer) clearTimeout(syncTimer);
  syncTimer = setTimeout(async () => {
    const elapsedSec = Math.max(0, Math.round((Date.now() - sessionStartedAt) / 1000));
    sessionStartedAt = Date.now();
    await apiRequest(`/api/v1/files/${fileId.value}/progress`, {
      method: 'PUT',
      body: {
        positionData: cfi,
        progressPercent: pct,
        sessionDurationSeconds: elapsedSec >= 5 ? elapsedSec : 0,
        deviceName: 'Yolk Web Reader',
      },
    }).catch(() => {});
  }, 1200);
}

async function loadNotebookAndFonts(): Promise<void> {
  const [fonts, notes] = await Promise.all([
    apiRequest<CustomFontView[]>('/api/v1/fonts').catch(() => []),
    workId.value ? apiRequest<NotebookEntryView[]>(`/api/v1/notebook?workId=${encodeURIComponent(workId.value)}`).catch(() => []) : Promise.resolve([]),
  ]);
  customFonts.value = fonts;
  notebookEntries.value = notes;
}

async function initReader(): Promise<void> {
  loading.value = true;
  loadError.value = '';
  try {
    // Load preferences & file metadata
    const epubInfo = await apiRequest<EpubInfoResponse>(`/api/v1/reader/epub/${fileId.value}/info`).catch(() => null);
    if (epubInfo && !workId.value) workId.value = epubInfo.workId;
    if (epubInfo?.fileName) bookTitle.value = epubInfo.fileName;

    const [prefsRes, progRes] = await Promise.all([
      apiRequest<{ effectivePrefsJson: string; workPrefsJson: string }>(
        `/api/v1/reader-preferences?readerKind=EBOOK${workId.value ? `&workId=${encodeURIComponent(workId.value)}` : ''}`,
      ).catch(() => null),
      workId.value ? apiRequest<WorkProgressView>(`/api/v1/works/${workId.value}/progress`).catch(() => null) : Promise.resolve(null),
      loadNotebookAndFonts(),
    ]);

    if (prefsRes?.effectivePrefsJson) {
      try {
        prefs.value = { ...DEFAULT_EBOOK_PREFS, ...(JSON.parse(prefsRes.effectivePrefsJson) as Partial<EbookReaderPrefs>) };
        if (prefsRes.workPrefsJson) prefsScope.value = 'WORK';
      } catch {
        // Keep default
      }
    }

    // Load foliate-js web component
    await import('foliate-js/view.js');
    if (!mountContainer.value) return;

    const el = document.createElement('foliate-view') as FoliateViewElement;
    el.style.display = 'block';
    el.style.width = '100%';
    el.style.height = '100%';
    mountContainer.value.innerHTML = '';
    mountContainer.value.appendChild(el);
    viewEl = el;

    el.addEventListener('relocate', (ev: Event) => {
      const detail = (ev as CustomEvent).detail as {
        cfi?: string;
        fraction?: number;
        tocItem?: { label?: string };
      };
      if (detail.cfi) currentCfi.value = detail.cfi;
      if (typeof detail.fraction === 'number') {
        progressPct.value = Math.round(detail.fraction * 1000) / 10;
      }
      if (detail.tocItem?.label) currentChapter.value = detail.tocItem.label;
      if (detail.cfi) scheduleProgressSync(detail.cfi, progressPct.value);
    });

    el.addEventListener('load', (ev: Event) => {
      const detail = (ev as CustomEvent).detail as { doc?: Document; index?: number };
      applyRendererStyles();
      if (detail.doc && typeof detail.index === 'number') {
        const idx = detail.index;
        detail.doc.addEventListener('mouseup', () => {
          const sel = detail.doc?.getSelection();
          if (!sel || sel.isCollapsed) return;
          const text = sel.toString().trim();
          if (text.length < 2) return;
          try {
            const cfi = el.getCFI?.(idx, sel.getRangeAt(0)) ?? currentCfi.value;
            pendingSelection.value = { cfi, text };
          } catch {
            pendingSelection.value = { cfi: currentCfi.value, text };
          }
        });
      }
    });

    const isEpub = epubInfo && ['EPUB', 'KEPUB'].includes(epubInfo.fileType.toUpperCase());
    if (isEpub && epubInfo) {
      const { EPUB } = await import('foliate-js/epub.js');
      const loader = createStreamingEpubLoader(fileId.value, epubInfo);
      const book = await new EPUB(loader).init();
      await el.open(book);
    } else {
      const rawRes = await fetch(`/api/v1/reader/ebook/${fileId.value}/raw`, { credentials: 'include' });
      if (!rawRes.ok) throw new Error(`HTTP ${rawRes.status}`);
      const blob = await rawRes.blob();
      const file = new File([blob], epubInfo?.fileName ?? 'book.mobi');
      await el.open(file);
    }

    if (el.book?.metadata?.title) {
      bookTitle.value = String(el.book.metadata.title);
    }
    const rawToc = el.book?.toc ?? [];
    toc.value = rawToc.map((item) => ({ label: item.label, href: item.href }));

    const savedFileProg = progRes?.files.find((f) => f.mediaFileId === fileId.value);
    const resumeCfi = initialCfi.value || savedFileProg?.positionData || '';
    await el.init(resumeCfi ? { lastLocation: resumeCfi } : { showTextStart: true });
    applyRendererStyles();

    // Render existing highlights in overlay
    for (const entry of notebookEntries.value) {
      if (entry.anchorType === 'CFI' && entry.entryType === 'HIGHLIGHT') {
        await el.addAnnotation({ value: entry.anchorValue }).catch(() => {});
      }
    }

    // Request Screen Wake Lock if supported
    const nav = navigator as Navigator & { wakeLock?: { request: (t: string) => Promise<{ release: () => Promise<void> }> } };
    wakeLock = (await nav.wakeLock?.request('screen').catch(() => null)) ?? null;
  } catch (err) {
    loadError.value = err instanceof Error ? err.message : 'Impossible d\'ouvrir cet e-book';
  } finally {
    loading.value = false;
  }
}

async function runIntraBookSearch(): Promise<void> {
  if (!viewEl || !searchQuery.value.trim()) return;
  searching.value = true;
  searchGroups.value = [];
  try {
    for await (const res of viewEl.search({ query: searchQuery.value.trim() })) {
      if (res && res.subitems && res.subitems.length > 0) {
        searchGroups.value.push({
          label: res.label || 'Chapitre',
          items: res.subitems.map((s) => ({
            cfi: s.cfi,
            pre: s.excerpt.pre,
            match: s.excerpt.match,
            post: s.excerpt.post,
          })),
        });
      }
    }
  } finally {
    searching.value = false;
  }
}

async function saveHighlightOrNote(entryType: 'HIGHLIGHT' | 'NOTE' | 'BOOKMARK'): Promise<void> {
  if (!workId.value) return;
  const anchorValue = pendingSelection.value?.cfi || currentCfi.value || 'start';
  const created = await apiRequest<NotebookEntryView>('/api/v1/notebook', {
    method: 'POST',
    body: {
      workId: workId.value,
      mediaFileId: fileId.value,
      entryType,
      anchorType: 'CFI',
      anchorValue,
      selectedText: pendingSelection.value?.text ?? null,
      noteContent: noteDraft.value.trim() || null,
      style: highlightStyle.value,
      color: highlightColor.value,
      chapterTitle: currentChapter.value || null,
    },
  });
  notebookEntries.value = [created, ...notebookEntries.value];
  if (entryType === 'HIGHLIGHT' && viewEl) {
    await viewEl.addAnnotation({ value: anchorValue }).catch(() => {});
  }
  pendingSelection.value = null;
  noteDraft.value = '';
  toast.push(t('common.saved'), 'success');
}

async function deleteNote(id: string): Promise<void> {
  await apiRequest(`/api/v1/notebook/${id}`, { method: 'DELETE' });
  notebookEntries.value = notebookEntries.value.filter((n) => n.id !== id);
}

async function uploadCustomFont(e: Event): Promise<void> {
  const input = e.target as HTMLInputElement;
  const f = input.files?.[0];
  if (!f) return;
  const fd = new FormData();
  fd.append('file', f);
  const created = await apiRequest<CustomFontView>('/api/v1/fonts', { method: 'POST', body: fd });
  customFonts.value = [...customFonts.value, created];
  prefs.value.fontFamily = created.familyName;
  toast.push(`Police ${created.familyName} ajoutée`, 'success');
  input.value = '';
}

function onKeyDown(e: KeyboardEvent): void {
  if ((e.target as HTMLElement)?.tagName === 'INPUT' || (e.target as HTMLElement)?.tagName === 'TEXTAREA') return;
  if (e.key === 'ArrowRight' || e.key === 'PageDown' || e.key === ' ') {
    e.preventDefault();
    void viewEl?.goRight();
  } else if (e.key === 'ArrowLeft' || e.key === 'PageUp') {
    e.preventDefault();
    void viewEl?.goLeft();
  } else if (e.key === '?') {
    shortcutsOpen.value = !shortcutsOpen.value;
  } else if (e.key === 'Escape') {
    activePanel.value = 'none';
    pendingSelection.value = null;
  }
}

onMounted(() => {
  window.addEventListener('keydown', onKeyDown);
  void initReader();
});

onUnmounted(() => {
  window.removeEventListener('keydown', onKeyDown);
  if (syncTimer) clearTimeout(syncTimer);
  viewEl?.close();
  void wakeLock?.release().catch(() => {});
});
</script>

<template>
  <div
    class="fixed inset-0 flex flex-col overflow-hidden"
    :class="audioPlayer.isVisible ? 'pb-20' : ''"
    :style="{ backgroundColor: currentTheme.bg, color: currentTheme.fg }"
  >
    <!-- Top Reader Chrome -->
    <header
      class="flex h-12 shrink-0 items-center justify-between gap-2 border-b px-3 text-xs"
      :style="{ borderColor: currentTheme.dark ? 'rgba(255,255,255,0.12)' : 'rgba(0,0,0,0.1)' }"
    >
      <div class="flex items-center gap-2 min-w-0">
        <button
          type="button"
          class="inline-flex items-center gap-1 rounded-md px-2 py-1 hover:bg-black/10 cursor-pointer"
          @click="workId ? router.push({ name: 'work-detail', params: { id: workId } }) : router.back()"
        >
          <ArrowLeft class="h-4 w-4" />
          <span class="hidden sm:inline">{{ t('reader.back') }}</span>
        </button>
        <span class="truncate font-semibold text-sm">{{ bookTitle }}</span>
        <span v-if="currentChapter" class="hidden md:inline truncate opacity-65">· {{ currentChapter }}</span>
      </div>

      <div class="flex items-center gap-1">
        <button
          v-if="workId"
          type="button"
          class="rounded-md p-2 hover:bg-black/10 cursor-pointer"
          :title="t('audio.readAndListen')"
          @click="audioPlayer.session?.workId === workId ? audioPlayer.togglePlay() : audioPlayer.startWork(workId)"
        >
          <Headphones class="h-4 w-4" />
        </button>
        <button type="button" class="rounded-md p-2 hover:bg-black/10 cursor-pointer" :title="t('reader.toc')" @click="activePanel = activePanel === 'toc' ? 'none' : 'toc'">
          <List class="h-4 w-4" />
        </button>
        <button type="button" class="rounded-md p-2 hover:bg-black/10 cursor-pointer" :title="t('reader.search')" @click="activePanel = activePanel === 'search' ? 'none' : 'search'">
          <Search class="h-4 w-4" />
        </button>
        <button type="button" class="rounded-md p-2 hover:bg-black/10 cursor-pointer" :title="t('reader.addBookmark')" @click="saveHighlightOrNote('BOOKMARK')">
          <Bookmark class="h-4 w-4" />
        </button>
        <button type="button" class="rounded-md p-2 hover:bg-black/10 cursor-pointer" :title="t('reader.notebook')" @click="activePanel = activePanel === 'notebook' ? 'none' : 'notebook'">
          <NotebookPen class="h-4 w-4" />
        </button>
        <button type="button" class="rounded-md p-2 hover:bg-black/10 cursor-pointer" :title="t('reader.settings')" @click="activePanel = activePanel === 'settings' ? 'none' : 'settings'">
          <Settings2 class="h-4 w-4" />
        </button>
        <button type="button" class="rounded-md p-2 hover:bg-black/10 cursor-pointer" :title="t('reader.shortcuts')" @click="shortcutsOpen = true">
          <HelpCircle class="h-4 w-4" />
        </button>
      </div>
    </header>

    <!-- Reader Viewport + Optional Side Drawer -->
    <div class="relative flex flex-1 min-h-0">
      <button
        type="button"
        class="hidden sm:flex w-10 shrink-0 items-center justify-center opacity-40 hover:opacity-100 cursor-pointer"
        aria-label="Page précédente"
        @click="viewEl?.goLeft()"
      >
        <ChevronLeft class="h-6 w-6" />
      </button>

      <div class="relative flex-1 min-w-0 h-full">
        <div v-if="loading" class="absolute inset-0 flex items-center justify-center text-sm opacity-70">
          {{ t('common.loading') }}
        </div>
        <div v-else-if="loadError" class="absolute inset-0 flex items-center justify-center p-6 text-center text-sm">
          {{ loadError }}
        </div>
        <div ref="mountContainer" class="h-full w-full" />

        <!-- Floating Selection Highlight / Note Popover -->
        <div
          v-if="pendingSelection"
          class="absolute bottom-4 left-1/2 z-30 -translate-x-1/2 w-[min(92vw,420px)] rounded-xl border border-[var(--yolk-border)] bg-[var(--yolk-surface)] text-[var(--yolk-fg)] p-3 shadow-xl space-y-2 text-xs"
        >
          <div class="line-clamp-2 italic text-[var(--yolk-fg-muted)]">« {{ pendingSelection.text }} »</div>
          <div class="flex flex-wrap items-center gap-2">
            <select v-model="highlightStyle" class="yolk-input rounded px-2 py-1 text-xs">
              <option value="highlight">Surligner</option>
              <option value="underline">Souligner</option>
              <option value="strikethrough">Barrer</option>
              <option value="outline">Encadrer</option>
            </select>
            <div class="flex gap-1">
              <button
                v-for="c in ['amber', 'emerald', 'blue', 'violet', 'rose']"
                :key="c"
                type="button"
                class="h-5 w-5 rounded-full border cursor-pointer"
                :class="highlightColor === c ? 'ring-2 ring-[var(--yolk-accent)]' : ''"
                :style="{ backgroundColor: c === 'amber' ? '#F59E0B' : c === 'emerald' ? '#10B981' : c === 'blue' ? '#3B82F6' : c === 'violet' ? '#8B5CF6' : '#F43F5E' }"
                @click="highlightColor = c"
              />
            </div>
          </div>
          <input v-model="noteDraft" placeholder="Ajouter une note (optionnel)…" class="yolk-input w-full rounded-md px-2.5 py-1.5 text-xs" />
          <div class="flex justify-end gap-2">
            <YButton variant="secondary" @click="pendingSelection = null">Annuler</YButton>
            <YButton @click="saveHighlightOrNote('HIGHLIGHT')">
              <Highlighter class="h-3.5 w-3.5" />
              {{ t('reader.highlight') }}
            </YButton>
          </div>
        </div>
      </div>

      <button
        type="button"
        class="hidden sm:flex w-10 shrink-0 items-center justify-center opacity-40 hover:opacity-100 cursor-pointer"
        aria-label="Page suivante"
        @click="viewEl?.goRight()"
      >
        <ChevronRight class="h-6 w-6" />
      </button>

      <!-- Side Drawer -->
      <aside
        v-if="activePanel !== 'none'"
        class="w-80 max-w-[90vw] shrink-0 overflow-y-auto border-l border-[var(--yolk-border)] bg-[var(--yolk-surface)] text-[var(--yolk-fg)] p-4 space-y-4 text-xs"
      >
        <!-- TOC -->
        <template v-if="activePanel === 'toc'">
          <h2 class="text-sm font-semibold">{{ t('reader.toc') }}</h2>
          <ul class="divide-y divide-[var(--yolk-border)]">
            <li v-for="(item, idx) in toc" :key="idx">
              <button
                type="button"
                class="w-full py-2 text-left hover:text-[var(--yolk-accent-text)] cursor-pointer truncate"
                @click="viewEl?.goTo(item.href)"
              >
                {{ item.label }}
              </button>
            </li>
          </ul>
        </template>

        <!-- Search -->
        <template v-else-if="activePanel === 'search'">
          <h2 class="text-sm font-semibold">{{ t('reader.search') }}</h2>
          <form class="flex gap-1.5" @submit.prevent="runIntraBookSearch">
            <input v-model="searchQuery" placeholder="Mot-clé dans le livre…" class="yolk-input flex-1 rounded-md px-2.5 py-1.5 text-xs" />
            <YButton type="submit" :disabled="searching">OK</YButton>
          </form>
          <div v-for="(grp, gIdx) in searchGroups" :key="gIdx" class="space-y-1">
            <div class="font-semibold text-[var(--yolk-fg-muted)]">{{ grp.label }}</div>
            <button
              v-for="(hit, hIdx) in grp.items"
              :key="hIdx"
              type="button"
              class="block w-full rounded-md border border-[var(--yolk-border)] p-2 text-left hover:bg-[var(--yolk-surface-subtle)] cursor-pointer"
              @click="viewEl?.goTo(hit.cfi)"
            >
              {{ hit.pre }}<mark class="bg-amber-200 text-black px-0.5 rounded">{{ hit.match }}</mark>{{ hit.post }}
            </button>
          </div>
        </template>

        <!-- Notebook -->
        <template v-else-if="activePanel === 'notebook'">
          <h2 class="text-sm font-semibold">{{ t('reader.notebook') }} ({{ notebookEntries.length }})</h2>
          <ul class="space-y-2">
            <li v-for="n in notebookEntries" :key="n.id" class="rounded-lg border border-[var(--yolk-border)] p-2.5 space-y-1">
              <div class="flex items-center justify-between">
                <span class="font-semibold">{{ n.entryType }}</span>
                <div class="flex gap-1.5">
                  <button type="button" class="text-[var(--yolk-accent-text)] cursor-pointer" @click="viewEl?.goTo(n.anchorValue)">Aller</button>
                  <button type="button" class="text-[var(--yolk-danger-text)] cursor-pointer" @click="deleteNote(n.id)"><Trash2 class="h-3.5 w-3.5" /></button>
                </div>
              </div>
              <div v-if="n.selectedText" class="italic text-[var(--yolk-fg-muted)] line-clamp-3">« {{ n.selectedText }} »</div>
              <div v-if="n.noteContent">{{ n.noteContent }}</div>
            </li>
          </ul>
        </template>

        <!-- Appearance Settings (13 themes, fonts, flow, columns, custom font upload) -->
        <template v-else-if="activePanel === 'settings'">
          <div class="flex items-center justify-between">
            <h2 class="text-sm font-semibold">{{ t('reader.settings') }}</h2>
            <select v-model="prefsScope" class="yolk-input rounded px-2 py-0.5 text-[11px]">
              <option value="GLOBAL">Global</option>
              <option value="WORK">Ce livre</option>
            </select>
          </div>

          <div class="space-y-1.5">
            <div class="font-medium text-[var(--yolk-fg-muted)]">Thèmes de lecture (13)</div>
            <div class="grid grid-cols-2 gap-1.5">
              <button
                v-for="th in EBOOK_THEMES"
                :key="th.id"
                type="button"
                class="rounded-lg border px-2 py-1.5 text-left text-[11px] font-medium cursor-pointer"
                :class="prefs.themeId === th.id ? 'ring-2 ring-[var(--yolk-accent)]' : ''"
                :style="{ backgroundColor: th.bg, color: th.fg, borderColor: 'var(--yolk-border)' }"
                @click="prefs.themeId = th.id"
              >
                {{ th.name }}
              </button>
            </div>
          </div>

          <div class="grid grid-cols-2 gap-2">
            <div class="space-y-1">
              <label class="text-[var(--yolk-fg-muted)]">Mode</label>
              <select v-model="prefs.flow" class="yolk-input w-full rounded px-2 py-1">
                <option value="paginated">Paginé</option>
                <option value="scrolled">Défilement continu</option>
              </select>
            </div>
            <div class="space-y-1">
              <label class="text-[var(--yolk-fg-muted)]">Colonnes</label>
              <select v-model.number="prefs.maxColumns" class="yolk-input w-full rounded px-2 py-1">
                <option :value="1">1 colonne</option>
                <option :value="2">2 colonnes</option>
                <option :value="3">3 colonnes</option>
                <option :value="4">4 colonnes</option>
              </select>
            </div>
          </div>

          <div class="space-y-1">
            <label class="text-[var(--yolk-fg-muted)]">Police</label>
            <select v-model="prefs.fontFamily" class="yolk-input w-full rounded px-2 py-1">
              <option value="serif">Serif éditorial</option>
              <option value="sans">Sans-serif</option>
              <option value="atkinson">Atkinson Hyperlegible</option>
              <option v-for="cf in customFonts" :key="cf.id" :value="cf.familyName">{{ cf.familyName }} (perso)</option>
            </select>
            <label class="mt-1 inline-flex items-center gap-1 text-[11px] text-[var(--yolk-accent-text)] cursor-pointer hover:underline">
              <Upload class="h-3 w-3" />
              Importer une police (.ttf/.otf/.woff2)
              <input type="file" accept=".ttf,.otf,.woff,.woff2" class="hidden" @change="uploadCustomFont" />
            </label>
          </div>

          <div class="space-y-2">
            <label class="block">
              Taille : {{ prefs.fontSizePx }}px
              <input v-model.number="prefs.fontSizePx" type="range" min="13" max="32" class="w-full accent-[var(--yolk-accent)]" />
            </label>
            <label class="block">
              Interligne : {{ prefs.lineHeight }}
              <input v-model.number="prefs.lineHeight" type="range" min="1.2" max="2.4" step="0.05" class="w-full accent-[var(--yolk-accent)]" />
            </label>
            <label class="block">
              Marges : {{ prefs.marginPx }}px
              <input v-model.number="prefs.marginPx" type="range" min="12" max="120" step="4" class="w-full accent-[var(--yolk-accent)]" />
            </label>
          </div>
        </template>
      </aside>
    </div>

    <!-- Bottom Progress Scrubber -->
    <footer
      class="flex h-10 shrink-0 items-center gap-3 border-t px-4 text-xs tabular-nums"
      :style="{ borderColor: currentTheme.dark ? 'rgba(255,255,255,0.12)' : 'rgba(0,0,0,0.1)' }"
    >
      <input
        type="range"
        min="0"
        max="100"
        step="0.5"
        :value="progressPct"
        class="flex-1 accent-[var(--yolk-accent)]"
        @change="viewEl?.goToFraction(Number(($event.target as HTMLInputElement).value) / 100)"
      />
      <span class="font-mono w-12 text-right">{{ progressPct.toFixed(1) }}%</span>
    </footer>

    <YDialog v-model:open="shortcutsOpen" :title="t('reader.shortcuts')" max-width-class="max-w-sm">
      <dl class="space-y-1.5 text-xs">
        <div class="flex justify-between"><dt>Page suivante</dt><dd class="font-mono">→ / Espace / PgDn</dd></div>
        <div class="flex justify-between"><dt>Page précédente</dt><dd class="font-mono">← / PgUp</dd></div>
        <div class="flex justify-between"><dt>Fermer les panneaux</dt><dd class="font-mono">Échap</dd></div>
        <div class="flex justify-between"><dt>Afficher l'aide</dt><dd class="font-mono">?</dd></div>
      </dl>
    </YDialog>
  </div>
</template>

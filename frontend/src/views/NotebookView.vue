<script setup lang="ts">
import { onMounted, ref, watch } from 'vue';
import { RouterLink, useRoute } from 'vue-router';
import { useI18n } from 'vue-i18n';
import { Download, Search, Trash2, BookOpen, Highlighter, StickyNote, Bookmark } from 'lucide-vue-next';
import YButton from '@/components/ui/YButton.vue';
import YBadge from '@/components/ui/YBadge.vue';
import { apiRequest } from '@/api/client';
import { useToastStore } from '@/stores/toast';
import type { NotebookEntryView } from '@/api/types';

const { t } = useI18n();
const route = useRoute();
const toast = useToastStore();

const entries = ref<NotebookEntryView[]>([]);
const searchQuery = ref('');
const entryTypeFilter = ref('');
const workIdFilter = ref(route.query.workId ? String(route.query.workId) : '');
const loading = ref(false);

async function loadEntries(): Promise<void> {
  loading.value = true;
  try {
    const p = new URLSearchParams();
    if (workIdFilter.value) p.set('workId', workIdFilter.value);
    if (entryTypeFilter.value) p.set('entryType', entryTypeFilter.value);
    if (searchQuery.value.trim()) p.set('q', searchQuery.value.trim());
    entries.value = await apiRequest<NotebookEntryView[]>(`/api/v1/notebook?${p.toString()}`);
  } finally {
    loading.value = false;
  }
}

let timer: ReturnType<typeof setTimeout> | null = null;
watch(searchQuery, () => {
  if (timer) clearTimeout(timer);
  timer = setTimeout(() => void loadEntries(), 200);
});
watch([entryTypeFilter, workIdFilter], () => void loadEntries());
onMounted(() => void loadEntries());

async function removeEntry(id: string): Promise<void> {
  await apiRequest(`/api/v1/notebook/${id}`, { method: 'DELETE' });
  toast.push('Entrée supprimée', 'info');
  await loadEntries();
}

function exportUrl(format: 'markdown' | 'json'): string {
  const p = new URLSearchParams({ format });
  if (workIdFilter.value) p.set('workId', workIdFilter.value);
  return `/api/v1/notebook/export?${p.toString()}`;
}

function readerJumpRoute(e: NotebookEntryView) {
  if (!e.mediaFileId) return { name: 'work-detail', params: { id: e.workId } };
  if (e.anchorType === 'PDF_JSON') {
    return { name: 'reader-pdf', params: { fileId: e.mediaFileId }, query: { workId: e.workId, anchor: e.anchorValue } };
  }
  if (e.anchorType === 'PAGE') {
    return { name: 'reader-comic', params: { fileId: e.mediaFileId }, query: { workId: e.workId, page: e.anchorValue } };
  }
  return { name: 'reader-ebook', params: { fileId: e.mediaFileId }, query: { workId: e.workId, cfi: e.anchorValue } };
}
</script>

<template>
  <div class="space-y-5">
    <div class="flex flex-wrap items-center justify-between gap-3">
      <div>
        <h1 class="text-2xl font-semibold tracking-tight">{{ t('notebook.title') }}</h1>
        <p class="text-sm text-[var(--yolk-fg-muted)]">{{ t('notebook.subtitle') }}</p>
      </div>
      <div class="flex flex-wrap items-center gap-2">
        <a :href="exportUrl('markdown')" download="yolk-notebook.md">
          <YButton variant="secondary">
            <Download class="h-3.5 w-3.5" />
            {{ t('notebook.exportMarkdown') }}
          </YButton>
        </a>
        <a :href="exportUrl('json')" download="yolk-notebook.json">
          <YButton variant="secondary">
            <Download class="h-3.5 w-3.5" />
            {{ t('notebook.exportJson') }}
          </YButton>
        </a>
      </div>
    </div>

    <div class="flex flex-wrap items-center gap-2">
      <div class="relative flex-1 min-w-[220px]">
        <Search class="pointer-events-none absolute left-3 top-2.5 h-4 w-4 text-[var(--yolk-fg-muted)]" />
        <input v-model="searchQuery" type="search" :placeholder="t('common.search')" class="yolk-input w-full rounded-lg py-1.5 pl-9 pr-3 text-sm" />
      </div>
      <select v-model="entryTypeFilter" class="yolk-input rounded-lg px-3 py-1.5 text-sm">
        <option value="">Tous les types</option>
        <option value="HIGHLIGHT">Surlignages</option>
        <option value="NOTE">Notes</option>
        <option value="BOOKMARK">Marque-pages</option>
        <option value="PDF_ANNOTATION">Annotations PDF</option>
      </select>
      <YButton v-if="workIdFilter" variant="secondary" @click="workIdFilter = ''">Toutes les œuvres</YButton>
    </div>

    <div v-if="!loading && entries.length === 0" class="rounded-xl yolk-surface py-16 text-center text-sm text-[var(--yolk-fg-muted)]">
      {{ t('notebook.empty') }}
    </div>

    <div v-else class="space-y-3">
      <article v-for="e in entries" :key="e.id" class="rounded-xl yolk-surface p-4 space-y-2">
        <div class="flex flex-wrap items-center justify-between gap-2">
          <div class="flex items-center gap-2 min-w-0">
            <Highlighter v-if="e.entryType === 'HIGHLIGHT'" class="h-4 w-4 shrink-0" :style="{ color: 'var(--yolk-warning-text)' }" />
            <Bookmark v-else-if="e.entryType === 'BOOKMARK'" class="h-4 w-4 shrink-0" :style="{ color: 'var(--yolk-accent-text)' }" />
            <StickyNote v-else class="h-4 w-4 shrink-0 text-[var(--yolk-fg-muted)]" />
            <RouterLink :to="{ name: 'work-detail', params: { id: e.workId } }" class="font-semibold text-sm hover:underline truncate">
              {{ e.workTitle }}
            </RouterLink>
            <YBadge tone="neutral">{{ e.entryType }}</YBadge>
            <span v-if="e.chapterTitle" class="text-xs text-[var(--yolk-fg-muted)] truncate">· {{ e.chapterTitle }}</span>
          </div>
          <div class="flex items-center gap-2 text-xs">
            <RouterLink :to="readerJumpRoute(e)" class="inline-flex items-center gap-1 font-medium hover:underline" :style="{ color: 'var(--yolk-accent-text)' }">
              <BookOpen class="h-3.5 w-3.5" />
              {{ t('notebook.jumpToReader') }}
            </RouterLink>
            <button type="button" class="text-[var(--yolk-fg-muted)] hover:text-[var(--yolk-danger-text)] cursor-pointer" @click="removeEntry(e.id)">
              <Trash2 class="h-3.5 w-3.5" />
            </button>
          </div>
        </div>

        <blockquote
          v-if="e.selectedText"
          class="border-l-2 pl-3 text-sm italic text-[var(--yolk-fg)]"
          :style="{ borderColor: 'var(--yolk-accent)' }"
        >
          « {{ e.selectedText }} »
        </blockquote>
        <p v-if="e.noteContent" class="text-sm text-[var(--yolk-fg)] whitespace-pre-wrap">{{ e.noteContent }}</p>
        <div class="text-[11px] font-mono text-[var(--yolk-fg-muted)]">
          {{ e.anchorType }}: {{ e.anchorValue }}
        </div>
      </article>
    </div>
  </div>
</template>

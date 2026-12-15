<script setup lang="ts">
import { ref, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import { Search, Check, Sparkles } from 'lucide-vue-next';
import YDialog from '@/components/ui/YDialog.vue';
import YButton from '@/components/ui/YButton.vue';
import YBadge from '@/components/ui/YBadge.vue';
import { apiRequest } from '@/api/client';
import { useToastStore } from '@/stores/toast';
import type { MetadataCandidate } from '@/api/types';

const open = defineModel<boolean>('open', { default: false });

const props = defineProps<{
  workId: string;
  initialTitle: string;
  initialAuthor: string;
  initialIsbn?: string;
}>();

const emit = defineEmits<{
  applied: [];
}>();

const { t } = useI18n();
const toast = useToastStore();

const title = ref('');
const author = ref('');
const isbn = ref('');
const applyMode = ref<'FILL_EMPTY' | 'OVERWRITE_ALL' | 'APPEND_TAGS'>('FILL_EMPTY');
const searching = ref(false);
const applying = ref(false);
const candidates = ref<MetadataCandidate[]>([]);
const selectedIdx = ref<number | null>(null);
const streamLog = ref<string[]>([]);
let abortCtrl: AbortController | null = null;

watch(open, (val) => {
  if (val) {
    title.value = props.initialTitle;
    author.value = props.initialAuthor;
    isbn.value = props.initialIsbn ?? '';
    candidates.value = [];
    selectedIdx.value = null;
    streamLog.value = [];
  } else {
    abortCtrl?.abort();
  }
});

async function runStreamSearch(): Promise<void> {
  abortCtrl?.abort();
  abortCtrl = new AbortController();
  candidates.value = [];
  selectedIdx.value = null;
  streamLog.value = [];
  searching.value = true;

  try {
    const params = new URLSearchParams();
    if (title.value.trim()) params.set('title', title.value.trim());
    if (author.value.trim()) params.set('author', author.value.trim());
    if (isbn.value.trim()) params.set('isbn', isbn.value.trim());

    const res = await fetch(`/api/v1/metadata/search/stream?${params.toString()}`, {
      credentials: 'include',
      headers: { Accept: 'text/event-stream' },
      signal: abortCtrl.signal,
    });
    if (!res.ok || !res.body) {
      // Fallback to JSON POST search
      const list = await apiRequest<MetadataCandidate[]>('/api/v1/metadata/search', {
        method: 'POST',
        body: { title: title.value, author: author.value, isbn: isbn.value },
      });
      candidates.value = list;
      return;
    }

    const reader = res.body.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    while (true) {
      const { value, done } = await reader.read();
      if (done) break;
      buffer += decoder.decode(value, { stream: true });
      const blocks = buffer.split('\n\n');
      buffer = blocks.pop() ?? '';
      for (const block of blocks) {
        let eventName = 'message';
        let dataLine = '';
        for (const line of block.split('\n')) {
          if (line.startsWith('event:')) eventName = line.slice(6).trim();
          else if (line.startsWith('data:')) dataLine += line.slice(5).trim();
        }
        if (!dataLine) continue;
        try {
          const payload = JSON.parse(dataLine);
          if (eventName === 'candidate') {
            candidates.value.push(payload as MetadataCandidate);
          } else if (eventName === 'provider_done') {
            streamLog.value.push(`${payload.provider}: ${payload.count} résultat(s)`);
          }
        } catch {
          // Ignore malformed SSE chunk
        }
      }
    }
    if (candidates.value.length > 0 && selectedIdx.value === null) {
      selectedIdx.value = 0;
    }
  } catch (err) {
    if ((err as Error).name !== 'AbortError') {
      toast.push(err instanceof Error ? err.message : 'Erreur de recherche', 'danger');
    }
  } finally {
    searching.value = false;
  }
}

async function applySelected(): Promise<void> {
  if (selectedIdx.value === null) return;
  const candidate = candidates.value[selectedIdx.value];
  if (!candidate) return;
  applying.value = true;
  try {
    await apiRequest(`/api/v1/works/${props.workId}/metadata/apply`, {
      method: 'POST',
      body: {
        candidate,
        mode: applyMode.value,
        selectedFields: [],
      },
    });
    toast.push(t('common.saved'), 'success');
    emit('applied');
    open.value = false;
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur application', 'danger');
  } finally {
    applying.value = false;
  }
}
</script>

<template>
  <YDialog v-model:open="open" :title="t('work.matchMetadata')" max-width-class="max-w-3xl">
    <div class="space-y-4">
      <form class="grid gap-2 sm:grid-cols-4" @submit.prevent="runStreamSearch">
        <input v-model="title" type="text" placeholder="Titre" class="yolk-input rounded-lg px-3 py-1.5 text-sm sm:col-span-2" />
        <input v-model="author" type="text" placeholder="Auteur" class="yolk-input rounded-lg px-3 py-1.5 text-sm" />
        <input v-model="isbn" type="text" placeholder="ISBN / ASIN" class="yolk-input rounded-lg px-3 py-1.5 text-sm font-mono" />
        <div class="sm:col-span-4 flex flex-wrap items-center justify-between gap-2">
          <div class="flex items-center gap-2 text-xs">
            <span class="text-[var(--yolk-fg-muted)]">Mode :</span>
            <select v-model="applyMode" class="yolk-input rounded-md px-2 py-1 text-xs">
              <option value="FILL_EMPTY">Compléter uniquement les champs vides</option>
              <option value="OVERWRITE_ALL">Remplacer tous les champs non verrouillés</option>
              <option value="APPEND_TAGS">Fusionner tags & catégories</option>
            </select>
          </div>
          <YButton type="submit" :disabled="searching">
            <Search class="h-3.5 w-3.5" />
            {{ searching ? 'Recherche SSE…' : 'Lancer la recherche' }}
          </YButton>
        </div>
      </form>

      <div v-if="streamLog.length" class="flex flex-wrap gap-1.5">
        <YBadge v-for="(line, i) in streamLog" :key="i" tone="neutral">{{ line }}</YBadge>
      </div>

      <div class="max-h-80 overflow-y-auto space-y-2">
        <button
          v-for="(c, idx) in candidates"
          :key="`${c.provider}-${c.externalId}-${idx}`"
          type="button"
          class="flex w-full items-start gap-3 rounded-xl border p-3 text-left transition-colors cursor-pointer"
          :style="
            selectedIdx === idx
              ? { borderColor: 'var(--yolk-accent)', backgroundColor: 'var(--yolk-accent-tint)' }
              : { borderColor: 'var(--yolk-border)', backgroundColor: 'var(--yolk-surface)' }
          "
          @click="selectedIdx = idx"
        >
          <img
            v-if="c.coverUrl"
            :src="c.coverUrl"
            :alt="c.title ?? ''"
            class="h-20 w-14 shrink-0 rounded object-cover border border-[var(--yolk-border)]"
          />
          <div class="min-w-0 flex-1 space-y-1">
            <div class="flex items-center justify-between gap-2">
              <span class="truncate text-sm font-semibold">{{ c.title ?? 'Sans titre' }}</span>
              <span class="flex items-center gap-1.5 shrink-0">
                <YBadge tone="accent">{{ c.provider }}</YBadge>
                <span class="text-xs font-mono text-[var(--yolk-fg-muted)] tabular-nums">
                  {{ Math.round((c.confidence ?? 0) * 100) }}%
                </span>
              </span>
            </div>
            <div class="text-xs text-[var(--yolk-fg-muted)]">
              {{ (c.authors ?? []).join(', ') || '—' }}
              <template v-if="c.publisher"> · {{ c.publisher }}</template>
              <template v-if="c.publishedYear"> ({{ c.publishedYear }})</template>
              <template v-if="c.seriesName"> · {{ c.seriesName }} #{{ c.seriesPosition ?? '?' }}</template>
            </div>
            <p v-if="c.description" class="line-clamp-2 text-xs text-[var(--yolk-fg-muted)]">
              {{ c.description }}
            </p>
          </div>
          <Check v-if="selectedIdx === idx" class="h-4 w-4 shrink-0" :style="{ color: 'var(--yolk-accent-text)' }" />
        </button>

        <div v-if="!searching && candidates.length === 0" class="py-10 text-center text-sm text-[var(--yolk-fg-muted)]">
          <Sparkles class="mx-auto mb-2 h-5 w-5 opacity-60" />
          Lancez une recherche pour interroger en parallèle OpenLibrary, Google Books, Hardcover, BnF, DNB, Audible et ComicVine.
        </div>
      </div>

      <div class="flex justify-end gap-2 pt-2 border-t border-[var(--yolk-border)]">
        <YButton variant="secondary" @click="open = false">{{ t('common.cancel') }}</YButton>
        <YButton :disabled="selectedIdx === null || applying" @click="applySelected">
          {{ applying ? t('common.saving') : 'Appliquer la correspondance' }}
        </YButton>
      </div>
    </div>
  </YDialog>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import { RefreshCw, Check, X, Wand2, Play } from 'lucide-vue-next';
import YButton from '@/components/ui/YButton.vue';
import YBadge from '@/components/ui/YBadge.vue';
import { apiRequest } from '@/api/client';
import { useLibraryStore } from '@/stores/library';
import { useToastStore } from '@/stores/toast';
import type { DropFileView } from '@/api/types';

const { t } = useI18n();
const libraryStore = useLibraryStore();
const toast = useToastStore();

const items = ref<DropFileView[]>([]);
const statusFilter = ref('PENDING_REVIEW');
const loading = ref(false);
const targetLibId = ref('');
const selectedIds = ref<Set<string>>(new Set());

// ReDoS-safe filename regex extractor
const regexPattern = ref('^(?<author>.+?)\\s*-\\s*(?<title>.+?)(?:\\s*\\((?<year>\\d{4})\\))?$');
const regexPreview = ref<Array<{ fileName: string; matched: boolean; groups: Record<string, string>; error?: string }>>([]);

async function loadDrop(): Promise<void> {
  loading.value = true;
  try {
    const q = statusFilter.value ? `?status=${encodeURIComponent(statusFilter.value)}` : '';
    items.value = await apiRequest<DropFileView[]>(`/api/v1/drop/files${q}`);
    if (!targetLibId.value && libraryStore.libraries[0]) {
      targetLibId.value = libraryStore.libraries[0].id;
    }
  } finally {
    loading.value = false;
  }
}

async function scanNow(): Promise<void> {
  await apiRequest('/api/v1/drop/scan', { method: 'POST' });
  toast.push('Scan /ingest terminé', 'success');
  await loadDrop();
  await libraryStore.refreshDropCount();
}

function parseMeta(raw: string | null): Record<string, unknown> {
  if (!raw) return {};
  try {
    return JSON.parse(raw) as Record<string, unknown>;
  } catch {
    return {};
  }
}

async function previewRegex(): Promise<void> {
  const ids = selectedIds.value.size > 0 ? Array.from(selectedIds.value) : items.value.slice(0, 5).map((i) => i.id);
  const res = await apiRequest<{ results: typeof regexPreview.value }>('/api/v1/drop/regex/preview', {
    method: 'POST',
    body: { pattern: regexPattern.value, fileIds: ids },
  });
  regexPreview.value = res.results ?? [];
}

async function applyRegex(): Promise<void> {
  const ids = selectedIds.value.size > 0 ? Array.from(selectedIds.value) : items.value.map((i) => i.id);
  if (ids.length === 0) return;
  await apiRequest('/api/v1/drop/regex/apply', {
    method: 'POST',
    body: { pattern: regexPattern.value, fileIds: ids },
  });
  toast.push('Regex appliquée au lot', 'success');
  await loadDrop();
}

async function finalizeOne(id: string): Promise<void> {
  const libId = targetLibId.value || libraryStore.libraries[0]?.id;
  if (!libId) {
    toast.push('Créez d\'abord une bibliothèque cible', 'warning');
    return;
  }
  await apiRequest('/api/v1/drop/finalize', {
    method: 'POST',
    body: { fileIds: [id], targetLibraryId: libId },
  });
  toast.push('Fichier importé dans le catalogue', 'success');
  await loadDrop();
  await libraryStore.refreshAll();
}

async function finalizeSelected(): Promise<void> {
  const ids = Array.from(selectedIds.value);
  const libId = targetLibId.value || libraryStore.libraries[0]?.id;
  if (!ids.length || !libId) return;
  await apiRequest('/api/v1/drop/finalize', {
    method: 'POST',
    body: { fileIds: ids, targetLibraryId: libId },
  });
  selectedIds.value = new Set();
  toast.push(`${ids.length} fichier(s) finalisé(s)`, 'success');
  await loadDrop();
  await libraryStore.refreshAll();
}

async function rejectOne(id: string): Promise<void> {
  await apiRequest(`/api/v1/drop/files/${id}`, { method: 'DELETE' });
  toast.push('Fichier rejeté', 'info');
  await loadDrop();
  await libraryStore.refreshDropCount();
}

function toggleSelect(id: string): void {
  const next = new Set(selectedIds.value);
  if (next.has(id)) next.delete(id);
  else next.add(id);
  selectedIds.value = next;
}

onMounted(() => void loadDrop());
</script>

<template>
  <div class="space-y-6">
    <div class="flex flex-wrap items-center justify-between gap-3">
      <div>
        <h1 class="text-2xl font-semibold tracking-tight">{{ t('drop.title') }}</h1>
        <p class="text-sm text-[var(--yolk-fg-muted)]">{{ t('drop.subtitle') }}</p>
      </div>
      <div class="flex flex-wrap items-center gap-2">
        <select v-model="statusFilter" class="yolk-input rounded-lg px-2.5 py-1.5 text-xs" @change="loadDrop">
          <option value="PENDING_REVIEW">En attente</option>
          <option value="FINALIZED">Finalisés</option>
          <option value="FAILED">En erreur</option>
          <option value="">Tous</option>
        </select>
        <select v-model="targetLibId" class="yolk-input rounded-lg px-2.5 py-1.5 text-xs">
          <option v-for="l in libraryStore.libraries" :key="l.id" :value="l.id">Cible : {{ l.name }}</option>
        </select>
        <YButton variant="secondary" @click="scanNow">
          <RefreshCw class="h-3.5 w-3.5" />
          {{ t('drop.scanNow') }}
        </YButton>
        <YButton v-if="selectedIds.size > 0" @click="finalizeSelected">
          <Check class="h-3.5 w-3.5" />
          {{ t('drop.finalize') }} ({{ selectedIds.size }})
        </YButton>
      </div>
    </div>

    <!-- Safe Filename Regex Extractor -->
    <section class="rounded-xl yolk-surface p-4 space-y-3">
      <div class="flex items-center gap-2 text-sm font-semibold">
        <Wand2 class="h-4 w-4" :style="{ color: 'var(--yolk-accent-text)' }" />
        {{ t('drop.regexTitle') }}
      </div>
      <div class="flex flex-wrap gap-2">
        <input
          v-model="regexPattern"
          type="text"
          class="yolk-input flex-1 min-w-[260px] rounded-lg px-3 py-1.5 font-mono text-xs"
        />
        <YButton variant="secondary" @click="previewRegex">
          <Play class="h-3.5 w-3.5" />
          {{ t('drop.regexPreview') }}
        </YButton>
        <YButton @click="applyRegex">{{ t('drop.regexApply') }}</YButton>
      </div>
      <ul v-if="regexPreview.length" class="divide-y divide-[var(--yolk-border)] text-xs">
        <li v-for="(p, i) in regexPreview" :key="i" class="flex flex-wrap items-center justify-between gap-2 py-1.5">
          <span class="font-mono truncate">{{ p.fileName }}</span>
          <span v-if="p.error" class="text-[var(--yolk-danger-text)]">{{ p.error }}</span>
          <span v-else-if="p.matched" class="font-mono text-[var(--yolk-success-text)]">{{ JSON.stringify(p.groups) }}</span>
          <span v-else class="text-[var(--yolk-fg-muted)]">Aucune correspondance</span>
        </li>
      </ul>
    </section>

    <!-- Drop Queue -->
    <div v-if="!loading && items.length === 0" class="rounded-xl yolk-surface py-16 text-center text-sm text-[var(--yolk-fg-muted)]">
      {{ t('drop.empty') }}
    </div>

    <div v-else class="space-y-2.5">
      <div
        v-for="item in items"
        :key="item.id"
        class="rounded-xl yolk-surface p-4 flex flex-wrap items-center justify-between gap-4 text-xs"
      >
        <div class="flex items-start gap-3 min-w-0 flex-1">
          <input
            type="checkbox"
            :checked="selectedIds.has(item.id)"
            class="mt-1 rounded cursor-pointer"
            @change="toggleSelect(item.id)"
          />
          <div class="min-w-0 space-y-1">
            <div class="flex flex-wrap items-center gap-2">
              <span class="font-semibold text-sm truncate">{{ item.fileName }}</span>
              <YBadge tone="neutral">{{ item.detectedFormat }}</YBadge>
              <YBadge :tone="item.status === 'FINALIZED' ? 'success' : item.status === 'FAILED' ? 'danger' : 'warning'">
                {{ item.status }}
              </YBadge>
            </div>
            <div class="text-[var(--yolk-fg-muted)]">
              Original : <span class="text-[var(--yolk-fg)]">{{ String(parseMeta(item.originalMetaJson).title ?? '—') }}</span>
              · {{ Array.isArray(parseMeta(item.originalMetaJson).authors) ? (parseMeta(item.originalMetaJson).authors as string[]).join(', ') : '—' }}
            </div>
            <div v-if="item.fetchedMetaJson" class="text-[var(--yolk-accent-text)]">
              Révisé : {{ String(parseMeta(item.fetchedMetaJson).title ?? '—') }}
              · {{ Array.isArray(parseMeta(item.fetchedMetaJson).authors) ? (parseMeta(item.fetchedMetaJson).authors as string[]).join(', ') : '—' }}
            </div>
            <div v-if="item.errorMessage" class="text-[var(--yolk-danger-text)]">{{ item.errorMessage }}</div>
          </div>
        </div>

        <div v-if="item.status === 'PENDING_REVIEW'" class="flex items-center gap-2 shrink-0">
          <YButton @click="finalizeOne(item.id)">
            <Check class="h-3.5 w-3.5" />
            {{ t('drop.finalize') }}
          </YButton>
          <YButton variant="danger" @click="rejectOne(item.id)">
            <X class="h-3.5 w-3.5" />
          </YButton>
        </div>
      </div>
    </div>
  </div>
</template>

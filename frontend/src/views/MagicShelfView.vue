<script setup lang="ts">
import { onMounted, ref, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import { Sparkles, Plus, EyeOff, Trash2, Tablet } from 'lucide-vue-next';
import YButton from '@/components/ui/YButton.vue';
import YBadge from '@/components/ui/YBadge.vue';
import YDialog from '@/components/ui/YDialog.vue';
import WorkCard from '@/components/catalog/WorkCard.vue';
import MagicShelfRuleEditor from '@/components/catalog/MagicShelfRuleEditor.vue';
import { apiRequest } from '@/api/client';
import { useLibraryStore } from '@/stores/library';
import { useToastStore } from '@/stores/toast';
import type { MagicShelfRuleGroup, MagicShelfView, WorkCardView } from '@/api/types';

const { t } = useI18n();
const libraryStore = useLibraryStore();
const toast = useToastStore();

const shelves = ref<MagicShelfView[]>([]);
const activeShelf = ref<MagicShelfView | null>(null);
const works = ref<WorkCardView[]>([]);
const editorOpen = ref(false);

const draftName = ref('');
const draftDesc = ref('');
const draftRule = ref<MagicShelfRuleGroup>({
  op: 'AND',
  rules: [{ field: 'read_status', operator: 'in', value: ['UNREAD', 'UNSET'] }],
});
const previewCount = ref<number | null>(null);
const previewItems = ref<WorkCardView[]>([]);

async function loadAll(): Promise<void> {
  shelves.value = await apiRequest<MagicShelfView[]>('/api/v1/magic-shelves');
  if (!activeShelf.value && shelves.value[0]) {
    await selectShelf(shelves.value[0]);
  }
}

async function selectShelf(s: MagicShelfView): Promise<void> {
  activeShelf.value = s;
  works.value = await apiRequest<WorkCardView[]>(`/api/v1/magic-shelves/${s.id}/works?limit=80`).catch(() => []);
}

let previewTimer: ReturnType<typeof setTimeout> | null = null;
watch(
  draftRule,
  (val) => {
    if (!editorOpen.value) return;
    if (previewTimer) clearTimeout(previewTimer);
    previewTimer = setTimeout(async () => {
      try {
        const res = await apiRequest<{ totalCount: number; items: WorkCardView[] }>('/api/v1/magic-shelves/preview', {
          method: 'POST',
          body: { filterJson: JSON.stringify(val), limit: 6 },
        });
        previewCount.value = res.totalCount;
        previewItems.value = res.items;
      } catch {
        previewCount.value = null;
      }
    }, 240);
  },
  { deep: true },
);

async function createMagicShelf(): Promise<void> {
  if (!draftName.value.trim()) return;
  const created = await apiRequest<MagicShelfView>('/api/v1/magic-shelves', {
    method: 'POST',
    body: {
      name: draftName.value.trim(),
      description: draftDesc.value || null,
      filterJson: JSON.stringify(draftRule.value),
      isPublic: false,
    },
  });
  editorOpen.value = false;
  draftName.value = '';
  draftDesc.value = '';
  toast.push(t('common.saved'), 'success');
  await libraryStore.refreshAll();
  await loadAll();
  await selectShelf(created);
}

async function removeOrHide(s: MagicShelfView): Promise<void> {
  await apiRequest(`/api/v1/magic-shelves/${s.id}`, { method: 'DELETE' });
  activeShelf.value = null;
  works.value = [];
  toast.push(s.isSystem ? 'Modèle masqué' : 'Magic Shelf supprimée', 'success');
  await loadAll();
}

async function toggleMagicFlag(field: 'koboSync' | 'opdsExposed'): Promise<void> {
  if (!activeShelf.value || activeShelf.value.isSystem) return;
  const updated = await apiRequest<MagicShelfView>(`/api/v1/magic-shelves/${activeShelf.value.id}`, {
    method: 'PATCH',
    body: { [field]: !activeShelf.value[field] },
  });
  activeShelf.value = updated;
  shelves.value = shelves.value.map((s) => (s.id === updated.id ? updated : s));
  toast.push(t('common.saved'), 'success');
}

onMounted(() => void loadAll());
</script>

<template>
  <div class="space-y-5">
    <div class="flex flex-wrap items-center justify-between gap-3">
      <h1 class="text-2xl font-semibold tracking-tight">{{ t('shelves.magicTitle') }}</h1>
      <YButton @click="editorOpen = true">
        <Plus class="h-4 w-4" />
        {{ t('shelves.newMagic') }}
      </YButton>
    </div>

    <div class="grid gap-5 lg:grid-cols-[280px_1fr] items-start">
      <aside class="rounded-xl yolk-surface p-3 space-y-1">
        <div
          v-for="s in shelves"
          :key="s.id"
          class="flex items-center justify-between gap-2 rounded-lg px-3 py-2 text-sm cursor-pointer transition-colors"
          :style="activeShelf?.id === s.id ? { backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' } : undefined"
          @click="selectShelf(s)"
        >
          <span class="flex items-center gap-2 min-w-0">
            <Sparkles class="h-4 w-4 shrink-0" />
            <span class="truncate font-medium">{{ s.name }}</span>
          </span>
          <span class="flex items-center gap-1.5 shrink-0 text-xs font-mono tabular-nums">
            {{ s.bookCount }}
            <button
              type="button"
              class="p-0.5 hover:text-[var(--yolk-danger-text)] cursor-pointer"
              :title="s.isSystem ? t('shelves.hideTemplate') : t('common.delete')"
              @click.stop="removeOrHide(s)"
            >
              <EyeOff v-if="s.isSystem" class="h-3.5 w-3.5" />
              <Trash2 v-else class="h-3.5 w-3.5" />
            </button>
          </span>
        </div>
      </aside>

      <div class="space-y-4">
        <div v-if="activeShelf" class="rounded-xl yolk-surface p-4 flex flex-wrap items-center justify-between gap-2">
          <div>
            <div class="flex items-center gap-2">
              <h2 class="text-base font-semibold">{{ activeShelf.name }}</h2>
              <YBadge v-if="activeShelf.isSystem" tone="neutral">Système</YBadge>
            </div>
            <p v-if="activeShelf.description" class="text-xs text-[var(--yolk-fg-muted)]">{{ activeShelf.description }}</p>
          </div>
          <div class="flex flex-wrap items-center gap-2">
            <YButton
              v-if="!activeShelf.isSystem"
              size="sm"
              :variant="activeShelf.koboSync ? 'primary' : 'secondary'"
              @click="toggleMagicFlag('koboSync')"
            >
              <Tablet class="h-3.5 w-3.5" />
              Kobo Sync
            </YButton>
            <YButton
              v-if="!activeShelf.isSystem"
              size="sm"
              :variant="activeShelf.opdsExposed ? 'primary' : 'secondary'"
              @click="toggleMagicFlag('opdsExposed')"
            >
              OPDS
            </YButton>
            <code class="text-[11px] font-mono text-[var(--yolk-fg-muted)] max-w-md truncate">{{ activeShelf.filterJson }}</code>
          </div>
        </div>

        <div v-if="works.length === 0" class="rounded-xl yolk-surface py-16 text-center text-sm text-[var(--yolk-fg-muted)]">
          Aucune œuvre ne correspond à cette règle dynamique.
        </div>
        <div v-else class="grid gap-4 grid-cols-2 sm:grid-cols-3 md:grid-cols-4 lg:grid-cols-5">
          <WorkCard v-for="w in works" :key="w.id" :work="w" />
        </div>
      </div>
    </div>

    <!-- Visual Recursive Rule Builder Dialog -->
    <YDialog v-model:open="editorOpen" :title="t('shelves.newMagic')" max-width-class="max-w-3xl">
      <form class="space-y-4" @submit.prevent="createMagicShelf">
        <div class="grid gap-3 sm:grid-cols-2">
          <div class="space-y-1">
            <label class="text-xs font-medium">Nom</label>
            <input v-model="draftName" required placeholder="Ex. Romans SF non lus (< 400p)" class="yolk-input w-full rounded-lg px-3 py-1.5 text-sm" />
          </div>
          <div class="space-y-1">
            <label class="text-xs font-medium">Description</label>
            <input v-model="draftDesc" class="yolk-input w-full rounded-lg px-3 py-1.5 text-sm" />
          </div>
        </div>

        <MagicShelfRuleEditor v-model="draftRule" />

        <div class="flex items-center justify-between rounded-lg bg-[var(--yolk-surface-subtle)] px-3 py-2 text-xs">
          <span class="font-medium tabular-nums">
            {{ previewCount !== null ? t('shelves.previewMatches', { count: previewCount }) : 'Aperçu dynamique…' }}
          </span>
          <span class="text-[var(--yolk-fg-muted)] truncate max-w-sm">
            {{ previewItems.map((i) => i.title).join(' · ') }}
          </span>
        </div>

        <div class="flex justify-end gap-2">
          <YButton variant="secondary" type="button" @click="editorOpen = false">{{ t('common.cancel') }}</YButton>
          <YButton type="submit">{{ t('common.create') }}</YButton>
        </div>
      </form>
    </YDialog>
  </div>
</template>

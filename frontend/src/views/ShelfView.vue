<script setup lang="ts">
import { computed, onMounted, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import { Bookmark, Plus, Trash2, ArrowUp, ArrowDown, Globe, Lock, ListMusic, Tablet, Rss } from 'lucide-vue-next';
import { useRouter } from 'vue-router';
import YButton from '@/components/ui/YButton.vue';
import YDialog from '@/components/ui/YDialog.vue';
import WorkCard from '@/components/catalog/WorkCard.vue';
import { apiRequest } from '@/api/client';
import { useAuthStore } from '@/stores/auth';
import { useLibraryStore } from '@/stores/library';
import { useToastStore } from '@/stores/toast';
import type { ShelfView, WorkCardView } from '@/api/types';

const { t } = useI18n();
const router = useRouter();
const auth = useAuthStore();
const libraryStore = useLibraryStore();
const toast = useToastStore();

const shelves = ref<ShelfView[]>([]);
const activeShelfId = ref<string | null>(null);
const activeShelf = computed(() => shelves.value.find((s) => s.id === activeShelfId.value) ?? null);
const shelfWorks = ref<WorkCardView[]>([]);
const createOpen = ref(false);
const newShelf = ref({ name: '', description: '', isPublic: false });

async function loadShelves(): Promise<void> {
  shelves.value = await apiRequest<ShelfView[]>('/api/v1/shelves');
  if (!activeShelfId.value && shelves.value[0]) {
    activeShelfId.value = shelves.value[0].id;
  }
  if (activeShelfId.value) {
    await loadShelfWorks(activeShelfId.value);
  }
}

async function loadShelfWorks(id: string): Promise<void> {
  activeShelfId.value = id;
  shelfWorks.value = await apiRequest<WorkCardView[]>(`/api/v1/shelves/${id}/works`).catch(() => []);
}

async function createShelf(): Promise<void> {
  if (!newShelf.value.name.trim()) return;
  const created = await apiRequest<ShelfView>('/api/v1/shelves', {
    method: 'POST',
    body: {
      name: newShelf.value.name.trim(),
      description: newShelf.value.description || null,
      isPublic: newShelf.value.isPublic,
    },
  });
  newShelf.value = { name: '', description: '', isPublic: false };
  createOpen.value = false;
  toast.push(t('common.saved'), 'success');
  await libraryStore.refreshAll();
  await loadShelves();
  await loadShelfWorks(created.id);
}

async function deleteShelf(id: string): Promise<void> {
  if (!window.confirm('Supprimer cette étagère ?')) return;
  await apiRequest(`/api/v1/shelves/${id}`, { method: 'DELETE' });
  activeShelfId.value = null;
  shelfWorks.value = [];
  toast.push(t('common.saved'), 'success');
  await libraryStore.refreshAll();
  await loadShelves();
}

async function moveWork(idx: number, delta: number): Promise<void> {
  if (!activeShelfId.value) return;
  const target = idx + delta;
  if (target < 0 || target >= shelfWorks.value.length) return;
  const next = [...shelfWorks.value];
  [next[idx], next[target]] = [next[target]!, next[idx]!];
  shelfWorks.value = next;
  await apiRequest(`/api/v1/shelves/${activeShelfId.value}/order`, {
    method: 'PUT',
    body: { workIds: next.map((w) => w.id) },
  });
}

async function removeFromShelf(workId: string): Promise<void> {
  if (!activeShelfId.value) return;
  await apiRequest(`/api/v1/shelves/${activeShelfId.value}/works/${workId}`, { method: 'DELETE' });
  await loadShelfWorks(activeShelfId.value);
  await loadShelves();
}

async function convertShelfToPlaylist(): Promise<void> {
  if (!activeShelfId.value) return;
  const created = await apiRequest<{ id: string; itemCount: number }>(`/api/v1/playlists/from-shelf/${activeShelfId.value}`, {
    method: 'POST',
  });
  toast.push(`Playlist audio créée (${created.itemCount} titre(s))`, 'success');
  void router.push({ name: 'playlists' });
}

async function toggleShelfFlag(field: 'koboSync' | 'opdsExposed'): Promise<void> {
  if (!activeShelf.value) return;
  const updated = await apiRequest<ShelfView>(`/api/v1/shelves/${activeShelf.value.id}`, {
    method: 'PATCH',
    body: { [field]: !activeShelf.value[field] },
  });
  shelves.value = shelves.value.map((s) => (s.id === updated.id ? updated : s));
  toast.push(t('common.saved'), 'success');
}

async function createShelfRss(): Promise<void> {
  if (!activeShelf.value) return;
  const feed = await apiRequest<{ feedPath: string }>('/api/v1/rss', {
    method: 'POST',
    body: { entityType: 'SHELF', entityId: activeShelf.value.id, title: activeShelf.value.name, preventIndexing: true },
  });
  void navigator.clipboard?.writeText(`${window.location.origin}${feed.feedPath}`);
  toast.push(`Flux RSS créé : ${feed.feedPath}`, 'success');
}

onMounted(() => void loadShelves());
</script>

<template>
  <div class="space-y-5">
    <div class="flex flex-wrap items-center justify-between gap-3">
      <h1 class="text-2xl font-semibold tracking-tight">{{ t('shelves.title') }}</h1>
      <div class="flex flex-wrap items-center gap-2">
        <YButton
          v-if="activeShelf"
          size="sm"
          :variant="activeShelf.koboSync ? 'primary' : 'secondary'"
          @click="toggleShelfFlag('koboSync')"
        >
          <Tablet class="h-3.5 w-3.5" />
          Kobo Sync
        </YButton>
        <YButton
          v-if="activeShelf"
          size="sm"
          :variant="activeShelf.opdsExposed ? 'primary' : 'secondary'"
          @click="toggleShelfFlag('opdsExposed')"
        >
          OPDS
        </YButton>
        <YButton v-if="activeShelf && auth.hasPermission('CAN_CREATE_RSS')" size="sm" variant="secondary" @click="createShelfRss">
          <Rss class="h-3.5 w-3.5" />
          RSS
        </YButton>
        <YButton v-if="activeShelfId" variant="secondary" @click="convertShelfToPlaylist">
          <ListMusic class="h-4 w-4" />
          {{ t('playlists.convertFromShelf') }}
        </YButton>
        <YButton @click="createOpen = true">
          <Plus class="h-4 w-4" />
          {{ t('shelves.newShelf') }}
        </YButton>
      </div>
    </div>

    <div class="grid gap-5 lg:grid-cols-[260px_1fr] items-start">
      <aside class="rounded-xl yolk-surface p-3 space-y-1">
        <div
          v-for="s in shelves"
          :key="s.id"
          class="flex items-center justify-between gap-2 rounded-lg px-3 py-2 text-sm cursor-pointer transition-colors"
          :style="activeShelfId === s.id ? { backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' } : undefined"
          @click="loadShelfWorks(s.id)"
        >
          <span class="flex items-center gap-2 min-w-0 truncate font-medium">
            <Bookmark class="h-4 w-4 shrink-0" />
            <span class="truncate">{{ s.name }}</span>
          </span>
          <span class="flex items-center gap-1.5 shrink-0 text-xs tabular-nums">
            <Globe v-if="s.isPublic" class="h-3 w-3 opacity-60" />
            <Lock v-else class="h-3 w-3 opacity-60" />
            {{ s.bookCount }}
            <button type="button" class="p-0.5 hover:text-[var(--yolk-danger-text)] cursor-pointer" @click.stop="deleteShelf(s.id)">
              <Trash2 class="h-3.5 w-3.5" />
            </button>
          </span>
        </div>
        <div v-if="shelves.length === 0" class="py-6 text-center text-xs text-[var(--yolk-fg-muted)]">
          {{ t('shelves.empty') }}
        </div>
      </aside>

      <div class="space-y-4">
        <div v-if="shelfWorks.length === 0" class="rounded-xl yolk-surface py-16 text-center text-sm text-[var(--yolk-fg-muted)]">
          Aucun ouvrage dans cette étagère. Ajoutez-en depuis le catalogue ou la fiche d'une œuvre.
        </div>
        <div v-else class="grid gap-4 grid-cols-2 sm:grid-cols-3 md:grid-cols-4 lg:grid-cols-5">
          <div v-for="(w, idx) in shelfWorks" :key="w.id" class="space-y-1.5">
            <WorkCard :work="w" />
            <div class="flex items-center justify-between text-[11px] text-[var(--yolk-fg-muted)]">
              <div class="flex items-center gap-1">
                <button type="button" class="rounded border border-[var(--yolk-border)] p-0.5 cursor-pointer" @click="moveWork(idx, -1)">
                  <ArrowUp class="h-3 w-3" />
                </button>
                <button type="button" class="rounded border border-[var(--yolk-border)] p-0.5 cursor-pointer" @click="moveWork(idx, 1)">
                  <ArrowDown class="h-3 w-3" />
                </button>
              </div>
              <button type="button" class="hover:text-[var(--yolk-danger-text)] cursor-pointer" @click="removeFromShelf(w.id)">
                Retirer
              </button>
            </div>
          </div>
        </div>
      </div>
    </div>

    <YDialog v-model:open="createOpen" :title="t('shelves.newShelf')" max-width-class="max-w-md">
      <form class="space-y-3" @submit.prevent="createShelf">
        <div class="space-y-1">
          <label class="text-xs font-medium">Nom</label>
          <input v-model="newShelf.name" required class="yolk-input w-full rounded-lg px-3 py-2 text-sm" />
        </div>
        <div class="space-y-1">
          <label class="text-xs font-medium">Description</label>
          <textarea v-model="newShelf.description" rows="2" class="yolk-input w-full rounded-lg px-3 py-2 text-sm" />
        </div>
        <label v-if="auth.hasPermission('CAN_MANAGE_PUBLIC_SHELVES')" class="flex items-center gap-2 text-xs cursor-pointer">
          <input v-model="newShelf.isPublic" type="checkbox" class="rounded" />
          {{ t('shelves.publicShelf') }}
        </label>
        <div class="flex justify-end gap-2 pt-2">
          <YButton variant="secondary" type="button" @click="createOpen = false">{{ t('common.cancel') }}</YButton>
          <YButton type="submit">{{ t('common.create') }}</YButton>
        </div>
      </form>
    </YDialog>
  </div>
</template>

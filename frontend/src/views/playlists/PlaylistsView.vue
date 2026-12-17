<script setup lang="ts">
import { computed, onMounted, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import {
  ListMusic,
  Plus,
  Play,
  Trash2,
  ArrowUp,
  ArrowDown,
  Headphones,
  Podcast,
} from 'lucide-vue-next';
import YButton from '@/components/ui/YButton.vue';
import YBadge from '@/components/ui/YBadge.vue';
import YDialog from '@/components/ui/YDialog.vue';
import { apiRequest } from '@/api/client';
import { useToastStore } from '@/stores/toast';
import { useAudioPlayerStore, formatAudioTime } from '@/stores/audioPlayer';
import type { PlaylistView } from '@/api/types';

const { t } = useI18n();
const toast = useToastStore();
const player = useAudioPlayerStore();

const playlists = ref<PlaylistView[]>([]);
const activeId = ref<string | null>(null);
const loading = ref(true);

const createOpen = ref(false);
const createForm = ref({ name: '', description: '' });

const activePlaylist = computed(() => playlists.value.find((p) => p.id === activeId.value) ?? null);

async function loadPlaylists(): Promise<void> {
  loading.value = true;
  try {
    playlists.value = await apiRequest<PlaylistView[]>('/api/v1/playlists');
    if (!activeId.value && playlists.value[0]) {
      activeId.value = playlists.value[0].id;
    } else if (activeId.value && !playlists.value.some((p) => p.id === activeId.value)) {
      activeId.value = playlists.value[0]?.id ?? null;
    }
  } finally {
    loading.value = false;
  }
}

async function createPlaylist(): Promise<void> {
  if (!createForm.value.name.trim()) return;
  const created = await apiRequest<PlaylistView>('/api/v1/playlists', {
    method: 'POST',
    body: {
      name: createForm.value.name.trim(),
      description: createForm.value.description || null,
      items: [],
    },
  });
  createForm.value = { name: '', description: '' };
  createOpen.value = false;
  toast.push(t('common.saved'), 'success');
  await loadPlaylists();
  activeId.value = created.id;
}

async function deletePlaylist(id: string): Promise<void> {
  if (!window.confirm('Supprimer cette playlist audio ?')) return;
  await apiRequest(`/api/v1/playlists/${id}`, { method: 'DELETE' });
  toast.push(t('common.saved'), 'success');
  await loadPlaylists();
}

async function moveItem(idx: number, delta: number): Promise<void> {
  const pl = activePlaylist.value;
  if (!pl) return;
  const target = idx + delta;
  if (target < 0 || target >= pl.items.length) return;
  const ids = pl.items.map((i) => i.id);
  [ids[idx], ids[target]] = [ids[target]!, ids[idx]!];
  const updated = await apiRequest<PlaylistView>(`/api/v1/playlists/${pl.id}/order`, {
    method: 'PUT',
    body: { playlistItemIds: ids },
  });
  const pos = playlists.value.findIndex((p) => p.id === pl.id);
  if (pos >= 0) playlists.value[pos] = updated;
}

async function removeItem(itemType: 'WORK' | 'PODCAST_EPISODE', itemId: string): Promise<void> {
  const pl = activePlaylist.value;
  if (!pl) return;
  const updated = await apiRequest<PlaylistView>(`/api/v1/playlists/${pl.id}/items/remove`, {
    method: 'POST',
    body: [{ itemType, itemId }],
  });
  const pos = playlists.value.findIndex((p) => p.id === pl.id);
  if (pos >= 0) playlists.value[pos] = updated;
}

function playAll(startIndex = 0): void {
  if (!activePlaylist.value) return;
  void player.playPlaylist(activePlaylist.value.items, startIndex);
}

onMounted(() => void loadPlaylists());
</script>

<template>
  <div class="space-y-5">
    <div class="flex flex-wrap items-center justify-between gap-3">
      <div class="flex items-center gap-2.5">
        <ListMusic class="h-6 w-6" :style="{ color: 'var(--yolk-accent-text)' }" />
        <h1 class="text-2xl font-semibold tracking-tight">{{ t('playlists.title') }}</h1>
      </div>
      <YButton @click="createOpen = true">
        <Plus class="h-4 w-4" />
        {{ t('playlists.newPlaylist') }}
      </YButton>
    </div>

    <div v-if="loading" class="py-12 text-center text-sm text-[var(--yolk-fg-muted)]">{{ t('common.loading') }}</div>

    <div v-else class="grid gap-5 lg:grid-cols-[280px_1fr] items-start">
      <aside class="rounded-xl yolk-surface p-3 space-y-1">
        <div
          v-for="pl in playlists"
          :key="pl.id"
          class="flex items-center justify-between gap-2 rounded-lg px-3 py-2 text-sm cursor-pointer transition-colors"
          :style="activeId === pl.id ? { backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' } : undefined"
          @click="activeId = pl.id"
        >
          <span class="truncate font-medium">{{ pl.name }}</span>
          <span class="flex items-center gap-1.5 text-xs shrink-0">
            <span class="font-mono">{{ pl.itemCount }}</span>
            <button type="button" class="p-0.5 hover:text-red-500 cursor-pointer" @click.stop="deletePlaylist(pl.id)">
              <Trash2 class="h-3.5 w-3.5" />
            </button>
          </span>
        </div>
        <div v-if="!playlists.length" class="py-6 text-center text-xs text-[var(--yolk-fg-muted)]">
          {{ t('playlists.empty') }}
        </div>
      </aside>

      <div v-if="activePlaylist" class="rounded-xl yolk-surface p-5 space-y-4">
        <div class="flex flex-wrap items-center justify-between gap-3">
          <div>
            <h2 class="text-lg font-semibold">{{ activePlaylist.name }}</h2>
            <p class="text-xs text-[var(--yolk-fg-muted)]">
              {{ activePlaylist.itemCount }} titre(s) · {{ formatAudioTime(activePlaylist.totalDurationSeconds, true) }}
            </p>
          </div>
          <YButton v-if="activePlaylist.items.length" @click="playAll(0)">
            <Play class="h-4 w-4" />
            {{ t('playlists.playAll') }}
          </YButton>
        </div>

        <div class="divide-y divide-[var(--yolk-border)]">
          <div
            v-for="(item, idx) in activePlaylist.items"
            :key="item.id"
            class="flex items-center justify-between gap-3 py-3"
          >
            <div class="flex items-center gap-3 min-w-0">
              <button
                type="button"
                class="flex h-8 w-8 shrink-0 items-center justify-center rounded-full border border-[var(--yolk-border)] hover:bg-[var(--yolk-surface-subtle)] cursor-pointer"
                @click="playAll(idx)"
              >
                <Play class="h-3.5 w-3.5 ml-0.5" />
              </button>
              <div class="min-w-0">
                <div class="text-sm font-medium truncate flex items-center gap-1.5">
                  <Headphones v-if="item.itemType === 'WORK'" class="h-3.5 w-3.5 shrink-0 opacity-70" />
                  <Podcast v-else class="h-3.5 w-3.5 shrink-0 opacity-70" />
                  {{ item.title }}
                </div>
                <div class="text-xs text-[var(--yolk-fg-muted)] truncate">
                  {{ item.subtitle || (item.itemType === 'WORK' ? 'Audiobook' : 'Podcast') }}
                  · <span class="font-mono">{{ formatAudioTime(item.durationSeconds, true) }}</span>
                </div>
              </div>
            </div>

            <div class="flex items-center gap-1 shrink-0">
              <YBadge v-if="item.isFinished" tone="success">Terminé</YBadge>
              <button type="button" class="rounded border border-[var(--yolk-border)] p-1 cursor-pointer" @click="moveItem(idx, -1)">
                <ArrowUp class="h-3.5 w-3.5" />
              </button>
              <button type="button" class="rounded border border-[var(--yolk-border)] p-1 cursor-pointer" @click="moveItem(idx, 1)">
                <ArrowDown class="h-3.5 w-3.5" />
              </button>
              <button type="button" class="p-1 text-[var(--yolk-fg-muted)] hover:text-red-500 cursor-pointer" @click="removeItem(item.itemType, item.itemId)">
                <Trash2 class="h-3.5 w-3.5" />
              </button>
            </div>
          </div>
          <div v-if="!activePlaylist.items.length" class="py-10 text-center text-xs text-[var(--yolk-fg-muted)]">
            Playlist vide — ajoutez des audiobooks, épisodes de podcasts ou convertissez une Étagère en 1 clic.
          </div>
        </div>
      </div>

      <div v-else class="rounded-xl yolk-surface py-16 text-center text-sm text-[var(--yolk-fg-muted)]">
        Sélectionnez ou créez une playlist audio.
      </div>
    </div>

    <YDialog v-model:open="createOpen" :title="t('playlists.newPlaylist')" max-width-class="max-w-md">
      <form class="space-y-3" @submit.prevent="createPlaylist">
        <div>
          <label class="block text-xs font-medium mb-1">Nom</label>
          <input v-model="createForm.name" required class="yolk-input w-full rounded-lg px-3 py-2 text-sm" />
        </div>
        <div>
          <label class="block text-xs font-medium mb-1">Description</label>
          <textarea v-model="createForm.description" rows="2" class="yolk-input w-full rounded-lg px-3 py-2 text-sm" />
        </div>
        <div class="flex justify-end gap-2">
          <YButton variant="secondary" type="button" @click="createOpen = false">{{ t('common.cancel') }}</YButton>
          <YButton type="submit">{{ t('common.create') }}</YButton>
        </div>
      </form>
    </YDialog>
  </div>
</template>

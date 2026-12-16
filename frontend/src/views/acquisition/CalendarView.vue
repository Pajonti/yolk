<script setup lang="ts">
import { computed, onMounted, ref } from 'vue';
import { RouterLink } from 'vue-router';
import { useI18n } from 'vue-i18n';
import { CalendarDays, Clock, Sparkles, Unlock } from 'lucide-vue-next';
import YButton from '@/components/ui/YButton.vue';
import YBadge from '@/components/ui/YBadge.vue';
import { apiRequest } from '@/api/client';
import { useToastStore } from '@/stores/toast';
import type { CalendarItem } from '@/api/types';

const { t } = useI18n();
const toast = useToastStore();

const items = ref<CalendarItem[]>([]);
const loading = ref(false);
const viewMode = ref<'list' | 'month'>('list');

async function loadCalendar(): Promise<void> {
  loading.value = true;
  try {
    items.value = await apiRequest<CalendarItem[]>('/api/v1/acquisition/calendar');
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur calendrier', 'danger');
  } finally {
    loading.value = false;
  }
}

async function runDiscovery(): Promise<void> {
  try {
    const res = await apiRequest<{ authorsChecked: number; holdsCreated: number; markedWanted: number }>(
      '/api/v1/acquisition/tasks/author-discovery',
      { method: 'POST' },
    );
    toast.push(`Découverte terminée : ${res.authorsChecked} auteur(s), ${res.holdsCreated} hold(s), ${res.markedWanted} voulu(s)`, 'success');
    await loadCalendar();
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur découverte auteurs', 'danger');
  }
}

async function releaseHold(workId: string): Promise<void> {
  await apiRequest(`/api/v1/acquisition/holds/${workId}`, { method: 'DELETE' });
  toast.push('Search Hold levé', 'success');
  await loadCalendar();
}

const groupedByMonth = computed(() => {
  const map = new Map<string, CalendarItem[]>();
  for (const item of items.value) {
    const key = (item.publishedDate || 'Inconnue').slice(0, 7);
    const arr = map.get(key) ?? [];
    arr.push(item);
    map.set(key, arr);
  }
  return Array.from(map.entries());
});

onMounted(() => void loadCalendar());
</script>

<template>
  <div class="space-y-6">
    <div class="flex flex-wrap items-center justify-between gap-3">
      <div>
        <h1 class="text-2xl font-semibold tracking-tight">{{ t('acquisition.calendarTitle') }}</h1>
        <p class="text-sm text-[var(--yolk-fg-muted)]">
          Sorties passées et à venir des livres surveillés avec statut de Search Hold.
        </p>
      </div>
      <div class="flex items-center gap-2">
        <button
          type="button"
          class="rounded-lg border border-[var(--yolk-border)] px-3 py-1.5 text-xs font-medium cursor-pointer"
          :class="viewMode === 'list' ? 'bg-[var(--yolk-accent-tint)]' : ''"
          @click="viewMode = 'list'"
        >
          Liste
        </button>
        <button
          type="button"
          class="rounded-lg border border-[var(--yolk-border)] px-3 py-1.5 text-xs font-medium cursor-pointer"
          :class="viewMode === 'month' ? 'bg-[var(--yolk-accent-tint)]' : ''"
          @click="viewMode = 'month'"
        >
          Par mois
        </button>
        <YButton size="sm" @click="runDiscovery">
          <Sparkles class="h-4 w-4" />
          Actualiser sorties auteurs
        </YButton>
      </div>
    </div>

    <div
      v-if="!loading && items.length === 0"
      class="rounded-2xl border border-dashed border-[var(--yolk-border)] p-10 text-center text-sm text-[var(--yolk-fg-muted)]"
    >
      <CalendarDays class="h-6 w-6 mx-auto mb-2 opacity-60" />
      Aucune sortie planifiée ou surveillée dans la fenêtre actuelle.
    </div>

    <div v-else-if="viewMode === 'list'" class="space-y-2.5">
      <div
        v-for="item in items"
        :key="item.workId"
        class="flex flex-wrap items-center justify-between gap-3 rounded-2xl border border-[var(--yolk-border)] bg-[var(--yolk-surface)] p-4"
      >
        <div class="space-y-1">
          <div class="flex flex-wrap items-center gap-2">
            <span class="font-mono text-xs font-semibold px-2 py-0.5 rounded bg-[var(--yolk-surface-subtle)]">{{ item.publishedDate }}</span>
            <RouterLink :to="{ name: 'work-detail', params: { id: item.workId } }" class="font-semibold hover:underline">
              {{ item.title }}
            </RouterLink>
            <YBadge :tone="item.hasFile ? 'success' : item.holdUntil ? 'warning' : 'accent'">
              {{ item.hasFile ? 'IMPORTED' : item.holdUntil ? 'HOLD' : item.acquisitionStatus }}
            </YBadge>
            <YBadge>{{ item.mediaMode }}</YBadge>
          </div>
          <div class="text-xs text-[var(--yolk-fg-muted)]">{{ item.authorName || 'Auteur inconnu' }}</div>
        </div>

        <YButton v-if="item.holdUntil" size="sm" variant="secondary" @click="releaseHold(item.workId)">
          <Unlock class="h-3.5 w-3.5" />
          Lever Hold ({{ item.holdUntil }})
        </YButton>
      </div>
    </div>

    <div v-else class="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-3 gap-4">
      <div
        v-for="[month, group] in groupedByMonth"
        :key="month"
        class="rounded-2xl border border-[var(--yolk-border)] bg-[var(--yolk-surface)] p-4 space-y-3"
      >
        <div class="flex items-center justify-between border-b border-[var(--yolk-border)] pb-2">
          <span class="font-semibold font-mono">{{ month }}</span>
          <YBadge>{{ group.length }}</YBadge>
        </div>
        <div class="space-y-2">
          <div v-for="item in group" :key="item.workId" class="text-sm flex items-center justify-between gap-2">
            <RouterLink :to="{ name: 'work-detail', params: { id: item.workId } }" class="truncate hover:underline">
              {{ item.title }}
            </RouterLink>
            <span v-if="item.holdUntil" class="inline-flex items-center gap-1 text-[11px] text-[var(--yolk-fg-muted)] shrink-0">
              <Clock class="h-3 w-3" /> Hold
            </span>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

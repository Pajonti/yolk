<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue';
import { RouterLink, useRoute } from 'vue-router';
import { useI18n } from 'vue-i18n';
import { ArrowLeft, EyeOff, Layers, DownloadCloud, Eye } from 'lucide-vue-next';
import YButton from '@/components/ui/YButton.vue';
import WorkCard from '@/components/catalog/WorkCard.vue';
import { apiRequest } from '@/api/client';
import { useAuthStore } from '@/stores/auth';
import { useToastStore } from '@/stores/toast';
import type { SeriesSummaryView, WorkCardView } from '@/api/types';

const { t } = useI18n();
const route = useRoute();
const auth = useAuthStore();
const toast = useToastStore();

const seriesId = computed(() => (route.params.id ? String(route.params.id) : null));
const list = ref<SeriesSummaryView[]>([]);
const detail = ref<{ id: string; title: string; description: string; works: WorkCardView[] } | null>(null);
const loading = ref(false);

async function load(): Promise<void> {
  loading.value = true;
  try {
    if (seriesId.value) {
      detail.value = await apiRequest(`/api/v1/series/${seriesId.value}`);
    } else {
      detail.value = null;
      list.value = await apiRequest<SeriesSummaryView[]>('/api/v1/series');
    }
  } finally {
    loading.value = false;
  }
}

watch(seriesId, () => void load());
onMounted(() => void load());

async function hideFromContinue(): Promise<void> {
  if (!seriesId.value) return;
  await apiRequest(`/api/v1/series/${seriesId.value}/hide`, { method: 'POST' });
  toast.push('Série masquée du rail "Continuer mes séries"', 'success');
}

async function monitorSeries(): Promise<void> {
  if (!seriesId.value) return;
  await apiRequest(`/api/v1/acquisition/series/${seriesId.value}/monitoring`, {
    method: 'PUT',
    body: { monitored: true, monitorMode: 'ALL', preferredMediaMode: 'EBOOK' },
  });
  toast.push('Série placée sous surveillance', 'success');
}

async function fillSeries(): Promise<void> {
  if (!seriesId.value) return;
  const res = await apiRequest<{ markedWanted: number; skippedOwned: number; skippedExcluded: number }>(
    `/api/v1/acquisition/series/${seriesId.value}/fill`,
    { method: 'POST' },
  );
  toast.push(`Série complétée : ${res.markedWanted} tome(s) WANTED (${res.skippedOwned} déjà présent(s))`, 'success');
}
</script>

<template>
  <div class="space-y-5">
    <template v-if="seriesId && detail">
      <div class="flex flex-wrap items-center justify-between gap-3">
        <div>
          <RouterLink :to="{ name: 'series' }" class="inline-flex items-center gap-1 text-xs text-[var(--yolk-fg-muted)] hover:text-[var(--yolk-fg)]">
            <ArrowLeft class="h-3.5 w-3.5" />
            {{ t('nav.series') }}
          </RouterLink>
          <h1 class="mt-1 text-2xl font-semibold tracking-tight">{{ detail.title }}</h1>
          <p v-if="detail.description" class="mt-1 text-sm text-[var(--yolk-fg-muted)] max-w-2xl">{{ detail.description }}</p>
        </div>
        <div class="flex flex-wrap items-center gap-2">
          <template v-if="auth.acquisitionEnabled && auth.hasPermission('CAN_MANAGE_ACQUISITION')">
            <YButton size="sm" variant="secondary" @click="monitorSeries">
              <Eye class="h-4 w-4" />
              Surveiller série
            </YButton>
            <YButton size="sm" @click="fillSeries">
              <DownloadCloud class="h-4 w-4" />
              {{ t('acquisition.fillSeries') }}
            </YButton>
          </template>
          <YButton variant="secondary" @click="hideFromContinue">
            <EyeOff class="h-4 w-4" />
            Masquer du tableau de bord
          </YButton>
        </div>
      </div>

      <div class="grid gap-4 grid-cols-2 sm:grid-cols-3 md:grid-cols-5 lg:grid-cols-6">
        <WorkCard v-for="w in detail.works" :key="w.id" :work="w" />
      </div>
    </template>

    <template v-else>
      <div class="flex items-center justify-between">
        <h1 class="text-2xl font-semibold tracking-tight">{{ t('nav.series') }}</h1>
        <span class="text-xs text-[var(--yolk-fg-muted)] tabular-nums">{{ list.length }} série(s)</span>
      </div>

      <div v-if="!loading && list.length === 0" class="rounded-xl yolk-surface py-16 text-center text-sm text-[var(--yolk-fg-muted)]">
        Aucune série détectée dans votre catalogue.
      </div>

      <div v-else class="grid gap-4 grid-cols-2 sm:grid-cols-3 md:grid-cols-4 lg:grid-cols-5">
        <RouterLink
          v-for="s in list"
          :key="s.id"
          :to="{ name: 'series-detail', params: { id: s.id } }"
          class="group rounded-xl yolk-surface p-3 space-y-2 hover:border-[var(--yolk-accent)] transition-colors"
        >
          <div class="relative aspect-[2/3] overflow-hidden rounded-lg bg-[var(--yolk-surface-subtle)] border border-[var(--yolk-border)]">
            <img
              :src="`/api/v1/covers/series/${encodeURIComponent(s.id)}`"
              :alt="s.title"
              loading="lazy"
              class="h-full w-full object-cover"
              @error="($event.target as HTMLImageElement).style.display = 'none'"
            />
            <div class="absolute inset-0 -z-0 flex items-center justify-center text-[var(--yolk-fg-muted)]">
              <Layers class="h-7 w-7 opacity-40" />
            </div>
            <span
              class="absolute bottom-1.5 right-1.5 rounded px-1.5 py-0.5 text-[11px] font-mono font-semibold tabular-nums"
              style="background: rgba(18, 19, 22, 0.8); color: #F4F3EF"
            >
              {{ s.bookCount }}
            </span>
          </div>
          <div class="truncate text-sm font-medium group-hover:underline">{{ s.title }}</div>
        </RouterLink>
      </div>
    </template>
  </div>
</template>

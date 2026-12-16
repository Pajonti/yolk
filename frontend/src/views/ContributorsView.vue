<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue';
import { RouterLink, useRoute } from 'vue-router';
import { useI18n } from 'vue-i18n';
import { ArrowLeft, UserPen, Eye } from 'lucide-vue-next';
import YBadge from '@/components/ui/YBadge.vue';
import YButton from '@/components/ui/YButton.vue';
import WorkCard from '@/components/catalog/WorkCard.vue';
import { apiRequest } from '@/api/client';
import { useAuthStore } from '@/stores/auth';
import { useToastStore } from '@/stores/toast';
import type { ContributorSummaryView, WorkCardView } from '@/api/types';

const { t } = useI18n();
const route = useRoute();
const auth = useAuthStore();
const toast = useToastStore();
const authorMonitorMode = ref<'all' | 'future' | 'latest' | 'series' | 'none'>('future');

const contributorId = computed(() => (route.params.id ? String(route.params.id) : null));
const kindFilter = ref('');
const list = ref<ContributorSummaryView[]>([]);
const detail = ref<{
  id: string;
  name: string;
  kind: string;
  description: string;
  aliases: string[];
  works: WorkCardView[];
} | null>(null);
const loading = ref(false);

async function load(): Promise<void> {
  loading.value = true;
  try {
    if (contributorId.value) {
      detail.value = await apiRequest(`/api/v1/contributors/${contributorId.value}`);
    } else {
      detail.value = null;
      const q = kindFilter.value ? `?kind=${encodeURIComponent(kindFilter.value)}` : '';
      list.value = await apiRequest<ContributorSummaryView[]>(`/api/v1/contributors${q}`);
    }
  } finally {
    loading.value = false;
  }
}

watch([contributorId, kindFilter], () => void load());
onMounted(() => void load());

async function saveAuthorMonitoring(): Promise<void> {
  if (!contributorId.value) return;
  await apiRequest(`/api/v1/acquisition/authors/${contributorId.value}/monitoring`, {
    method: 'PUT',
    body: {
      monitored: authorMonitorMode.value !== 'none',
      monitorMode: authorMonitorMode.value,
    },
  });
  toast.push(`Surveillance auteur enregistrée (${authorMonitorMode.value})`, 'success');
}
</script>

<template>
  <div class="space-y-5">
    <template v-if="contributorId && detail">
      <div>
        <RouterLink :to="{ name: 'authors' }" class="inline-flex items-center gap-1 text-xs text-[var(--yolk-fg-muted)] hover:text-[var(--yolk-fg)]">
          <ArrowLeft class="h-3.5 w-3.5" />
          {{ t('nav.authors') }}
        </RouterLink>
        <div class="mt-1 flex flex-wrap items-center justify-between gap-3">
          <div class="flex items-center gap-2.5">
            <h1 class="text-2xl font-semibold tracking-tight">{{ detail.name }}</h1>
            <YBadge tone="neutral">{{ detail.kind }}</YBadge>
          </div>
          <div
            v-if="auth.acquisitionEnabled && auth.hasPermission('CAN_MANAGE_ACQUISITION')"
            class="flex items-center gap-2"
          >
            <select
              v-model="authorMonitorMode"
              class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-2.5 py-1.5 text-xs"
            >
              <option value="all">Surveiller : Tous les livres</option>
              <option value="future">Surveiller : Sorties futures</option>
              <option value="latest">Surveiller : 5 derniers</option>
              <option value="series">Surveiller : Séries uniquement</option>
              <option value="none">Ne pas surveiller</option>
            </select>
            <YButton size="sm" @click="saveAuthorMonitoring">
              <Eye class="h-3.5 w-3.5" />
              Appliquer
            </YButton>
          </div>
        </div>
        <p v-if="detail.description" class="mt-2 text-sm text-[var(--yolk-fg-muted)] max-w-3xl">{{ detail.description }}</p>
        <div v-if="detail.aliases.length" class="mt-2 flex flex-wrap gap-1.5 text-xs">
          <YBadge v-for="a in detail.aliases" :key="a" tone="neutral">{{ a }}</YBadge>
        </div>
      </div>

      <div class="grid gap-4 grid-cols-2 sm:grid-cols-3 md:grid-cols-5 lg:grid-cols-6">
        <WorkCard v-for="w in detail.works" :key="w.id" :work="w" />
      </div>
    </template>

    <template v-else>
      <div class="flex flex-wrap items-center justify-between gap-3">
        <h1 class="text-2xl font-semibold tracking-tight">{{ t('nav.authors') }}</h1>
        <div class="flex items-center gap-1.5 text-xs">
          <button
            v-for="k in ['', 'AUTHOR', 'NARRATOR', 'COMIC_CREATOR']"
            :key="k"
            type="button"
            class="rounded-lg border px-2.5 py-1 cursor-pointer"
            :style="
              kindFilter === k
                ? { borderColor: 'var(--yolk-accent)', backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' }
                : { borderColor: 'var(--yolk-border)' }
            "
            @click="kindFilter = k"
          >
            {{ k || 'Tous' }}
          </button>
        </div>
      </div>

      <div v-if="!loading && list.length === 0" class="rounded-xl yolk-surface py-16 text-center text-sm text-[var(--yolk-fg-muted)]">
        Aucun contributeur répertorié.
      </div>

      <div v-else class="grid gap-3 sm:grid-cols-2 md:grid-cols-3 lg:grid-cols-4">
        <RouterLink
          v-for="c in list"
          :key="c.id"
          :to="{ name: 'author-detail', params: { id: c.id } }"
          class="flex items-center justify-between gap-3 rounded-xl yolk-surface px-4 py-3 hover:border-[var(--yolk-accent)] transition-colors"
        >
          <div class="flex items-center gap-2.5 min-w-0">
            <UserPen class="h-4 w-4 shrink-0 text-[var(--yolk-fg-muted)]" />
            <div class="min-w-0">
              <div class="truncate text-sm font-medium">{{ c.name }}</div>
              <div class="text-[11px] text-[var(--yolk-fg-muted)]">{{ c.kind }}</div>
            </div>
          </div>
          <span class="font-mono text-xs text-[var(--yolk-fg-muted)] tabular-nums shrink-0">{{ c.bookCount }}</span>
        </RouterLink>
      </div>
    </template>
  </div>
</template>

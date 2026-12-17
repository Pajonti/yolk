<script setup lang="ts">
import { computed, onMounted, ref } from 'vue';
import { RouterLink, useRoute, useRouter } from 'vue-router';
import { useI18n } from 'vue-i18n';
import {
  ArrowLeft,
  Play,
  Download,
  RefreshCw,
  Trash2,
  CheckCircle2,
  FolderSearch,
  AlertTriangle,
  Settings2,
  ListPlus,
} from 'lucide-vue-next';
import YButton from '@/components/ui/YButton.vue';
import YBadge from '@/components/ui/YBadge.vue';
import { apiRequest } from '@/api/client';
import { useAuthStore } from '@/stores/auth';
import { useToastStore } from '@/stores/toast';
import { useAudioPlayerStore, formatAudioTime } from '@/stores/audioPlayer';
import type { FeedCheckResult, PodcastDetailView, RemoteEpisodeView } from '@/api/types';

const { t } = useI18n();
const route = useRoute();
const router = useRouter();
const auth = useAuthStore();
const toast = useToastStore();
const player = useAudioPlayerStore();

const podcastId = computed(() => String(route.params.id ?? ''));
const detail = ref<PodcastDetailView | null>(null);
const feedCheck = ref<FeedCheckResult | null>(null);
const loading = ref(true);
const checking = ref(false);
const downloading = ref(false);
const tab = ref<'downloaded' | 'remote' | 'settings'>('downloaded');
const selectedIds = ref<string[]>([]);

const settingsForm = ref({
  autoDownload: false,
  autoDownloadCron: '0 0 * * *',
  maxEpisodesToKeep: 0,
  maxNewEpisodes: 3,
});

async function loadDetail(): Promise<void> {
  loading.value = true;
  try {
    const d = await apiRequest<PodcastDetailView>(`/api/v1/podcasts/${podcastId.value}`);
    detail.value = d;
    settingsForm.value = {
      autoDownload: d.podcast.autoDownload,
      autoDownloadCron: d.podcast.autoDownloadCron,
      maxEpisodesToKeep: d.podcast.maxEpisodesToKeep,
      maxNewEpisodes: d.podcast.maxNewEpisodes,
    };
  } finally {
    loading.value = false;
  }
}

async function checkRemoteFeed(): Promise<void> {
  checking.value = true;
  try {
    feedCheck.value = await apiRequest<FeedCheckResult>(`/api/v1/podcasts/${podcastId.value}/check`, { method: 'POST' });
    tab.value = 'remote';
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur lecture flux RSS', 'danger');
  } finally {
    checking.value = false;
  }
}

async function downloadRemoteEpisode(ep: RemoteEpisodeView): Promise<void> {
  downloading.value = true;
  try {
    await apiRequest(`/api/v1/podcasts/${podcastId.value}/episodes/download`, {
      method: 'POST',
      body: [
        {
          guid: ep.guid,
          title: ep.title,
          subtitle: ep.subtitle,
          description: ep.description,
          season: ep.season,
          episodeNumber: ep.episodeNumber,
          episodeType: ep.episodeType,
          pubDate: ep.pubDate,
          publishedAt: ep.publishedAt,
          enclosureUrl: ep.enclosureUrl,
          enclosureSizeBytes: ep.enclosureSizeBytes,
          enclosureType: ep.enclosureType,
          durationSeconds: ep.durationSeconds,
          chapters: [],
        },
      ],
    });
    ep.alreadyDownloaded = true;
    toast.push(`Téléchargé : ${ep.title}`, 'success');
    await loadDetail();
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur téléchargement', 'danger');
  } finally {
    downloading.value = false;
  }
}

async function runQuickMatch(): Promise<void> {
  const res = await apiRequest<{ matched: number; imported: number }>(`/api/v1/podcasts/${podcastId.value}/quick-match`, {
    method: 'POST',
  });
  toast.push(`Quick Match : ${res.imported} fichier(s) importé(s) (${res.matched} associés au RSS)`, 'success');
  await loadDetail();
}

async function batchAction(action: 'MARK_FINISHED' | 'MARK_UNFINISHED' | 'DELETE_DISK_AND_DB'): Promise<void> {
  if (!selectedIds.value.length) return;
  await apiRequest(`/api/v1/podcasts/${podcastId.value}/episodes/batch`, {
    method: 'POST',
    body: { action, episodeIds: selectedIds.value },
  });
  selectedIds.value = [];
  toast.push(t('common.saved'), 'success');
  await loadDetail();
}

async function saveSettings(): Promise<void> {
  await apiRequest(`/api/v1/podcasts/${podcastId.value}`, {
    method: 'PATCH',
    body: { ...settingsForm.value },
  });
  toast.push(t('common.saved'), 'success');
  await loadDetail();
}

async function deletePodcast(): Promise<void> {
  if (!window.confirm('Supprimer ce podcast et ses fichiers téléchargés ?')) return;
  await apiRequest(`/api/v1/podcasts/${podcastId.value}?deleteFiles=true`, { method: 'DELETE' });
  toast.push(t('common.saved'), 'success');
  void router.push({ name: 'podcasts' });
}

onMounted(() => void loadDetail());
</script>

<template>
  <div v-if="loading" class="py-12 text-center text-sm text-[var(--yolk-fg-muted)]">{{ t('common.loading') }}</div>

  <div v-else-if="detail" class="space-y-6">
    <div>
      <RouterLink :to="{ name: 'podcasts' }" class="inline-flex items-center gap-1.5 text-xs text-[var(--yolk-fg-muted)] hover:text-[var(--yolk-fg)]">
        <ArrowLeft class="h-3.5 w-3.5" /> {{ t('podcasts.title') }}
      </RouterLink>
    </div>

    <!-- Circuit-breaker alert -->
    <div
      v-if="detail.podcast.failedCheckCount > 0 && !detail.podcast.autoDownload"
      class="rounded-xl border border-amber-500/40 bg-amber-500/10 p-3 text-xs text-amber-700 dark:text-amber-300 flex items-center gap-2"
    >
      <AlertTriangle class="h-4 w-4 shrink-0" />
      <span>{{ t('podcasts.circuitBreakerAlert', { count: detail.podcast.failedCheckCount }) }} — {{ detail.podcast.lastError }}</span>
    </div>

    <!-- Hero -->
    <div class="rounded-xl yolk-surface p-5 flex flex-col sm:flex-row gap-5 items-start">
      <img v-if="detail.podcast.coverUrl" :src="detail.podcast.coverUrl" :alt="detail.podcast.title" class="h-28 w-28 rounded-xl object-cover shrink-0" />
      <div class="flex-1 min-w-0 space-y-2">
        <h1 class="text-2xl font-semibold tracking-tight">{{ detail.podcast.title }}</h1>
        <p class="text-sm text-[var(--yolk-fg-muted)]">{{ detail.podcast.author }}</p>
        <p v-if="detail.podcast.description" class="text-xs text-[var(--yolk-fg-muted)] line-clamp-3">{{ detail.podcast.description }}</p>
        <div class="flex flex-wrap gap-2 pt-1">
          <YButton size="sm" :loading="checking" @click="checkRemoteFeed">
            <RefreshCw class="h-3.5 w-3.5" /> {{ t('podcasts.checkFeed') }}
          </YButton>
          <YButton v-if="auth.hasPermission('CAN_EDIT_METADATA') || auth.isAdmin" size="sm" variant="secondary" @click="runQuickMatch">
            <FolderSearch class="h-3.5 w-3.5" /> {{ t('podcasts.quickMatch') }}
          </YButton>
          <a
            v-if="auth.hasPermission('CAN_DOWNLOAD') && detail.episodes.length"
            :href="`/api/v1/podcasts/${podcastId}/episodes/download-zip`"
            class="inline-flex items-center gap-1.5 rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-surface)] px-3 py-1.5 text-xs font-medium hover:bg-[var(--yolk-surface-subtle)]"
          >
            <Download class="h-3.5 w-3.5" /> ZIP (STORED)
          </a>
          <YButton v-if="auth.hasPermission('CAN_DELETE_BOOK') || auth.isAdmin" size="sm" variant="danger" @click="deletePodcast">
            <Trash2 class="h-3.5 w-3.5" /> {{ t('common.delete') }}
          </YButton>
        </div>
      </div>
    </div>

    <!-- Tabs -->
    <div class="inline-flex rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-surface-subtle)] p-1 text-xs">
      <button
        type="button"
        class="rounded-md px-3 py-1.5 font-medium cursor-pointer"
        :style="tab === 'downloaded' ? { backgroundColor: 'var(--yolk-accent)', color: 'var(--yolk-accent-fg)' } : undefined"
        @click="tab = 'downloaded'"
      >
        {{ t('podcasts.downloaded') }} ({{ detail.episodes.length }})
      </button>
      <button
        type="button"
        class="rounded-md px-3 py-1.5 font-medium cursor-pointer"
        :style="tab === 'remote' ? { backgroundColor: 'var(--yolk-accent)', color: 'var(--yolk-accent-fg)' } : undefined"
        @click="tab = 'remote'"
      >
        {{ t('podcasts.remoteEpisodes') }} ({{ feedCheck?.totalRemoteEpisodes ?? '—' }})
      </button>
      <button
        type="button"
        class="rounded-md px-3 py-1.5 font-medium cursor-pointer flex items-center gap-1"
        :style="tab === 'settings' ? { backgroundColor: 'var(--yolk-accent)', color: 'var(--yolk-accent-fg)' } : undefined"
        @click="tab = 'settings'"
      >
        <Settings2 class="h-3.5 w-3.5" /> Cron & Rétention
      </button>
    </div>

    <!-- Tab: Downloaded Episodes -->
    <div v-if="tab === 'downloaded'" class="space-y-3">
      <div v-if="selectedIds.length" class="flex flex-wrap items-center gap-2 rounded-lg yolk-surface p-2 text-xs">
        <span class="font-medium">{{ selectedIds.length }} sélectionné(s)</span>
        <YButton size="sm" variant="secondary" @click="batchAction('MARK_FINISHED')">Marquer terminé</YButton>
        <YButton size="sm" variant="secondary" @click="batchAction('MARK_UNFINISHED')">Marquer non lu</YButton>
        <YButton size="sm" variant="danger" @click="batchAction('DELETE_DISK_AND_DB')">Supprimer (disque + DB)</YButton>
      </div>

      <div class="rounded-xl yolk-surface divide-y divide-[var(--yolk-border)]">
        <div v-for="ep in detail.episodes" :key="ep.id" class="flex items-center justify-between gap-3 p-3.5">
          <div class="flex items-center gap-3 min-w-0">
            <input v-model="selectedIds" type="checkbox" :value="ep.id" />
            <button
              type="button"
              class="flex h-8 w-8 shrink-0 items-center justify-center rounded-full cursor-pointer"
              :style="{ backgroundColor: 'var(--yolk-accent)', color: 'var(--yolk-accent-fg)' }"
              @click="player.startEpisode(ep.id)"
            >
              <Play class="h-3.5 w-3.5 ml-0.5" />
            </button>
            <div class="min-w-0">
              <div class="text-sm font-medium truncate flex items-center gap-1.5">
                {{ ep.title }}
                <CheckCircle2 v-if="ep.progress?.isFinished" class="h-3.5 w-3.5 text-emerald-500 shrink-0" />
              </div>
              <div class="text-xs text-[var(--yolk-fg-muted)] font-mono">
                {{ formatAudioTime(ep.durationSeconds, true) }}
                <span v-if="ep.chapters.length"> · {{ ep.chapters.length }} chapitres</span>
                <span v-if="ep.progress && ep.progress.progressPercent > 0"> · {{ Math.round(ep.progress.progressPercent) }}%</span>
              </div>
            </div>
          </div>
          <button
            type="button"
            class="rounded-lg p-1.5 text-[var(--yolk-fg-muted)] hover:bg-[var(--yolk-surface-subtle)] cursor-pointer"
            title="Ajouter à la file d'attente"
            @click="player.enqueue({ itemType: 'PODCAST_EPISODE', itemId: ep.id, title: ep.title, subtitle: detail.podcast.title, coverUrl: detail.podcast.coverUrl, durationSeconds: ep.durationSeconds })"
          >
            <ListPlus class="h-4 w-4" />
          </button>
        </div>
        <div v-if="!detail.episodes.length" class="p-8 text-center text-xs text-[var(--yolk-fg-muted)]">
          Aucun épisode téléchargé. Cliquez sur « Vérifier le flux » pour parcourir et télécharger des épisodes.
        </div>
      </div>
    </div>

    <!-- Tab: Remote RSS Episodes -->
    <div v-else-if="tab === 'remote'" class="rounded-xl yolk-surface divide-y divide-[var(--yolk-border)]">
      <div v-for="ep in feedCheck?.remoteEpisodes ?? []" :key="ep.guid" class="flex items-center justify-between gap-3 p-3.5">
        <div class="min-w-0">
          <div class="text-sm font-medium truncate">{{ ep.title }}</div>
          <div class="text-xs text-[var(--yolk-fg-muted)]">
            {{ ep.pubDate || ep.publishedAt }} · {{ formatAudioTime(ep.durationSeconds, true) }}
            <span v-if="ep.chapterCount"> · {{ ep.chapterCount }} chapitres Podlove</span>
          </div>
        </div>
        <YBadge v-if="ep.alreadyDownloaded" tone="success">Téléchargé</YBadge>
        <YButton v-else size="sm" :disabled="downloading || !ep.enclosureUrl" @click="downloadRemoteEpisode(ep)">
          <Download class="h-3.5 w-3.5" /> Télécharger
        </YButton>
      </div>
      <div v-if="!feedCheck" class="p-8 text-center text-xs text-[var(--yolk-fg-muted)]">
        Cliquez sur « Vérifier le flux » pour charger la liste des épisodes distants.
      </div>
    </div>

    <!-- Tab: Cron & Retention Settings -->
    <form v-else class="rounded-xl yolk-surface p-5 space-y-4 max-w-xl text-sm" @submit.prevent="saveSettings">
      <label class="flex items-center gap-2 text-xs font-medium">
        <input v-model="settingsForm.autoDownload" type="checkbox" />
        {{ t('podcasts.autoDownload') }}
      </label>
      <div class="grid gap-3 sm:grid-cols-3 text-xs">
        <label class="space-y-1">
          <span class="font-medium block">Cron (5 champs)</span>
          <input v-model="settingsForm.autoDownloadCron" type="text" class="yolk-input w-full rounded px-2.5 py-1.5 font-mono" />
        </label>
        <label class="space-y-1">
          <span class="font-medium block">{{ t('podcasts.retention') }}</span>
          <input v-model.number="settingsForm.maxEpisodesToKeep" type="number" min="0" max="500" class="yolk-input w-full rounded px-2.5 py-1.5 font-mono" />
        </label>
        <label class="space-y-1">
          <span class="font-medium block">Max nouveaux / relève</span>
          <input v-model.number="settingsForm.maxNewEpisodes" type="number" min="1" max="50" class="yolk-input w-full rounded px-2.5 py-1.5 font-mono" />
        </label>
      </div>
      <div class="flex justify-end">
        <YButton type="submit">{{ t('common.save') }}</YButton>
      </div>
    </form>
  </div>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue';
import { RouterLink } from 'vue-router';
import { useI18n } from 'vue-i18n';
import {
  Podcast,
  Search,
  Plus,
  Upload,
  Download,
  RefreshCw,
  AlertTriangle,
  Check,
  Clock,
} from 'lucide-vue-next';
import YButton from '@/components/ui/YButton.vue';
import YBadge from '@/components/ui/YBadge.vue';
import YDialog from '@/components/ui/YDialog.vue';
import { apiRequest } from '@/api/client';
import { useAuthStore } from '@/stores/auth';
import { useToastStore } from '@/stores/toast';
import type { ItunesPodcastResult, OpmlFeedPreview, PodcastSummaryView } from '@/api/types';

const { t } = useI18n();
const auth = useAuthStore();
const toast = useToastStore();

const podcasts = ref<PodcastSummaryView[]>([]);
const filterQuery = ref('');
const loading = ref(true);

// iTunes 31-region search modal
const itunesOpen = ref(false);
const regions = ref<string[]>(['fr', 'us', 'gb', 'de', 'ca']);
const itunesRegion = ref('fr');
const itunesQuery = ref('');
const itunesResults = ref<ItunesPodcastResult[]>([]);
const searchingItunes = ref(false);

// Direct RSS subscribe modal
const rssOpen = ref(false);
const rssForm = ref({
  feedUrl: '',
  autoDownload: true,
  autoDownloadCron: '0 0 * * *',
  maxEpisodesToKeep: 10,
  maxNewEpisodes: 3,
  downloadLatestNow: true,
});
const subscribing = ref(false);

// OPML Import modal
const opmlOpen = ref(false);
const opmlXml = ref('');
const opmlPreview = ref<OpmlFeedPreview[]>([]);
const opmlSelected = ref<string[]>([]);
const opmlAutoDownload = ref(false);

async function loadPodcasts(): Promise<void> {
  loading.value = true;
  try {
    const q = filterQuery.value.trim();
    const qs = q ? `?q=${encodeURIComponent(q)}` : '';
    const [list, regs] = await Promise.all([
      apiRequest<PodcastSummaryView[]>(`/api/v1/podcasts${qs}`),
      apiRequest<string[]>('/api/v1/podcasts/regions').catch(() => regions.value),
    ]);
    podcasts.value = list;
    if (regs.length) regions.value = regs;
  } finally {
    loading.value = false;
  }
}

async function searchItunes(): Promise<void> {
  if (!itunesQuery.value.trim()) return;
  searchingItunes.value = true;
  try {
    itunesResults.value = await apiRequest<ItunesPodcastResult[]>(
      `/api/v1/podcasts/search/itunes?q=${encodeURIComponent(itunesQuery.value.trim())}&region=${encodeURIComponent(itunesRegion.value)}&limit=20`,
    );
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur recherche iTunes', 'danger');
  } finally {
    searchingItunes.value = false;
  }
}

async function subscribeFromItunes(item: ItunesPodcastResult): Promise<void> {
  subscribing.value = true;
  try {
    await apiRequest('/api/v1/podcasts', {
      method: 'POST',
      body: {
        feedUrl: item.feedUrl,
        itunesId: item.itunesId,
        itunesPageUrl: item.itunesPageUrl,
        autoDownload: false,
        downloadLatestNow: false,
      },
    });
    item.alreadyInLibrary = true;
    toast.push(`Abonné à ${item.title}`, 'success');
    await loadPodcasts();
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur abonnement', 'danger');
  } finally {
    subscribing.value = false;
  }
}

async function subscribeRss(): Promise<void> {
  if (!rssForm.value.feedUrl.trim()) return;
  subscribing.value = true;
  try {
    await apiRequest('/api/v1/podcasts', {
      method: 'POST',
      body: { ...rssForm.value },
    });
    rssOpen.value = false;
    rssForm.value.feedUrl = '';
    toast.push(t('common.saved'), 'success');
    await loadPodcasts();
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Flux RSS invalide', 'danger');
  } finally {
    subscribing.value = false;
  }
}

async function onOpmlFile(e: Event): Promise<void> {
  const file = (e.target as HTMLInputElement).files?.[0];
  if (!file) return;
  opmlXml.value = await file.text();
  await previewOpml();
}

async function previewOpml(): Promise<void> {
  if (!opmlXml.value.trim()) return;
  try {
    const res = await apiRequest<OpmlFeedPreview[]>('/api/v1/podcasts/opml/preview', {
      method: 'POST',
      headers: { 'Content-Type': 'application/xml' },
      body: opmlXml.value,
    });
    opmlPreview.value = res;
    opmlSelected.value = res.filter((f) => !f.alreadySubscribed).map((f) => f.feedUrl);
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'OPML invalide', 'danger');
  }
}

async function commitOpmlImport(): Promise<void> {
  if (!opmlSelected.value.length) return;
  subscribing.value = true;
  try {
    const res = await apiRequest<{ added: number; skipped: number }>('/api/v1/podcasts/opml/import', {
      method: 'POST',
      body: {
        feedUrls: opmlSelected.value,
        autoDownload: opmlAutoDownload.value,
      },
    });
    toast.push(`OPML importé : ${res.added} ajouté(s), ${res.skipped} ignoré(s)`, 'success');
    opmlOpen.value = false;
    opmlPreview.value = [];
    opmlXml.value = '';
    await loadPodcasts();
  } finally {
    subscribing.value = false;
  }
}

async function triggerSweep(): Promise<void> {
  const res = await apiRequest<{ podcastsChecked: number; episodesDownloaded: number; episodesPurged: number }>(
    '/api/v1/podcasts/sweep?force=true',
    { method: 'POST' },
  );
  toast.push(
    `Relève terminée : ${res.podcastsChecked} flux, ${res.episodesDownloaded} téléchargé(s), ${res.episodesPurged} purgé(s)`,
    'success',
  );
  await loadPodcasts();
}

onMounted(() => void loadPodcasts());
</script>

<template>
  <div class="space-y-6">
    <div class="flex flex-wrap items-center justify-between gap-3">
      <div class="flex items-center gap-2.5">
        <Podcast class="h-6 w-6" :style="{ color: 'var(--yolk-accent-text)' }" />
        <h1 class="text-2xl font-semibold tracking-tight">{{ t('podcasts.title') }}</h1>
      </div>

      <div class="flex flex-wrap items-center gap-2">
        <YButton v-if="auth.hasPermission('CAN_EDIT_METADATA') || auth.isAdmin" variant="secondary" @click="itunesOpen = true">
          <Search class="h-4 w-4" />
          {{ t('podcasts.searchItunes') }}
        </YButton>
        <YButton v-if="auth.hasPermission('CAN_EDIT_METADATA') || auth.isAdmin" @click="rssOpen = true">
          <Plus class="h-4 w-4" />
          {{ t('podcasts.addByRss') }}
        </YButton>
        <YButton v-if="auth.hasPermission('CAN_EDIT_METADATA') || auth.isAdmin" variant="secondary" @click="opmlOpen = true">
          <Upload class="h-4 w-4" />
          {{ t('podcasts.importOpml') }}
        </YButton>
        <a
          href="/api/v1/podcasts/opml/export"
          class="inline-flex items-center gap-1.5 rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-surface)] px-3 py-2 text-xs font-medium hover:bg-[var(--yolk-surface-subtle)]"
        >
          <Download class="h-3.5 w-3.5" />
          {{ t('podcasts.exportOpml') }}
        </a>
        <YButton v-if="auth.isAdmin" variant="secondary" size="sm" @click="triggerSweep">
          <RefreshCw class="h-3.5 w-3.5" />
          {{ t('podcasts.sweepNow') }}
        </YButton>
      </div>
    </div>

    <!-- FTS5 Search Bar -->
    <form class="flex gap-2 max-w-md" @submit.prevent="loadPodcasts">
      <input
        v-model="filterQuery"
        type="search"
        :placeholder="t('common.search')"
        class="yolk-input flex-1 rounded-lg px-3 py-2 text-sm"
      />
      <YButton type="submit" variant="secondary">{{ t('common.refresh') }}</YButton>
    </form>

    <div v-if="loading" class="py-12 text-center text-sm text-[var(--yolk-fg-muted)]">{{ t('common.loading') }}</div>

    <div v-else-if="!podcasts.length" class="rounded-xl yolk-surface py-16 text-center space-y-2">
      <Podcast class="h-10 w-10 mx-auto text-[var(--yolk-fg-muted)] opacity-50" />
      <p class="text-sm text-[var(--yolk-fg-muted)]">Aucun podcast abonné pour l'instant.</p>
    </div>

    <div v-else class="grid gap-4 grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 xl:grid-cols-4">
      <RouterLink
        v-for="pod in podcasts"
        :key="pod.id"
        :to="{ name: 'podcast-detail', params: { id: pod.id } }"
        class="rounded-xl yolk-surface p-4 flex flex-col gap-3 hover:border-[var(--yolk-accent)] transition-colors"
      >
        <div class="flex gap-3 items-start">
          <img
            v-if="pod.coverUrl"
            :src="pod.coverUrl"
            :alt="pod.title"
            class="h-16 w-16 rounded-lg object-cover shrink-0 bg-[var(--yolk-surface-subtle)]"
          />
          <div v-else class="h-16 w-16 rounded-lg bg-[var(--yolk-surface-subtle)] flex items-center justify-center shrink-0">
            <Podcast class="h-7 w-7 text-[var(--yolk-fg-muted)]" />
          </div>
          <div class="min-w-0 flex-1">
            <div class="font-semibold text-sm line-clamp-2">{{ pod.title }}</div>
            <div class="text-xs text-[var(--yolk-fg-muted)] truncate">{{ pod.author || 'Auteur inconnu' }}</div>
          </div>
        </div>
        <div class="flex flex-wrap items-center gap-1.5 text-[11px]">
          <YBadge tone="accent">{{ pod.downloadedEpisodeCount }} épisode(s)</YBadge>
          <YBadge v-if="pod.autoDownload" tone="success">
            <Clock class="h-3 w-3 inline mr-0.5" /> {{ pod.autoDownloadCron }}
          </YBadge>
          <YBadge v-if="pod.maxEpisodesToKeep > 0">Max {{ pod.maxEpisodesToKeep }}</YBadge>
          <YBadge v-if="pod.failedCheckCount > 0" tone="warning">
            <AlertTriangle class="h-3 w-3 inline mr-0.5" /> {{ pod.failedCheckCount }} échec(s)
          </YBadge>
        </div>
      </RouterLink>
    </div>

    <!-- Modal: iTunes 31-region Directory Search -->
    <YDialog v-model:open="itunesOpen" :title="t('podcasts.searchItunes')" max-width-class="max-w-3xl">
      <div class="space-y-4">
        <form class="flex flex-wrap gap-2" @submit.prevent="searchItunes">
          <input v-model="itunesQuery" type="text" placeholder="Nom du podcast ou sujet…" class="yolk-input flex-1 rounded-lg px-3 py-2 text-sm" />
          <select v-model="itunesRegion" class="yolk-input rounded-lg px-2.5 py-2 text-sm uppercase">
            <option v-for="r in regions" :key="r" :value="r">{{ r }}</option>
          </select>
          <YButton type="submit" :loading="searchingItunes">Rechercher</YButton>
        </form>

        <div class="max-h-96 overflow-y-auto divide-y divide-[var(--yolk-border)]">
          <div v-for="item in itunesResults" :key="item.feedUrl" class="flex items-center justify-between gap-3 py-3">
            <div class="flex items-center gap-3 min-w-0">
              <img v-if="item.imageUrl" :src="item.imageUrl" alt="" class="h-12 w-12 rounded-lg object-cover shrink-0" />
              <div class="min-w-0">
                <div class="font-medium text-sm truncate">{{ item.title }}</div>
                <div class="text-xs text-[var(--yolk-fg-muted)] truncate">{{ item.author }} · {{ item.primaryGenre }} ({{ item.trackCount }} ép.)</div>
              </div>
            </div>
            <YBadge v-if="item.alreadyInLibrary" tone="success"><Check class="h-3 w-3 inline mr-0.5" /> Déjà abonné</YBadge>
            <YButton v-else size="sm" :disabled="subscribing" @click="subscribeFromItunes(item)">S'abonner</YButton>
          </div>
        </div>
      </div>
    </YDialog>

    <!-- Modal: Add by RSS URL -->
    <YDialog v-model:open="rssOpen" :title="t('podcasts.addByRss')" max-width-class="max-w-lg">
      <form class="space-y-3 text-sm" @submit.prevent="subscribeRss">
        <div>
          <label class="block text-xs font-medium mb-1">URL du flux RSS</label>
          <input v-model="rssForm.feedUrl" type="url" required placeholder="https://example.com/feed.xml" class="yolk-input w-full rounded-lg px-3 py-2 text-sm" />
        </div>
        <div class="grid grid-cols-2 gap-3 text-xs">
          <label class="space-y-1">
            <span class="font-medium block">Cron (5 champs)</span>
            <input v-model="rssForm.autoDownloadCron" type="text" class="yolk-input w-full rounded px-2.5 py-1.5 font-mono" />
          </label>
          <label class="space-y-1">
            <span class="font-medium block">Rétention (0 = illimité)</span>
            <input v-model.number="rssForm.maxEpisodesToKeep" type="number" min="0" max="500" class="yolk-input w-full rounded px-2.5 py-1.5 font-mono" />
          </label>
        </div>
        <div class="flex flex-wrap gap-4 text-xs">
          <label class="inline-flex items-center gap-1.5"><input v-model="rssForm.autoDownload" type="checkbox" /> Téléchargement automatique</label>
          <label class="inline-flex items-center gap-1.5"><input v-model="rssForm.downloadLatestNow" type="checkbox" /> Télécharger le dernier épisode maintenant</label>
        </div>
        <div class="flex justify-end gap-2 pt-2">
          <YButton variant="secondary" type="button" @click="rssOpen = false">{{ t('common.cancel') }}</YButton>
          <YButton type="submit" :loading="subscribing">S'abonner</YButton>
        </div>
      </form>
    </YDialog>

    <!-- Modal: OPML Import -->
    <YDialog v-model:open="opmlOpen" :title="t('podcasts.importOpml')" max-width-class="max-w-2xl">
      <div class="space-y-4 text-sm">
        <div class="flex items-center gap-3">
          <input type="file" accept=".opml,.xml,text/xml" class="text-xs" @change="onOpmlFile" />
        </div>
        <textarea v-model="opmlXml" rows="4" placeholder="Ou collez le contenu XML OPML ici…" class="yolk-input w-full rounded-lg px-3 py-2 text-xs font-mono" />
        <div class="flex justify-end">
          <YButton size="sm" variant="secondary" @click="previewOpml">Analyser OPML</YButton>
        </div>

        <div v-if="opmlPreview.length" class="space-y-3">
          <label class="inline-flex items-center gap-2 text-xs">
            <input v-model="opmlAutoDownload" type="checkbox" /> Activer auto-download sur les flux importés
          </label>
          <div class="max-h-56 overflow-y-auto border border-[var(--yolk-border)] rounded-lg divide-y divide-[var(--yolk-border)] text-xs">
            <label v-for="f in opmlPreview" :key="f.feedUrl" class="flex items-center justify-between gap-2 px-3 py-2 cursor-pointer">
              <span class="flex items-center gap-2 min-w-0">
                <input v-model="opmlSelected" type="checkbox" :value="f.feedUrl" :disabled="f.alreadySubscribed" />
                <span class="truncate font-medium">{{ f.title }}</span>
              </span>
              <YBadge v-if="f.alreadySubscribed" tone="success">Déjà abonné</YBadge>
            </label>
          </div>
          <div class="flex justify-end">
            <YButton :loading="subscribing" :disabled="!opmlSelected.length" @click="commitOpmlImport">
              Importer {{ opmlSelected.length }} flux
            </YButton>
          </div>
        </div>
      </div>
    </YDialog>
  </div>
</template>

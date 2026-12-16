<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import { RefreshCw, Play, Ban, Trash2, Clock, CheckCircle2, AlertTriangle, PackageCheck } from 'lucide-vue-next';
import YButton from '@/components/ui/YButton.vue';
import YBadge from '@/components/ui/YBadge.vue';
import { apiRequest } from '@/api/client';
import { useRealtimeStore } from '@/stores/realtime';
import { useToastStore } from '@/stores/toast';
import type { BlocklistView, DownloadView, HistoryView, PendingReleaseView } from '@/api/types';

const { t } = useI18n();
const realtime = useRealtimeStore();
const toast = useToastStore();

const activeTab = ref<'queue' | 'pending' | 'history' | 'blocklist'>('queue');
const loading = ref(false);
const downloads = ref<DownloadView[]>([]);
const pending = ref<PendingReleaseView[]>([]);
const history = ref<HistoryView[]>([]);
const blocklist = ref<BlocklistView[]>([]);
let unsub: (() => void) | null = null;

async function refreshAll(): Promise<void> {
  loading.value = true;
  try {
    const [dls, pend, hist, blk] = await Promise.all([
      apiRequest<DownloadView[]>('/api/v1/acquisition/downloads?limit=150'),
      apiRequest<PendingReleaseView[]>('/api/v1/acquisition/pending-releases'),
      apiRequest<HistoryView[]>('/api/v1/acquisition/history?limit=150'),
      apiRequest<BlocklistView[]>('/api/v1/acquisition/blocklist?limit=150'),
    ]);
    downloads.value = dls;
    pending.value = pend;
    history.value = hist;
    blocklist.value = blk;
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur de chargement', 'danger');
  } finally {
    loading.value = false;
  }
}

async function pollNow(): Promise<void> {
  try {
    const res = await apiRequest<{ polled: number; promoted: number; released: number }>('/api/v1/acquisition/downloads/poll', {
      method: 'POST',
    });
    toast.push(`Sondage terminé (${res.polled} actif(s), ${res.promoted} promu(s), ${res.released} libéré(s))`, 'success');
    await refreshAll();
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Échec du sondage', 'danger');
  }
}

async function triggerImport(dl: DownloadView, forceReleaseHold = false): Promise<void> {
  try {
    await apiRequest(`/api/v1/acquisition/downloads/${dl.id}/import?forceReleaseHold=${forceReleaseHold}`, { method: 'POST' });
    toast.push('Import déclenché', 'success');
    await refreshAll();
  } catch (err) {
    toast.push(err instanceof Error ? err.message : "Échec de l'import", 'danger');
  }
}

async function rejectImport(dl: DownloadView): Promise<void> {
  if (!window.confirm(`Rejeter "${dl.releaseTitle}" ? Le fichier importé sera retiré de la bibliothèque, la release ajoutée en liste noire et le livre repassé en WANTED.`)) {
    return;
  }
  try {
    await apiRequest(`/api/v1/acquisition/downloads/${dl.id}/reject`, {
      method: 'POST',
      body: { reason: 'Rejected via Activity UI' },
    });
    toast.push('Import rejeté, release ajoutée en liste noire', 'warning');
    await refreshAll();
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Échec du rejet', 'danger');
  }
}

async function promotePending(id: string): Promise<void> {
  try {
    await apiRequest(`/api/v1/acquisition/pending-releases/${id}/grab`, { method: 'POST' });
    toast.push('Release promue immédiatement', 'success');
    await refreshAll();
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Échec de promotion', 'danger');
  }
}

async function deletePending(id: string): Promise<void> {
  await apiRequest(`/api/v1/acquisition/pending-releases/${id}`, { method: 'DELETE' });
  await refreshAll();
}

async function removeBlocklist(id: string): Promise<void> {
  await apiRequest(`/api/v1/acquisition/blocklist/${id}`, { method: 'DELETE' });
  toast.push('Entrée retirée de la liste noire', 'success');
  await refreshAll();
}

function stateTone(state: string): 'neutral' | 'accent' | 'success' | 'warning' | 'danger' {
  if (state === 'IMPORTED' || state === 'IMPORT_EXTERNAL') return 'success';
  if (state === 'FAILED' || state === 'IMPORT_FAILED' || state === 'IMPORT_BLOCKED') return 'danger';
  if (state === 'IMPORT_HELD') return 'warning';
  if (state === 'DOWNLOADING' || state === 'IMPORTING') return 'accent';
  return 'neutral';
}

onMounted(() => {
  void refreshAll();
  unsub = realtime.subscribe((msg) => {
    if (msg.type === 'DOWNLOAD_UPDATED') {
      void refreshAll();
    }
  });
});

onUnmounted(() => {
  unsub?.();
});
</script>

<template>
  <div class="space-y-6">
    <div class="flex flex-wrap items-center justify-between gap-3">
      <div>
        <h1 class="text-2xl font-semibold tracking-tight">{{ t('acquisition.activityTitle') }}</h1>
        <p class="text-sm text-[var(--yolk-fg-muted)]">
          Suivi temps réel FSM 11 états, file d'attente de délai, historique immuable et liste noire.
        </p>
      </div>
      <div class="flex items-center gap-2">
        <YButton size="sm" variant="secondary" :disabled="loading" @click="pollNow">
          <RefreshCw class="h-4 w-4" :class="{ 'animate-spin': loading }" />
          {{ t('acquisition.pollNow') }}
        </YButton>
      </div>
    </div>

    <!-- Tabs -->
    <div class="flex flex-wrap gap-1 border-b border-[var(--yolk-border)]">
      <button
        v-for="tab in ([
          ['queue', t('acquisition.tabs.queue'), downloads.length],
          ['pending', t('acquisition.tabs.pending'), pending.length],
          ['history', t('acquisition.tabs.history'), history.length],
          ['blocklist', t('acquisition.tabs.blocklist'), blocklist.length],
        ] as const)"
        :key="tab[0]"
        type="button"
        class="px-4 py-2 text-sm font-medium border-b-2 transition-colors cursor-pointer"
        :class="
          activeTab === tab[0]
            ? 'border-[var(--yolk-accent)] text-[var(--yolk-fg)]'
            : 'border-transparent text-[var(--yolk-fg-muted)] hover:text-[var(--yolk-fg)]'
        "
        @click="activeTab = tab[0]"
      >
        {{ tab[1] }} <span class="ml-1 font-mono text-xs opacity-75">({{ tab[2] }})</span>
      </button>
    </div>

    <!-- Tab 1: Active & Recent 11-state Downloads -->
    <div v-if="activeTab === 'queue'" class="space-y-3">
      <div
        v-if="downloads.length === 0"
        class="rounded-2xl border border-dashed border-[var(--yolk-border)] p-10 text-center text-sm text-[var(--yolk-fg-muted)]"
      >
        Aucun téléchargement actif ou récent. Lancez une recherche interactive depuis la fiche d'un livre.
      </div>
      <div
        v-for="dl in downloads"
        :key="dl.id"
        class="rounded-2xl border border-[var(--yolk-border)] bg-[var(--yolk-surface)] p-4 space-y-2.5"
      >
        <div class="flex flex-wrap items-start justify-between gap-3">
          <div class="min-w-0 flex-1 space-y-1">
            <div class="flex flex-wrap items-center gap-2">
              <YBadge :tone="stateTone(dl.state)">{{ dl.state }}</YBadge>
              <YBadge>{{ dl.mediaSlot }}</YBadge>
              <YBadge>{{ dl.protocol }}</YBadge>
              <YBadge v-if="dl.isUpgrade" tone="warning">UPGRADE</YBadge>
              <YBadge v-if="dl.isSlskd" tone="accent">SLSKD</YBadge>
              <span class="font-semibold text-sm truncate">{{ dl.workTitle || dl.releaseTitle }}</span>
            </div>
            <div class="text-xs text-[var(--yolk-fg-muted)] truncate font-mono">{{ dl.releaseTitle }}</div>
            <div v-if="dl.errorMessage" class="flex items-center gap-1.5 text-xs text-[var(--yolk-danger-text)]">
              <AlertTriangle class="h-3.5 w-3.5 shrink-0" />
              {{ dl.errorMessage }}
            </div>
            <div v-if="dl.heldUntil && dl.state === 'IMPORT_HELD'" class="flex items-center gap-1.5 text-xs text-[var(--yolk-fg-muted)]">
              <Clock class="h-3.5 w-3.5" />
              Pair Gating en attente jusqu'au {{ new Date(dl.heldUntil).toLocaleString() }}
            </div>
          </div>

          <div class="flex items-center gap-2 shrink-0">
            <YButton
              v-if="dl.state === 'IMPORT_HELD'"
              size="sm"
              variant="secondary"
              @click="triggerImport(dl, true)"
            >
              <PackageCheck class="h-3.5 w-3.5" />
              Libérer Pair Gating
            </YButton>
            <YButton
              v-if="['COMPLETED', 'IMPORT_FAILED', 'IMPORT_BLOCKED'].includes(dl.state)"
              size="sm"
              variant="secondary"
              @click="triggerImport(dl, false)"
            >
              <Play class="h-3.5 w-3.5" />
              Réessayer import
            </YButton>
            <YButton
              v-if="dl.state === 'IMPORTED' || dl.state === 'IMPORT_EXTERNAL'"
              size="sm"
              variant="danger"
              @click="rejectImport(dl)"
            >
              <Ban class="h-3.5 w-3.5" />
              {{ t('acquisition.rejectImport') }}
            </YButton>
          </div>
        </div>

        <div class="h-1.5 w-full rounded-full bg-[var(--yolk-surface-subtle)] overflow-hidden">
          <div
            class="h-full transition-all"
            :style="{
              width: `${Math.min(100, Math.max(0, dl.progressPercent))}%`,
              backgroundColor: dl.state === 'IMPORTED' ? 'var(--yolk-success-text)' : 'var(--yolk-accent)',
            }"
          />
        </div>
      </div>
    </div>

    <!-- Tab 2: Pending Releases (DelayProfile) -->
    <div v-else-if="activeTab === 'pending'" class="space-y-2.5">
      <div
        v-if="pending.length === 0"
        class="rounded-2xl border border-dashed border-[var(--yolk-border)] p-10 text-center text-sm text-[var(--yolk-fg-muted)]"
      >
        Aucune release en attente de délai (DelayProfile).
      </div>
      <div
        v-for="p in pending"
        :key="p.id"
        class="flex flex-wrap items-center justify-between gap-3 rounded-2xl border border-[var(--yolk-border)] bg-[var(--yolk-surface)] p-4"
      >
        <div class="space-y-1 min-w-0">
          <div class="flex items-center gap-2">
            <YBadge tone="warning">{{ p.reason }}</YBadge>
            <YBadge>{{ p.protocol }}</YBadge>
            <span class="font-medium text-sm">{{ p.workTitle || p.releaseTitle }}</span>
          </div>
          <div class="text-xs font-mono text-[var(--yolk-fg-muted)]">
            {{ p.releaseTitle }} • Score {{ p.score }} • Libération : {{ new Date(p.releaseAfter).toLocaleString() }}
          </div>
        </div>
        <div class="flex items-center gap-2">
          <YButton size="sm" @click="promotePending(p.id)">Télécharger maintenant</YButton>
          <YButton size="sm" variant="danger" @click="deletePending(p.id)"><Trash2 class="h-3.5 w-3.5" /></YButton>
        </div>
      </div>
    </div>

    <!-- Tab 3: Immutable History -->
    <div v-else-if="activeTab === 'history'" class="rounded-2xl border border-[var(--yolk-border)] bg-[var(--yolk-surface)] overflow-x-auto">
      <table class="w-full text-left text-sm">
        <thead class="border-b border-[var(--yolk-border)] bg-[var(--yolk-surface-subtle)] text-xs uppercase text-[var(--yolk-fg-muted)]">
          <tr>
            <th class="px-4 py-2.5">Date</th>
            <th class="px-4 py-2.5">Événement</th>
            <th class="px-4 py-2.5">Livre</th>
            <th class="px-4 py-2.5">Release</th>
          </tr>
        </thead>
        <tbody class="divide-y divide-[var(--yolk-border)]">
          <tr v-for="h in history" :key="h.id">
            <td class="px-4 py-2.5 text-xs font-mono whitespace-nowrap">{{ new Date(h.createdAt).toLocaleString() }}</td>
            <td class="px-4 py-2.5"><YBadge :tone="stateTone(h.eventType)">{{ h.eventType }}</YBadge></td>
            <td class="px-4 py-2.5 font-medium">{{ h.workTitle || '—' }}</td>
            <td class="px-4 py-2.5 text-xs font-mono text-[var(--yolk-fg-muted)]">{{ h.releaseTitle || '—' }}</td>
          </tr>
        </tbody>
      </table>
    </div>

    <!-- Tab 4: Blocklist -->
    <div v-else class="space-y-2.5">
      <div
        v-if="blocklist.length === 0"
        class="rounded-2xl border border-dashed border-[var(--yolk-border)] p-10 text-center text-sm text-[var(--yolk-fg-muted)]"
      >
        <CheckCircle2 class="h-6 w-6 mx-auto mb-2 opacity-60" />
        Liste noire vide.
      </div>
      <div
        v-for="b in blocklist"
        :key="b.id"
        class="flex flex-wrap items-center justify-between gap-3 rounded-2xl border border-[var(--yolk-border)] bg-[var(--yolk-surface)] p-4"
      >
        <div class="space-y-1 min-w-0">
          <div class="flex items-center gap-2">
            <YBadge tone="danger">{{ b.scope }}</YBadge>
            <span class="font-medium text-sm">{{ b.releaseTitle }}</span>
          </div>
          <div class="text-xs text-[var(--yolk-fg-muted)]">{{ b.reason }}</div>
        </div>
        <YButton size="sm" variant="secondary" @click="removeBlocklist(b.id)">
          <Trash2 class="h-3.5 w-3.5" />
          Retirer
        </YButton>
      </div>
    </div>
  </div>
</template>

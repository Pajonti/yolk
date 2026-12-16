<script setup lang="ts">
import { ref, watch } from 'vue';
import { Search, Download, ChevronDown, ChevronRight, ShieldAlert, Bug, Loader2 } from 'lucide-vue-next';
import YDialog from '@/components/ui/YDialog.vue';
import YButton from '@/components/ui/YButton.vue';
import YBadge from '@/components/ui/YBadge.vue';
import { apiRequest } from '@/api/client';
import { useToastStore } from '@/stores/toast';
import type { EvaluatedRelease, InteractiveSearchResult, SlskdSearchResult } from '@/api/types';

const props = defineProps<{
  open: boolean;
  workId: string;
  workTitle: string;
  defaultSlot?: string;
}>();

const emit = defineEmits<{
  'update:open': [value: boolean];
  grabbed: [];
}>();

const toast = useToastStore();
const mediaSlot = ref(props.defaultSlot || 'EBOOK');
const mode = ref<'indexers' | 'slskd'>('indexers');
const loading = ref(false);
const grabbingGuid = ref<string | null>(null);
const result = ref<InteractiveSearchResult | null>(null);
const slskdQuery = ref('');
const slskdResults = ref<SlskdSearchResult[]>([]);
const expandedScoreGuid = ref<string | null>(null);
const showRejected = ref(false);
const showDebug = ref(false);

watch(
  () => props.open,
  (isOpen) => {
    if (isOpen) {
      mediaSlot.value = props.defaultSlot || 'EBOOK';
      slskdQuery.value = props.workTitle;
      if (mode.value === 'indexers') {
        void runIndexerSearch();
      }
    }
  },
);

async function runIndexerSearch(): Promise<void> {
  if (!props.workId) return;
  loading.value = true;
  try {
    result.value = await apiRequest<InteractiveSearchResult>(
      `/api/v1/acquisition/works/${props.workId}/search?mediaSlot=${encodeURIComponent(mediaSlot.value)}`,
      { method: 'POST' },
    );
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur lors de la recherche', 'danger');
  } finally {
    loading.value = false;
  }
}

async function runSlskdSearch(): Promise<void> {
  if (!slskdQuery.value.trim()) return;
  loading.value = true;
  try {
    slskdResults.value = await apiRequest<SlskdSearchResult[]>(
      `/api/v1/acquisition/slskd/search?query=${encodeURIComponent(slskdQuery.value.trim())}`,
      { method: 'POST' },
    );
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Recherche slskd indisponible', 'danger');
  } finally {
    loading.value = false;
  }
}

async function grabEvaluated(ev: EvaluatedRelease): Promise<void> {
  grabbingGuid.value = ev.release.guid;
  try {
    await apiRequest('/api/v1/acquisition/grab', {
      method: 'POST',
      body: {
        workId: props.workId,
        mediaSlot: mediaSlot.value,
        indexerId: ev.release.indexerId,
        protocol: ev.release.protocol,
        releaseTitle: ev.release.title,
        releaseGuid: ev.release.guid,
        downloadUrl: ev.release.downloadUrl,
        infoHash: ev.release.infoHash,
        sizeBytes: ev.release.sizeBytes,
        qualityFormat: ev.release.detectedFormat,
        score: ev.score.total,
        isUpgrade: ev.isUpgrade,
        meetsCutoff: ev.meetsCutoff,
        automatic: false,
        slskd: false,
      },
    });
    toast.push(`Téléchargement lancé : ${ev.release.title}`, 'success');
    emit('grabbed');
    emit('update:open', false);
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Échec du lancement', 'danger');
  } finally {
    grabbingGuid.value = null;
  }
}

async function grabSlskdItem(item: SlskdSearchResult): Promise<void> {
  grabbingGuid.value = item.filename;
  try {
    await apiRequest('/api/v1/acquisition/grab', {
      method: 'POST',
      body: {
        workId: props.workId,
        mediaSlot: mediaSlot.value,
        protocol: 'SOULSEEK',
        releaseTitle: item.filename,
        releaseGuid: `slskd:${item.username}:${item.filename}`,
        sizeBytes: item.sizeBytes,
        qualityFormat: item.extension.toUpperCase(),
        automatic: false,
        slskd: true,
        slskdUsername: item.username,
        slskdFiles: [{ filename: item.filename, sizeBytes: item.sizeBytes }],
      },
    });
    toast.push(`Transfert Soulseek démarré (Content Check BLOCK actif)`, 'success');
    emit('grabbed');
    emit('update:open', false);
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Échec transfert slskd', 'danger');
  } finally {
    grabbingGuid.value = null;
  }
}

function formatSize(bytes: number): string {
  if (!bytes || bytes <= 0) return '—';
  const mb = bytes / (1024 * 1024);
  return mb >= 1024 ? `${(mb / 1024).toFixed(2)} GiB` : `${mb.toFixed(1)} MiB`;
}
</script>

<template>
  <YDialog
    :open="open"
    :title="`Recherche interactive — ${workTitle}`"
    max-width-class="max-w-4xl"
    @update:open="(v) => emit('update:open', v)"
  >
    <div class="space-y-4">
      <!-- Toolbar -->
      <div class="flex flex-wrap items-center justify-between gap-2 border-b border-[var(--yolk-border)] pb-3">
        <div class="flex items-center gap-2">
          <button
            type="button"
            class="rounded-lg px-3 py-1.5 text-xs font-medium cursor-pointer"
            :class="mode === 'indexers' ? 'bg-[var(--yolk-accent)] text-[var(--yolk-accent-fg)]' : 'bg-[var(--yolk-surface-subtle)]'"
            @click="mode = 'indexers'; runIndexerSearch()"
          >
            Indexeurs (Newznab / Torznab)
          </button>
          <button
            type="button"
            class="rounded-lg px-3 py-1.5 text-xs font-medium cursor-pointer"
            :class="mode === 'slskd' ? 'bg-[var(--yolk-accent)] text-[var(--yolk-accent-fg)]' : 'bg-[var(--yolk-surface-subtle)]'"
            @click="mode = 'slskd'"
          >
            Soulseek (slskd interactif)
          </button>
        </div>

        <div class="flex items-center gap-2">
          <select
            v-model="mediaSlot"
            class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-2.5 py-1.5 text-xs"
            @change="mode === 'indexers' && runIndexerSearch()"
          >
            <option value="EBOOK">Ebook</option>
            <option value="AUDIOBOOK">Audiobook</option>
            <option value="COMIC">Comic / Manga</option>
          </select>
          <YButton v-if="mode === 'indexers'" size="sm" :disabled="loading" @click="runIndexerSearch">
            <Search class="h-3.5 w-3.5" />
            Relancer
          </YButton>
        </div>
      </div>

      <!-- Indexer Search Mode -->
      <div v-if="mode === 'indexers'" class="space-y-4 max-h-[65vh] overflow-y-auto pr-1">
        <div v-if="loading" class="flex items-center justify-center py-10 text-sm text-[var(--yolk-fg-muted)] gap-2">
          <Loader2 class="h-4 w-4 animate-spin" />
          Interrogation parallèle des indexeurs (cascade 4 niveaux)…
        </div>

        <template v-else-if="result">
          <!-- Accepted Candidates -->
          <div class="space-y-2">
            <div class="flex items-center justify-between">
              <h3 class="text-xs font-semibold uppercase tracking-wider text-[var(--yolk-fg-muted)]">
                Releases acceptées ({{ result.accepted.length }})
              </h3>
              <button
                type="button"
                class="inline-flex items-center gap-1 text-xs text-[var(--yolk-fg-muted)] hover:text-[var(--yolk-fg)] cursor-pointer"
                @click="showDebug = !showDebug"
              >
                <Bug class="h-3.5 w-3.5" />
                Trace Debug ({{ result.debug.queriesExecuted.length }} requêtes)
              </button>
            </div>

            <div
              v-if="result.accepted.length === 0"
              class="rounded-xl border border-dashed border-[var(--yolk-border)] p-6 text-center text-sm text-[var(--yolk-fg-muted)]"
            >
              Aucune release acceptée. Inspectez les releases filtrées ci-dessous ou ajustez vos profils.
            </div>

            <div
              v-for="ev in result.accepted"
              :key="ev.release.guid"
              class="rounded-xl border border-[var(--yolk-border)] bg-[var(--yolk-surface)] p-3 space-y-2"
            >
              <div class="flex items-start justify-between gap-3">
                <div class="min-w-0 flex-1 space-y-1">
                  <div class="text-sm font-medium break-words">{{ ev.release.title }}</div>
                  <div class="flex flex-wrap items-center gap-1.5 text-xs text-[var(--yolk-fg-muted)]">
                    <YBadge tone="accent">{{ ev.release.detectedFormat }}</YBadge>
                    <YBadge v-if="ev.release.detectedLanguage">{{ ev.release.detectedLanguage.toUpperCase() }}</YBadge>
                    <YBadge v-if="ev.release.freeleech" tone="success">FREELEECH</YBadge>
                    <YBadge v-if="ev.release.retail">RETAIL</YBadge>
                    <YBadge v-if="ev.release.unabridged">UNABRIDGED</YBadge>
                    <YBadge v-if="ev.isUpgrade" tone="warning">UPGRADE</YBadge>
                    <span>{{ ev.release.indexerName }}</span>
                    <span>• {{ ev.release.protocol }}</span>
                    <span>• {{ formatSize(ev.release.sizeBytes) }}</span>
                    <span v-if="ev.release.protocol === 'TORRENT'">• {{ ev.release.seeders }} seed(s)</span>
                  </div>
                </div>

                <div class="flex items-center gap-2 shrink-0">
                  <button
                    type="button"
                    class="rounded-lg border border-[var(--yolk-border)] px-2 py-1 text-xs font-mono font-semibold hover:bg-[var(--yolk-surface-subtle)] cursor-pointer"
                    :title="'Voir le détail du score'"
                    @click="expandedScoreGuid = expandedScoreGuid === ev.release.guid ? null : ev.release.guid"
                  >
                    Score {{ ev.score.total }}
                  </button>
                  <YButton size="sm" :disabled="grabbingGuid === ev.release.guid" @click="grabEvaluated(ev)">
                    <Download class="h-3.5 w-3.5" />
                    Grab
                  </YButton>
                </div>
              </div>

              <!-- Transparent Score Breakdown -->
              <div
                v-if="expandedScoreGuid === ev.release.guid"
                class="grid grid-cols-2 sm:grid-cols-5 gap-2 rounded-lg bg-[var(--yolk-surface-subtle)] p-2.5 text-[11px] font-mono"
              >
                <div>Format: +{{ ev.score.formatScore }}</div>
                <div>Langue: +{{ ev.score.languageScore }}</div>
                <div>Édition: {{ ev.score.editionScore >= 0 ? '+' : '' }}{{ ev.score.editionScore }}</div>
                <div>Narrateur: +{{ ev.score.narratorScore }}</div>
                <div>Année: +{{ ev.score.yearScore }}</div>
                <div>Popularité: +{{ ev.score.popularityScore }}</div>
                <div>Densité audio: {{ ev.score.audioDensityScore }}</div>
                <div>ISBN/ASIN: +{{ ev.score.identifierMatchScore }}</div>
                <div>Priorité idx: +{{ ev.score.indexerPriorityScore }}</div>
                <div class="font-bold">Total: {{ ev.score.total }}</div>
              </div>
            </div>
          </div>

          <!-- Rejected / Filtered Candidates -->
          <div v-if="result.rejected.length > 0" class="border-t border-[var(--yolk-border)] pt-3 space-y-2">
            <button
              type="button"
              class="flex items-center gap-1.5 text-xs font-semibold uppercase tracking-wider text-[var(--yolk-fg-muted)] hover:text-[var(--yolk-fg)] cursor-pointer"
              @click="showRejected = !showRejected"
            >
              <ChevronDown v-if="showRejected" class="h-4 w-4" />
              <ChevronRight v-else class="h-4 w-4" />
              Releases filtrées / rejetées ({{ result.rejected.length }})
            </button>

            <div v-if="showRejected" class="space-y-2">
              <div
                v-for="ev in result.rejected"
                :key="ev.release.guid"
                class="rounded-xl border border-[var(--yolk-border)] bg-[var(--yolk-surface-subtle)] p-3 space-y-1.5 opacity-90"
              >
                <div class="flex items-start justify-between gap-2">
                  <div class="text-xs font-medium break-words">{{ ev.release.title }}</div>
                  <YButton size="sm" variant="secondary" :disabled="grabbingGuid === ev.release.guid" @click="grabEvaluated(ev)">
                    Forcer Grab
                  </YButton>
                </div>
                <div class="flex flex-wrap gap-1.5">
                  <span
                    v-for="(rej, idx) in ev.rejections"
                    :key="idx"
                    class="inline-flex items-center gap-1 rounded-md px-2 py-0.5 text-[11px] font-medium"
                    style="background-color: var(--yolk-danger-bg); color: var(--yolk-danger-text)"
                  >
                    <ShieldAlert class="h-3 w-3" />
                    {{ rej.spec }}: {{ rej.message }}
                  </span>
                </div>
              </div>
            </div>
          </div>

          <!-- Debug Trace Panel -->
          <div v-if="showDebug" class="rounded-xl border border-[var(--yolk-border)] bg-[var(--yolk-surface-subtle)] p-3 space-y-2 text-xs">
            <div class="font-semibold">Cascade exécutée (4 niveaux)</div>
            <div class="flex flex-wrap gap-1.5">
              <span
                v-for="q in result.debug.queriesExecuted"
                :key="`${q.level}-${q.query}`"
                class="rounded bg-[var(--yolk-surface)] px-2 py-0.5 font-mono text-[11px] border border-[var(--yolk-border)]"
              >
                L{{ q.level }} [{{ q.strategy }}]: {{ q.query }}
              </span>
            </div>
            <div class="font-semibold pt-1">Indexeurs interrogés</div>
            <div class="space-y-1">
              <div v-for="t in result.debug.indexerTraces" :key="t.indexerId" class="flex items-center justify-between font-mono text-[11px]">
                <span>{{ t.indexerName }} — {{ t.status }} ({{ t.rawItems }} brut{{ t.cannedFeedFiltered ? ', flux générique filtré' : '' }})</span>
                <span>{{ t.latencyMs }}ms {{ t.error ? `| ${t.error}` : '' }}</span>
              </div>
            </div>
          </div>
        </template>
      </div>

      <!-- Soulseek (slskd) Interactive Mode -->
      <div v-else class="space-y-3">
        <div class="flex gap-2">
          <input
            v-model="slskdQuery"
            type="text"
            class="flex-1 rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-1.5 text-sm"
            placeholder="Rechercher sur Soulseek (slskd >= 0.26.0)…"
            @keyup.enter="runSlskdSearch"
          />
          <YButton size="sm" :disabled="loading" @click="runSlskdSearch">
            <Search class="h-3.5 w-3.5" />
            Chercher slskd
          </YButton>
        </div>
        <p class="text-xs text-[var(--yolk-fg-muted)]">
          Mode interactif uniquement : caps stricts (200 fichiers / 10 GiB max) et Content Check forcé sur BLOCK à l'import.
        </p>
        <div class="space-y-2 max-h-[50vh] overflow-y-auto">
          <div
            v-for="item in slskdResults"
            :key="`${item.username}-${item.filename}`"
            class="flex items-center justify-between gap-2 rounded-xl border border-[var(--yolk-border)] bg-[var(--yolk-surface)] p-2.5 text-xs"
          >
            <div class="min-w-0">
              <div class="font-medium truncate">{{ item.filename }}</div>
              <div class="text-[var(--yolk-fg-muted)]">
                Peer: {{ item.username }} • {{ formatSize(item.sizeBytes) }} • {{ item.extension.toUpperCase() }} • File: {{ item.queueLength }}
              </div>
            </div>
            <YButton size="sm" :disabled="grabbingGuid === item.filename" @click="grabSlskdItem(item)">
              <Download class="h-3.5 w-3.5" />
              Grab
            </YButton>
          </div>
        </div>
      </div>
    </div>
  </YDialog>
</template>

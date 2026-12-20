<script setup lang="ts">
import { onMounted, onUnmounted, reactive, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import {
  Wrench,
  CopyCheck,
  FolderSync,
  ArrowLeftRight,
  RefreshCw,
  XCircle,
  RotateCcw,
  Sparkles,
  CheckCircle2,
  EyeOff,
} from 'lucide-vue-next';
import YButton from '@/components/ui/YButton.vue';
import YBadge from '@/components/ui/YBadge.vue';
import { apiRequest } from '@/api/client';
import { useLibraryStore } from '@/stores/library';
import { useRealtimeStore } from '@/stores/realtime';
import { useToastStore } from '@/stores/toast';
import type {
  ConversionJobView,
  DuplicateGroupView,
  DuplicateResolutionPreview,
  MigrationRunView,
  OrganizePlanView,
  PipelineCapabilitiesView,
  RollbackPreviewView,
  UnmatchedUnitView,
} from '@/api/types';

const { t } = useI18n();
const libraryStore = useLibraryStore();
const realtime = useRealtimeStore();
const toast = useToastStore();

type TabId = 'conversions' | 'organizer' | 'duplicates' | 'migrations';
const activeTab = ref<TabId>('conversions');

// 1. Pipelines & Jobs
const capabilities = ref<PipelineCapabilitiesView | null>(null);
const jobs = ref<ConversionJobView[]>([]);
const convertLibForm = reactive({
  libraryId: '',
  sourceFormats: 'MOBI,AZW3',
  targetFormat: 'EPUB',
  skipIfTargetExists: true,
});

// 2. Organizer
const orgForm = reactive({
  scope: 'LIBRARY' as 'LIBRARY' | 'WORK' | 'AUTHOR',
  targetId: '',
  template: '{Author}/{Series}/{SeriesNumber:2} - {Title}{ ({Year}) }',
  flattenMultiDisc: false,
});
const orgPlan = ref<OrganizePlanView | null>(null);

// 3. Duplicates
const dupGroups = ref<DuplicateGroupView[]>([]);
const dupSignalFilter = ref('');
const dupStrategy = ref<'merge' | 'highest_quality_format' | 'most_metadata' | 'newest' | 'oldest' | 'largest_file_size'>('merge');
const dupPreview = ref<DuplicateResolutionPreview | null>(null);
const dupSelectedWorkIds = ref<string[]>([]);

// 4. Migrations & Unmatched Adoption
const migrationRuns = ref<MigrationRunView[]>([]);
const unmatchedUnits = ref<UnmatchedUnitView[]>([]);
const rollbackPreview = ref<RollbackPreviewView | null>(null);
const calibreForm = reactive({ metadataDbPath: '', calibreLibraryDir: '', targetLibraryId: '', importCovers: true, importCustomColumns: true, dryRun: true });
const readarrForm = reactive({ readarrDbPath: '', dryRun: true });
const absForm = reactive({ baseUrl: '', apiToken: '', targetLibraryId: '', dryRun: true });
const grimmoryJson = ref('');
const goodreadsCsv = ref('');
const goodreadsInclude = ref('');
const goodreadsPreviewRun = ref<MigrationRunView | null>(null);
const authorsCsv = ref('');

let unsubWs: (() => void) | null = null;

async function loadPipelines(): Promise<void> {
  const [caps, j] = await Promise.all([
    apiRequest<PipelineCapabilitiesView>('/api/v1/pipelines/capabilities'),
    apiRequest<ConversionJobView[]>('/api/v1/pipelines/jobs?limit=50'),
  ]);
  capabilities.value = caps;
  jobs.value = j;
  if (!convertLibForm.libraryId && libraryStore.libraries[0]) {
    convertLibForm.libraryId = libraryStore.libraries[0].id;
    orgForm.targetId = libraryStore.libraries[0].id;
    calibreForm.targetLibraryId = libraryStore.libraries[0].id;
    absForm.targetLibraryId = libraryStore.libraries[0].id;
  }
}

async function runConvertLibrary(): Promise<void> {
  try {
    const res = await apiRequest<{ queuedCount: number; skippedCount: number }>('/api/v1/pipelines/convert-library', {
      method: 'POST',
      body: {
        libraryId: convertLibForm.libraryId,
        sourceFormats: convertLibForm.sourceFormats.split(',').map((s) => s.trim()).filter(Boolean),
        targetFormat: convertLibForm.targetFormat,
        skipIfTargetExists: convertLibForm.skipIfTargetExists,
      },
    });
    toast.push(`${res.queuedCount} conversion(s) en file (${res.skippedCount} ignorée(s))`, 'success');
    await loadPipelines();
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur Convert Library', 'danger');
  }
}

async function cancelJob(jobId: string): Promise<void> {
  await apiRequest(`/api/v1/pipelines/jobs/${jobId}/cancel`, { method: 'POST' });
  toast.push('Job annulé', 'info');
  await loadPipelines();
}

async function previewOrganize(): Promise<void> {
  try {
    orgPlan.value = await apiRequest<OrganizePlanView>('/api/v1/pipelines/organize/preview', {
      method: 'POST',
      body: { ...orgForm },
    });
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur aperçu organisation', 'danger');
  }
}

async function applyOrganize(): Promise<void> {
  try {
    const res = await apiRequest<{ movedCount: number; errorCount: number }>('/api/v1/pipelines/organize/apply', {
      method: 'POST',
      body: { ...orgForm },
    });
    toast.push(`${res.movedCount} fichier(s) réorganisé(s) (${res.errorCount} erreur(s))`, 'success');
    await previewOrganize();
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur réorganisation', 'danger');
  }
}

async function loadDuplicates(): Promise<void> {
  const qs = dupSignalFilter.value ? `?signal=${encodeURIComponent(dupSignalFilter.value)}` : '';
  dupGroups.value = await apiRequest<DuplicateGroupView[]>(`/api/v1/duplicates${qs}`);
}

async function scanDuplicates(): Promise<void> {
  const res = await apiRequest<{ worksIndexed: number; openGroupsCount: number }>('/api/v1/duplicates/scan', { method: 'POST' });
  toast.push(`${res.worksIndexed} œuvres indexées — ${res.openGroupsCount} groupe(s) de doublons`, 'success');
  await loadDuplicates();
}

async function previewDuplicateResolve(workIds: string[]): Promise<void> {
  dupSelectedWorkIds.value = workIds;
  dupPreview.value = await apiRequest<DuplicateResolutionPreview>('/api/v1/duplicates/resolve/preview', {
    method: 'POST',
    body: { workIds, strategy: dupStrategy.value },
  });
}

async function executeDuplicateResolve(): Promise<void> {
  if (dupSelectedWorkIds.value.length < 2) return;
  try {
    const res = await apiRequest<{ removedWorkIds: string[]; filesReparented: number }>('/api/v1/duplicates/resolve', {
      method: 'POST',
      body: { workIds: dupSelectedWorkIds.value, strategy: dupStrategy.value },
    });
    toast.push(`Doublons résolus (${res.removedWorkIds.length} supprimé(s), ${res.filesReparented} fusionné(s))`, 'success');
    dupPreview.value = null;
    await loadDuplicates();
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur résolution doublons', 'danger');
  }
}

async function dismissDuplicateGroup(workIds: string[]): Promise<void> {
  await apiRequest('/api/v1/duplicates/dismiss', { method: 'POST', body: { workIds, reason: 'Dismissed in UI' } });
  toast.push('Groupe masqué', 'info');
  await loadDuplicates();
}

async function loadMigrations(): Promise<void> {
  const [runs, unmatched] = await Promise.all([
    apiRequest<MigrationRunView[]>('/api/v1/migrations?limit=30'),
    apiRequest<UnmatchedUnitView[]>('/api/v1/migrations/unmatched'),
  ]);
  migrationRuns.value = runs;
  unmatchedUnits.value = unmatched;
}

async function runCalibreImport(): Promise<void> {
  try {
    const run = await apiRequest<MigrationRunView>('/api/v1/migrations/calibre', { method: 'POST', body: { ...calibreForm } });
    toast.push(`Calibre: ${run.status} (${JSON.stringify(run.stats)})`, 'success');
    await loadMigrations();
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur Calibre', 'danger');
  }
}

async function runReadarrImport(): Promise<void> {
  try {
    const run = await apiRequest<MigrationRunView>('/api/v1/migrations/readarr', { method: 'POST', body: { ...readarrForm } });
    toast.push(`Readarr: ${run.status}`, 'success');
    await loadMigrations();
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur Readarr', 'danger');
  }
}

async function runAbsImport(): Promise<void> {
  try {
    const run = await apiRequest<MigrationRunView>('/api/v1/migrations/audiobookshelf', { method: 'POST', body: { ...absForm } });
    toast.push(`Audiobookshelf: ${run.status}`, 'success');
    await loadMigrations();
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur Audiobookshelf', 'danger');
  }
}

async function runGrimmoryImport(): Promise<void> {
  try {
    const run = await apiRequest<MigrationRunView>('/api/v1/migrations/grimmory', {
      method: 'POST',
      body: { targetLibraryId: calibreForm.targetLibraryId || null, payloadJson: grimmoryJson.value, dryRun: false },
    });
    toast.push(`Grimmory JSON: ${run.status}`, 'success');
    grimmoryJson.value = '';
    await loadMigrations();
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur Grimmory JSON', 'danger');
  }
}

async function previewGoodreads(): Promise<void> {
  try {
    goodreadsPreviewRun.value = await apiRequest<MigrationRunView>('/api/v1/migrations/goodreads/preview', {
      method: 'POST',
      body: {
        targetLibraryId: calibreForm.targetLibraryId || null,
        csvContent: goodreadsCsv.value,
        includeShelves: goodreadsInclude.value.split(',').map((s) => s.trim()).filter(Boolean),
        createMissingWorks: true,
      },
    });
    toast.push('Aperçu Goodreads prêt', 'success');
    await loadMigrations();
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur Goodreads CSV', 'danger');
  }
}

async function commitGoodreads(): Promise<void> {
  if (!goodreadsPreviewRun.value) return;
  try {
    await apiRequest(`/api/v1/migrations/goodreads/${goodreadsPreviewRun.value.id}/commit`, {
      method: 'POST',
      body: { createMissingWorks: true, importShelves: true, importReviews: true },
    });
    goodreadsPreviewRun.value = null;
    goodreadsCsv.value = '';
    toast.push('Goodreads importé avec succès', 'success');
    await loadMigrations();
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur commit Goodreads', 'danger');
  }
}

async function runAuthorsCsv(): Promise<void> {
  try {
    await apiRequest('/api/v1/migrations/authors-csv', {
      method: 'POST',
      body: { csvContent: authorsCsv.value, defaultMonitorMode: 'all', defaultMediaMode: 'EBOOK' },
    });
    authorsCsv.value = '';
    toast.push('Auteurs CSV importés', 'success');
    await loadMigrations();
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur Authors CSV', 'danger');
  }
}

async function adoptUnmatched(unit: UnmatchedUnitView): Promise<void> {
  const res = await apiRequest<{ runId: string; title: string }>(`/api/v1/migrations/unmatched/${unit.id}/adopt`, {
    method: 'POST',
    body: { title: unit.guessedTitle, author: unit.guessedAuthor, seriesName: unit.seriesHint },
  });
  toast.push(`Adopté : ${res.title} (Annulable via Rollback)`, 'success');
  await loadMigrations();
}

async function previewRollback(runId: string): Promise<void> {
  rollbackPreview.value = await apiRequest<RollbackPreviewView>(`/api/v1/migrations/${runId}/rollback-preview`);
}

async function executeRollback(runId: string): Promise<void> {
  const res = await apiRequest<{ deletedCount: number; restoredCount: number }>(`/api/v1/migrations/${runId}/rollback`, { method: 'POST' });
  toast.push(`Rollback exécuté (${res.deletedCount} supprimé(s), ${res.restoredCount} restauré(s))`, 'success');
  rollbackPreview.value = null;
  await loadMigrations();
}

onMounted(async () => {
  await Promise.all([loadPipelines(), loadDuplicates(), loadMigrations()]);
  unsubWs = realtime.subscribe((msg) => {
    if (msg.type === 'PIPELINE_JOB_PROGRESS') {
      void loadPipelines();
    }
  });
});

onUnmounted(() => {
  unsubWs?.();
});
</script>

<template>
  <div class="space-y-6">
    <div>
      <h1 class="text-2xl font-semibold tracking-tight flex items-center gap-2">
        <Wrench class="h-6 w-6" :style="{ color: 'var(--yolk-accent-text)' }" />
        {{ t('pipelines.title') }}
      </h1>
      <p class="text-sm text-[var(--yolk-fg-muted)]">{{ t('pipelines.subtitle') }}</p>
    </div>

    <!-- 4 Tabs -->
    <div class="flex flex-wrap gap-2 border-b border-[var(--yolk-border)] pb-2">
      <button
        type="button"
        class="rounded-lg px-3 py-1.5 text-sm font-medium cursor-pointer"
        :style="activeTab === 'conversions' ? { backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' } : undefined"
        @click="activeTab = 'conversions'"
      >
        <Wrench class="h-3.5 w-3.5 inline mr-1" />
        {{ t('pipelines.tabConversions') }}
      </button>
      <button
        type="button"
        class="rounded-lg px-3 py-1.5 text-sm font-medium cursor-pointer"
        :style="activeTab === 'organizer' ? { backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' } : undefined"
        @click="activeTab = 'organizer'"
      >
        <FolderSync class="h-3.5 w-3.5 inline mr-1" />
        {{ t('pipelines.tabOrganizer') }}
      </button>
      <button
        type="button"
        class="rounded-lg px-3 py-1.5 text-sm font-medium cursor-pointer"
        :style="activeTab === 'duplicates' ? { backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' } : undefined"
        @click="activeTab = 'duplicates'"
      >
        <CopyCheck class="h-3.5 w-3.5 inline mr-1" />
        {{ t('pipelines.tabDuplicates') }} ({{ dupGroups.length }})
      </button>
      <button
        type="button"
        class="rounded-lg px-3 py-1.5 text-sm font-medium cursor-pointer"
        :style="activeTab === 'migrations' ? { backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' } : undefined"
        @click="activeTab = 'migrations'"
      >
        <ArrowLeftRight class="h-3.5 w-3.5 inline mr-1" />
        {{ t('pipelines.tabMigrations') }}
      </button>
    </div>

    <!-- TAB 1: CONVERSIONS & POLISH -->
    <div v-if="activeTab === 'conversions'" class="space-y-5">
      <div v-if="capabilities" class="rounded-xl yolk-surface p-4 flex flex-wrap items-center gap-2 text-xs">
        <span class="font-semibold">Outils CLI :</span>
        <YBadge :tone="capabilities.ebookConvertAvailable ? 'success' : 'neutral'">ebook-convert</YBadge>
        <YBadge :tone="capabilities.ebookPolishAvailable ? 'success' : 'neutral'">ebook-polish</YBadge>
        <YBadge :tone="capabilities.kepubifyAvailable ? 'success' : 'neutral'">kepubify</YBadge>
        <YBadge :tone="capabilities.bsdtarAvailable || capabilities.sevenZipAvailable ? 'success' : 'neutral'">bsdtar / 7zz</YBadge>
        <span class="text-[var(--yolk-fg-muted)] ml-auto">{{ capabilities.supportedFormats.length }} formats supportés</span>
      </div>

      <form class="rounded-xl yolk-surface p-4 grid gap-3 sm:grid-cols-4 items-end text-xs" @submit.prevent="runConvertLibrary">
        <label class="space-y-1">
          <span class="font-medium">Bibliothèque</span>
          <select v-model="convertLibForm.libraryId" class="yolk-input w-full rounded-lg px-2.5 py-1.5 text-sm">
            <option v-for="l in libraryStore.libraries" :key="l.id" :value="l.id">{{ l.name }}</option>
          </select>
        </label>
        <label class="space-y-1">
          <span class="font-medium">Formats sources (CSV)</span>
          <input v-model="convertLibForm.sourceFormats" class="yolk-input w-full rounded-lg px-2.5 py-1.5 text-sm font-mono" />
        </label>
        <label class="space-y-1">
          <span class="font-medium">Format cible</span>
          <select v-model="convertLibForm.targetFormat" class="yolk-input w-full rounded-lg px-2.5 py-1.5 text-sm font-mono">
            <option v-for="f in (capabilities?.targetFormats ?? ['EPUB', 'KEPUB', 'AZW3', 'MOBI', 'PDF'])" :key="f" :value="f">{{ f }}</option>
          </select>
        </label>
        <YButton type="submit">Convert Library (Masse)</YButton>
      </form>

      <div class="rounded-xl yolk-surface overflow-x-auto">
        <div class="flex items-center justify-between px-4 py-3 border-b border-[var(--yolk-border)]">
          <h2 class="text-sm font-semibold">File persistante & Historique des pipelines</h2>
          <YButton size="sm" variant="secondary" @click="loadPipelines"><RefreshCw class="h-3.5 w-3.5" /></YButton>
        </div>
        <table class="w-full text-left text-xs">
          <thead class="bg-[var(--yolk-surface-subtle)] text-[var(--yolk-fg-muted)] uppercase">
            <tr>
              <th class="px-3 py-2">Type</th>
              <th class="px-3 py-2">Œuvre</th>
              <th class="px-3 py-2">Flux</th>
              <th class="px-3 py-2">Statut</th>
              <th class="px-3 py-2">Logs</th>
              <th class="px-3 py-2"></th>
            </tr>
          </thead>
          <tbody class="divide-y divide-[var(--yolk-border)]">
            <tr v-if="jobs.length === 0">
              <td colspan="6" class="px-4 py-6 text-center text-[var(--yolk-fg-muted)]">Aucun job de pipeline enregistré.</td>
            </tr>
            <tr v-for="j in jobs" :key="j.id">
              <td class="px-3 py-2 font-mono font-medium">{{ j.jobType }}</td>
              <td class="px-3 py-2">{{ j.workTitle ?? j.workId }}</td>
              <td class="px-3 py-2 font-mono">{{ j.sourceFormat }} → {{ j.targetFormat }}</td>
              <td class="px-3 py-2">
                <YBadge :tone="j.status === 'COMPLETED' ? 'success' : j.status === 'FAILED' ? 'danger' : 'warning'">
                  {{ j.status }} ({{ j.progressPercent }}%)
                </YBadge>
              </td>
              <td class="px-3 py-2 max-w-xs truncate font-mono text-[11px] text-[var(--yolk-fg-muted)]">
                {{ j.errorMessage ?? j.logOutput ?? '—' }}
              </td>
              <td class="px-3 py-2 text-right">
                <YButton
                  v-if="j.status === 'PENDING' || j.status === 'RUNNING'"
                  size="sm"
                  variant="ghost"
                  @click="cancelJob(j.id)"
                >
                  <XCircle class="h-3.5 w-3.5 text-[var(--yolk-danger-text)]" />
                </YButton>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>

    <!-- TAB 2: DISK ORGANIZER -->
    <div v-if="activeTab === 'organizer'" class="space-y-4">
      <div class="rounded-xl yolk-surface p-5 space-y-4 text-xs">
        <h2 class="text-sm font-semibold">Réorganisation & Renommage Disque (Templates unifiés)</h2>
        <div class="grid gap-3 sm:grid-cols-3">
          <label class="space-y-1">
            <span class="font-medium">Portée</span>
            <select v-model="orgForm.scope" class="yolk-input w-full rounded-lg px-2.5 py-1.5 text-sm">
              <option value="LIBRARY">Bibliothèque</option>
              <option value="WORK">Œuvre (ID)</option>
              <option value="AUTHOR">Auteur (ID)</option>
            </select>
          </label>
          <label class="space-y-1">
            <span class="font-medium">Cible (ID)</span>
            <select v-if="orgForm.scope === 'LIBRARY'" v-model="orgForm.targetId" class="yolk-input w-full rounded-lg px-2.5 py-1.5 text-sm">
              <option v-for="l in libraryStore.libraries" :key="l.id" :value="l.id">{{ l.name }}</option>
            </select>
            <input v-else v-model="orgForm.targetId" class="yolk-input w-full rounded-lg px-2.5 py-1.5 text-sm font-mono" />
          </label>
          <label class="flex items-center gap-2 pt-5">
            <input v-model="orgForm.flattenMultiDisc" type="checkbox" />
            <span>Aplatir multi-disques (Disc 1/ → D01_)</span>
          </label>
        </div>
        <label class="block space-y-1">
          <span class="font-medium">Template (troncature auto 214 octets UTF-8, blocs conditionnels <code>{ ({Year}) }</code>, fallback <code>&lt;{Series}|Standalone&gt;</code>)</span>
          <input v-model="orgForm.template" class="yolk-input w-full rounded-lg px-3 py-2 text-sm font-mono" />
        </label>
        <div class="flex gap-2">
          <YButton variant="secondary" @click="previewOrganize">Prévisualiser (Dry-Run)</YButton>
          <YButton :disabled="!orgPlan || orgPlan.plannedChanges === 0" @click="applyOrganize">Appliquer atomiquement</YButton>
        </div>
      </div>

      <div v-if="orgPlan" class="rounded-xl yolk-surface p-4 space-y-2 text-xs">
        <div class="flex flex-wrap gap-3 font-medium">
          <span>Fichiers : {{ orgPlan.totalFiles }}</span>
          <span>Déplacements prévus : {{ orgPlan.plannedChanges }}</span>
          <span>Conflits : {{ orgPlan.conflicts }}</span>
        </div>
        <ul class="divide-y divide-[var(--yolk-border)] max-h-80 overflow-y-auto font-mono text-[11px]">
          <li v-for="m in orgPlan.items" :key="m.mediaFileId" class="py-2 flex flex-wrap justify-between gap-2">
            <span>{{ m.currentRelPath }} → <strong>{{ m.targetRelPath }}</strong></span>
            <YBadge :tone="m.conflict ? 'danger' : m.changed ? 'accent' : 'neutral'">{{ m.note }}</YBadge>
          </li>
        </ul>
      </div>
    </div>

    <!-- TAB 3: DUPLICATES -->
    <div v-if="activeTab === 'duplicates'" class="space-y-4">
      <div class="flex flex-wrap items-center justify-between gap-2">
        <div class="flex flex-wrap items-center gap-2">
          <select v-model="dupSignalFilter" class="yolk-input rounded-lg px-2.5 py-1.5 text-xs" @change="loadDuplicates">
            <option value="">Tous les 5 signaux</option>
            <option value="ISBN">ISBN</option>
            <option value="EXTERNAL_ID">ID Externe</option>
            <option value="TITLE_AUTHOR">Titre + Auteur</option>
            <option value="SAME_FOLDER">Même dossier</option>
            <option value="FILENAME">Nom de fichier</option>
          </select>
          <select v-model="dupStrategy" class="yolk-input rounded-lg px-2.5 py-1.5 text-xs">
            <option value="merge">Stratégie : Fusionner (merge)</option>
            <option value="highest_quality_format">Meilleur format (priorité)</option>
            <option value="most_metadata">Métadonnées les plus riches</option>
            <option value="largest_file_size">Fichier le plus volumineux</option>
            <option value="newest">Plus récent (newest)</option>
            <option value="oldest">Plus ancien (oldest)</option>
          </select>
        </div>
        <YButton @click="scanDuplicates"><Sparkles class="h-4 w-4" /> Ré-indexer les doublons</YButton>
      </div>

      <div v-if="dupPreview" class="rounded-xl border border-[var(--yolk-accent)] bg-[var(--yolk-accent-tint)] p-4 space-y-2 text-xs">
        <div class="font-semibold">
          Aperçu résolution ({{ dupPreview.strategy }}) — Survivant : {{ dupPreview.survivorTitle }}
        </div>
        <div>
          Suppression : {{ dupPreview.removedWorkIds.length }} œuvre(s) · Fichiers fusionnés : {{ dupPreview.filesReparented }} · Fichiers supprimés : {{ dupPreview.filesDeleted }} · Backup auto : {{ dupPreview.backupEnabled ? 'Oui' : 'Non' }}
        </div>
        <div class="flex gap-2">
          <YButton size="sm" @click="executeDuplicateResolve"><CheckCircle2 class="h-3.5 w-3.5" /> Confirmer l'exécution</YButton>
          <YButton size="sm" variant="secondary" @click="dupPreview = null">Annuler</YButton>
        </div>
      </div>

      <div v-if="dupGroups.length === 0" class="rounded-xl yolk-surface p-6 text-center text-sm text-[var(--yolk-fg-muted)]">
        Aucun groupe de doublons détecté.
      </div>
      <div v-for="g in dupGroups" :key="g.groupId" class="rounded-xl yolk-surface p-4 space-y-3">
        <div class="flex flex-wrap items-center justify-between gap-2">
          <div class="flex flex-wrap items-center gap-1.5">
            <YBadge v-for="s in g.signals" :key="s" tone="accent">{{ s }}</YBadge>
            <span class="text-xs font-mono text-[var(--yolk-fg-muted)]">confiance {{ Math.round(g.maxConfidence * 100) }}%</span>
          </div>
          <div class="flex gap-2">
            <YButton size="sm" variant="secondary" @click="previewDuplicateResolve(g.members.map((m) => m.workId))">
              Prévisualiser résolution
            </YButton>
            <YButton size="sm" variant="ghost" @click="dismissDuplicateGroup(g.members.map((m) => m.workId))">
              <EyeOff class="h-3.5 w-3.5" /> Masquer
            </YButton>
          </div>
        </div>
        <ul class="divide-y divide-[var(--yolk-border)] text-xs">
          <li v-for="m in g.members" :key="m.workId" class="py-2 flex flex-wrap justify-between gap-2">
            <div>
              <div class="font-medium">{{ m.title }}</div>
              <div class="text-[var(--yolk-fg-muted)]">{{ m.authors.join(', ') || '—' }} · {{ m.formats.join(', ') }}</div>
            </div>
            <div class="font-mono text-[var(--yolk-fg-muted)] tabular-nums">
              Meta {{ m.metadataScore }}/13 · {{ m.fileCount }} fichier(s)
            </div>
          </li>
        </ul>
      </div>
    </div>

    <!-- TAB 4: MIGRATIONS & ROLLBACK -->
    <div v-if="activeTab === 'migrations'" class="space-y-5">
      <div class="grid gap-4 lg:grid-cols-2">
        <!-- Calibre -->
        <form class="rounded-xl yolk-surface p-4 space-y-2 text-xs" @submit.prevent="runCalibreImport">
          <h3 class="text-sm font-semibold">Calibre (metadata.db lecture seule)</h3>
          <input v-model="calibreForm.metadataDbPath" placeholder="/path/to/metadata.db" class="yolk-input w-full rounded-lg px-2.5 py-1.5 font-mono" required />
          <input v-model="calibreForm.calibreLibraryDir" placeholder="Dossier Calibre (optionnel)" class="yolk-input w-full rounded-lg px-2.5 py-1.5 font-mono" />
          <div class="flex flex-wrap gap-3">
            <label class="flex items-center gap-1"><input v-model="calibreForm.importCustomColumns" type="checkbox" /> Colonnes custom</label>
            <label class="flex items-center gap-1"><input v-model="calibreForm.importCovers" type="checkbox" /> Couvertures</label>
            <label class="flex items-center gap-1"><input v-model="calibreForm.dryRun" type="checkbox" /> Dry-run</label>
          </div>
          <YButton size="sm" type="submit">Lancer Calibre</YButton>
        </form>

        <!-- Goodreads CSV 2-Phase -->
        <div class="rounded-xl yolk-surface p-4 space-y-2 text-xs">
          <h3 class="text-sm font-semibold">Goodreads CSV (2 phases Preview → Commit)</h3>
          <textarea v-model="goodreadsCsv" rows="3" placeholder="Coller le CSV Goodreads (UTF-8 BOM et =ISBN supportés)..." class="yolk-input w-full rounded-lg p-2 font-mono" />
          <input v-model="goodreadsInclude" placeholder="Filtrer étagères (ex: read,currently-reading)" class="yolk-input w-full rounded-lg px-2.5 py-1.5" />
          <div class="flex gap-2">
            <YButton size="sm" variant="secondary" :disabled="!goodreadsCsv.trim()" @click="previewGoodreads">1. Prévisualiser</YButton>
            <YButton size="sm" :disabled="!goodreadsPreviewRun" @click="commitGoodreads">2. Valider l'import</YButton>
          </div>
        </div>

        <!-- Readarr DB -->
        <form class="rounded-xl yolk-surface p-4 space-y-2 text-xs" @submit.prevent="runReadarrImport">
          <h3 class="text-sm font-semibold">Readarr (readarr.db lecture seule)</h3>
          <input v-model="readarrForm.readarrDbPath" placeholder="/path/to/readarr.db" class="yolk-input w-full rounded-lg px-2.5 py-1.5 font-mono" required />
          <label class="flex items-center gap-1"><input v-model="readarrForm.dryRun" type="checkbox" /> Dry-run</label>
          <YButton size="sm" type="submit">Lancer Readarr</YButton>
        </form>

        <!-- Audiobookshelf API & Grimmory JSON / Authors CSV -->
        <div class="rounded-xl yolk-surface p-4 space-y-2 text-xs">
          <h3 class="text-sm font-semibold">Audiobookshelf API / Grimmory JSON / Authors CSV</h3>
          <div class="grid grid-cols-2 gap-2">
            <input v-model="absForm.baseUrl" placeholder="http://abs:13378" class="yolk-input rounded-lg px-2 py-1 font-mono" />
            <input v-model="absForm.apiToken" type="password" placeholder="ABS API Token" class="yolk-input rounded-lg px-2 py-1" />
          </div>
          <div class="flex gap-2">
            <YButton size="sm" variant="secondary" :disabled="!absForm.baseUrl" @click="runAbsImport">Importer ABS</YButton>
            <YButton size="sm" variant="secondary" :disabled="!grimmoryJson.trim()" @click="runGrimmoryImport">Importer Grimmory JSON</YButton>
            <YButton size="sm" variant="secondary" :disabled="!authorsCsv.trim()" @click="runAuthorsCsv">Importer Authors CSV</YButton>
          </div>
          <textarea v-model="grimmoryJson" rows="2" placeholder="JSON Grimmory/BookLore..." class="yolk-input w-full rounded-lg p-2 font-mono" />
          <textarea v-model="authorsCsv" rows="2" placeholder="name,monitor_mode,media_mode..." class="yolk-input w-full rounded-lg p-2 font-mono" />
        </div>
      </div>

      <!-- Unmatched Units Adoption -->
      <div v-if="unmatchedUnits.length" class="rounded-xl yolk-surface p-4 space-y-2 text-xs">
        <h3 class="text-sm font-semibold">Unités non appariées (Adoption avec Undo)</h3>
        <div v-for="u in unmatchedUnits" :key="u.id" class="flex flex-wrap items-center justify-between gap-2 py-1.5 border-t border-[var(--yolk-border)]">
          <span class="font-mono truncate">{{ u.path }} ({{ u.guessedTitle ?? '?' }} — {{ u.guessedAuthor ?? '?' }})</span>
          <YButton size="sm" @click="adoptUnmatched(u)">Adopter</YButton>
        </div>
      </div>

      <!-- Rollback Preview Box -->
      <div v-if="rollbackPreview" class="rounded-xl border border-[var(--yolk-warning-text)] p-4 space-y-2 text-xs">
        <div class="font-semibold">
          Aperçu Rollback ({{ rollbackPreview.sourceType }}) : {{ rollbackPreview.toDeleteCount }} suppression(s), {{ rollbackPreview.toRestoreCount }} restauration(s)
        </div>
        <div class="flex gap-2">
          <YButton size="sm" variant="danger" @click="executeRollback(rollbackPreview.runId)">
            <RotateCcw class="h-3.5 w-3.5" /> Confirmer le Rollback complet
          </YButton>
          <YButton size="sm" variant="secondary" @click="rollbackPreview = null">Annuler</YButton>
        </div>
      </div>

      <!-- Migration History -->
      <div class="rounded-xl yolk-surface overflow-x-auto">
        <table class="w-full text-left text-xs">
          <thead class="bg-[var(--yolk-surface-subtle)] text-[var(--yolk-fg-muted)] uppercase">
            <tr>
              <th class="px-3 py-2">Source</th>
              <th class="px-3 py-2">Libellé</th>
              <th class="px-3 py-2">Statut</th>
              <th class="px-3 py-2">Stats</th>
              <th class="px-3 py-2 text-right">Rollback</th>
            </tr>
          </thead>
          <tbody class="divide-y divide-[var(--yolk-border)]">
            <tr v-for="r in migrationRuns" :key="r.id">
              <td class="px-3 py-2 font-mono font-medium">{{ r.sourceType }}</td>
              <td class="px-3 py-2">{{ r.sourceLabel ?? '—' }}</td>
              <td class="px-3 py-2">
                <YBadge :tone="r.status === 'COMPLETED' ? 'success' : r.status === 'ROLLED_BACK' ? 'neutral' : 'warning'">
                  {{ r.status }}
                </YBadge>
              </td>
              <td class="px-3 py-2 font-mono text-[11px]">{{ JSON.stringify(r.stats) }}</td>
              <td class="px-3 py-2 text-right">
                <YButton v-if="r.status === 'COMPLETED'" size="sm" variant="secondary" @click="previewRollback(r.id)">
                  <RotateCcw class="h-3.5 w-3.5" /> Rollback
                </YButton>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
  </div>
</template>

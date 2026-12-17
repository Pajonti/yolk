<script setup lang="ts">
import { ref, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import {
  Lock,
  Unlock,
  Play,
  Plus,
  Trash2,
  Search,
  Sparkles,
  FileAudio,
  Layers,
  ShieldCheck,
  Loader2,
  XCircle,
} from 'lucide-vue-next';
import YDialog from '@/components/ui/YDialog.vue';
import YButton from '@/components/ui/YButton.vue';
import YBadge from '@/components/ui/YBadge.vue';
import { apiRequest } from '@/api/client';
import { useToastStore } from '@/stores/toast';
import { useAudioPlayerStore, formatAudioTime } from '@/stores/audioPlayer';
import type {
  AudnexusLookupResponse,
  ChapterEditorItem,
  ChapterEditorView,
  EmbedPreviewResponse,
  EmbedResult,
  MergeM4bResult,
} from '@/api/types';

const props = defineProps<{
  open: boolean;
  workId: string;
}>();

const emit = defineEmits<{
  (e: 'update:open', value: boolean): void;
  (e: 'updated'): void;
}>();

const { t } = useI18n();
const toast = useToastStore();
const player = useAudioPlayerStore();

const tab = ref<'chapters' | 'embed' | 'm4b'>('chapters');
const loading = ref(false);
const busy = ref(false);

// Chapter editor state
const editor = ref<ChapterEditorView | null>(null);
const draftChapters = ref<ChapterEditorItem[]>([]);
const shiftSeconds = ref(0);
const bulkPattern = ref('Chapter {01}');
const bulkStart = ref(1);
const bulkEnd = ref(10);

// Audnexus 10-region lookup state
const AUDNEXUS_REGIONS = ['us', 'uk', 'ca', 'au', 'de', 'fr', 'it', 'es', 'in', 'jp'] as const;
const audnexusAsin = ref('');
const audnexusRegion = ref<string>('us');
const removeAudibleBranding = ref(true);
const audnexusPreview = ref<AudnexusLookupResponse | null>(null);

// Embed preview/run state
const embedPreview = ref<EmbedPreviewResponse | null>(null);
const embedCover = ref(true);
const embedChapters = ref(true);
const embedCreateBackup = ref(true);
const lastEmbedResult = ref<EmbedResult | null>(null);

// M4B Merger state
const m4bPreset = ref<'auto_copy' | 'aac_64k' | 'aac_128k' | 'aac_192k' | 'opus_64k'>('auto_copy');
const m4bChannels = ref<number | null>(null);
const m4bEmbedCover = ref(true);
const m4bEmbedChapters = ref(true);
const m4bBackupOriginals = ref(true);
const m4bDeleteOriginals = ref(true);
const lastMergeResult = ref<MergeM4bResult | null>(null);

watch(
  () => props.open,
  (isOpen) => {
    if (isOpen) {
      void loadAll();
    }
  },
);

async function loadAll(): Promise<void> {
  loading.value = true;
  try {
    const [ch, prev] = await Promise.all([
      apiRequest<ChapterEditorView>(`/api/v1/audio/works/${props.workId}/chapters`),
      apiRequest<EmbedPreviewResponse>(`/api/v1/audio/works/${props.workId}/embed/preview`).catch(() => null),
    ]);
    editor.value = ch;
    draftChapters.value = ch.chapters.map((c) => ({ ...c }));
    audnexusAsin.value = ch.asin ?? '';
    embedPreview.value = prev;
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur chargement outils audio', 'danger');
  } finally {
    loading.value = false;
  }
}

function addChapter(): void {
  const last = draftChapters.value[draftChapters.value.length - 1];
  const start = last ? last.end : 0;
  const end = Math.max(start + 10, editor.value?.durationSeconds ?? start + 60);
  const idx = draftChapters.value.length;
  draftChapters.value.push({
    id: idx,
    start,
    end,
    title: `Chapter ${idx + 1}`,
    locked: false,
    startFormatted: formatAudioTime(start, true),
    endFormatted: formatAudioTime(end, true),
  });
}

function nudgeChapter(idx: number, deltaSec: number): void {
  const ch = draftChapters.value[idx];
  if (!ch || ch.locked) return;
  ch.start = Math.max(0, ch.start + deltaSec);
  ch.startFormatted = formatAudioTime(ch.start, true);
}

function removeChapter(idx: number): void {
  draftChapters.value.splice(idx, 1);
}

function previewChapterInline(startSec: number): void {
  void player.startWork(props.workId, { startTimeSeconds: startSec });
}

async function saveChapters(extra?: {
  shiftSeconds?: number;
  bulkPattern?: string;
  regenerateFromTracks?: boolean;
  reparseOverdriveMarkers?: boolean;
}): Promise<void> {
  busy.value = true;
  try {
    const updated = await apiRequest<ChapterEditorView>(`/api/v1/audio/works/${props.workId}/chapters`, {
      method: 'PUT',
      body: {
        chapters: extra?.regenerateFromTracks || extra?.reparseOverdriveMarkers
          ? null
          : draftChapters.value.map((c) => ({
              startFormatted: c.startFormatted,
              endFormatted: c.endFormatted,
              title: c.title,
              locked: c.locked,
            })),
        shiftSeconds: extra?.shiftSeconds ?? null,
        bulkPattern: extra?.bulkPattern ?? null,
        bulkStartIndex: extra?.bulkPattern ? bulkStart.value : null,
        bulkEndIndex: extra?.bulkPattern ? bulkEnd.value : null,
        regenerateFromTracks: extra?.regenerateFromTracks ?? false,
        reparseOverdriveMarkers: extra?.reparseOverdriveMarkers ?? false,
      },
    });
    editor.value = updated;
    draftChapters.value = updated.chapters.map((c) => ({ ...c }));
    toast.push(t('common.saved'), 'success');
    emit('updated');
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur sauvegarde chapitres', 'danger');
  } finally {
    busy.value = false;
  }
}

async function runAudnexusLookup(applyMode: 'PREVIEW' | 'TITLES_ONLY' | 'APPLY_ALL'): Promise<void> {
  if (!audnexusAsin.value.trim()) {
    toast.push('ASIN requis pour Audnexus', 'warning');
    return;
  }
  busy.value = true;
  try {
    const res = await apiRequest<AudnexusLookupResponse>(`/api/v1/audio/works/${props.workId}/chapters/lookup`, {
      method: 'POST',
      body: {
        asin: audnexusAsin.value.trim(),
        region: audnexusRegion.value,
        removeAudibleBranding: removeAudibleBranding.value,
        applyMode,
      },
    });
    audnexusPreview.value = res;
    if (res.applied) {
      draftChapters.value = res.chapters.map((c) => ({ ...c }));
      toast.push(`${res.chapters.length} chapitres appliqués (${applyMode})`, 'success');
      emit('updated');
    }
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Échec lookup Audnexus', 'danger');
  } finally {
    busy.value = false;
  }
}

async function runEmbed(): Promise<void> {
  busy.value = true;
  try {
    const res = await apiRequest<EmbedResult>(`/api/v1/audio/works/${props.workId}/embed`, {
      method: 'POST',
      body: {
        embedCover: embedCover.value,
        embedChapters: embedChapters.value,
        createBackup: embedCreateBackup.value,
      },
    });
    lastEmbedResult.value = res;
    toast.push(`Tags/Cover/Chapitres écrits sur ${res.filesProcessed} fichier(s)`, 'success');
    await loadAll();
    emit('updated');
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Échec embed FFmpeg', 'danger');
  } finally {
    busy.value = false;
  }
}

async function runMergeM4b(): Promise<void> {
  busy.value = true;
  try {
    const res = await apiRequest<MergeM4bResult>(`/api/v1/audio/works/${props.workId}/merge-m4b`, {
      method: 'POST',
      body: {
        preset: m4bPreset.value,
        channels: m4bChannels.value,
        sampleRate: null,
        embedCover: m4bEmbedCover.value,
        embedChapters: m4bEmbedChapters.value,
        backupOriginals: m4bBackupOriginals.value,
        deleteOriginals: m4bDeleteOriginals.value,
        async: false,
      },
    });
    lastMergeResult.value = res;
    toast.push(`Fusion M4B terminée : ${res.outputFileName}`, 'success');
    await loadAll();
    emit('updated');
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Échec fusion M4B', 'danger');
  } finally {
    busy.value = false;
  }
}

async function cancelActiveJob(): Promise<void> {
  const jobId = player.activeToolProgress?.jobId;
  if (!jobId) return;
  await apiRequest(`/api/v1/audio/tools/jobs/${jobId}/cancel`, { method: 'POST' });
  toast.push('Annulation FFmpeg demandée', 'warning');
}
</script>

<template>
  <YDialog
    :open="open"
    :title="`${t('audio.tools')} — ${editor?.workTitle ?? ''}`"
    max-width-class="max-w-4xl"
    @update:open="emit('update:open', $event)"
  >
    <div class="space-y-4">
      <!-- Tabs -->
      <div class="inline-flex rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-surface-subtle)] p-1 text-xs">
        <button
          type="button"
          class="rounded-md px-3 py-1.5 font-medium cursor-pointer flex items-center gap-1.5"
          :style="tab === 'chapters' ? { backgroundColor: 'var(--yolk-accent)', color: 'var(--yolk-accent-fg)' } : undefined"
          @click="tab = 'chapters'"
        >
          <Layers class="h-3.5 w-3.5" />
          Chapitres & Audnexus
        </button>
        <button
          type="button"
          class="rounded-md px-3 py-1.5 font-medium cursor-pointer flex items-center gap-1.5"
          :style="tab === 'embed' ? { backgroundColor: 'var(--yolk-accent)', color: 'var(--yolk-accent-fg)' } : undefined"
          @click="tab = 'embed'"
        >
          <ShieldCheck class="h-3.5 w-3.5" />
          Embed Tags / Cover
        </button>
        <button
          type="button"
          class="rounded-md px-3 py-1.5 font-medium cursor-pointer flex items-center gap-1.5"
          :style="tab === 'm4b' ? { backgroundColor: 'var(--yolk-accent)', color: 'var(--yolk-accent-fg)' } : undefined"
          @click="tab = 'm4b'"
        >
          <FileAudio class="h-3.5 w-3.5" />
          Fusion / Encodeur M4B
        </button>
      </div>

      <!-- Live WS FFmpeg progress -->
      <div
        v-if="player.activeToolProgress && player.activeToolProgress.workId === workId && player.activeToolProgress.status === 'RUNNING'"
        class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-surface-subtle)] p-3 flex items-center justify-between gap-3 text-xs"
      >
        <div class="flex items-center gap-2">
          <Loader2 class="h-4 w-4 animate-spin" />
          <span>{{ player.activeToolProgress.message }} ({{ player.activeToolProgress.progressPercent }}%)</span>
        </div>
        <button type="button" class="text-red-500 flex items-center gap-1 cursor-pointer" @click="cancelActiveJob">
          <XCircle class="h-4 w-4" /> Annuler
        </button>
      </div>

      <div v-if="loading" class="py-8 text-center text-sm text-[var(--yolk-fg-muted)]">{{ t('common.loading') }}</div>

      <!-- TAB 1: Interactive Chapter Editor + Audnexus Lookup -->
      <div v-else-if="tab === 'chapters' && editor" class="space-y-4">
        <!-- Audnexus 10-Region Lookup Bar -->
        <div class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-surface-subtle)] p-3 space-y-2">
          <div class="text-xs font-semibold flex items-center gap-1.5">
            <Sparkles class="h-3.5 w-3.5" /> Lookup Chapitres Audnexus / Audible (10 régions)
          </div>
          <div class="flex flex-wrap items-center gap-2 text-xs">
            <input v-model="audnexusAsin" type="text" placeholder="ASIN (ex. B002V1B2T2)" class="yolk-input rounded px-2.5 py-1.5 w-40 font-mono" />
            <select v-model="audnexusRegion" class="yolk-input rounded px-2 py-1.5 uppercase">
              <option v-for="r in AUDNEXUS_REGIONS" :key="r" :value="r">{{ r }}</option>
            </select>
            <label class="inline-flex items-center gap-1">
              <input v-model="removeAudibleBranding" type="checkbox" />
              Retirer branding Audible
            </label>
            <YButton size="sm" variant="secondary" :disabled="busy" @click="runAudnexusLookup('PREVIEW')">
              <Search class="h-3.5 w-3.5" /> Prévisualiser
            </YButton>
            <YButton size="sm" variant="secondary" :disabled="busy" @click="runAudnexusLookup('TITLES_ONLY')">
              Titres seuls
            </YButton>
            <YButton size="sm" :disabled="busy" @click="runAudnexusLookup('APPLY_ALL')">
              Tout appliquer
            </YButton>
          </div>
          <div v-if="audnexusPreview" class="text-xs text-[var(--yolk-fg-muted)]">
            {{ audnexusPreview.matchedCount }} chapitre(s) trouvés sur Audible ({{ audnexusPreview.region.toUpperCase() }}).
          </div>
        </div>

        <!-- Bulk Tools: Shift Times, Pattern Generator 1-50, Regenerate, OverDrive -->
        <div class="flex flex-wrap items-center gap-2 text-xs">
          <div class="flex items-center gap-1 rounded border border-[var(--yolk-border)] px-2 py-1">
            <span>Shift (s):</span>
            <input v-model.number="shiftSeconds" type="number" step="0.5" class="yolk-input w-16 rounded px-1 py-0.5 font-mono" />
            <button type="button" class="underline cursor-pointer" @click="saveChapters({ shiftSeconds })">Décaler</button>
          </div>
          <div class="flex items-center gap-1 rounded border border-[var(--yolk-border)] px-2 py-1">
            <input v-model="bulkPattern" type="text" class="yolk-input w-28 rounded px-1 py-0.5" />
            <input v-model.number="bulkStart" type="number" min="1" max="50" class="yolk-input w-12 rounded px-1 py-0.5 font-mono" />
            <span>-</span>
            <input v-model.number="bulkEnd" type="number" min="1" max="50" class="yolk-input w-12 rounded px-1 py-0.5 font-mono" />
            <button type="button" class="underline cursor-pointer" @click="saveChapters({ bulkPattern })">Générer</button>
          </div>
          <YButton size="sm" variant="secondary" :disabled="busy" @click="saveChapters({ regenerateFromTracks: true })">
            Depuis les pistes
          </YButton>
          <YButton size="sm" variant="secondary" :disabled="busy" @click="saveChapters({ reparseOverdriveMarkers: true })">
            OverDrive Markers
          </YButton>
          <YButton size="sm" variant="secondary" @click="addChapter">
            <Plus class="h-3.5 w-3.5" /> Ajouter
          </YButton>
        </div>

        <!-- Chapters Table (HH:MM:SS > 100h, +/-1s, Lock, Preview Play) -->
        <div class="max-h-72 overflow-y-auto border border-[var(--yolk-border)] rounded-lg divide-y divide-[var(--yolk-border)]">
          <div
            v-for="(ch, idx) in draftChapters"
            :key="idx"
            class="flex flex-wrap items-center gap-2 p-2 text-xs"
          >
            <button
              type="button"
              class="p-1 rounded hover:bg-[var(--yolk-surface-subtle)] cursor-pointer"
              title="Pré-écouter"
              @click="previewChapterInline(ch.start)"
            >
              <Play class="h-3.5 w-3.5" />
            </button>
            <button
              type="button"
              class="p-1 rounded hover:bg-[var(--yolk-surface-subtle)] cursor-pointer"
              :title="ch.locked ? 'Déverrouiller' : 'Verrouiller'"
              @click="ch.locked = !ch.locked"
            >
              <Lock v-if="ch.locked" class="h-3.5 w-3.5 text-amber-500" />
              <Unlock v-else class="h-3.5 w-3.5 text-[var(--yolk-fg-muted)]" />
            </button>
            <input
              v-model="ch.startFormatted"
              :disabled="ch.locked"
              type="text"
              class="yolk-input w-24 rounded px-2 py-1 font-mono"
              aria-label="Start HH:MM:SS"
            />
            <button type="button" :disabled="ch.locked" class="rounded border border-[var(--yolk-border)] px-1.5 py-0.5 cursor-pointer" @click="nudgeChapter(idx, -1)">-1s</button>
            <button type="button" :disabled="ch.locked" class="rounded border border-[var(--yolk-border)] px-1.5 py-0.5 cursor-pointer" @click="nudgeChapter(idx, 1)">+1s</button>
            <input
              v-model="ch.title"
              :disabled="ch.locked"
              type="text"
              class="yolk-input flex-1 min-w-[160px] rounded px-2 py-1"
              aria-label="Chapter title"
            />
            <button type="button" class="p-1 text-[var(--yolk-fg-muted)] hover:text-red-500 cursor-pointer" @click="removeChapter(idx)">
              <Trash2 class="h-3.5 w-3.5" />
            </button>
          </div>
          <p v-if="!draftChapters.length" class="p-4 text-center text-xs text-[var(--yolk-fg-muted)]">
            Aucun chapitre — utilisez « Ajouter », « Depuis les pistes » ou Audnexus.
          </p>
        </div>

        <div class="flex justify-end gap-2">
          <YButton :disabled="busy" @click="saveChapters()">Enregistrer les chapitres</YButton>
        </div>
      </div>

      <!-- TAB 2: Embed Metadata / Cover / Chapters (ADR-03 Hardlink-Safe) -->
      <div v-else-if="tab === 'embed' && embedPreview" class="space-y-4 text-sm">
        <div class="flex flex-wrap items-center gap-2 text-xs">
          <YBadge tone="accent">Politique : {{ embedPreview.storagePolicy }}</YBadge>
          <YBadge>{{ embedPreview.trackCount }} piste(s)</YBadge>
          <YBadge>{{ embedPreview.chapterCount }} chapitre(s)</YBadge>
          <YBadge :tone="embedPreview.hasCover ? 'success' : 'neutral'">
            Cover : {{ embedPreview.hasCover ? embedPreview.coverSlot : 'Aucune' }}
          </YBadge>
          <YBadge v-if="embedPreview.hardlinkedTrackCount > 0" tone="warning">
            {{ embedPreview.hardlinkedTrackCount }} hardlink(s) protégé(s) (Copy-On-Write)
          </YBadge>
        </div>

        <div class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-surface-subtle)] p-3 max-h-52 overflow-y-auto">
          <div class="text-xs font-semibold mb-2">Prévisualisation exacte des tags FFMETADATA1 :</div>
          <dl class="grid grid-cols-1 sm:grid-cols-2 gap-x-4 gap-y-1 text-xs">
            <div v-for="(val, key) in embedPreview.tags" :key="key" class="flex gap-2">
              <dt class="font-mono text-[var(--yolk-fg-muted)] shrink-0">{{ key }}:</dt>
              <dd class="truncate">{{ val }}</dd>
            </div>
          </dl>
        </div>

        <div class="flex flex-wrap gap-4 text-xs">
          <label class="inline-flex items-center gap-1.5"><input v-model="embedCover" type="checkbox" /> Embarquer la couverture JPEG</label>
          <label class="inline-flex items-center gap-1.5"><input v-model="embedChapters" type="checkbox" /> Embarquer les chapitres</label>
          <label class="inline-flex items-center gap-1.5"><input v-model="embedCreateBackup" type="checkbox" /> Backup .bak avec rollback auto</label>
        </div>

        <div v-if="lastEmbedResult" class="rounded-lg bg-emerald-500/10 p-3 text-xs text-emerald-700 dark:text-emerald-300">
          Terminé : {{ lastEmbedResult.filesProcessed }} fichier(s), {{ lastEmbedResult.hardlinksBrokenSafely }} hardlink(s) isolés proprement.
        </div>

        <div class="flex justify-end">
          <YButton :disabled="busy || embedPreview.storagePolicy === 'READ_ONLY'" @click="runEmbed">
            Écrire dans les fichiers audio (FFmpeg)
          </YButton>
        </div>
      </div>

      <!-- TAB 3: M4B Merger / Encoder -->
      <div v-else-if="tab === 'm4b'" class="space-y-4 text-sm">
        <p class="text-xs text-[var(--yolk-fg-muted)]">
          Fusionne un dossier multi-pistes (ou ré-encode un fichier unique) en un seul fichier <code>.m4b</code> chapitré avec couverture et métadonnées.
        </p>

        <div class="grid gap-3 sm:grid-cols-2 text-xs">
          <label class="space-y-1">
            <span class="font-medium block">Preset FFmpeg</span>
            <select v-model="m4bPreset" class="yolk-input w-full rounded-lg px-3 py-2">
              <option value="auto_copy">Auto Copy (sans perte si AAC homogène, sinon AAC 128k)</option>
              <option value="aac_64k">AAC 64 kbps (voix compacte)</option>
              <option value="aac_128k">AAC 128 kbps (recommandé)</option>
              <option value="aac_192k">AAC 192 kbps (haute fidélité)</option>
              <option value="opus_64k">Opus 64 kbps</option>
            </select>
          </label>
          <label class="space-y-1">
            <span class="font-medium block">Canaux audio</span>
            <select v-model="m4bChannels" class="yolk-input w-full rounded-lg px-3 py-2">
              <option :value="null">Conserver d'origine</option>
              <option :value="1">Mono (1 canal)</option>
              <option :value="2">Stéréo (2 canaux)</option>
            </select>
          </label>
        </div>

        <div class="flex flex-wrap gap-4 text-xs">
          <label class="inline-flex items-center gap-1.5"><input v-model="m4bEmbedCover" type="checkbox" /> Couverture JPEG</label>
          <label class="inline-flex items-center gap-1.5"><input v-model="m4bEmbedChapters" type="checkbox" /> Chapitres</label>
          <label class="inline-flex items-center gap-1.5"><input v-model="m4bBackupOriginals" type="checkbox" /> Sauvegarder les pistes originales</label>
          <label class="inline-flex items-center gap-1.5"><input v-model="m4bDeleteOriginals" type="checkbox" /> Remplacer les pistes sources</label>
        </div>

        <div v-if="lastMergeResult" class="rounded-lg bg-emerald-500/10 p-3 text-xs text-emerald-700 dark:text-emerald-300">
          M4B créé : <strong>{{ lastMergeResult.outputFileName }}</strong> ({{ lastMergeResult.codecUsed }}, {{ lastMergeResult.chaptersEmbedded }} chapitres).
        </div>

        <div class="flex justify-end">
          <YButton :disabled="busy" @click="runMergeM4b">
            <Loader2 v-if="busy" class="h-4 w-4 animate-spin" />
            Lancer la fusion M4B
          </YButton>
        </div>
      </div>
    </div>
  </YDialog>
</template>

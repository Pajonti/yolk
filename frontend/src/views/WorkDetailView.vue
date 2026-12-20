<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue';
import { RouterLink, useRoute, useRouter } from 'vue-router';
import { useI18n } from 'vue-i18n';
import {
  ArrowLeft,
  BookOpen,
  Sparkles,
  Pencil,
  Lock,
  Unlock,
  Download,
  Upload,
  Bookmark,
  Star,
  NotebookPen,
  Trash2,
  RotateCcw,
  Search,
  Eye,
  Ban,
  Headphones,
  SlidersHorizontal,
  Mail,
  Share2,
  Rss,
  BookCheck,
  Crop,
  Palette,
  Wrench,
  Wand2,
  Repeat,
  Unlink,
  Sliders,
} from 'lucide-vue-next';
import YButton from '@/components/ui/YButton.vue';
import YBadge from '@/components/ui/YBadge.vue';
import YDialog from '@/components/ui/YDialog.vue';
import WorkCover from '@/components/catalog/WorkCover.vue';
import MetadataMatchModal from '@/components/catalog/MetadataMatchModal.vue';
import InteractiveSearchModal from '@/components/acquisition/InteractiveSearchModal.vue';
import AudioToolsModal from '@/components/audio/AudioToolsModal.vue';
import { apiRequest } from '@/api/client';
import { useAuthStore } from '@/stores/auth';
import { useLibraryStore } from '@/stores/library';
import { useAudioPlayerStore } from '@/stores/audioPlayer';
import { useToastStore } from '@/stores/toast';
import {
  ALL_READ_STATUSES,
  type ConversionJobView,
  type EreaderDeviceView,
  type FixResultView,
  type HardcoverBlacklistView,
  type PublicShareView,
  type ReadStatus,
  type RssFeedView,
  type SendEmailResult,
  type WorkCustomValueView,
  type WorkDetailView,
  type WorkProgressView,
} from '@/api/types';

const { t } = useI18n();
const route = useRoute();
const router = useRouter();
const auth = useAuthStore();
const libraryStore = useLibraryStore();
const audioPlayer = useAudioPlayerStore();
const toast = useToastStore();

const workId = computed(() => String(route.params.id ?? ''));
const detail = ref<WorkDetailView | null>(null);
const progress = ref<WorkProgressView | null>(null);
const loading = ref(true);
const activeCoverSlot = ref<'book' | 'audio'>('book');

const matchOpen = ref(false);
const interactiveSearchOpen = ref(false);
const audioToolsOpen = ref(false);
const editOpen = ref(false);
const sendModalOpen = ref(false);
const shareModalOpen = ref(false);
const hcModalOpen = ref(false);
const ereaderDevices = ref<EreaderDeviceView[]>([]);
const sendForm = ref({ deviceId: '', adhocEmail: '', targetFormat: '' });
const sendingEmail = ref(false);
const shareForm = ref({ slug: '', password: '', downloadable: false, expiresAt: '' });
const createdShareUrl = ref('');
const hcBlacklist = ref<HardcoverBlacklistView | null>(null);
const syncingHc = ref(false);
const monitoredState = ref(false);
const excludedState = ref(false);
const coverUrlInput = ref('');
const coverUrlOpen = ref(false);
const coverBusy = ref(false);
const customFields = ref<WorkCustomValueView[]>([]);
const customDrafts = ref<Record<string, string>>({});
const savingCustomFields = ref(false);
const convertModalOpen = ref(false);
const convertTargetFileId = ref('');
const convertTargetFormat = ref('EPUB');
const pipelineBusyId = ref<string | null>(null);

const editForm = ref({
  title: '',
  subtitle: '',
  description: '',
  publisher: '',
  publishedYear: '',
  language: '',
  pageCount: '',
  authors: '',
  seriesName: '',
  seriesPosition: '',
  categories: '',
  tags: '',
  moods: '',
  lockedFields: [] as string[],
});

const LOCKABLE_FIELDS = ['title', 'subtitle', 'description', 'authors', 'publisher', 'publishedYear', 'series', 'categories', 'tags', 'cover'];

async function loadWork(): Promise<void> {
  if (!workId.value) return;
  loading.value = true;
  try {
    const [d, p, cf] = await Promise.all([
      apiRequest<WorkDetailView>(`/api/v1/works/${workId.value}`),
      apiRequest<WorkProgressView>(`/api/v1/works/${workId.value}/progress`).catch(() => null),
      apiRequest<WorkCustomValueView[]>(`/api/v1/works/${workId.value}/custom-fields`).catch(() => []),
    ]);
    detail.value = d;
    progress.value = p;
    customFields.value = cf;
    const nextDrafts: Record<string, string> = {};
    for (const f of cf) {
      if (f.fieldType === 'BOOL') {
        nextDrafts[f.fieldId] = f.valueBool === true ? 'true' : f.valueBool === false ? 'false' : '';
      } else if (f.fieldType === 'INT' || f.fieldType === 'FLOAT' || f.fieldType === 'RATING') {
        nextDrafts[f.fieldId] = f.valueNum !== null && f.valueNum !== undefined ? String(f.valueNum) : '';
      } else if (f.fieldType === 'MULTI_TEXT') {
        nextDrafts[f.fieldId] = f.valueList.join(', ');
      } else {
        nextDrafts[f.fieldId] = f.valueText ?? '';
      }
    }
    customDrafts.value = nextDrafts;
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Œuvre introuvable', 'danger');
    void router.push({ name: 'catalog' });
  } finally {
    loading.value = false;
  }
}

watch(workId, () => void loadWork());
onMounted(() => void loadWork());

function openEdit(): void {
  if (!detail.value) return;
  const d = detail.value;
  editForm.value = {
    title: d.card.title,
    subtitle: d.card.subtitle ?? '',
    description: d.description ?? '',
    publisher: d.publisher ?? '',
    publishedYear: d.card.publishedYear ? String(d.card.publishedYear) : '',
    language: d.card.language ?? '',
    pageCount: d.card.pageCount ? String(d.card.pageCount) : '',
    authors: d.card.authors.join(', '),
    seriesName: d.series[0]?.title ?? '',
    seriesPosition: d.series[0]?.positionStr ?? '',
    categories: d.categories.join(', '),
    tags: d.tags.join(', '),
    moods: d.moods.join(', '),
    lockedFields: [...d.lockedFields],
  };
  editOpen.value = true;
}

function toggleLock(field: string): void {
  const s = new Set(editForm.value.lockedFields);
  if (s.has(field)) s.delete(field);
  else s.add(field);
  editForm.value.lockedFields = Array.from(s);
}

async function saveMetadata(): Promise<void> {
  const splitCsv = (s: string) => s.split(',').map((x) => x.trim()).filter(Boolean);
  await apiRequest(`/api/v1/works/${workId.value}`, {
    method: 'PATCH',
    body: {
      title: editForm.value.title,
      subtitle: editForm.value.subtitle || null,
      description: editForm.value.description,
      publisher: editForm.value.publisher || null,
      publishedYear: editForm.value.publishedYear ? Number(editForm.value.publishedYear) : null,
      language: editForm.value.language || null,
      pageCount: editForm.value.pageCount ? Number(editForm.value.pageCount) : null,
      authors: splitCsv(editForm.value.authors),
      seriesName: editForm.value.seriesName,
      seriesPosition: editForm.value.seriesPosition || null,
      categories: splitCsv(editForm.value.categories),
      tags: splitCsv(editForm.value.tags),
      moods: splitCsv(editForm.value.moods),
      lockedFields: editForm.value.lockedFields,
    },
  });
  editOpen.value = false;
  toast.push(t('common.saved'), 'success');
  await loadWork();
}

async function updateStatus(status: ReadStatus): Promise<void> {
  progress.value = await apiRequest<WorkProgressView>(`/api/v1/works/${workId.value}/progress`, {
    method: 'PUT',
    body: { readStatus: status },
  });
  toast.push(t('common.saved'), 'success');
}

async function updateRating(stars: number): Promise<void> {
  const next = progress.value?.personalRating === stars ? 0 : stars;
  progress.value = await apiRequest<WorkProgressView>(`/api/v1/works/${workId.value}/progress`, {
    method: 'PUT',
    body: { personalRating: next },
  });
}

async function toggleWorkMonitoring(kind: 'monitored' | 'excluded'): Promise<void> {
  const nextMonitored = kind === 'monitored' ? !monitoredState.value : false;
  const nextExcluded = kind === 'excluded' ? !excludedState.value : false;
  const res = await apiRequest<{ monitored: boolean; excluded: boolean }>(`/api/v1/acquisition/works/${workId.value}/monitoring`, {
    method: 'PUT',
    body: { monitored: nextMonitored, excluded: nextExcluded },
  });
  monitoredState.value = res.monitored;
  excludedState.value = res.excluded;
  toast.push(res.excluded ? 'Livre exclu du suivi' : res.monitored ? 'Livre surveillé (WANTED)' : 'Suivi désactivé', 'success');
}

async function resetProgress(): Promise<void> {
  progress.value = await apiRequest<WorkProgressView>(`/api/v1/works/${workId.value}/progress`, {
    method: 'PUT',
    body: { resetProgress: true },
  });
  toast.push(t('common.saved'), 'success');
}

async function toggleShelf(shelfId: string): Promise<void> {
  if (!detail.value) return;
  const onShelf = detail.value.shelfIds.includes(shelfId);
  await apiRequest(`/api/v1/shelves/${shelfId}/works/${workId.value}`, {
    method: onShelf ? 'DELETE' : 'POST',
  });
  await loadWork();
  await libraryStore.refreshAll();
}

async function onCoverFileSelected(e: Event): Promise<void> {
  const input = e.target as HTMLInputElement;
  const f = input.files?.[0];
  if (!f) return;
  const fd = new FormData();
  fd.append('file', f);
  await apiRequest(`/api/v1/works/${workId.value}/cover?slot=${activeCoverSlot.value}`, { method: 'POST', body: fd });
  toast.push(t('common.saved'), 'success');
  await loadWork();
  input.value = '';
}

async function submitCoverUrl(): Promise<void> {
  if (!coverUrlInput.value.trim()) return;
  await apiRequest(`/api/v1/works/${workId.value}/cover-url`, {
    method: 'POST',
    body: { url: coverUrlInput.value.trim(), slot: activeCoverSlot.value },
  });
  coverUrlOpen.value = false;
  coverUrlInput.value = '';
  toast.push(t('common.saved'), 'success');
  await loadWork();
}

async function generateProceduralCover(): Promise<void> {
  coverBusy.value = true;
  try {
    await apiRequest(`/api/v1/works/${workId.value}/cover/generate`, {
      method: 'POST',
      body: { slot: activeCoverSlot.value },
    });
    toast.push('Couverture procédurale HD générée', 'success');
    await loadWork();
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur génération couverture', 'danger');
  } finally {
    coverBusy.value = false;
  }
}

async function runSmartCropCover(): Promise<void> {
  coverBusy.value = true;
  try {
    await apiRequest(`/api/v1/works/${workId.value}/cover/smart-crop?slot=${activeCoverSlot.value}`, {
      method: 'POST',
    });
    toast.push('Smart Crop appliqué à la couverture', 'success');
    await loadWork();
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur Smart Crop', 'danger');
  } finally {
    coverBusy.value = false;
  }
}

async function saveCustomFields(): Promise<void> {
  savingCustomFields.value = true;
  try {
    const payload = customFields.value.map((f) => {
      const raw = (customDrafts.value[f.fieldId] ?? '').trim();
      if (f.fieldType === 'BOOL') {
        return { fieldId: f.fieldId, slug: f.slug, valueBool: raw === 'true' ? true : raw === 'false' ? false : null };
      }
      if (f.fieldType === 'INT' || f.fieldType === 'FLOAT' || f.fieldType === 'RATING') {
        const parsed = raw === '' ? null : Number(raw);
        return { fieldId: f.fieldId, slug: f.slug, valueNum: parsed !== null && Number.isFinite(parsed) ? parsed : null };
      }
      if (f.fieldType === 'MULTI_TEXT') {
        const list = raw ? raw.split(',').map((x) => x.trim()).filter(Boolean) : [];
        return { fieldId: f.fieldId, slug: f.slug, valueList: list };
      }
      return { fieldId: f.fieldId, slug: f.slug, valueText: raw || null };
    });
    customFields.value = await apiRequest<WorkCustomValueView[]>(`/api/v1/works/${workId.value}/custom-fields`, {
      method: 'PUT',
      body: payload,
    });
    toast.push(t('common.saved'), 'success');
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur champs personnalisés', 'danger');
  } finally {
    savingCustomFields.value = false;
  }
}

async function runEpubFixer(mediaFileId: string): Promise<void> {
  pipelineBusyId.value = mediaFileId;
  try {
    const res = await apiRequest<FixResultView>(`/api/v1/pipelines/epub-fixer/${mediaFileId}`, {
      method: 'POST',
      body: {},
    });
    toast.push(
      res.modified
        ? `EPUB Fixer appliqué (${res.notes.length} correction(s))`
        : 'EPUB déjà conforme (aucune modification nécessaire)',
      'success',
    );
    await loadWork();
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur EPUB Fixer', 'danger');
  } finally {
    pipelineBusyId.value = null;
  }
}

async function runPolishFile(mediaFileId: string): Promise<void> {
  pipelineBusyId.value = mediaFileId;
  try {
    const job = await apiRequest<ConversionJobView>('/api/v1/pipelines/polish', {
      method: 'POST',
      body: {
        mediaFileId,
        compressImages: true,
        subsetFonts: true,
        upgradeBook: true,
        embedMetadata: true,
        embedCover: true,
      },
    });
    toast.push(`Polish mis en file (${job.status})`, 'success');
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur Polish', 'danger');
  } finally {
    pipelineBusyId.value = null;
  }
}

function openConvertModal(mediaFileId: string): void {
  convertTargetFileId.value = mediaFileId;
  convertTargetFormat.value = 'EPUB';
  convertModalOpen.value = true;
}

async function submitConvertFile(): Promise<void> {
  if (!convertTargetFileId.value) return;
  pipelineBusyId.value = convertTargetFileId.value;
  try {
    const job = await apiRequest<ConversionJobView>('/api/v1/pipelines/convert', {
      method: 'POST',
      body: {
        mediaFileId: convertTargetFileId.value,
        targetFormat: convertTargetFormat.value,
      },
    });
    convertModalOpen.value = false;
    toast.push(`Conversion vers ${job.targetFormat} en file (${job.status})`, 'success');
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur conversion', 'danger');
  } finally {
    pipelineBusyId.value = null;
  }
}

async function detachMediaFile(mediaFileId: string): Promise<void> {
  if (!window.confirm('Détacher ce fichier vers une nouvelle œuvre indépendante ?')) return;
  pipelineBusyId.value = mediaFileId;
  try {
    await apiRequest(`/api/v1/duplicates/files/${mediaFileId}/detach`, { method: 'POST', body: {} });
    toast.push('Fichier détaché vers une nouvelle œuvre', 'success');
    await loadWork();
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur détachement', 'danger');
  } finally {
    pipelineBusyId.value = null;
  }
}

async function onAttachFile(e: Event): Promise<void> {
  const input = e.target as HTMLInputElement;
  const f = input.files?.[0];
  if (!f) return;
  const fd = new FormData();
  fd.append('file', f);
  await apiRequest(`/api/v1/works/${workId.value}/files`, { method: 'POST', body: fd });
  toast.push(t('common.saved'), 'success');
  await loadWork();
  input.value = '';
}

async function deleteWork(): Promise<void> {
  if (!window.confirm('Supprimer cette œuvre du catalogue ?')) return;
  await apiRequest(`/api/v1/works/${workId.value}`, { method: 'DELETE' });
  toast.push(t('common.saved'), 'success');
  await libraryStore.refreshAll();
  void router.push({ name: 'catalog' });
}

function formatSize(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KiB`;
  return `${(bytes / (1024 * 1024)).toFixed(2)} MiB`;
}

const primaryReadableFile = computed(() =>
  detail.value?.files.find((f) => !f.missing && f.slot !== 'AUDIOBOOK') ?? null,
);
const primaryAudioFile = computed(() =>
  detail.value?.files.find((f) => !f.missing && f.slot === 'AUDIOBOOK') ?? null,
);

async function startListening(): Promise<void> {
  if (!detail.value) return;
  try {
    await audioPlayer.startWork(detail.value.card.id);
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur lecture audio', 'danger');
  }
}

async function startReadAndListen(): Promise<void> {
  if (!detail.value || !primaryReadableFile.value) return;
  await startListening();
  void router.push(libraryStore.readerRouteFor(primaryReadableFile.value.fileType, primaryReadableFile.value.id, detail.value.card.id));
}

async function openSendModal(): Promise<void> {
  sendModalOpen.value = true;
  ereaderDevices.value = await apiRequest<EreaderDeviceView[]>('/api/v1/email/devices').catch(() => []);
  if (!sendForm.value.deviceId && ereaderDevices.value[0]) {
    sendForm.value.deviceId = ereaderDevices.value[0].id;
  }
}

async function submitSendToEreader(): Promise<void> {
  if (!detail.value) return;
  sendingEmail.value = true;
  try {
    const res = await apiRequest<SendEmailResult>('/api/v1/email/send', {
      method: 'POST',
      body: {
        workId: detail.value.card.id,
        deviceId: sendForm.value.deviceId || null,
        adhocEmail: sendForm.value.deviceId ? null : sendForm.value.adhocEmail.trim() || null,
        targetFormat: sendForm.value.targetFormat || null,
      },
    });
    sendModalOpen.value = false;
    toast.push(`Envoyé à ${res.recipient} (${res.sentFormat})`, 'success');
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur envoi e-mail', 'danger');
  } finally {
    sendingEmail.value = false;
  }
}

async function submitPublicShare(): Promise<void> {
  if (!detail.value) return;
  try {
    const created = await apiRequest<PublicShareView>('/api/v1/shares', {
      method: 'POST',
      body: {
        itemType: 'WORK',
        itemId: detail.value.card.id,
        slug: shareForm.value.slug.trim() || null,
        password: shareForm.value.password || null,
        downloadable: shareForm.value.downloadable,
        expiresAt: shareForm.value.expiresAt ? new Date(shareForm.value.expiresAt).toISOString() : null,
      },
    });
    createdShareUrl.value = `${window.location.origin}${created.sharePath}`;
    void navigator.clipboard?.writeText(createdShareUrl.value);
    toast.push('Lien de partage copié !', 'success');
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur création partage', 'danger');
  }
}

async function createWorkRssFeed(): Promise<void> {
  if (!detail.value) return;
  try {
    const feed = await apiRequest<RssFeedView>('/api/v1/rss', {
      method: 'POST',
      body: {
        entityType: 'WORK',
        entityId: detail.value.card.id,
        title: detail.value.card.title,
        preventIndexing: true,
      },
    });
    const url = `${window.location.origin}${feed.feedPath}`;
    void navigator.clipboard?.writeText(url);
    toast.push(`Flux RSS créé et copié : ${feed.feedPath}`, 'success');
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur création RSS', 'danger');
  }
}

async function openHardcoverModal(): Promise<void> {
  if (!detail.value) return;
  hcModalOpen.value = true;
  hcBlacklist.value = await apiRequest<HardcoverBlacklistView>(`/api/v1/hardcover/works/${detail.value.card.id}/blacklist`).catch(() => null);
}

async function saveHardcoverBlacklist(): Promise<void> {
  if (!detail.value || !hcBlacklist.value) return;
  hcBlacklist.value = await apiRequest<HardcoverBlacklistView>(`/api/v1/hardcover/works/${detail.value.card.id}/blacklist`, {
    method: 'PUT',
    body: {
      blacklistProgress: hcBlacklist.value.blacklistProgress,
      blacklistAnnotations: hcBlacklist.value.blacklistAnnotations,
    },
  });
  toast.push(t('common.saved'), 'success');
}

async function triggerHardcoverSync(): Promise<void> {
  if (!detail.value) return;
  syncingHc.value = true;
  try {
    const res = await apiRequest<{ progressPushed: boolean; annotationsPushed: number; skippedReason: string | null }>(
      `/api/v1/hardcover/sync/${detail.value.card.id}`,
      { method: 'POST' },
    );
    toast.push(
      res.skippedReason
        ? res.skippedReason
        : `Hardcover synchronisé (${res.annotationsPushed} annotation(s))`,
      res.skippedReason ? 'warning' : 'success',
    );
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur Hardcover', 'danger');
  } finally {
    syncingHc.value = false;
  }
}
</script>

<template>
  <div v-if="loading" class="py-16 text-center text-sm text-[var(--yolk-fg-muted)]">{{ t('common.loading') }}</div>

  <div v-else-if="detail" class="space-y-6">
    <div>
      <RouterLink :to="{ name: 'catalog' }" class="inline-flex items-center gap-1.5 text-xs text-[var(--yolk-fg-muted)] hover:text-[var(--yolk-fg)]">
        <ArrowLeft class="h-3.5 w-3.5" />
        {{ t('work.backToCatalog') }}
      </RouterLink>
    </div>

    <!-- Hero Layout -->
    <div class="grid gap-6 md:grid-cols-[240px_1fr]">
      <!-- Cover Column -->
      <div class="space-y-3">
        <WorkCover
          :work-id="detail.card.id"
          :title="detail.card.title"
          :authors="detail.card.authors"
          :book-cover-hash="detail.card.bookCoverHash"
          :audio-cover-hash="detail.card.audioCoverHash"
          :slot="activeCoverSlot"
          size="lg"
          :format="detail.card.primaryFormat"
          :progress-percent="progress?.progressPercent ?? detail.card.progressPercent"
          :media-mode="detail.card.mediaMode"
        />

        <!-- Dual Cover Toggle -->
        <div v-if="detail.card.bookCoverHash && detail.card.audioCoverHash" class="grid grid-cols-2 gap-1.5 text-xs">
          <button
            type="button"
            class="rounded-md border py-1 cursor-pointer"
            :style="activeCoverSlot === 'book' ? { borderColor: 'var(--yolk-accent)', color: 'var(--yolk-accent-text)' } : { borderColor: 'var(--yolk-border)' }"
            @click="activeCoverSlot = 'book'"
          >
            Livre
          </button>
          <button
            type="button"
            class="rounded-md border py-1 cursor-pointer"
            :style="activeCoverSlot === 'audio' ? { borderColor: 'var(--yolk-accent)', color: 'var(--yolk-accent-text)' } : { borderColor: 'var(--yolk-border)' }"
            @click="activeCoverSlot = 'audio'"
          >
            Audio
          </button>
        </div>

        <div v-if="auth.hasPermission('CAN_EDIT_METADATA')" class="grid grid-cols-2 gap-1.5 text-xs">
          <label class="flex items-center justify-center gap-1 rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-surface)] py-1.5 cursor-pointer hover:bg-[var(--yolk-surface-subtle)]">
            <Upload class="h-3.5 w-3.5" />
            Fichier
            <input type="file" accept="image/*" class="hidden" @change="onCoverFileSelected" />
          </label>
          <button
            type="button"
            class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-surface)] py-1.5 hover:bg-[var(--yolk-surface-subtle)] cursor-pointer"
            @click="coverUrlOpen = true"
          >
            URL
          </button>
          <button
            type="button"
            :disabled="coverBusy"
            class="inline-flex items-center justify-center gap-1 rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-surface)] py-1.5 hover:bg-[var(--yolk-surface-subtle)] cursor-pointer disabled:opacity-50"
            @click="generateProceduralCover"
          >
            <Palette class="h-3.5 w-3.5" />
            {{ t('work.proceduralCover') }}
          </button>
          <button
            type="button"
            :disabled="coverBusy || !(activeCoverSlot === 'audio' ? detail.card.audioCoverHash : detail.card.bookCoverHash)"
            class="inline-flex items-center justify-center gap-1 rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-surface)] py-1.5 hover:bg-[var(--yolk-surface-subtle)] cursor-pointer disabled:opacity-50"
            @click="runSmartCropCover"
          >
            <Crop class="h-3.5 w-3.5" />
            {{ t('work.smartCrop') }}
          </button>
        </div>

        <!-- Primary Launch Reader / Audio Buttons -->
        <RouterLink
          v-if="primaryReadableFile"
          :to="libraryStore.readerRouteFor(primaryReadableFile.fileType, primaryReadableFile.id, detail.card.id)"
          class="block"
        >
          <YButton class="w-full justify-center">
            <BookOpen class="h-4 w-4" />
            {{ t('work.readNow') }} ({{ primaryReadableFile.fileType }})
          </YButton>
        </RouterLink>

        <template v-if="primaryAudioFile">
          <YButton class="w-full justify-center" :variant="primaryReadableFile ? 'secondary' : 'primary'" @click="startListening">
            <Headphones class="h-4 w-4" />
            {{ t('audio.listen') }} ({{ primaryAudioFile.fileType }})
          </YButton>
          <YButton v-if="primaryReadableFile" class="w-full justify-center" variant="secondary" @click="startReadAndListen">
            <Headphones class="h-4 w-4" />
            {{ t('audio.readAndListen') }}
          </YButton>
          <div class="grid grid-cols-2 gap-1.5">
            <YButton
              v-if="auth.hasPermission('CAN_EDIT_METADATA')"
              size="sm"
              variant="secondary"
              @click="audioToolsOpen = true"
            >
              <SlidersHorizontal class="h-3.5 w-3.5" />
              {{ t('audio.tools') }}
            </YButton>
            <a
              v-if="auth.hasPermission('CAN_DOWNLOAD')"
              :href="`/api/v1/audio/download/work/${detail.card.id}`"
              class="inline-flex items-center justify-center gap-1 rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-surface)] px-2 py-1.5 text-xs font-medium hover:bg-[var(--yolk-surface-subtle)]"
            >
              <Download class="h-3.5 w-3.5" />
              ZIP/Audio
            </a>
          </div>
        </template>

        <!-- Phase 4 E-Readers, Sharing & Hardcover Controls -->
        <div v-if="!auth.isRequesterOnly" class="grid grid-cols-2 gap-1.5 pt-1">
          <YButton v-if="auth.hasPermission('CAN_SEND_EMAIL') && primaryReadableFile" size="sm" variant="secondary" @click="openSendModal">
            <Mail class="h-3.5 w-3.5" />
            {{ t('protocols.sendToEreader') }}
          </YButton>
          <YButton v-if="auth.sharesPublicEnabled && auth.hasPermission('CAN_SHARE_PUBLIC')" size="sm" variant="secondary" @click="createdShareUrl = ''; shareModalOpen = true">
            <Share2 class="h-3.5 w-3.5" />
            {{ t('protocols.publicShare') }}
          </YButton>
          <YButton v-if="auth.rssOpenFeedsEnabled && auth.hasPermission('CAN_CREATE_RSS')" size="sm" variant="secondary" @click="createWorkRssFeed">
            <Rss class="h-3.5 w-3.5" />
            {{ t('protocols.createRss') }}
          </YButton>
          <YButton size="sm" variant="secondary" @click="openHardcoverModal">
            <BookCheck class="h-3.5 w-3.5" />
            {{ t('protocols.hardcoverSync') }}
          </YButton>
        </div>

        <!-- Phase 2 Acquisition Controls -->
        <div v-if="auth.acquisitionEnabled && auth.hasPermission('CAN_MANAGE_ACQUISITION')" class="space-y-1.5 pt-1">
          <YButton class="w-full justify-center" variant="secondary" @click="interactiveSearchOpen = true">
            <Search class="h-4 w-4" />
            {{ t('acquisition.interactiveSearch') }}
          </YButton>
          <div class="grid grid-cols-2 gap-1.5">
            <YButton size="sm" :variant="monitoredState ? 'primary' : 'secondary'" @click="toggleWorkMonitoring('monitored')">
              <Eye class="h-3.5 w-3.5" />
              {{ t('acquisition.monitored') }}
            </YButton>
            <YButton size="sm" :variant="excludedState ? 'danger' : 'secondary'" @click="toggleWorkMonitoring('excluded')">
              <Ban class="h-3.5 w-3.5" />
              {{ t('acquisition.excluded') }}
            </YButton>
          </div>
        </div>
      </div>

      <!-- Metadata & Actions Column -->
      <div class="space-y-5 min-w-0">
        <div class="flex flex-wrap items-start justify-between gap-3">
          <div class="space-y-1 min-w-0">
            <h1 class="text-2xl font-semibold tracking-tight">{{ detail.card.title }}</h1>
            <p v-if="detail.card.subtitle" class="text-base text-[var(--yolk-fg-muted)]">{{ detail.card.subtitle }}</p>
            <div class="flex flex-wrap items-center gap-2 text-sm">
              <RouterLink
                v-for="c in detail.contributors.filter((x) => x.role === 'AUTHOR')"
                :key="c.id"
                :to="{ name: 'author-detail', params: { id: c.id } }"
                class="font-medium hover:underline"
                :style="{ color: 'var(--yolk-accent-text)' }"
              >
                {{ c.name }}
              </RouterLink>
              <template v-for="s in detail.series" :key="s.id">
                <span class="text-[var(--yolk-fg-muted)]">·</span>
                <RouterLink :to="{ name: 'series-detail', params: { id: s.id } }" class="hover:underline text-[var(--yolk-fg-muted)]">
                  {{ s.title }}<template v-if="s.positionStr"> #{{ s.positionStr }}</template>
                </RouterLink>
              </template>
            </div>
          </div>

          <div class="flex flex-wrap items-center gap-2">
            <YButton v-if="auth.hasPermission('CAN_EDIT_METADATA')" variant="secondary" @click="matchOpen = true">
              <Sparkles class="h-4 w-4" />
              {{ t('work.matchMetadata') }}
            </YButton>
            <YButton v-if="auth.hasPermission('CAN_EDIT_METADATA')" variant="secondary" @click="openEdit">
              <Pencil class="h-4 w-4" />
              {{ t('work.editMetadata') }}
            </YButton>
            <YButton v-if="auth.hasPermission('CAN_DELETE_BOOK')" variant="danger" @click="deleteWork">
              <Trash2 class="h-4 w-4" />
            </YButton>
          </div>
        </div>

        <!-- Progress, 9 Statuses & Personal Rating -->
        <div class="rounded-xl yolk-surface p-4 flex flex-wrap items-center justify-between gap-4">
          <div class="flex flex-wrap items-center gap-3">
            <select
              :value="progress?.readStatus ?? 'UNSET'"
              class="yolk-input rounded-lg px-3 py-1.5 text-sm font-medium"
              @change="updateStatus(($event.target as HTMLSelectElement).value as ReadStatus)"
            >
              <option v-for="s in ALL_READ_STATUSES" :key="s" :value="s">{{ t(`status.${s}`) }}</option>
            </select>

            <div class="flex items-center gap-1" :aria-label="t('work.rating')">
              <button
                v-for="star in [1, 2, 3, 4, 5]"
                :key="star"
                type="button"
                class="p-0.5 cursor-pointer"
                @click="updateRating(star)"
              >
                <Star
                  class="h-4 w-4"
                  :fill="(progress?.personalRating ?? 0) >= star ? 'currentColor' : 'none'"
                  :style="{ color: (progress?.personalRating ?? 0) >= star ? 'var(--yolk-warning-text)' : 'var(--yolk-fg-muted)' }"
                />
              </button>
            </div>

            <span class="text-xs font-mono text-[var(--yolk-fg-muted)] tabular-nums">
              {{ Math.round(progress?.progressPercent ?? 0) }}%
            </span>
          </div>

          <div class="flex items-center gap-2">
            <RouterLink :to="{ name: 'notebook', query: { workId: detail.card.id } }">
              <YButton variant="secondary">
                <NotebookPen class="h-3.5 w-3.5" />
                {{ t('work.notebook') }} ({{ detail.notebookCount }})
              </YButton>
            </RouterLink>
            <YButton v-if="(progress?.progressPercent ?? 0) > 0" variant="secondary" :title="t('work.resetProgress')" @click="resetProgress">
              <RotateCcw class="h-3.5 w-3.5" />
            </YButton>
          </div>
        </div>

        <!-- Description -->
        <div v-if="detail.description" class="rounded-xl yolk-surface p-4 prose prose-sm max-w-none text-sm leading-relaxed text-[var(--yolk-fg)]" v-html="detail.description" />

        <!-- Key Metadata Grid -->
        <dl class="grid grid-cols-2 sm:grid-cols-4 gap-3 rounded-xl yolk-surface p-4 text-xs">
          <div>
            <dt class="text-[var(--yolk-fg-muted)]">Éditeur</dt>
            <dd class="mt-0.5 font-medium">{{ detail.publisher || '—' }}</dd>
          </div>
          <div>
            <dt class="text-[var(--yolk-fg-muted)]">Année</dt>
            <dd class="mt-0.5 font-medium tabular-nums">{{ detail.card.publishedYear || '—' }}</dd>
          </div>
          <div>
            <dt class="text-[var(--yolk-fg-muted)]">Langue</dt>
            <dd class="mt-0.5 font-medium uppercase">{{ detail.card.language || '—' }}</dd>
          </div>
          <div>
            <dt class="text-[var(--yolk-fg-muted)]">Pages</dt>
            <dd class="mt-0.5 font-medium tabular-nums">{{ detail.card.pageCount || '—' }}</dd>
          </div>
        </dl>

        <!-- Categories, Tags, Moods & Locks -->
        <div class="flex flex-wrap gap-1.5">
          <YBadge v-for="cat in detail.categories" :key="`c-${cat}`" tone="accent">{{ cat }}</YBadge>
          <YBadge v-for="tag in detail.tags" :key="`t-${tag}`" tone="neutral">#{{ tag }}</YBadge>
          <YBadge v-for="mood in detail.moods" :key="`m-${mood}`" tone="warning">{{ mood }}</YBadge>
          <YBadge v-for="lf in detail.lockedFields" :key="`l-${lf}`" tone="neutral">
            <Lock class="h-3 w-3 inline mr-0.5" />{{ lf }}
          </YBadge>
        </div>

        <!-- Comic Metadata -->
        <section v-if="detail.comicMetadata" class="rounded-xl yolk-surface p-4 space-y-2 text-xs">
          <h2 class="text-sm font-semibold">{{ t('work.comicInfo') }}</h2>
          <div class="grid grid-cols-2 sm:grid-cols-4 gap-2">
            <div v-if="detail.comicMetadata.issueNumber"><span class="text-[var(--yolk-fg-muted)]">Numéro :</span> #{{ detail.comicMetadata.issueNumber }}</div>
            <div v-if="detail.comicMetadata.storyArc"><span class="text-[var(--yolk-fg-muted)]">Arc :</span> {{ detail.comicMetadata.storyArc }}</div>
            <div v-if="detail.comicMetadata.imprint"><span class="text-[var(--yolk-fg-muted)]">Imprint :</span> {{ detail.comicMetadata.imprint }}</div>
            <div><span class="text-[var(--yolk-fg-muted)]">Direction :</span> {{ detail.comicMetadata.readingDirection ?? 'LTR' }}</div>
          </div>
        </section>

        <!-- Shelves assignment -->
        <section v-if="libraryStore.shelves.length" class="rounded-xl yolk-surface p-4 space-y-2">
          <h2 class="text-sm font-semibold flex items-center gap-1.5">
            <Bookmark class="h-4 w-4" :style="{ color: 'var(--yolk-accent-text)' }" />
            {{ t('work.shelves') }}
          </h2>
          <div class="flex flex-wrap gap-1.5">
            <button
              v-for="s in libraryStore.shelves"
              :key="s.id"
              type="button"
              class="rounded-lg border px-2.5 py-1 text-xs font-medium cursor-pointer transition-colors"
              :style="
                detail.shelfIds.includes(s.id)
                  ? { borderColor: 'var(--yolk-accent)', backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' }
                  : { borderColor: 'var(--yolk-border)' }
              "
              @click="toggleShelf(s.id)"
            >
              {{ detail.shelfIds.includes(s.id) ? '✓ ' : '+ ' }}{{ s.name }}
            </button>
          </div>
        </section>

        <!-- Phase 5: Custom Fields -->
        <section v-if="customFields.length" class="rounded-xl yolk-surface p-4 space-y-3 text-xs">
          <div class="flex items-center justify-between">
            <h2 class="text-sm font-semibold flex items-center gap-1.5">
              <Sliders class="h-4 w-4" :style="{ color: 'var(--yolk-accent-text)' }" />
              {{ t('work.customFields') }}
            </h2>
            <YButton
              v-if="auth.hasPermission('CAN_EDIT_METADATA')"
              size="sm"
              variant="secondary"
              :loading="savingCustomFields"
              @click="saveCustomFields"
            >
              {{ t('common.save') }}
            </YButton>
          </div>
          <div class="grid gap-3 sm:grid-cols-2">
            <div v-for="cf in customFields" :key="cf.fieldId" class="space-y-1">
              <label class="block font-medium text-[var(--yolk-fg-muted)]">
                {{ cf.label }}
                <span class="font-mono text-[10px] opacity-75">({{ cf.fieldType }})</span>
              </label>
              <select
                v-if="cf.fieldType === 'BOOL'"
                v-model="customDrafts[cf.fieldId]"
                :disabled="!auth.hasPermission('CAN_EDIT_METADATA')"
                class="yolk-input w-full rounded-lg px-2.5 py-1.5 text-xs"
              >
                <option value="">—</option>
                <option value="true">{{ t('common.yes') }}</option>
                <option value="false">{{ t('common.no') }}</option>
              </select>
              <select
                v-else-if="cf.fieldType === 'ENUM'"
                v-model="customDrafts[cf.fieldId]"
                :disabled="!auth.hasPermission('CAN_EDIT_METADATA')"
                class="yolk-input w-full rounded-lg px-2.5 py-1.5 text-xs"
              >
                <option value="">—</option>
                <option v-for="opt in cf.enumOptions" :key="opt" :value="opt">{{ opt }}</option>
              </select>
              <input
                v-else-if="cf.fieldType === 'DATE'"
                v-model="customDrafts[cf.fieldId]"
                type="date"
                :disabled="!auth.hasPermission('CAN_EDIT_METADATA')"
                class="yolk-input w-full rounded-lg px-2.5 py-1.5 text-xs"
              />
              <input
                v-else-if="cf.fieldType === 'INT' || cf.fieldType === 'FLOAT' || cf.fieldType === 'RATING'"
                v-model="customDrafts[cf.fieldId]"
                type="number"
                :step="cf.fieldType === 'FLOAT' ? '0.1' : '1'"
                :disabled="!auth.hasPermission('CAN_EDIT_METADATA')"
                class="yolk-input w-full rounded-lg px-2.5 py-1.5 text-xs tabular-nums"
              />
              <input
                v-else
                v-model="customDrafts[cf.fieldId]"
                type="text"
                :placeholder="cf.fieldType === 'MULTI_TEXT' ? 'val1, val2…' : ''"
                :disabled="!auth.hasPermission('CAN_EDIT_METADATA')"
                class="yolk-input w-full rounded-lg px-2.5 py-1.5 text-xs"
              />
            </div>
          </div>
        </section>

        <!-- Files & Formats -->
        <section class="rounded-xl yolk-surface p-4 space-y-3">
          <div class="flex items-center justify-between">
            <h2 class="text-sm font-semibold">{{ t('work.files') }}</h2>
            <label
              v-if="auth.hasPermission('CAN_UPLOAD')"
              class="inline-flex items-center gap-1 rounded-lg border border-[var(--yolk-border)] px-2.5 py-1 text-xs font-medium cursor-pointer hover:bg-[var(--yolk-surface-subtle)]"
            >
              <Upload class="h-3.5 w-3.5" />
              {{ t('work.attachFormat') }}
              <input type="file" class="hidden" @change="onAttachFile" />
            </label>
          </div>
          <ul class="divide-y divide-[var(--yolk-border)] text-xs">
            <li v-for="f in detail.files" :key="f.id" class="flex flex-wrap items-center justify-between gap-2 py-2.5">
              <div class="min-w-0">
                <div class="font-medium truncate">{{ f.fileName }}</div>
                <div class="text-[var(--yolk-fg-muted)] font-mono tabular-nums">
                  {{ f.fileType }} · {{ formatSize(f.sizeBytes) }} · {{ f.role }}
                  <span v-if="f.missing" class="text-[var(--yolk-warning-text)]"> (Absent)</span>
                </div>
              </div>
              <div class="flex flex-wrap items-center gap-1.5">
                <RouterLink
                  v-if="!f.missing"
                  :to="libraryStore.readerRouteFor(f.fileType, f.id, detail.card.id)"
                >
                  <YButton size="sm" variant="secondary">
                    <BookOpen class="h-3.5 w-3.5" />
                    Lire
                  </YButton>
                </RouterLink>
                <template v-if="!f.missing && (auth.hasPermission('CAN_EDIT_METADATA') || auth.isAdmin)">
                  <YButton
                    v-if="f.fileType === 'EPUB' || f.fileType === 'KEPUB'"
                    size="sm"
                    variant="secondary"
                    :loading="pipelineBusyId === f.id"
                    title="Kindle EPUB Fixer 2.0 (ADR-03)"
                    @click="runEpubFixer(f.id)"
                  >
                    <Wand2 class="h-3.5 w-3.5" />
                    Fixer
                  </YButton>
                  <YButton
                    v-if="f.fileType === 'EPUB' || f.fileType === 'AZW3'"
                    size="sm"
                    variant="secondary"
                    :loading="pipelineBusyId === f.id"
                    title="Calibre ebook-polish (-c -o -U)"
                    @click="runPolishFile(f.id)"
                  >
                    <Wrench class="h-3.5 w-3.5" />
                    Polish
                  </YButton>
                  <YButton
                    v-if="f.slot !== 'AUDIOBOOK'"
                    size="sm"
                    variant="secondary"
                    :loading="pipelineBusyId === f.id"
                    title="Convertir via Calibre CLI / kepubify"
                    @click="openConvertModal(f.id)"
                  >
                    <Repeat class="h-3.5 w-3.5" />
                    Convert
                  </YButton>
                  <YButton
                    v-if="detail.files.length > 1"
                    size="sm"
                    variant="ghost"
                    :loading="pipelineBusyId === f.id"
                    title="Détacher ce fichier vers une nouvelle œuvre"
                    @click="detachMediaFile(f.id)"
                  >
                    <Unlink class="h-3.5 w-3.5" />
                  </YButton>
                </template>
                <a
                  v-if="!f.missing && auth.hasPermission('CAN_DOWNLOAD')"
                  :href="`/api/v1/reader/ebook/${f.id}/raw`"
                  :download="f.fileName"
                  class="inline-flex items-center gap-1 rounded-lg border border-[var(--yolk-border)] px-2.5 py-1.5 hover:bg-[var(--yolk-surface-subtle)]"
                >
                  <Download class="h-3.5 w-3.5" />
                </a>
              </div>
            </li>
            <li v-if="detail.files.length === 0" class="py-3 text-[var(--yolk-fg-muted)]">
              Ouvrage physique sans fichier numérique associé.
            </li>
          </ul>
        </section>
      </div>
    </div>

    <!-- SSE Metadata Match Modal -->
    <MetadataMatchModal
      v-model:open="matchOpen"
      :work-id="detail.card.id"
      :initial-title="detail.card.title"
      :initial-author="detail.card.authors[0] ?? ''"
      :initial-isbn="detail.identifiers.find((i) => i.providerType === 'isbn13' || i.providerType === 'isbn10')?.externalId"
      @applied="loadWork"
    />

    <!-- Edit Metadata + Field Locks Modal -->
    <YDialog v-model:open="editOpen" :title="t('work.editMetadata')" max-width-class="max-w-2xl">
      <form class="space-y-3 text-xs" @submit.prevent="saveMetadata">
        <div class="grid gap-3 sm:grid-cols-2">
          <div class="space-y-1">
            <label class="font-medium">Titre</label>
            <input v-model="editForm.title" required class="yolk-input w-full rounded-lg px-3 py-1.5 text-sm" />
          </div>
          <div class="space-y-1">
            <label class="font-medium">Sous-titre</label>
            <input v-model="editForm.subtitle" class="yolk-input w-full rounded-lg px-3 py-1.5 text-sm" />
          </div>
          <div class="space-y-1">
            <label class="font-medium">Auteur(s) (séparés par virgules)</label>
            <input v-model="editForm.authors" class="yolk-input w-full rounded-lg px-3 py-1.5 text-sm" />
          </div>
          <div class="space-y-1">
            <label class="font-medium">Éditeur</label>
            <input v-model="editForm.publisher" class="yolk-input w-full rounded-lg px-3 py-1.5 text-sm" />
          </div>
          <div class="space-y-1">
            <label class="font-medium">Série</label>
            <input v-model="editForm.seriesName" class="yolk-input w-full rounded-lg px-3 py-1.5 text-sm" />
          </div>
          <div class="grid grid-cols-3 gap-2">
            <div class="space-y-1">
              <label class="font-medium">Tome</label>
              <input v-model="editForm.seriesPosition" class="yolk-input w-full rounded-lg px-2 py-1.5 text-sm" />
            </div>
            <div class="space-y-1">
              <label class="font-medium">Année</label>
              <input v-model="editForm.publishedYear" class="yolk-input w-full rounded-lg px-2 py-1.5 text-sm" />
            </div>
            <div class="space-y-1">
              <label class="font-medium">Langue</label>
              <input v-model="editForm.language" class="yolk-input w-full rounded-lg px-2 py-1.5 text-sm" />
            </div>
          </div>
          <div class="space-y-1">
            <label class="font-medium">Catégories</label>
            <input v-model="editForm.categories" class="yolk-input w-full rounded-lg px-3 py-1.5 text-sm" />
          </div>
          <div class="space-y-1">
            <label class="font-medium">Tags</label>
            <input v-model="editForm.tags" class="yolk-input w-full rounded-lg px-3 py-1.5 text-sm" />
          </div>
        </div>

        <div class="space-y-1">
          <label class="font-medium">Résumé</label>
          <textarea v-model="editForm.description" rows="4" class="yolk-input w-full rounded-lg px-3 py-2 text-sm" />
        </div>

        <!-- Per-field Lock Toggles -->
        <div class="space-y-1.5 pt-2 border-t border-[var(--yolk-border)]">
          <div class="font-medium text-[var(--yolk-fg-muted)]">{{ t('work.lockedField') }}</div>
          <div class="flex flex-wrap gap-1.5">
            <button
              v-for="field in LOCKABLE_FIELDS"
              :key="field"
              type="button"
              class="inline-flex items-center gap-1 rounded-md border px-2 py-1 cursor-pointer"
              :style="
                editForm.lockedFields.includes(field)
                  ? { borderColor: 'var(--yolk-accent)', backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' }
                  : { borderColor: 'var(--yolk-border)' }
              "
              @click="toggleLock(field)"
            >
              <Lock v-if="editForm.lockedFields.includes(field)" class="h-3 w-3" />
              <Unlock v-else class="h-3 w-3 opacity-50" />
              {{ field }}
            </button>
          </div>
        </div>

        <div class="flex justify-end gap-2 pt-2">
          <YButton variant="secondary" type="button" @click="editOpen = false">{{ t('common.cancel') }}</YButton>
          <YButton type="submit">{{ t('common.save') }}</YButton>
        </div>
      </form>
    </YDialog>

    <!-- Cover URL Modal -->
    <YDialog v-model:open="coverUrlOpen" :title="t('work.coverFromUrl')" max-width-class="max-w-md">
      <form class="space-y-3" @submit.prevent="submitCoverUrl">
        <input v-model="coverUrlInput" type="url" required placeholder="https://…" class="yolk-input w-full rounded-lg px-3 py-2 text-sm" />
        <div class="flex justify-end gap-2">
          <YButton variant="secondary" type="button" @click="coverUrlOpen = false">{{ t('common.cancel') }}</YButton>
          <YButton type="submit">{{ t('common.save') }}</YButton>
        </div>
      </form>
    </YDialog>

    <InteractiveSearchModal
      v-model:open="interactiveSearchOpen"
      :work-id="detail.card.id"
      :work-title="detail.card.title"
      :default-slot="detail.card.mediaMode === 'AUDIOBOOK' ? 'AUDIOBOOK' : detail.card.mediaMode === 'COMIC' ? 'COMIC' : 'EBOOK'"
      @grabbed="loadWork"
    />

    <AudioToolsModal
      v-if="primaryAudioFile"
      v-model:open="audioToolsOpen"
      :work-id="detail.card.id"
      @updated="loadWork"
    />

    <!-- Phase 4: Send-to-eReader Dialog -->
    <YDialog v-model:open="sendModalOpen" :title="t('protocols.sendToEreader')" max-width-class="max-w-md">
      <form class="space-y-3" @submit.prevent="submitSendToEreader">
        <label class="block space-y-1 text-xs">
          <span class="font-medium">Liseuse enregistrée</span>
          <select v-model="sendForm.deviceId" class="yolk-input w-full rounded-lg px-3 py-2 text-sm">
            <option value="">— Adresse ad-hoc —</option>
            <option v-for="d in ereaderDevices" :key="d.id" :value="d.id">{{ d.name }} ({{ d.email }} · {{ d.preferredFormat }})</option>
          </select>
        </label>
        <label v-if="!sendForm.deviceId" class="block space-y-1 text-xs">
          <span class="font-medium">Adresse e-mail destinataire</span>
          <input v-model="sendForm.adhocEmail" type="email" required placeholder="lecteur@kindle.com" class="yolk-input w-full rounded-lg px-3 py-2 text-sm" />
        </label>
        <label class="block space-y-1 text-xs">
          <span class="font-medium">Format cible (optionnel)</span>
          <select v-model="sendForm.targetFormat" class="yolk-input w-full rounded-lg px-3 py-2 text-sm">
            <option value="">Préférence de la liseuse / Original</option>
            <option value="EPUB">EPUB</option>
            <option value="MOBI">MOBI</option>
            <option value="AZW3">AZW3</option>
            <option value="PDF">PDF</option>
          </select>
        </label>
        <div class="flex justify-end gap-2 pt-2">
          <YButton variant="secondary" type="button" @click="sendModalOpen = false">{{ t('common.cancel') }}</YButton>
          <YButton type="submit" :loading="sendingEmail">Envoyer</YButton>
        </div>
      </form>
    </YDialog>

    <!-- Phase 4: Public Share Dialog -->
    <YDialog v-model:open="shareModalOpen" :title="t('protocols.publicShare')" max-width-class="max-w-md">
      <div v-if="createdShareUrl" class="space-y-3">
        <p class="text-xs text-[var(--yolk-fg-muted)]">Lien public créé et copié dans le presse-papiers :</p>
        <code class="block rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-surface-subtle)] p-2.5 text-xs font-mono break-all">
          {{ createdShareUrl }}
        </code>
        <div class="flex justify-end">
          <YButton @click="shareModalOpen = false">{{ t('common.close') }}</YButton>
        </div>
      </div>
      <form v-else class="space-y-3" @submit.prevent="submitPublicShare">
        <label class="block space-y-1 text-xs">
          <span class="font-medium">Slug personnalisé (optionnel)</span>
          <input v-model="shareForm.slug" placeholder="ex. dune-partage" class="yolk-input w-full rounded-lg px-3 py-2 text-sm" />
        </label>
        <label class="block space-y-1 text-xs">
          <span class="font-medium">Mot de passe (optionnel, Argon2id)</span>
          <input v-model="shareForm.password" type="password" placeholder="Laisser vide pour un accès libre" class="yolk-input w-full rounded-lg px-3 py-2 text-sm" />
        </label>
        <label class="block space-y-1 text-xs">
          <span class="font-medium">Date d'expiration (optionnelle)</span>
          <input v-model="shareForm.expiresAt" type="datetime-local" class="yolk-input w-full rounded-lg px-3 py-2 text-sm" />
        </label>
        <label class="flex items-center gap-2 text-xs cursor-pointer">
          <input v-model="shareForm.downloadable" type="checkbox" class="rounded" />
          Autoriser le téléchargement du fichier
        </label>
        <div class="flex justify-end gap-2 pt-2">
          <YButton variant="secondary" type="button" @click="shareModalOpen = false">{{ t('common.cancel') }}</YButton>
          <YButton type="submit">{{ t('common.create') }}</YButton>
        </div>
      </form>
    </YDialog>

    <!-- Phase 5: Convert File Modal -->
    <YDialog v-model:open="convertModalOpen" title="Convertir le fichier (Calibre CLI / kepubify)" max-width-class="max-w-sm">
      <form class="space-y-3" @submit.prevent="submitConvertFile">
        <label class="block space-y-1 text-xs">
          <span class="font-medium">Format cible</span>
          <select v-model="convertTargetFormat" class="yolk-input w-full rounded-lg px-3 py-2 text-sm font-mono">
            <option v-for="fmt in ['EPUB', 'KEPUB', 'AZW3', 'MOBI', 'PDF', 'FB2', 'DOCX', 'RTF', 'TXT']" :key="fmt" :value="fmt">{{ fmt }}</option>
          </select>
        </label>
        <div class="flex justify-end gap-2 pt-2">
          <YButton variant="secondary" type="button" @click="convertModalOpen = false">{{ t('common.cancel') }}</YButton>
          <YButton type="submit">Lancer la conversion</YButton>
        </div>
      </form>
    </YDialog>

    <!-- Phase 4: Hardcover.app Dialog -->
    <YDialog v-model:open="hcModalOpen" title="Hardcover.app Sync" max-width-class="max-w-md">
      <div v-if="hcBlacklist" class="space-y-4 text-sm">
        <div class="text-xs text-[var(--yolk-fg-muted)]">
          ID Hardcover lié : <strong class="font-mono">{{ hcBlacklist.hardcoverId ?? 'Aucun (lancez Auto-Fetch dans Liseuses & Partages)' }}</strong>
        </div>
        <label class="flex items-center gap-2 cursor-pointer">
          <input v-model="hcBlacklist.blacklistProgress" type="checkbox" @change="saveHardcoverBlacklist" />
          Exclure ce livre de la synchronisation de progression
        </label>
        <label class="flex items-center gap-2 cursor-pointer">
          <input v-model="hcBlacklist.blacklistAnnotations" type="checkbox" @change="saveHardcoverBlacklist" />
          Exclure ce livre de la synchronisation des annotations
        </label>
        <div class="flex justify-end gap-2 pt-2">
          <YButton variant="secondary" @click="hcModalOpen = false">{{ t('common.close') }}</YButton>
          <YButton :loading="syncingHc" @click="triggerHardcoverSync">Synchroniser maintenant</YButton>
        </div>
      </div>
    </YDialog>
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import { Upload, FolderUp, FileText, X, CheckCircle2, AlertTriangle } from 'lucide-vue-next';
import YDialog from '@/components/ui/YDialog.vue';
import YButton from '@/components/ui/YButton.vue';
import { apiRequest, ApiError } from '@/api/client';
import { useLibraryStore } from '@/stores/library';
import { useToastStore } from '@/stores/toast';

const open = defineModel<boolean>('open', { default: false });

const { t } = useI18n();
const libraryStore = useLibraryStore();
const toast = useToastStore();

const files = ref<File[]>([]);
const targetMode = ref<'library' | 'drop'>('library');
const selectedLibraryId = ref('');
const overwrite = ref(false);
const dragging = ref(false);
const uploading = ref(false);
const results = ref<Array<{ name: string; status: 'ok' | 'conflict' | 'error'; message?: string }>>([]);

const effectiveLibraryId = computed(() => selectedLibraryId.value || libraryStore.libraries[0]?.id || '');

function onFileInput(e: Event): void {
  const input = e.target as HTMLInputElement;
  if (!input.files) return;
  addFiles(Array.from(input.files));
  input.value = '';
}

function addFiles(incoming: File[]): void {
  const seen = new Set(files.value.map((f) => `${f.name}:${f.size}`));
  for (const f of incoming) {
    if (f.name.startsWith('.')) continue;
    const key = `${f.name}:${f.size}`;
    if (!seen.has(key)) {
      files.value.push(f);
      seen.add(key);
    }
  }
}

function onDrop(e: DragEvent): void {
  dragging.value = false;
  if (e.dataTransfer?.files) {
    addFiles(Array.from(e.dataTransfer.files));
  }
}

function removeFile(idx: number): void {
  files.value.splice(idx, 1);
}

function formatSize(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KiB`;
  return `${(bytes / (1024 * 1024)).toFixed(1)} MiB`;
}

async function submitUpload(): Promise<void> {
  if (files.value.length === 0) return;
  uploading.value = true;
  results.value = [];

  try {
    const fd = new FormData();
    for (const f of files.value) {
      fd.append('files', f, f.name);
      if (f.webkitRelativePath) fd.append('relativePaths', f.webkitRelativePath);
    }
    const params = new URLSearchParams();
    params.set('target', targetMode.value);
    if (targetMode.value === 'library' && effectiveLibraryId.value) {
      params.set('libraryId', effectiveLibraryId.value);
    }
    if (overwrite.value) {
      params.set('overwrite', 'true');
    }

    const res = await apiRequest<{ uploaded: Array<{ fileName: string; format: string }> }>(
      `/api/v1/upload?${params.toString()}`,
      { method: 'POST', body: fd },
    );

    results.value = (res.uploaded ?? []).map((u) => ({
      name: u.fileName,
      status: 'ok',
      message: u.format,
    }));
    files.value = [];
    toast.push(t('common.saved'), 'success');
    await libraryStore.refreshAll();
  } catch (err) {
    if (err instanceof ApiError && err.status === 409) {
      results.value = [{ name: 'Conflit 409', status: 'conflict', message: err.detail }];
      toast.push(err.detail, 'warning');
    } else {
      const msg = err instanceof Error ? err.message : 'Erreur import';
      results.value = [{ name: 'Erreur', status: 'error', message: msg }];
      toast.push(msg, 'danger');
    }
  } finally {
    uploading.value = false;
  }
}
</script>

<template>
  <YDialog v-model:open="open" :title="t('nav.upload')" max-width-class="max-w-xl">
    <div class="space-y-4">
      <!-- Destination toggle -->
      <div class="grid grid-cols-2 gap-2">
        <button
          type="button"
          class="rounded-lg border px-3 py-2 text-left text-sm cursor-pointer transition-colors"
          :style="
            targetMode === 'library'
              ? { borderColor: 'var(--yolk-accent)', backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' }
              : { borderColor: 'var(--yolk-border)' }
          "
          @click="targetMode = 'library'"
        >
          <div class="font-medium">Bibliothèque directe</div>
          <div class="text-xs opacity-80">Import immédiat & scan</div>
        </button>
        <button
          type="button"
          class="rounded-lg border px-3 py-2 text-left text-sm cursor-pointer transition-colors"
          :style="
            targetMode === 'drop'
              ? { borderColor: 'var(--yolk-accent)', backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' }
              : { borderColor: 'var(--yolk-border)' }
          "
          @click="targetMode = 'drop'"
        >
          <div class="font-medium">Yolk Drop (/ingest)</div>
          <div class="text-xs opacity-80">Révision & métadonnées avant ajout</div>
        </button>
      </div>

      <div v-if="targetMode === 'library'" class="space-y-1">
        <label class="text-xs font-medium text-[var(--yolk-fg-muted)]">Bibliothèque cible</label>
        <select v-model="selectedLibraryId" class="yolk-input w-full rounded-lg px-3 py-2 text-sm">
          <option v-for="lib in libraryStore.libraries" :key="lib.id" :value="lib.id">
            {{ lib.name }} ({{ lib.mediaType }})
          </option>
        </select>
      </div>

      <!-- Drop zone -->
      <div
        class="rounded-xl border-2 border-dashed p-6 text-center transition-colors"
        :style="{
          borderColor: dragging ? 'var(--yolk-accent)' : 'var(--yolk-border)',
          backgroundColor: dragging ? 'var(--yolk-accent-tint)' : 'var(--yolk-surface-subtle)',
        }"
        @dragover.prevent="dragging = true"
        @dragleave.prevent="dragging = false"
        @drop.prevent="onDrop"
      >
        <Upload class="mx-auto h-7 w-7 text-[var(--yolk-fg-muted)]" />
        <p class="mt-2 text-sm font-medium">Glissez vos fichiers EPUB, PDF, CBZ, MOBI, FB2 ou dossiers audio ici</p>
        <div class="mt-3 flex flex-wrap items-center justify-center gap-2">
          <label class="inline-flex items-center gap-1.5 rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-surface)] px-3 py-1.5 text-xs font-medium cursor-pointer hover:bg-[var(--yolk-bg)]">
            <FileText class="h-3.5 w-3.5" />
            Choisir des fichiers
            <input type="file" multiple class="hidden" @change="onFileInput" />
          </label>
          <label class="inline-flex items-center gap-1.5 rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-surface)] px-3 py-1.5 text-xs font-medium cursor-pointer hover:bg-[var(--yolk-bg)]">
            <FolderUp class="h-3.5 w-3.5" />
            Choisir un dossier
            <input type="file" webkitdirectory multiple class="hidden" @change="onFileInput" />
          </label>
        </div>
      </div>

      <!-- Queued files -->
      <ul v-if="files.length" class="max-h-44 overflow-y-auto divide-y divide-[var(--yolk-border)] rounded-lg border border-[var(--yolk-border)]">
        <li v-for="(f, idx) in files" :key="`${f.name}-${idx}`" class="flex items-center justify-between gap-2 px-3 py-1.5 text-xs">
          <span class="truncate font-medium">{{ f.webkitRelativePath || f.name }}</span>
          <span class="flex items-center gap-2 shrink-0 text-[var(--yolk-fg-muted)] tabular-nums">
            {{ formatSize(f.size) }}
            <button type="button" class="hover:text-[var(--yolk-danger-text)] cursor-pointer" @click="removeFile(idx)">
              <X class="h-3.5 w-3.5" />
            </button>
          </span>
        </li>
      </ul>

      <label class="flex items-center gap-2 text-xs text-[var(--yolk-fg-muted)] cursor-pointer">
        <input v-model="overwrite" type="checkbox" class="rounded" />
        Écraser en cas de fichier homonyme existant (sinon 409 Conflict)
      </label>

      <!-- Results -->
      <ul v-if="results.length" class="space-y-1 text-xs">
        <li v-for="(r, i) in results" :key="i" class="flex items-center gap-2">
          <CheckCircle2 v-if="r.status === 'ok'" class="h-4 w-4 shrink-0" :style="{ color: 'var(--yolk-success-text)' }" />
          <AlertTriangle v-else class="h-4 w-4 shrink-0" :style="{ color: 'var(--yolk-warning-text)' }" />
          <span class="truncate">{{ r.name }}</span>
          <span v-if="r.message" class="text-[var(--yolk-fg-muted)]">— {{ r.message }}</span>
        </li>
      </ul>

      <div class="flex justify-end gap-2 pt-2">
        <YButton variant="secondary" @click="open = false">{{ t('common.close') }}</YButton>
        <YButton :disabled="files.length === 0 || uploading" @click="submitUpload">
          {{ uploading ? t('common.saving') : `${t('common.upload')} (${files.length})` }}
        </YButton>
      </div>
    </div>
  </YDialog>
</template>

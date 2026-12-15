<script setup lang="ts">
import { onMounted, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import { Plus, RefreshCw, FolderOpen, Trash2, BookPlus, Barcode, Plug } from 'lucide-vue-next';
import YButton from '@/components/ui/YButton.vue';
import YBadge from '@/components/ui/YBadge.vue';
import YDialog from '@/components/ui/YDialog.vue';
import { apiRequest } from '@/api/client';
import { useLibraryStore } from '@/stores/library';
import { useToastStore } from '@/stores/toast';
import type { CustomProviderView, DirectoryEntry, LibraryView } from '@/api/types';

const { t } = useI18n();
const libraryStore = useLibraryStore();
const toast = useToastStore();

const libraries = ref<LibraryView[]>([]);
const providers = ref<CustomProviderView[]>([]);
const createOpen = ref(false);
const browseOpen = ref(false);
const physicalOpen = ref(false);
const isbnOpen = ref(false);
const providerOpen = ref(false);

const browsePath = ref('');
const browseEntries = ref<DirectoryEntry[]>([]);

const libForm = ref({
  name: '',
  mediaType: 'BOOK',
  organizationMode: 'BOOK_PER_FILE',
  storagePolicy: 'SAFE_COPY_ON_WRITE',
  watchEnabled: true,
  rootPath: '/libraries',
});

const physForm = ref({
  libraryId: '',
  title: '',
  authors: '',
  publisher: '',
  publishedYear: '',
  isbn13: '',
  seriesName: '',
  seriesPosition: '',
});

const isbnBatchText = ref('');
const isbnTargetLibraryId = ref('');
const isbnReport = ref<{ created: number; skippedDuplicates: number; invalidEntries: string[] } | null>(null);

const provForm = ref({ name: '', mediaType: 'BOOK', baseUrl: '', authHeader: '', priority: 50 });

async function loadAll(): Promise<void> {
  const [libs, provs] = await Promise.all([
    apiRequest<LibraryView[]>('/api/v1/libraries'),
    apiRequest<CustomProviderView[]>('/api/v1/metadata/custom-providers').catch(() => []),
  ]);
  libraries.value = libs;
  providers.value = provs;
  if (libs[0]) {
    if (!physForm.value.libraryId) physForm.value.libraryId = libs[0].id;
    if (!isbnTargetLibraryId.value) isbnTargetLibraryId.value = libs[0].id;
  }
}

async function openBrowser(startPath = ''): Promise<void> {
  browseOpen.value = true;
  await navigateBrowser(startPath);
}

async function navigateBrowser(path: string): Promise<void> {
  browsePath.value = path;
  const q = path ? `?path=${encodeURIComponent(path)}` : '';
  browseEntries.value = await apiRequest<DirectoryEntry[]>(`/api/v1/fs/browse${q}`).catch(() => []);
}

async function createLibrary(): Promise<void> {
  await apiRequest('/api/v1/libraries', {
    method: 'POST',
    body: {
      name: libForm.value.name.trim(),
      mediaType: libForm.value.mediaType,
      organizationMode: libForm.value.organizationMode,
      storagePolicy: libForm.value.storagePolicy,
      watchEnabled: libForm.value.watchEnabled,
      roots: libForm.value.rootPath.trim()
        ? [{ path: libForm.value.rootPath.trim(), mediaSlot: 'ANY', isDefault: true }]
        : [],
      assignedUserIds: [],
    },
  });
  createOpen.value = false;
  libForm.value.name = '';
  toast.push('Bibliothèque créée', 'success');
  await loadAll();
  await libraryStore.refreshAll();
}

async function triggerScan(id: string, force: boolean): Promise<void> {
  await apiRequest(`/api/v1/libraries/${id}/scan?force=${force}`, { method: 'POST' });
  toast.push('Scan démarré', 'info');
}

async function deleteLibrary(id: string): Promise<void> {
  if (!window.confirm('Supprimer cette bibliothèque du catalogue (fichiers sur disque intacts) ?')) return;
  await apiRequest(`/api/v1/libraries/${id}`, { method: 'DELETE' });
  toast.push('Bibliothèque supprimée', 'success');
  await loadAll();
  await libraryStore.refreshAll();
}

async function createPhysical(): Promise<void> {
  await apiRequest('/api/v1/works/physical', {
    method: 'POST',
    body: {
      libraryId: physForm.value.libraryId,
      title: physForm.value.title.trim(),
      authors: physForm.value.authors.split(',').map((s) => s.trim()).filter(Boolean),
      publisher: physForm.value.publisher || null,
      publishedYear: physForm.value.publishedYear ? Number(physForm.value.publishedYear) : null,
      isbn13: physForm.value.isbn13 || null,
      seriesName: physForm.value.seriesName || null,
      seriesPosition: physForm.value.seriesPosition || null,
    },
  });
  physicalOpen.value = false;
  physForm.value.title = '';
  toast.push('Livre physique ajouté', 'success');
  await libraryStore.refreshAll();
}

async function submitBulkIsbn(): Promise<void> {
  isbnReport.value = await apiRequest('/api/v1/works/import-isbn', {
    method: 'POST',
    body: { libraryId: isbnTargetLibraryId.value, rawInput: isbnBatchText.value, enrichOnline: true },
  });
  toast.push(`${isbnReport.value?.created ?? 0} livre(s) créé(s)`, 'success');
  await libraryStore.refreshAll();
}

async function createProvider(): Promise<void> {
  await apiRequest('/api/v1/metadata/custom-providers', {
    method: 'POST',
    body: {
      name: provForm.value.name.trim(),
      mediaType: provForm.value.mediaType,
      baseUrl: provForm.value.baseUrl.trim(),
      authHeader: provForm.value.authHeader || null,
      enabled: true,
      priority: provForm.value.priority,
    },
  });
  providerOpen.value = false;
  provForm.value = { name: '', mediaType: 'BOOK', baseUrl: '', authHeader: '', priority: 50 };
  toast.push('Provider OpenAPI ajouté', 'success');
  await loadAll();
}

async function deleteProvider(id: string): Promise<void> {
  await apiRequest(`/api/v1/metadata/custom-providers/${id}`, { method: 'DELETE' });
  await loadAll();
}

onMounted(() => void loadAll());
</script>

<template>
  <div class="space-y-8">
    <div class="flex flex-wrap items-center justify-between gap-3">
      <h1 class="text-2xl font-semibold tracking-tight">{{ t('libraries.title') }}</h1>
      <div class="flex flex-wrap items-center gap-2">
        <YButton variant="secondary" @click="physicalOpen = true">
          <BookPlus class="h-4 w-4" />
          {{ t('libraries.physicalBook') }}
        </YButton>
        <YButton variant="secondary" @click="isbnOpen = true">
          <Barcode class="h-4 w-4" />
          {{ t('libraries.bulkIsbn') }}
        </YButton>
        <YButton @click="createOpen = true">
          <Plus class="h-4 w-4" />
          {{ t('libraries.newLibrary') }}
        </YButton>
      </div>
    </div>

    <!-- Libraries List -->
    <section class="grid gap-4 md:grid-cols-2">
      <article v-for="lib in libraries" :key="lib.id" class="rounded-xl yolk-surface p-5 space-y-3">
        <div class="flex items-start justify-between gap-2">
          <div>
            <div class="flex items-center gap-2">
              <h2 class="text-base font-semibold">{{ lib.name }}</h2>
              <YBadge tone="accent">{{ lib.mediaType }}</YBadge>
              <YBadge tone="neutral">{{ lib.storagePolicy }}</YBadge>
            </div>
            <p class="mt-0.5 text-xs text-[var(--yolk-fg-muted)] tabular-nums">
              {{ lib.workCount }} œuvre(s) · {{ lib.organizationMode }}
            </p>
          </div>
          <button type="button" class="p-1 text-[var(--yolk-fg-muted)] hover:text-[var(--yolk-danger-text)] cursor-pointer" @click="deleteLibrary(lib.id)">
            <Trash2 class="h-4 w-4" />
          </button>
        </div>

        <ul class="space-y-1 text-xs font-mono text-[var(--yolk-fg-muted)]">
          <li v-for="r in lib.roots" :key="r.id" class="truncate">• {{ r.path }} ({{ r.mediaSlot }})</li>
        </ul>

        <div class="flex flex-wrap gap-2 pt-1">
          <YButton variant="secondary" @click="triggerScan(lib.id, false)">
            <RefreshCw class="h-3.5 w-3.5" />
            {{ t('libraries.scan') }}
          </YButton>
          <YButton variant="secondary" @click="triggerScan(lib.id, true)">
            {{ t('libraries.forceRescan') }}
          </YButton>
        </div>
      </article>
    </section>

    <!-- Custom OpenAPI Metadata Providers -->
    <section class="rounded-xl yolk-surface p-5 space-y-3">
      <div class="flex items-center justify-between">
        <h2 class="text-base font-semibold flex items-center gap-2">
          <Plug class="h-4 w-4" :style="{ color: 'var(--yolk-accent-text)' }" />
          {{ t('libraries.customProviders') }}
        </h2>
        <YButton variant="secondary" @click="providerOpen = true">
          <Plus class="h-3.5 w-3.5" />
          Ajouter
        </YButton>
      </div>
      <ul class="divide-y divide-[var(--yolk-border)] text-xs">
        <li v-for="p in providers" :key="p.id" class="flex items-center justify-between gap-3 py-2">
          <div class="min-w-0">
            <div class="font-medium">{{ p.name }} <span class="text-[var(--yolk-fg-muted)]">({{ p.mediaType }})</span></div>
            <div class="font-mono text-[var(--yolk-fg-muted)] truncate">{{ p.baseUrl }}</div>
          </div>
          <button type="button" class="text-[var(--yolk-fg-muted)] hover:text-[var(--yolk-danger-text)] cursor-pointer" @click="deleteProvider(p.id)">
            <Trash2 class="h-3.5 w-3.5" />
          </button>
        </li>
        <li v-if="providers.length === 0" class="py-3 text-[var(--yolk-fg-muted)]">Aucun provider OpenAPI personnalisé configuré.</li>
      </ul>
    </section>

    <!-- Create Library Modal -->
    <YDialog v-model:open="createOpen" :title="t('libraries.newLibrary')" max-width-class="max-w-lg">
      <form class="space-y-3 text-xs" @submit.prevent="createLibrary">
        <div class="space-y-1">
          <label class="font-medium">Nom</label>
          <input v-model="libForm.name" required class="yolk-input w-full rounded-lg px-3 py-2 text-sm" />
        </div>
        <div class="grid grid-cols-2 gap-3">
          <div class="space-y-1">
            <label class="font-medium">Type de média</label>
            <select v-model="libForm.mediaType" class="yolk-input w-full rounded-lg px-2.5 py-2 text-sm">
              <option value="BOOK">BOOK</option>
              <option value="COMIC">COMIC</option>
              <option value="AUDIOBOOK">AUDIOBOOK</option>
              <option value="MIXED">MIXED</option>
            </select>
          </div>
          <div class="space-y-1">
            <label class="font-medium">Organisation</label>
            <select v-model="libForm.organizationMode" class="yolk-input w-full rounded-lg px-2.5 py-2 text-sm">
              <option value="BOOK_PER_FILE">BOOK_PER_FILE</option>
              <option value="BOOK_PER_FOLDER">BOOK_PER_FOLDER</option>
            </select>
          </div>
        </div>
        <div class="space-y-1">
          <label class="font-medium">{{ t('libraries.storagePolicy') }}</label>
          <select v-model="libForm.storagePolicy" class="yolk-input w-full rounded-lg px-2.5 py-2 text-sm">
            <option value="SAFE_COPY_ON_WRITE">SAFE_COPY_ON_WRITE (Recommandé, préserve hardlinks)</option>
            <option value="READ_ONLY">READ_ONLY (Lecture seule stricte)</option>
            <option value="IN_PLACE">IN_PLACE</option>
          </select>
        </div>
        <div class="space-y-1">
          <label class="font-medium">Dossier racine</label>
          <div class="flex gap-2">
            <input v-model="libForm.rootPath" class="yolk-input flex-1 rounded-lg px-3 py-2 font-mono text-xs" />
            <YButton type="button" variant="secondary" @click="openBrowser('')">
              <FolderOpen class="h-3.5 w-3.5" />
            </YButton>
          </div>
        </div>
        <div class="flex justify-end gap-2 pt-2">
          <YButton variant="secondary" type="button" @click="createOpen = false">{{ t('common.cancel') }}</YButton>
          <YButton type="submit">{{ t('common.create') }}</YButton>
        </div>
      </form>
    </YDialog>

    <!-- Confined Server Folder Browser Modal -->
    <YDialog v-model:open="browseOpen" :title="t('libraries.browseServer')" max-width-class="max-w-md">
      <div class="space-y-3 text-xs">
        <div class="font-mono text-[var(--yolk-fg-muted)] truncate">{{ browsePath || 'Racines autorisées' }}</div>
        <ul class="max-h-64 overflow-y-auto divide-y divide-[var(--yolk-border)] rounded-lg border border-[var(--yolk-border)]">
          <li
            v-for="entry in browseEntries"
            :key="entry.path"
            class="flex items-center justify-between px-3 py-2 hover:bg-[var(--yolk-surface-subtle)]"
          >
            <button type="button" class="flex items-center gap-2 font-mono text-left truncate cursor-pointer" @click="navigateBrowser(entry.path)">
              <FolderOpen class="h-3.5 w-3.5 shrink-0" />
              <span class="truncate">{{ entry.name }}</span>
            </button>
            <button
              type="button"
              class="text-[var(--yolk-accent-text)] font-medium shrink-0 cursor-pointer"
              @click="libForm.rootPath = entry.path; browseOpen = false"
            >
              Choisir
            </button>
          </li>
        </ul>
      </div>
    </YDialog>

    <!-- Physical Book Modal -->
    <YDialog v-model:open="physicalOpen" :title="t('libraries.physicalBook')" max-width-class="max-w-md">
      <form class="space-y-3 text-xs" @submit.prevent="createPhysical">
        <select v-model="physForm.libraryId" required class="yolk-input w-full rounded-lg px-2.5 py-2 text-sm">
          <option v-for="l in libraries" :key="l.id" :value="l.id">{{ l.name }}</option>
        </select>
        <input v-model="physForm.title" required placeholder="Titre" class="yolk-input w-full rounded-lg px-3 py-2 text-sm" />
        <input v-model="physForm.authors" placeholder="Auteur(s)" class="yolk-input w-full rounded-lg px-3 py-2 text-sm" />
        <div class="grid grid-cols-2 gap-2">
          <input v-model="physForm.isbn13" placeholder="ISBN-13" class="yolk-input rounded-lg px-3 py-2 font-mono text-xs" />
          <input v-model="physForm.publishedYear" placeholder="Année" class="yolk-input rounded-lg px-3 py-2 text-sm" />
        </div>
        <div class="flex justify-end gap-2">
          <YButton variant="secondary" type="button" @click="physicalOpen = false">{{ t('common.cancel') }}</YButton>
          <YButton type="submit">{{ t('common.create') }}</YButton>
        </div>
      </form>
    </YDialog>

    <!-- Bulk ISBN Import Modal -->
    <YDialog v-model:open="isbnOpen" :title="t('libraries.bulkIsbn')" max-width-class="max-w-lg">
      <form class="space-y-3 text-xs" @submit.prevent="submitBulkIsbn">
        <select v-model="isbnTargetLibraryId" required class="yolk-input w-full rounded-lg px-2.5 py-2 text-sm">
          <option v-for="l in libraries" :key="l.id" :value="l.id">{{ l.name }}</option>
        </select>
        <textarea
          v-model="isbnBatchText"
          rows="5"
          required
          placeholder="Collez un ISBN par ligne (ou séparés par virgules / CSV)…"
          class="yolk-input w-full rounded-lg px-3 py-2 font-mono text-xs"
        />
        <div v-if="isbnReport" class="rounded-lg bg-[var(--yolk-surface-subtle)] p-3 tabular-nums">
          Créés : {{ isbnReport.created }} · Doublons ignorés : {{ isbnReport.skippedDuplicates }} · Invalides : {{ isbnReport.invalidEntries.length }}
        </div>
        <div class="flex justify-end gap-2">
          <YButton variant="secondary" type="button" @click="isbnOpen = false">{{ t('common.close') }}</YButton>
          <YButton type="submit">Importer</YButton>
        </div>
      </form>
    </YDialog>

    <!-- Custom Provider Modal -->
    <YDialog v-model:open="providerOpen" :title="t('libraries.customProviders')" max-width-class="max-w-md">
      <form class="space-y-3 text-xs" @submit.prevent="createProvider">
        <input v-model="provForm.name" required placeholder="Nom du provider" class="yolk-input w-full rounded-lg px-3 py-2 text-sm" />
        <input v-model="provForm.baseUrl" required type="url" placeholder="https://provider.example/search" class="yolk-input w-full rounded-lg px-3 py-2 font-mono text-xs" />
        <input v-model="provForm.authHeader" placeholder="Authorization header (optionnel, chiffré AES-GCM)" class="yolk-input w-full rounded-lg px-3 py-2 font-mono text-xs" />
        <div class="flex justify-end gap-2">
          <YButton variant="secondary" type="button" @click="providerOpen = false">{{ t('common.cancel') }}</YButton>
          <YButton type="submit">{{ t('common.create') }}</YButton>
        </div>
      </form>
    </YDialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue';
import { RouterLink, useRoute } from 'vue-router';
import { useI18n } from 'vue-i18n';
import {
  LayoutGrid,
  Library,
  Table2,
  Filter,
  Search,
  Shuffle,
  Download,
  ArrowLeftRight,
  Lock,
  Trash2,
  X,
  BookOpen,
  CheckSquare,
} from 'lucide-vue-next';
import {
  createColumnHelper,
  FlexRender,
  tableFeatures,
  useTable,
} from '@tanstack/vue-table';
import { useVirtualizer } from '@tanstack/vue-virtual';
import YButton from '@/components/ui/YButton.vue';
import YBadge from '@/components/ui/YBadge.vue';
import WorkCard from '@/components/catalog/WorkCard.vue';
import { apiRequest, readCookie } from '@/api/client';
import { useLibraryStore } from '@/stores/library';
import { useToastStore } from '@/stores/toast';
import { ALL_READ_STATUSES, type CatalogFacets, type CursorPage, type ReadStatus, type WorkCardView } from '@/api/types';

type ViewMode = 'grid' | 'bookshelf' | 'table';

const { t } = useI18n();
const route = useRoute();
const libraryStore = useLibraryStore();
const toast = useToastStore();

const isUnshelved = computed(() => route.name === 'unshelved');
const currentLibraryId = computed(() => (route.name === 'library-catalog' ? String(route.params.id ?? '') : ''));
const currentLibraryName = computed(() => {
  if (isUnshelved.value) return t('catalog.unshelvedTitle');
  if (currentLibraryId.value) {
    return libraryStore.libraries.find((l) => l.id === currentLibraryId.value)?.name ?? t('catalog.title');
  }
  return t('catalog.title');
});

// Persisted view preferences
const viewMode = ref<ViewMode>((localStorage.getItem('yolk.catalog.view') as ViewMode) || 'grid');
const coverSize = ref<number>(Number(localStorage.getItem('yolk.catalog.coverSize') || 168));
const collapseSeries = ref<boolean>(localStorage.getItem('yolk.catalog.collapseSeries') === 'true');
const filtersOpen = ref<boolean>(true);

watch(viewMode, (v) => localStorage.setItem('yolk.catalog.view', v));
watch(coverSize, (v) => localStorage.setItem('yolk.catalog.coverSize', String(v)));
watch(collapseSeries, (v) => localStorage.setItem('yolk.catalog.collapseSeries', String(v)));

// Query filters
const searchQuery = ref('');
const formatFilter = ref('');
const languageFilter = ref('');
const mediaModeFilter = ref('');
const statusFilter = ref('');
const categoryFilter = ref('');
const excludeCategoryFilter = ref('');
const tagFilter = ref('');
const excludeTagFilter = ref('');
const missingFieldFilter = ref('');
const sortBy = ref('added_at');
const sortDir = ref<'asc' | 'desc'>('desc');
const randomSeed = ref(String(Date.now()));

const works = ref<WorkCardView[]>([]);
const totalCount = ref(0);
const nextCursor = ref<string | null>(null);
const hasMore = ref(false);
const loading = ref(false);
const facets = ref<CatalogFacets | null>(null);

// Multi-selection & Shift+Click range
const selectedIds = ref<Set<string>>(new Set());
const lastSelectedIdx = ref<number | null>(null);
const bulkStatus = ref<ReadStatus>('READ');
const bulkShelfId = ref('');

// Collapse series view helper (keeps first work per series in grid/bookshelf when enabled)
const displayedWorks = computed<WorkCardView[]>(() => {
  if (!collapseSeries.value) return works.value;
  const seenSeries = new Set<string>();
  return works.value.filter((w) => {
    if (!w.seriesId) return true;
    if (seenSeries.has(w.seriesId)) return false;
    seenSeries.add(w.seriesId);
    return true;
  });
});

// Bookshelf grouping (rows of 6)
const bookshelfRows = computed<WorkCardView[][]>(() => {
  const rows: WorkCardView[][] = [];
  const items = displayedWorks.value;
  for (let i = 0; i < items.length; i += 6) {
    rows.push(items.slice(i, i + 6));
  }
  return rows;
});

function buildQueryParams(cursor?: string | null): URLSearchParams {
  const p = new URLSearchParams();
  if (searchQuery.value.trim()) p.set('q', searchQuery.value.trim());
  if (currentLibraryId.value) p.set('libraryId', currentLibraryId.value);
  if (isUnshelved.value) p.set('unshelved', 'true');
  if (formatFilter.value) p.set('format', formatFilter.value);
  if (languageFilter.value) p.set('language', languageFilter.value);
  if (mediaModeFilter.value) p.set('mediaMode', mediaModeFilter.value);
  if (statusFilter.value) p.set('readStatus', statusFilter.value);
  if (categoryFilter.value) p.set('category', categoryFilter.value);
  if (excludeCategoryFilter.value) p.set('excludeCategory', excludeCategoryFilter.value);
  if (tagFilter.value) p.set('tag', tagFilter.value);
  if (excludeTagFilter.value) p.set('excludeTag', excludeTagFilter.value);
  if (missingFieldFilter.value) p.set('missingField', missingFieldFilter.value);
  p.set('sortBy', sortBy.value);
  p.set('sortDir', sortDir.value);
  if (sortBy.value === 'random') p.set('randomSeed', randomSeed.value);
  if (cursor) p.set('cursor', cursor);
  p.set('limit', '60');
  return p;
}

async function fetchWorks(append = false): Promise<void> {
  loading.value = true;
  try {
    const params = buildQueryParams(append ? nextCursor.value : null);
    const page = await apiRequest<CursorPage<WorkCardView>>(`/api/v1/works?${params.toString()}`);
    if (append) {
      works.value = [...works.value, ...page.items];
    } else {
      works.value = page.items;
      selectedIds.value = new Set();
      lastSelectedIdx.value = null;
    }
    totalCount.value = page.totalCount;
    nextCursor.value = page.nextCursor;
    hasMore.value = page.hasMore;
  } finally {
    loading.value = false;
  }
}

async function fetchFacets(): Promise<void> {
  const q = currentLibraryId.value ? `?libraryId=${encodeURIComponent(currentLibraryId.value)}` : '';
  facets.value = await apiRequest<CatalogFacets>(`/api/v1/works/facets${q}`).catch(() => null);
}

let searchTimer: ReturnType<typeof setTimeout> | null = null;
watch(searchQuery, () => {
  if (searchTimer) clearTimeout(searchTimer);
  searchTimer = setTimeout(() => void fetchWorks(false), 200);
});

watch(
  [
    currentLibraryId,
    isUnshelved,
    formatFilter,
    languageFilter,
    mediaModeFilter,
    statusFilter,
    categoryFilter,
    excludeCategoryFilter,
    tagFilter,
    excludeTagFilter,
    missingFieldFilter,
    sortBy,
    sortDir,
    randomSeed,
  ],
  () => {
    void fetchWorks(false);
    void fetchFacets();
  },
);

onMounted(() => {
  void fetchWorks(false);
  void fetchFacets();
});

function clearFilters(): void {
  searchQuery.value = '';
  formatFilter.value = '';
  languageFilter.value = '';
  mediaModeFilter.value = '';
  statusFilter.value = '';
  categoryFilter.value = '';
  excludeCategoryFilter.value = '';
  tagFilter.value = '';
  excludeTagFilter.value = '';
  missingFieldFilter.value = '';
}

function toggleSelect(idx: number, id: string, ev: MouseEvent): void {
  const next = new Set(selectedIds.value);
  if (ev.shiftKey && lastSelectedIdx.value !== null) {
    const start = Math.min(lastSelectedIdx.value, idx);
    const end = Math.max(lastSelectedIdx.value, idx);
    for (let i = start; i <= end; i++) {
      const w = displayedWorks.value[i];
      if (w) next.add(w.id);
    }
  } else if (next.has(id)) {
    next.delete(id);
  } else {
    next.add(id);
  }
  selectedIds.value = next;
  lastSelectedIdx.value = idx;
}

function selectAllVisible(): void {
  if (selectedIds.value.size === displayedWorks.value.length) {
    selectedIds.value = new Set();
  } else {
    selectedIds.value = new Set(displayedWorks.value.map((w) => w.id));
  }
}

async function runBulk(action: string, extra: Record<string, unknown> = {}): Promise<void> {
  const workIds = Array.from(selectedIds.value);
  if (workIds.length === 0) return;
  try {
    await apiRequest('/api/v1/works/bulk', {
      method: 'POST',
      body: { workIds, action, ...extra },
    });
    toast.push(t('common.saved'), 'success');
    selectedIds.value = new Set();
    await fetchWorks(false);
    await libraryStore.refreshAll();
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur action lot', 'danger');
  }
}

async function downloadBulkZip(): Promise<void> {
  const workIds = Array.from(selectedIds.value).slice(0, 40);
  if (workIds.length === 0) return;
  const headers: Record<string, string> = {
    'Content-Type': 'application/json',
    'X-Requested-With': 'yolk-ui',
  };
  const csrf = readCookie('yolk_csrf');
  if (csrf) headers['X-CSRF-Token'] = csrf;
  const res = await fetch('/api/v1/works/bulk/download-zip', {
    method: 'POST',
    credentials: 'include',
    headers,
    body: JSON.stringify({ workIds }),
  });
  if (!res.ok) {
    toast.push(`ZIP error HTTP ${res.status}`, 'danger');
    return;
  }
  const blob = await res.blob();
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = 'yolk-selection.zip';
  a.click();
  URL.revokeObjectURL(url);
}

// Inline edit inside Virtualized Table
const editingWorkId = ref<string | null>(null);
const editTitle = ref('');
const editYear = ref('');

function startInlineEdit(w: WorkCardView): void {
  editingWorkId.value = w.id;
  editTitle.value = w.title;
  editYear.value = w.publishedYear ? String(w.publishedYear) : '';
}

async function commitInlineEdit(w: WorkCardView): Promise<void> {
  const yearNum = editYear.value.trim() ? Number(editYear.value) : null;
  await apiRequest(`/api/v1/works/${w.id}`, {
    method: 'PATCH',
    body: {
      title: editTitle.value.trim() || w.title,
      publishedYear: Number.isFinite(yearNum) ? yearNum : null,
    },
  });
  editingWorkId.value = null;
  toast.push(t('common.saved'), 'success');
  await fetchWorks(false);
}

// TanStack Table v9 + Virtualizer
const features = tableFeatures({});
const columnHelper = createColumnHelper<typeof features, WorkCardView>();
const columns = columnHelper.columns([
  columnHelper.accessor('title', { header: 'Titre' }),
  columnHelper.accessor('authors', { header: 'Auteur(s)', cell: (info) => info.getValue().join(', ') || '—' }),
  columnHelper.accessor('seriesName', {
    header: 'Série',
    cell: (info) => {
      const row = info.row.original;
      return row.seriesName ? `${row.seriesName}${row.seriesPosition ? ` #${row.seriesPosition}` : ''}` : '—';
    },
  }),
  columnHelper.accessor('primaryFormat', { header: 'Format', cell: (info) => info.getValue() ?? '—' }),
  columnHelper.accessor('publishedYear', { header: 'Année', cell: (info) => info.getValue() ?? '—' }),
  columnHelper.accessor('readStatus', { header: 'Statut', cell: (info) => t(`status.${info.getValue()}`) }),
  columnHelper.accessor('progressPercent', { header: 'Prog.', cell: (info) => `${Math.round(info.getValue())}%` }),
]);

const table = useTable({
  features,
  data: displayedWorks,
  columns,
});

const tableScrollRef = ref<HTMLElement | null>(null);
const rowVirtualizer = useVirtualizer(
  computed(() => ({
    count: table.getRowModel().rows.length,
    getScrollElement: () => tableScrollRef.value,
    estimateSize: () => 44,
    overscan: 12,
  })),
);
</script>

<template>
  <div class="space-y-4">
    <!-- Top Header & Controls -->
    <div class="flex flex-wrap items-center justify-between gap-3">
      <div>
        <h1 class="text-2xl font-semibold tracking-tight">{{ currentLibraryName }}</h1>
        <p class="text-xs text-[var(--yolk-fg-muted)] tabular-nums">
          {{ t('catalog.totalWorks', { count: totalCount }) }}
        </p>
      </div>

      <div class="flex flex-wrap items-center gap-2">
        <!-- Search -->
        <div class="relative">
          <Search class="pointer-events-none absolute left-2.5 top-2 h-4 w-4 text-[var(--yolk-fg-muted)]" />
          <input
            v-model="searchQuery"
            type="search"
            :placeholder="t('catalog.searchPlaceholder')"
            class="yolk-input w-56 sm:w-64 rounded-lg py-1.5 pl-8 pr-3 text-sm"
          />
        </div>

        <!-- Sort -->
        <select v-model="sortBy" class="yolk-input rounded-lg px-2.5 py-1.5 text-sm">
          <option value="added_at">{{ t('catalog.sortBy.added_at') }}</option>
          <option value="title">{{ t('catalog.sortBy.title') }}</option>
          <option value="published_year">{{ t('catalog.sortBy.published_year') }}</option>
          <option value="random">{{ t('catalog.sortBy.random') }}</option>
        </select>

        <YButton
          v-if="sortBy === 'random'"
          variant="secondary"
          :title="t('catalog.reshuffle')"
          @click="randomSeed = String(Date.now())"
        >
          <Shuffle class="h-4 w-4" />
        </YButton>
        <YButton
          v-else
          variant="secondary"
          @click="sortDir = sortDir === 'asc' ? 'desc' : 'asc'"
        >
          {{ sortDir === 'asc' ? '↑' : '↓' }}
        </YButton>

        <!-- View Mode Switcher -->
        <div class="inline-flex rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-surface)] p-0.5">
          <button
            v-for="m in (['grid', 'bookshelf', 'table'] as ViewMode[])"
            :key="m"
            type="button"
            class="rounded-md px-2.5 py-1 text-xs font-medium flex items-center gap-1 cursor-pointer transition-colors"
            :style="viewMode === m ? { backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' } : undefined"
            @click="viewMode = m"
          >
            <LayoutGrid v-if="m === 'grid'" class="h-3.5 w-3.5" />
            <Library v-else-if="m === 'bookshelf'" class="h-3.5 w-3.5" />
            <Table2 v-else class="h-3.5 w-3.5" />
            <span class="hidden lg:inline">{{ t(`catalog.view${m.charAt(0).toUpperCase() + m.slice(1)}`) }}</span>
          </button>
        </div>

        <YButton variant="secondary" @click="filtersOpen = !filtersOpen">
          <Filter class="h-4 w-4" />
          <span class="hidden sm:inline">{{ t('catalog.filters') }}</span>
        </YButton>
      </div>
    </div>

    <!-- Secondary toolbar (Cover size, Collapse Series, Select All) -->
    <div class="flex flex-wrap items-center justify-between gap-3 rounded-xl yolk-surface px-3.5 py-2 text-xs">
      <div class="flex flex-wrap items-center gap-4">
        <label v-if="viewMode === 'grid'" class="flex items-center gap-2 text-[var(--yolk-fg-muted)]">
          <span>{{ t('catalog.coverSize') }}</span>
          <input v-model.number="coverSize" type="range" min="120" max="240" step="12" class="w-24 accent-[var(--yolk-accent)]" />
        </label>
        <label class="flex items-center gap-1.5 cursor-pointer text-[var(--yolk-fg-muted)]">
          <input v-model="collapseSeries" type="checkbox" class="rounded" />
          {{ t('catalog.collapseSeries') }}
        </label>
      </div>
      <button
        type="button"
        class="inline-flex items-center gap-1.5 text-[var(--yolk-fg-muted)] hover:text-[var(--yolk-fg)] cursor-pointer"
        @click="selectAllVisible"
      >
        <CheckSquare class="h-3.5 w-3.5" />
        {{ selectedIds.size === displayedWorks.length && displayedWorks.length > 0 ? 'Tout désélectionner' : 'Tout sélectionner' }}
      </button>
    </div>

    <!-- Main Content + Facets Sidebar -->
    <div class="flex flex-col lg:flex-row gap-5 items-start">
      <!-- Facets Sidebar -->
      <aside
        v-if="filtersOpen"
        class="w-full lg:w-60 shrink-0 rounded-xl yolk-surface p-4 space-y-4 text-xs"
      >
        <div class="flex items-center justify-between">
          <span class="font-semibold uppercase tracking-wider text-[11px] text-[var(--yolk-fg-muted)]">
            {{ t('catalog.filters') }}
          </span>
          <button type="button" class="text-[var(--yolk-accent-text)] hover:underline cursor-pointer" @click="clearFilters">
            {{ t('catalog.clearFilters') }}
          </button>
        </div>

        <div class="space-y-1">
          <label class="font-medium text-[var(--yolk-fg-muted)]">Statut</label>
          <select v-model="statusFilter" class="yolk-input w-full rounded-md px-2 py-1.5 text-xs">
            <option value="">Tous</option>
            <option v-for="s in ALL_READ_STATUSES" :key="s" :value="s">{{ t(`status.${s}`) }}</option>
          </select>
        </div>

        <div v-if="facets?.formats.length" class="space-y-1">
          <label class="font-medium text-[var(--yolk-fg-muted)]">Format</label>
          <div class="flex flex-wrap gap-1">
            <button
              v-for="b in facets.formats"
              :key="b.value"
              type="button"
              class="rounded-md border px-2 py-0.5 font-mono cursor-pointer tabular-nums"
              :style="
                formatFilter === b.value
                  ? { borderColor: 'var(--yolk-accent)', backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' }
                  : { borderColor: 'var(--yolk-border)' }
              "
              @click="formatFilter = formatFilter === b.value ? '' : b.value"
            >
              {{ b.value }} ({{ b.count }})
            </button>
          </div>
        </div>

        <div v-if="facets?.languages.length" class="space-y-1">
          <label class="font-medium text-[var(--yolk-fg-muted)]">Langue</label>
          <select v-model="languageFilter" class="yolk-input w-full rounded-md px-2 py-1.5 text-xs">
            <option value="">Toutes</option>
            <option v-for="b in facets.languages" :key="b.value" :value="b.value">{{ b.value }} ({{ b.count }})</option>
          </select>
        </div>

        <div v-if="facets?.categories.length" class="space-y-1">
          <label class="font-medium text-[var(--yolk-fg-muted)]">Catégorie (Inclure / Exclure)</label>
          <select v-model="categoryFilter" class="yolk-input w-full rounded-md px-2 py-1 text-xs">
            <option value="">Inclure…</option>
            <option v-for="b in facets.categories" :key="b.value" :value="b.value">{{ b.value }} ({{ b.count }})</option>
          </select>
          <select v-model="excludeCategoryFilter" class="yolk-input w-full rounded-md px-2 py-1 text-xs">
            <option value="">Exclure (NOT)…</option>
            <option v-for="b in facets.categories" :key="b.value" :value="b.value">¬ {{ b.value }}</option>
          </select>
        </div>

        <div v-if="facets?.tags.length" class="space-y-1">
          <label class="font-medium text-[var(--yolk-fg-muted)]">Tag (Inclure / Exclure)</label>
          <select v-model="tagFilter" class="yolk-input w-full rounded-md px-2 py-1 text-xs">
            <option value="">Inclure…</option>
            <option v-for="b in facets.tags" :key="b.value" :value="b.value">{{ b.value }} ({{ b.count }})</option>
          </select>
          <select v-model="excludeTagFilter" class="yolk-input w-full rounded-md px-2 py-1 text-xs">
            <option value="">Exclure (NOT)…</option>
            <option v-for="b in facets.tags" :key="b.value" :value="b.value">¬ {{ b.value }}</option>
          </select>
        </div>

        <div v-if="facets?.missingCounts" class="space-y-1 pt-2 border-t border-[var(--yolk-border)]">
          <label class="font-medium text-[var(--yolk-fg-muted)]">{{ t('catalog.missingAudit') }}</label>
          <div class="space-y-1">
            <button
              v-for="(cnt, key) in facets.missingCounts"
              :key="key"
              type="button"
              class="flex w-full items-center justify-between rounded px-2 py-1 text-left cursor-pointer hover:bg-[var(--yolk-surface-subtle)] tabular-nums"
              :style="missingFieldFilter === key ? { backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' } : undefined"
              @click="missingFieldFilter = missingFieldFilter === key ? '' : key"
            >
              <span class="capitalize">{{ key }}</span>
              <span class="font-mono text-[11px]">{{ cnt }}</span>
            </button>
          </div>
        </div>
      </aside>

      <!-- Works Viewport -->
      <div class="flex-1 min-w-0 space-y-4">
        <!-- Empty -->
        <div v-if="!loading && displayedWorks.length === 0" class="rounded-xl yolk-surface py-16 text-center text-sm text-[var(--yolk-fg-muted)]">
          {{ t('catalog.empty') }}
        </div>

        <!-- VIEW 1: Modern Grid -->
        <div
          v-else-if="viewMode === 'grid'"
          class="grid gap-4"
          :style="{ gridTemplateColumns: `repeat(auto-fill, minmax(${coverSize}px, 1fr))` }"
        >
          <WorkCard
            v-for="(work, idx) in displayedWorks"
            :key="work.id"
            :work="work"
            selectable
            :selected="selectedIds.has(work.id)"
            @toggle-select="toggleSelect(idx, work.id, $event)"
          />
        </div>

        <!-- VIEW 2: Visual Bookshelf -->
        <div v-else-if="viewMode === 'bookshelf'" class="space-y-8">
          <div v-for="(row, rIdx) in bookshelfRows" :key="rIdx" class="space-y-0">
            <div class="grid grid-cols-2 sm:grid-cols-3 md:grid-cols-6 gap-4 px-3 items-end">
              <WorkCard
                v-for="(work, cIdx) in row"
                :key="work.id"
                :work="work"
                compact
                selectable
                :selected="selectedIds.has(work.id)"
                @toggle-select="toggleSelect(rIdx * 6 + cIdx, work.id, $event)"
              />
            </div>
            <div
              class="h-3 rounded-b-lg border-t-2 border-[var(--yolk-border)] shadow-sm"
              style="background: linear-gradient(180deg, var(--yolk-surface-subtle) 0%, var(--yolk-border) 100%)"
              aria-hidden="true"
            />
          </div>
        </div>

        <!-- VIEW 3: Virtualized Power-User Table (@tanstack/vue-table + @tanstack/vue-virtual) -->
        <div v-else class="rounded-xl yolk-surface overflow-hidden">
          <div
            class="grid grid-cols-[36px_2fr_1.4fr_1.2fr_76px_76px_110px_68px_88px] items-center gap-2 border-b border-[var(--yolk-border)] bg-[var(--yolk-surface-subtle)] px-3 py-2 text-[11px] font-semibold uppercase tracking-wider text-[var(--yolk-fg-muted)]"
          >
            <span />
            <span v-for="header in table.getFlatHeaders()" :key="header.id">
              <FlexRender :render="header.column.columnDef.header" :props="header.getContext()" />
            </span>
            <span>Actions</span>
          </div>

          <div ref="tableScrollRef" class="max-h-[600px] overflow-y-auto relative">
            <div :style="{ height: `${rowVirtualizer.getTotalSize()}px`, position: 'relative' }">
              <div
                v-for="vRow in rowVirtualizer.getVirtualItems()"
                :key="String(vRow.key)"
                class="grid grid-cols-[36px_2fr_1.4fr_1.2fr_76px_76px_110px_68px_88px] items-center gap-2 border-b border-[var(--yolk-border)] px-3 text-xs hover:bg-[var(--yolk-surface-subtle)]/60"
                :style="{
                  position: 'absolute',
                  top: 0,
                  left: 0,
                  width: '100%',
                  height: `${vRow.size}px`,
                  transform: `translateY(${vRow.start}px)`,
                }"
              >
                <template v-for="row in [table.getRowModel().rows[vRow.index]!]" :key="row.id">
                  <input
                    type="checkbox"
                    :checked="selectedIds.has(row.original.id)"
                    class="rounded cursor-pointer"
                    @click="toggleSelect(vRow.index, row.original.id, $event)"
                  />

                  <!-- Inline editable Title -->
                  <div class="min-w-0 truncate">
                    <input
                      v-if="editingWorkId === row.original.id"
                      v-model="editTitle"
                      class="yolk-input w-full rounded px-1.5 py-0.5 text-xs"
                      @keyup.enter="commitInlineEdit(row.original)"
                    />
                    <RouterLink
                      v-else
                      :to="{ name: 'work-detail', params: { id: row.original.id } }"
                      class="font-medium hover:underline truncate block"
                    >
                      {{ row.original.title }}
                    </RouterLink>
                  </div>

                  <span class="truncate text-[var(--yolk-fg-muted)]">{{ row.original.authors.join(', ') || '—' }}</span>
                  <span class="truncate text-[var(--yolk-fg-muted)]">
                    {{ row.original.seriesName ? `${row.original.seriesName}${row.original.seriesPosition ? ` #${row.original.seriesPosition}` : ''}` : '—' }}
                  </span>
                  <span class="font-mono uppercase">{{ row.original.primaryFormat ?? '—' }}</span>

                  <div class="tabular-nums">
                    <input
                      v-if="editingWorkId === row.original.id"
                      v-model="editYear"
                      class="yolk-input w-16 rounded px-1.5 py-0.5 text-xs font-mono"
                      @keyup.enter="commitInlineEdit(row.original)"
                    />
                    <span v-else>{{ row.original.publishedYear ?? '—' }}</span>
                  </div>

                  <YBadge tone="neutral">{{ t(`status.${row.original.readStatus}`) }}</YBadge>
                  <span class="font-mono tabular-nums">{{ Math.round(row.original.progressPercent) }}%</span>

                  <div class="flex items-center gap-1.5">
                    <template v-if="editingWorkId === row.original.id">
                      <button type="button" class="text-[var(--yolk-accent-text)] font-medium cursor-pointer" @click="commitInlineEdit(row.original)">OK</button>
                      <button type="button" class="text-[var(--yolk-fg-muted)] cursor-pointer" @click="editingWorkId = null">×</button>
                    </template>
                    <template v-else>
                      <button type="button" class="text-[var(--yolk-fg-muted)] hover:text-[var(--yolk-fg)] cursor-pointer" @click="startInlineEdit(row.original)">Édit.</button>
                      <RouterLink
                        v-if="row.original.primaryFileId"
                        :to="libraryStore.readerRouteFor(row.original.primaryFormat, row.original.primaryFileId, row.original.id)"
                        class="text-[var(--yolk-accent-text)]"
                        title="Lire"
                      >
                        <BookOpen class="h-3.5 w-3.5" />
                      </RouterLink>
                    </template>
                  </div>
                </template>
              </div>
            </div>
          </div>
        </div>

        <!-- Load More Keyset Cursor -->
        <div v-if="hasMore" class="flex justify-center pt-2">
          <YButton variant="secondary" :disabled="loading" @click="fetchWorks(true)">
            {{ loading ? t('common.loading') : t('catalog.loadMore') }}
          </YButton>
        </div>
      </div>
    </div>

    <!-- Floating Bulk Actions Bar -->
    <div
      v-if="selectedIds.size > 0"
      class="fixed bottom-12 left-1/2 z-40 -translate-x-1/2 flex flex-wrap items-center gap-2 rounded-2xl border border-[var(--yolk-border)] bg-[var(--yolk-surface)] px-4 py-2.5 shadow-xl text-xs"
    >
      <span class="font-semibold tabular-nums">{{ t('catalog.bulkSelected', { count: selectedIds.size }) }}</span>

      <select v-model="bulkStatus" class="yolk-input rounded-md px-2 py-1 text-xs">
        <option v-for="s in ALL_READ_STATUSES" :key="s" :value="s">{{ t(`status.${s}`) }}</option>
      </select>
      <YButton variant="secondary" @click="runBulk('SET_STATUS', { readStatus: bulkStatus })">Statut</YButton>

      <template v-if="libraryStore.shelves.length">
        <select v-model="bulkShelfId" class="yolk-input rounded-md px-2 py-1 text-xs">
          <option value="">Étagère…</option>
          <option v-for="s in libraryStore.shelves" :key="s.id" :value="s.id">{{ s.name }}</option>
        </select>
        <YButton v-if="bulkShelfId" variant="secondary" @click="runBulk('ADD_TO_SHELF', { shelfId: bulkShelfId })">+ Étagère</YButton>
      </template>

      <YButton variant="secondary" @click="runBulk('SWAP_AUTHOR_TITLE')">
        <ArrowLeftRight class="h-3.5 w-3.5" />
        {{ t('catalog.bulkSwap') }}
      </YButton>
      <YButton variant="secondary" @click="runBulk('LOCK_FIELDS', { fields: ['title', 'authors', 'description'] })">
        <Lock class="h-3.5 w-3.5" />
        {{ t('catalog.bulkLock') }}
      </YButton>
      <YButton variant="secondary" @click="downloadBulkZip">
        <Download class="h-3.5 w-3.5" />
        {{ t('catalog.bulkZip') }}
      </YButton>
      <YButton variant="danger" @click="runBulk('DELETE_SOFT')">
        <Trash2 class="h-3.5 w-3.5" />
      </YButton>
      <button type="button" class="p-1 text-[var(--yolk-fg-muted)] cursor-pointer" @click="selectedIds = new Set()">
        <X class="h-4 w-4" />
      </button>
    </div>
  </div>
</template>

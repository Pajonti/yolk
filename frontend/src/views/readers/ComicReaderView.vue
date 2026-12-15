<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { useI18n } from 'vue-i18n';
import {
  ArrowLeft,
  ChevronLeft,
  ChevronRight,
  Columns2,
  RotateCw,
  FlipHorizontal2,
  FlipVertical2,
  ZoomIn,
  Play,
  Pause,
  Info,
  Download,
  Bookmark,
  SkipForward,
  SkipBack,
} from 'lucide-vue-next';
import { apiRequest } from '@/api/client';
import { useToastStore } from '@/stores/toast';
import {
  backdropColor,
  buildComicSpreads,
  findSpreadIndexForPage,
  type ComicBackdrop,
  type ComicFitMode,
  type ComicScrollMode,
} from '@/readers/comicLayout';
import type { ComicManifestResponse, WorkProgressView } from '@/api/types';

const { t } = useI18n();
const route = useRoute();
const router = useRouter();
const toast = useToastStore();

const fileId = computed(() => String(route.params.fileId ?? ''));
const manifest = ref<ComicManifestResponse | null>(null);
const loading = ref(true);

const fitMode = ref<ComicFitMode>('FIT_PAGE');
const scrollMode = ref<ComicScrollMode>('PAGINATED');
const doublePage = ref(false);
const rtl = ref(false);
const rotationDeg = ref(0);
const flipH = ref(false);
const flipV = ref(false);
const backdrop = ref<ComicBackdrop>('black');
const infoOpen = ref(false);

// Magnifier Loupe (M)
const loupeActive = ref(false);
const loupePos = ref({ x: 0, y: 0, imgSrc: '', bgX: 50, bgY: 50, visible: false });

// Slideshow (P)
const slideshowActive = ref(false);
const slideshowIntervalSec = ref(5);
let slideshowTimer: ReturnType<typeof setInterval> | null = null;

const currentSpreadIdx = ref(0);
let sessionStart = Date.now();

const spreads = computed(() =>
  manifest.value ? buildComicSpreads(manifest.value.pages, doublePage.value, rtl.value, true) : [],
);

const currentSpread = computed(() => spreads.value[currentSpreadIdx.value] ?? null);
const currentPageIndex = computed(() => currentSpread.value?.pages[0]?.index ?? 0);

function pageUrl(idx: number): string {
  return `/api/v1/reader/cbx/${encodeURIComponent(fileId.value)}/page/${idx}`;
}

function pageTransformStyle(): Record<string, string> {
  const parts: string[] = [];
  if (rotationDeg.value !== 0) parts.push(`rotate(${rotationDeg.value}deg)`);
  if (flipH.value) parts.push('scaleX(-1)');
  if (flipV.value) parts.push('scaleY(-1)');
  return parts.length ? { transform: parts.join(' ') } : {};
}

const fitClass = computed(() => {
  switch (fitMode.value) {
    case 'FIT_WIDTH':
      return 'w-full h-auto max-w-5xl';
    case 'FIT_HEIGHT':
      return 'h-[calc(100vh-96px)] w-auto';
    case 'ACTUAL_SIZE':
      return 'max-w-none';
    default:
      return 'max-h-[calc(100vh-96px)] max-w-full object-contain';
  }
});

async function loadComic(): Promise<void> {
  loading.value = true;
  try {
    const m = await apiRequest<ComicManifestResponse>(`/api/v1/reader/cbx/${fileId.value}/manifest`);
    manifest.value = m;
    rtl.value = m.manga || m.readingDirection === 'RTL';

    const prog = await apiRequest<WorkProgressView>(`/api/v1/works/${m.workId}/progress`).catch(() => null);
    const startPage = Number(
      route.query.page ?? prog?.files.find((f) => f.mediaFileId === fileId.value)?.positionData ?? 0,
    );
    const sp = buildComicSpreads(m.pages, doublePage.value, rtl.value, true);
    currentSpreadIdx.value = findSpreadIndexForPage(sp, Number.isFinite(startPage) ? startPage : 0);
  } finally {
    loading.value = false;
  }
}

watch(fileId, () => void loadComic());

watch(currentSpreadIdx, () => {
  if (!manifest.value || manifest.value.pageCount <= 0) return;
  const pageNum = currentPageIndex.value + 1;
  const pct = Math.round((pageNum / manifest.value.pageCount) * 1000) / 10;
  const elapsed = Math.max(0, Math.round((Date.now() - sessionStart) / 1000));
  sessionStart = Date.now();
  void apiRequest(`/api/v1/files/${fileId.value}/progress`, {
    method: 'PUT',
    body: {
      positionData: String(currentPageIndex.value),
      progressPercent: pct,
      sessionDurationSeconds: elapsed >= 5 ? elapsed : 0,
      deviceName: 'Yolk Comic Canvas',
    },
  }).catch(() => {});
});

watch(slideshowActive, (active) => {
  if (slideshowTimer) clearInterval(slideshowTimer);
  slideshowTimer = null;
  if (active) {
    slideshowTimer = setInterval(() => {
      if (currentSpreadIdx.value + 1 < spreads.value.length) {
        currentSpreadIdx.value++;
      } else {
        slideshowActive.value = false;
      }
    }, slideshowIntervalSec.value * 1000);
  }
});

function nextSpread(): void {
  if (currentSpreadIdx.value + 1 < spreads.value.length) currentSpreadIdx.value++;
}

function prevSpread(): void {
  if (currentSpreadIdx.value > 0) currentSpreadIdx.value--;
}

function onArrow(dir: 'left' | 'right'): void {
  if (rtl.value) {
    if (dir === 'left') nextSpread();
    else prevSpread();
  } else {
    if (dir === 'right') nextSpread();
    else prevSpread();
  }
}

function onImageMouseMove(ev: MouseEvent, idx: number): void {
  if (!loupeActive.value) return;
  const img = ev.currentTarget as HTMLImageElement;
  const rect = img.getBoundingClientRect();
  const bgX = ((ev.clientX - rect.left) / rect.width) * 100;
  const bgY = ((ev.clientY - rect.top) / rect.height) * 100;
  loupePos.value = { x: ev.clientX, y: ev.clientY, imgSrc: pageUrl(idx), bgX, bgY, visible: true };
}

async function bookmarkCurrentPage(): Promise<void> {
  if (!manifest.value) return;
  const note = window.prompt(`Note pour la page ${currentPageIndex.value + 1} (optionnel) :`, '') ?? '';
  await apiRequest('/api/v1/notebook', {
    method: 'POST',
    body: {
      workId: manifest.value.workId,
      mediaFileId: fileId.value,
      entryType: note ? 'NOTE' : 'BOOKMARK',
      anchorType: 'PAGE',
      anchorValue: String(currentPageIndex.value),
      noteContent: note || null,
      chapterTitle: `Page ${currentPageIndex.value + 1}`,
    },
  });
  toast.push(`Page ${currentPageIndex.value + 1} ajoutée au Carnet`, 'success');
}

function onKeyDown(e: KeyboardEvent): void {
  if ((e.target as HTMLElement)?.tagName === 'INPUT') return;
  if (e.key === 'ArrowRight') onArrow('right');
  else if (e.key === 'ArrowLeft') onArrow('left');
  else if (e.key.toLowerCase() === 'd') rtl.value = !rtl.value;
  else if (e.key.toLowerCase() === 'r') rotationDeg.value = (rotationDeg.value + 90) % 360;
  else if (e.key.toLowerCase() === 'm') loupeActive.value = !loupeActive.value;
  else if (e.key.toLowerCase() === 'p') slideshowActive.value = !slideshowActive.value;
}

onMounted(() => {
  window.addEventListener('keydown', onKeyDown);
  void loadComic();
});

onUnmounted(() => {
  window.removeEventListener('keydown', onKeyDown);
  if (slideshowTimer) clearInterval(slideshowTimer);
});
</script>

<template>
  <div
    class="fixed inset-0 flex flex-col overflow-hidden"
    :style="{ backgroundColor: backdropColor(backdrop), color: backdrop === 'white' ? '#1A1916' : '#F4F3EF' }"
  >
    <!-- Top Controls -->
    <header class="flex h-12 shrink-0 items-center justify-between gap-2 border-b border-white/10 bg-black/75 text-white px-3 text-xs">
      <div class="flex items-center gap-2 min-w-0">
        <button
          type="button"
          class="inline-flex items-center gap-1 rounded px-2 py-1 hover:bg-white/10 cursor-pointer"
          @click="manifest ? router.push({ name: 'work-detail', params: { id: manifest.workId } }) : router.back()"
        >
          <ArrowLeft class="h-4 w-4" />
          {{ t('reader.back') }}
        </button>
        <span class="truncate font-semibold text-sm">{{ manifest?.title ?? 'Lecteur BD / Manga' }}</span>
      </div>

      <div class="flex flex-wrap items-center gap-1">
        <select v-model="scrollMode" class="rounded bg-white/10 px-2 py-1 text-xs">
          <option value="PAGINATED" class="text-black">Paginé</option>
          <option value="INFINITE" class="text-black">Continu</option>
          <option value="LONG_STRIP" class="text-black">Webtoon (Long Strip)</option>
        </select>
        <select v-model="fitMode" class="rounded bg-white/10 px-2 py-1 text-xs">
          <option value="FIT_PAGE" class="text-black">Page entière</option>
          <option value="FIT_WIDTH" class="text-black">Largeur</option>
          <option value="FIT_HEIGHT" class="text-black">Hauteur</option>
          <option value="ACTUAL_SIZE" class="text-black">100%</option>
        </select>
        <button
          type="button"
          class="rounded px-2 py-1 cursor-pointer"
          :class="doublePage ? 'bg-emerald-700' : 'hover:bg-white/10'"
          title="Double page"
          @click="doublePage = !doublePage"
        >
          <Columns2 class="h-4 w-4" />
        </button>
        <button
          type="button"
          class="rounded px-2 py-1 font-mono cursor-pointer"
          :class="rtl ? 'bg-emerald-700' : 'hover:bg-white/10'"
          :title="t('reader.mangaRtl')"
          @click="rtl = !rtl"
        >
          {{ rtl ? 'RTL' : 'LTR' }}
        </button>
        <button type="button" class="rounded p-1.5 hover:bg-white/10 cursor-pointer" title="Pivoter 90° (R)" @click="rotationDeg = (rotationDeg + 90) % 360">
          <RotateCw class="h-4 w-4" />
        </button>
        <button type="button" class="rounded p-1.5 hover:bg-white/10 cursor-pointer" title="Miroir H" @click="flipH = !flipH">
          <FlipHorizontal2 class="h-4 w-4" />
        </button>
        <button type="button" class="rounded p-1.5 hover:bg-white/10 cursor-pointer" title="Miroir V" @click="flipV = !flipV">
          <FlipVertical2 class="h-4 w-4" />
        </button>
        <button
          type="button"
          class="rounded p-1.5 cursor-pointer"
          :class="loupeActive ? 'bg-emerald-700' : 'hover:bg-white/10'"
          :title="`${t('reader.loupe')} (M)`"
          @click="loupeActive = !loupeActive"
        >
          <ZoomIn class="h-4 w-4" />
        </button>
        <button
          type="button"
          class="rounded p-1.5 cursor-pointer"
          :class="slideshowActive ? 'bg-emerald-700' : 'hover:bg-white/10'"
          :title="`${t('reader.slideshow')} (P)`"
          @click="slideshowActive = !slideshowActive"
        >
          <Pause v-if="slideshowActive" class="h-4 w-4" />
          <Play v-else class="h-4 w-4" />
        </button>
        <select v-model="backdrop" class="rounded bg-white/10 px-1.5 py-1 text-xs">
          <option value="black" class="text-black">Noir</option>
          <option value="gray" class="text-black">Gris</option>
          <option value="white" class="text-black">Blanc</option>
        </select>
        <button type="button" class="rounded p-1.5 hover:bg-white/10 cursor-pointer" title="Marque-page" @click="bookmarkCurrentPage">
          <Bookmark class="h-4 w-4" />
        </button>
        <a
          v-if="manifest"
          :href="pageUrl(currentPageIndex)"
          :download="`page-${currentPageIndex + 1}.png`"
          class="rounded p-1.5 hover:bg-white/10"
          title="Télécharger cette page"
        >
          <Download class="h-4 w-4" />
        </a>
        <button type="button" class="rounded p-1.5 hover:bg-white/10 cursor-pointer" title="ComicInfo.xml" @click="infoOpen = !infoOpen">
          <Info class="h-4 w-4" />
        </button>
      </div>
    </header>

    <!-- Main Comic Stage -->
    <div class="relative flex flex-1 min-h-0">
      <!-- Paginated Mode -->
      <div
        v-if="scrollMode === 'PAGINATED'"
        class="relative flex-1 flex items-center justify-center overflow-auto select-none"
      >
        <button type="button" class="absolute left-2 z-10 rounded-full bg-black/50 p-2 text-white hover:bg-black/80 cursor-pointer" @click="onArrow('left')">
          <ChevronLeft class="h-6 w-6" />
        </button>

        <div v-if="loading" class="text-sm opacity-70">{{ t('common.loading') }}</div>
        <div v-else-if="currentSpread" class="flex items-center justify-center gap-1 p-2">
          <img
            v-for="p in currentSpread.pages"
            :key="p.index"
            :src="pageUrl(p.index)"
            :width="p.width || undefined"
            :height="p.height || undefined"
            :alt="`Page ${p.index + 1}`"
            :class="fitClass"
            :style="pageTransformStyle()"
            class="transition-transform"
            @mousemove="onImageMouseMove($event, p.index)"
            @mouseleave="loupePos.visible = false"
          />
        </div>

        <button type="button" class="absolute right-2 z-10 rounded-full bg-black/50 p-2 text-white hover:bg-black/80 cursor-pointer" @click="onArrow('right')">
          <ChevronRight class="h-6 w-6" />
        </button>
      </div>

      <!-- Infinite / Long Strip Webtoon Mode -->
      <div v-else class="flex-1 overflow-y-auto flex flex-col items-center" :class="scrollMode === 'LONG_STRIP' ? 'gap-0' : 'gap-4 py-4'">
        <img
          v-for="p in manifest?.pages ?? []"
          :key="p.index"
          :src="pageUrl(p.index)"
          :width="p.width || undefined"
          :height="p.height || undefined"
          :alt="`Page ${p.index + 1}`"
          loading="lazy"
          class="max-w-4xl w-full h-auto"
          :style="pageTransformStyle()"
          @mousemove="onImageMouseMove($event, p.index)"
          @mouseleave="loupePos.visible = false"
        />
      </div>

      <!-- ComicInfo.xml Inspector -->
      <aside v-if="infoOpen && manifest" class="w-72 shrink-0 overflow-y-auto border-l border-white/10 bg-[#181A1F] text-white p-4 space-y-2 text-xs">
        <h2 class="text-sm font-semibold">ComicInfo.xml</h2>
        <dl class="space-y-1.5">
          <div v-for="(val, key) in manifest.comicInfo" :key="String(key)">
            <dt class="opacity-60">{{ key }}</dt>
            <dd class="font-medium">{{ String(val) }}</dd>
          </div>
          <div v-if="Object.keys(manifest.comicInfo).length === 0" class="opacity-60">Aucune métadonnée ComicInfo.xml embarquée.</div>
        </dl>
      </aside>

      <!-- Interactive Magnifier Loupe -->
      <div
        v-if="loupeActive && loupePos.visible"
        class="pointer-events-none fixed z-50 h-44 w-44 rounded-full border-2 border-emerald-400 shadow-2xl"
        :style="{
          left: `${loupePos.x - 88}px`,
          top: `${loupePos.y - 88}px`,
          backgroundImage: `url(${loupePos.imgSrc})`,
          backgroundSize: '250%',
          backgroundPosition: `${loupePos.bgX}% ${loupePos.bgY}%`,
          backgroundRepeat: 'no-repeat',
        }"
      />
    </div>

    <!-- Bottom Scrubber & Series Prev/Next Jump -->
    <footer class="flex h-11 shrink-0 items-center gap-3 border-t border-white/10 bg-black/75 text-white px-4 text-xs tabular-nums">
      <button
        v-if="manifest?.prevVolume?.fileId"
        type="button"
        class="inline-flex items-center gap-1 rounded bg-white/10 px-2 py-1 hover:bg-white/20 cursor-pointer"
        @click="router.push({ name: 'reader-comic', params: { fileId: manifest.prevVolume!.fileId! } })"
      >
        <SkipBack class="h-3.5 w-3.5" />
        Tome préc.
      </button>

      <input
        v-model.number="currentSpreadIdx"
        type="range"
        min="0"
        :max="Math.max(0, spreads.length - 1)"
        class="flex-1 accent-emerald-500"
      />
      <span class="font-mono">{{ currentPageIndex + 1 }} / {{ manifest?.pageCount ?? 0 }}</span>

      <button
        v-if="manifest?.nextVolume?.fileId"
        type="button"
        class="inline-flex items-center gap-1 rounded bg-white/10 px-2 py-1 hover:bg-white/20 cursor-pointer"
        @click="router.push({ name: 'reader-comic', params: { fileId: manifest.nextVolume!.fileId! } })"
      >
        Tome suiv.
        <SkipForward class="h-3.5 w-3.5" />
      </button>
    </footer>
  </div>
</template>

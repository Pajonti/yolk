<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue';
import { useRoute } from 'vue-router';
import { useI18n } from 'vue-i18n';
import {
  ArrowLeft,
  ChevronLeft,
  ChevronRight,
  ZoomIn,
  ZoomOut,
  RotateCw,
  Moon,
  Sun,
  BookOpen,
  FileText,
  Bookmark,
  Save,
  Search,
  Lock,
} from 'lucide-vue-next';
import { init as initPdfium, type WrappedPdfiumModule } from '@embedpdf/pdfium';
import pdfiumWasmUrl from '@embedpdf/pdfium/pdfium.wasm?url';
import { apiRequest, readCookie } from '@/api/client';
import { useAuthStore } from '@/stores/auth';
import { useToastStore } from '@/stores/toast';
import type { NotebookEntryView, WorkProgressView } from '@/api/types';

const { t } = useI18n();
const route = useRoute();
const auth = useAuthStore();
const toast = useToastStore();

const fileId = computed(() => String(route.query.fileId ?? ''));
const workId = computed(() => String(route.query.workId ?? ''));

const mode = ref<'book' | 'document'>('book');
const spreadMode = ref<'none' | 'odd' | 'even'>('none');
const darkInvert = ref(false);
const zoom = ref(1.25);
const rotationSteps = ref(0); // 0,1,2,3 -> 0,90,180,270 deg
const currentPage = ref(1);
const pageCount = ref(0);
const loading = ref(true);
const loadError = ref('');
const passwordNeeded = ref(false);
const passwordInput = ref('');

const searchQuery = ref('');
const searchHits = ref<Array<{ page: number; snippet: string }>>([]);
const showSearch = ref(false);
const savingPdf = ref(false);
const annotations = ref<NotebookEntryView[]>([]);

const leftCanvas = ref<HTMLCanvasElement | null>(null);
const rightCanvas = ref<HTMLCanvasElement | null>(null);

let pdfiumMod: WrappedPdfiumModule | null = null;
let docPtr = 0;
let dataPtr = 0;
let rawPdfBytes: Uint8Array | null = null;
let sessionStart = Date.now();

function heapU8(m: WrappedPdfiumModule): Uint8Array {
  return (m.pdfium as unknown as { HEAPU8: Uint8Array }).HEAPU8;
}

const visiblePages = computed<number[]>(() => {
  if (pageCount.value <= 0) return [];
  const p = Math.min(Math.max(1, currentPage.value), pageCount.value);
  if (spreadMode.value === 'none') return [p];
  if (spreadMode.value === 'odd' && p === 1) return [1];
  const pairStart = spreadMode.value === 'odd' ? (p % 2 === 0 ? p : p - 1) : (p % 2 === 1 ? p : p - 1);
  return pairStart + 1 <= pageCount.value ? [pairStart, pairStart + 1] : [pairStart];
});

function renderPageToCanvas(pageNumber: number, canvas: HTMLCanvasElement | null): void {
  if (!pdfiumMod || !docPtr || !canvas || pageNumber < 1 || pageNumber > pageCount.value) return;
  const pagePtr = pdfiumMod.FPDF_LoadPage(docPtr, pageNumber - 1);
  if (!pagePtr) return;
  try {
    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    const rot = rotationSteps.value % 4;
    const rawW = pdfiumMod.FPDF_GetPageWidthF(pagePtr);
    const rawH = pdfiumMod.FPDF_GetPageHeightF(pagePtr);
    const swapped = rot === 1 || rot === 3;
    const cssW = Math.max(1, Math.round((swapped ? rawH : rawW) * zoom.value));
    const cssH = Math.max(1, Math.round((swapped ? rawW : rawH) * zoom.value));
    const pxW = Math.round(cssW * dpr);
    const pxH = Math.round(cssH * dpr);

    canvas.width = pxW;
    canvas.height = pxH;
    canvas.style.width = `${cssW}px`;
    canvas.style.height = `${cssH}px`;

    const bufSize = pxW * pxH * 4;
    const bufPtr = pdfiumMod.pdfium.wasmExports.malloc(bufSize);
    const bmp = pdfiumMod.FPDFBitmap_CreateEx(pxW, pxH, 4 /* BGRA */, bufPtr, pxW * 4);
    try {
      pdfiumMod.FPDFBitmap_FillRect(bmp, 0, 0, pxW, pxH, 0xffffffff);
      pdfiumMod.FPDF_RenderPageBitmap(bmp, pagePtr, 0, 0, pxW, pxH, rot, 0x01 /* ANNOT */);

      const heap = new Uint8Array(heapU8(pdfiumMod).buffer, bufPtr, bufSize);
      const rgba = new Uint8ClampedArray(bufSize);
      for (let i = 0; i < bufSize; i += 4) {
        rgba[i] = heap[i + 2]!;
        rgba[i + 1] = heap[i + 1]!;
        rgba[i + 2] = heap[i]!;
        rgba[i + 3] = heap[i + 3]!;
      }
      const ctx = canvas.getContext('2d');
      ctx?.putImageData(new ImageData(rgba, pxW, pxH), 0, 0);
    } finally {
      pdfiumMod.FPDFBitmap_Destroy(bmp);
      pdfiumMod.pdfium.wasmExports.free(bufPtr);
    }
  } finally {
    pdfiumMod.FPDF_ClosePage(pagePtr);
  }
}

function renderActiveView(): void {
  const pages = visiblePages.value;
  if (pages[0]) renderPageToCanvas(pages[0], leftCanvas.value);
  if (pages[1]) renderPageToCanvas(pages[1], rightCanvas.value);
}

watch([visiblePages, zoom, rotationSteps], () => {
  requestAnimationFrame(() => renderActiveView());
  void syncProgress();
});

async function syncProgress(): Promise<void> {
  if (!fileId.value || pageCount.value <= 0) return;
  const pct = Math.round((currentPage.value / pageCount.value) * 1000) / 10;
  const elapsed = Math.max(0, Math.round((Date.now() - sessionStart) / 1000));
  sessionStart = Date.now();
  await apiRequest(`/api/v1/files/${fileId.value}/progress`, {
    method: 'PUT',
    body: {
      positionData: String(currentPage.value),
      progressPercent: pct,
      sessionDurationSeconds: elapsed >= 5 ? elapsed : 0,
      deviceName: 'Yolk PDFium WASM',
    },
  }).catch(() => {});
}

function openDocument(password = ''): boolean {
  if (!pdfiumMod || !rawPdfBytes) return false;
  if (docPtr) {
    pdfiumMod.FPDF_CloseDocument(docPtr);
    docPtr = 0;
  }
  if (!dataPtr) {
    dataPtr = pdfiumMod.pdfium.wasmExports.malloc(rawPdfBytes.length);
    heapU8(pdfiumMod).set(rawPdfBytes, dataPtr);
  }
  docPtr = pdfiumMod.FPDF_LoadMemDocument(dataPtr, rawPdfBytes.length, password);
  if (!docPtr) {
    passwordNeeded.value = true;
    return false;
  }
  passwordNeeded.value = false;
  pageCount.value = pdfiumMod.FPDF_GetPageCount(docPtr);
  requestAnimationFrame(() => renderActiveView());
  return true;
}

async function initReader(): Promise<void> {
  loading.value = true;
  loadError.value = '';
  try {
    const [wasmMod, pdfRes, progRes] = await Promise.all([
      initPdfium({ locateFile: () => pdfiumWasmUrl }),
      fetch(`/api/v1/reader/pdf/${encodeURIComponent(fileId.value)}`, { credentials: 'include' }),
      workId.value ? apiRequest<WorkProgressView>(`/api/v1/works/${workId.value}/progress`).catch(() => null) : Promise.resolve(null),
    ]);
    if (!pdfRes.ok) throw new Error(`HTTP ${pdfRes.status}`);
    rawPdfBytes = new Uint8Array(await pdfRes.arrayBuffer());

    pdfiumMod = wasmMod;
    pdfiumMod.PDFiumExt_Init();

    const savedPage = Number(route.query.anchor || progRes?.files.find((f) => f.mediaFileId === fileId.value)?.positionData || 1);
    currentPage.value = Number.isFinite(savedPage) && savedPage >= 1 ? savedPage : 1;

    openDocument('');

    if (workId.value) {
      annotations.value = await apiRequest<NotebookEntryView[]>(
        `/api/v1/notebook?workId=${encodeURIComponent(workId.value)}&entryType=PDF_ANNOTATION`,
      ).catch(() => []);
    }
  } catch (err) {
    loadError.value = err instanceof Error ? err.message : 'Erreur chargement PDFium WASM';
  } finally {
    loading.value = false;
  }
}

function runPdfTextSearch(): void {
  if (!pdfiumMod || !docPtr || !searchQuery.value.trim()) return;
  const needle = searchQuery.value.trim().toLowerCase();
  const hits: Array<{ page: number; snippet: string }> = [];
  for (let i = 0; i < pageCount.value && hits.length < 40; i++) {
    const pagePtr = pdfiumMod.FPDF_LoadPage(docPtr, i);
    if (!pagePtr) continue;
    const textPage = pdfiumMod.FPDFText_LoadPage(pagePtr);
    try {
      const count = pdfiumMod.FPDFText_CountChars(textPage);
      if (count > 0) {
        const buf = pdfiumMod.pdfium.wasmExports.malloc((count + 1) * 2);
        try {
          pdfiumMod.FPDFText_GetText(textPage, 0, count, buf);
          const text = pdfiumMod.pdfium.UTF16ToString(buf);
          const idx = text.toLowerCase().indexOf(needle);
          if (idx >= 0) {
            hits.push({
              page: i + 1,
              snippet: text.slice(Math.max(0, idx - 35), Math.min(text.length, idx + needle.length + 45)).replace(/\s+/g, ' '),
            });
          }
        } finally {
          pdfiumMod.pdfium.wasmExports.free(buf);
        }
      }
    } finally {
      pdfiumMod.FPDFText_ClosePage(textPage);
      pdfiumMod.FPDF_ClosePage(pagePtr);
    }
  }
  searchHits.value = hits;
}

async function addPageAnnotation(): Promise<void> {
  if (!workId.value) return;
  const note = window.prompt(`Note sur la page ${currentPage.value} :`);
  if (!note) return;
  const created = await apiRequest<NotebookEntryView>('/api/v1/notebook', {
    method: 'POST',
    body: {
      workId: workId.value,
      mediaFileId: fileId.value,
      entryType: 'PDF_ANNOTATION',
      anchorType: 'PDF_JSON',
      anchorValue: JSON.stringify({ page: currentPage.value }),
      noteContent: note,
      chapterTitle: `Page ${currentPage.value}`,
      color: 'amber',
    },
  });
  annotations.value = [created, ...annotations.value];
  toast.push('Annotation enregistrée dans le Carnet', 'success');
}

async function saveAnnotatedPdfToServer(): Promise<void> {
  if (!pdfiumMod || !docPtr) return;
  savingPdf.value = true;
  try {
    const writer = pdfiumMod.PDFiumExt_OpenFileWriter();
    try {
      const ok = pdfiumMod.PDFiumExt_SaveAsCopy(docPtr, writer);
      if (!ok) throw new Error('PDFium save failed');
      const size = pdfiumMod.PDFiumExt_GetFileWriterSize(writer);
      const outPtr = pdfiumMod.pdfium.wasmExports.malloc(size);
      let bytes: Uint8Array;
      try {
        pdfiumMod.PDFiumExt_GetFileWriterData(writer, outPtr, size);
        bytes = new Uint8Array(heapU8(pdfiumMod).slice(outPtr, outPtr + size));
      } finally {
        pdfiumMod.pdfium.wasmExports.free(outPtr);
      }
      const headers: Record<string, string> = {
        'Content-Type': 'application/pdf',
        'X-Requested-With': 'yolk-ui',
      };
      const csrf = readCookie('yolk_csrf');
      if (csrf) headers['X-CSRF-Token'] = csrf;
      const res = await fetch(`/api/v1/reader/pdf/${encodeURIComponent(fileId.value)}`, {
        method: 'PUT',
        credentials: 'include',
        headers,
        body: bytes as unknown as BodyInit,
      });
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      toast.push('PDF annoté sauvegardé (SAFE_COPY_ON_WRITE)', 'success');
    } finally {
      pdfiumMod.PDFiumExt_CloseFileWriter(writer);
    }
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur sauvegarde PDF', 'danger');
  } finally {
    savingPdf.value = false;
  }
}

function exitReader(): void {
  if (window.parent && window.parent !== window) {
    window.parent.postMessage({ type: 'YOLK_PDF_EXIT' }, window.location.origin);
  } else {
    window.history.back();
  }
}

function stepPage(delta: number): void {
  const step = spreadMode.value === 'none' ? delta : delta * 2;
  currentPage.value = Math.min(Math.max(1, currentPage.value + step), pageCount.value || 1);
}

function onKeyDown(e: KeyboardEvent): void {
  if ((e.target as HTMLElement)?.tagName === 'INPUT') return;
  if (e.key === 'ArrowRight' || e.key === 'PageDown') stepPage(1);
  else if (e.key === 'ArrowLeft' || e.key === 'PageUp') stepPage(-1);
}

onMounted(() => {
  window.addEventListener('keydown', onKeyDown);
  void initReader();
});

onUnmounted(() => {
  window.removeEventListener('keydown', onKeyDown);
  if (pdfiumMod) {
    if (docPtr) pdfiumMod.FPDF_CloseDocument(docPtr);
    if (dataPtr) pdfiumMod.pdfium.wasmExports.free(dataPtr);
  }
});
</script>

<template>
  <div class="fixed inset-0 flex flex-col bg-[#141518] text-[#F4F3EF]">
    <!-- Top Chrome -->
    <header class="flex h-12 shrink-0 items-center justify-between gap-2 border-b border-white/10 bg-[#1B1D22] px-3 text-xs">
      <div class="flex items-center gap-2">
        <button type="button" class="inline-flex items-center gap-1 rounded px-2 py-1 hover:bg-white/10 cursor-pointer" @click="exitReader">
          <ArrowLeft class="h-4 w-4" />
          {{ t('reader.back') }}
        </button>

        <!-- Book vs Document mode toggle -->
        <div class="inline-flex rounded-md border border-white/15 p-0.5">
          <button
            type="button"
            class="flex items-center gap-1 rounded px-2 py-0.5 cursor-pointer"
            :class="mode === 'book' ? 'bg-emerald-700 text-white' : 'text-white/70'"
            @click="mode = 'book'"
          >
            <BookOpen class="h-3.5 w-3.5" />
            Livre
          </button>
          <button
            type="button"
            class="flex items-center gap-1 rounded px-2 py-0.5 cursor-pointer"
            :class="mode === 'document' ? 'bg-emerald-700 text-white' : 'text-white/70'"
            @click="mode = 'document'"
          >
            <FileText class="h-3.5 w-3.5" />
            Document
          </button>
        </div>
      </div>

      <!-- Page Nav -->
      <div class="flex items-center gap-1.5 tabular-nums">
        <button type="button" class="rounded p-1.5 hover:bg-white/10 cursor-pointer" @click="stepPage(-1)">
          <ChevronLeft class="h-4 w-4" />
        </button>
        <input
          v-model.number="currentPage"
          type="number"
          min="1"
          :max="pageCount"
          class="w-14 rounded bg-black/40 border border-white/15 px-1.5 py-0.5 text-center font-mono"
        />
        <span class="opacity-65">/ {{ pageCount }}</span>
        <button type="button" class="rounded p-1.5 hover:bg-white/10 cursor-pointer" @click="stepPage(1)">
          <ChevronRight class="h-4 w-4" />
        </button>
      </div>

      <!-- Controls -->
      <div class="flex items-center gap-1">
        <select v-model="spreadMode" class="rounded bg-black/40 border border-white/15 px-2 py-1 text-xs">
          <option value="none">1 page</option>
          <option value="odd">Double (couv.)</option>
          <option value="even">Double (pair)</option>
        </select>
        <button type="button" class="rounded p-1.5 hover:bg-white/10 cursor-pointer" @click="zoom = Math.max(0.5, +(zoom - 0.15).toFixed(2))">
          <ZoomOut class="h-4 w-4" />
        </button>
        <span class="font-mono w-10 text-center tabular-nums">{{ Math.round(zoom * 100) }}%</span>
        <button type="button" class="rounded p-1.5 hover:bg-white/10 cursor-pointer" @click="zoom = Math.min(3, +(zoom + 0.15).toFixed(2))">
          <ZoomIn class="h-4 w-4" />
        </button>
        <button type="button" class="rounded p-1.5 hover:bg-white/10 cursor-pointer" title="Pivoter 90°" @click="rotationSteps = (rotationSteps + 1) % 4">
          <RotateCw class="h-4 w-4" />
        </button>
        <button type="button" class="rounded p-1.5 hover:bg-white/10 cursor-pointer" title="Inversion sombre" @click="darkInvert = !darkInvert">
          <Sun v-if="darkInvert" class="h-4 w-4" />
          <Moon v-else class="h-4 w-4" />
        </button>
        <button type="button" class="rounded p-1.5 hover:bg-white/10 cursor-pointer" title="Rechercher" @click="showSearch = !showSearch">
          <Search class="h-4 w-4" />
        </button>
        <button type="button" class="rounded p-1.5 hover:bg-white/10 cursor-pointer" title="Annoter cette page" @click="addPageAnnotation">
          <Bookmark class="h-4 w-4" />
        </button>
        <button
          v-if="mode === 'document' && auth.hasPermission('CAN_EDIT_METADATA')"
          type="button"
          class="inline-flex items-center gap-1 rounded bg-emerald-700 px-2.5 py-1 font-medium hover:bg-emerald-600 cursor-pointer"
          :disabled="savingPdf"
          @click="saveAnnotatedPdfToServer"
        >
          <Save class="h-3.5 w-3.5" />
          <span class="hidden md:inline">{{ t('reader.saveAnnotated') }}</span>
        </button>
      </div>
    </header>

    <!-- Main Body -->
    <div class="flex flex-1 min-h-0">
      <!-- Document mode left pages / annotations rail -->
      <aside v-if="mode === 'document'" class="w-56 shrink-0 overflow-y-auto border-r border-white/10 bg-[#181A1F] p-3 space-y-3 text-xs">
        <div class="font-semibold uppercase tracking-wider text-[11px] opacity-60">Pages ({{ pageCount }})</div>
        <div class="grid grid-cols-3 gap-1.5">
          <button
            v-for="p in Math.min(pageCount, 300)"
            :key="p"
            type="button"
            class="rounded border py-1.5 font-mono cursor-pointer tabular-nums"
            :class="p === currentPage ? 'border-emerald-500 bg-emerald-950 text-emerald-300' : 'border-white/10 hover:bg-white/5'"
            @click="currentPage = p"
          >
            {{ p }}
          </button>
        </div>
        <div v-if="annotations.length" class="pt-3 border-t border-white/10 space-y-1.5">
          <div class="font-semibold uppercase tracking-wider text-[11px] opacity-60">Annotations</div>
          <div v-for="a in annotations" :key="a.id" class="rounded bg-white/5 p-2">
            <div class="font-semibold text-[11px]">{{ a.chapterTitle }}</div>
            <div class="opacity-80">{{ a.noteContent }}</div>
          </div>
        </div>
      </aside>

      <!-- Canvas Viewport -->
      <main class="flex-1 overflow-auto flex items-center justify-center p-6">
        <div v-if="loading" class="text-sm opacity-75">Initialisation de PDFium WASM…</div>

        <form v-else-if="passwordNeeded" class="rounded-xl bg-[#1B1D22] border border-white/15 p-6 space-y-3 w-80" @submit.prevent="openDocument(passwordInput)">
          <div class="flex items-center gap-2 font-semibold text-sm">
            <Lock class="h-4 w-4 text-amber-400" />
            PDF protégé par mot de passe
          </div>
          <input v-model="passwordInput" type="password" required class="w-full rounded bg-black/40 border border-white/20 px-3 py-1.5 text-sm" />
          <button type="submit" class="w-full rounded bg-emerald-700 py-1.5 text-xs font-semibold cursor-pointer">Déverrouiller</button>
        </form>

        <div v-else-if="loadError" class="text-sm text-rose-400">{{ loadError }}</div>

        <div
          v-else
          class="flex items-start justify-center gap-3"
          :style="darkInvert ? { filter: 'invert(0.92) hue-rotate(180deg)' } : undefined"
        >
          <canvas ref="leftCanvas" class="shadow-2xl rounded-sm bg-white" />
          <canvas v-if="visiblePages.length > 1" ref="rightCanvas" class="shadow-2xl rounded-sm bg-white" />
        </div>
      </main>

      <!-- Search Panel -->
      <aside v-if="showSearch" class="w-72 shrink-0 overflow-y-auto border-l border-white/10 bg-[#181A1F] p-3 space-y-3 text-xs">
        <form class="flex gap-1.5" @submit.prevent="runPdfTextSearch">
          <input v-model="searchQuery" placeholder="Rechercher dans le PDF…" class="flex-1 rounded bg-black/40 border border-white/15 px-2.5 py-1.5" />
          <button type="submit" class="rounded bg-emerald-700 px-3 py-1 font-semibold cursor-pointer">OK</button>
        </form>
        <ul class="space-y-1.5">
          <li v-for="(h, i) in searchHits" :key="i">
            <button type="button" class="w-full rounded border border-white/10 p-2 text-left hover:bg-white/5 cursor-pointer" @click="currentPage = h.page">
              <div class="font-mono text-emerald-400">Page {{ h.page }}</div>
              <div class="opacity-80 line-clamp-2">{{ h.snippet }}</div>
            </button>
          </li>
        </ul>
      </aside>
    </div>
  </div>
</template>

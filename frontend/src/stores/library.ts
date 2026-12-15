import { ref } from 'vue';
import { defineStore } from 'pinia';
import { apiRequest } from '@/api/client';
import type { LibraryView, MagicShelfView, ShelfView } from '@/api/types';

export interface ActiveScanState {
  libraryId: string;
  scanned: number;
  total: number;
  currentFile?: string;
}

export const useLibraryStore = defineStore('library', () => {
  const libraries = ref<LibraryView[]>([]);
  const shelves = ref<ShelfView[]>([]);
  const magicShelves = ref<MagicShelfView[]>([]);
  const dropPendingCount = ref(0);
  const activeScan = ref<ActiveScanState | null>(null);
  const loaded = ref(false);

  async function refreshAll(): Promise<void> {
    const [libs, sh, ms, dropRes] = await Promise.all([
      apiRequest<LibraryView[]>('/api/v1/libraries').catch(() => []),
      apiRequest<ShelfView[]>('/api/v1/shelves').catch(() => []),
      apiRequest<MagicShelfView[]>('/api/v1/magic-shelves').catch(() => []),
      apiRequest<{ pendingCount: number }>('/api/v1/drop/files?status=PENDING_REVIEW').catch(() => ({ pendingCount: 0 })),
    ]);
    libraries.value = Array.isArray(libs) ? libs : [];
    shelves.value = Array.isArray(sh) ? sh : [];
    magicShelves.value = Array.isArray(ms) ? ms : [];
    dropPendingCount.value = dropRes?.pendingCount ?? 0;
    loaded.value = true;
  }

  async function refreshDropCount(): Promise<void> {
    const res = await apiRequest<{ pendingCount: number }>('/api/v1/drop/files?status=PENDING_REVIEW').catch(() => ({ pendingCount: 0 }));
    dropPendingCount.value = res?.pendingCount ?? 0;
  }

  function handleRealtimeEvent(type: string, payload: Record<string, unknown>): void {
    if (type === 'DROP_PENDING_COUNT' && typeof payload.count === 'number') {
      dropPendingCount.value = payload.count;
    } else if (type === 'LIBRARY_SCAN_PROGRESS') {
      activeScan.value = {
        libraryId: String(payload.libraryId ?? ''),
        scanned: Number(payload.scanned ?? 0),
        total: Number(payload.total ?? 0),
        currentFile: payload.currentFile ? String(payload.currentFile) : undefined,
      };
    } else if (type === 'LIBRARY_SCAN_COMPLETED') {
      activeScan.value = null;
      void refreshAll();
    }
  }

  function readerRouteFor(format: string | null | undefined, fileId: string | null | undefined, workId: string) {
    if (!fileId) return { name: 'work-detail', params: { id: workId } };
    const f = (format ?? '').toUpperCase();
    if (f === 'PDF') return { name: 'reader-pdf', params: { fileId }, query: { workId } };
    if (['CBZ', 'CBR', 'CB7', 'CBT'].includes(f)) return { name: 'reader-comic', params: { fileId }, query: { workId } };
    return { name: 'reader-ebook', params: { fileId }, query: { workId } };
  }

  return {
    libraries,
    shelves,
    magicShelves,
    dropPendingCount,
    activeScan,
    loaded,
    refreshAll,
    refreshDropCount,
    handleRealtimeEvent,
    readerRouteFor,
  };
});

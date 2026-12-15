<script setup lang="ts">
import { RouterLink } from 'vue-router';
import { BookOpen, Check, AlertCircle } from 'lucide-vue-next';
import WorkCover from '@/components/catalog/WorkCover.vue';
import { useLibraryStore } from '@/stores/library';
import type { WorkCardView } from '@/api/types';

withDefaults(
  defineProps<{
    work: WorkCardView;
    selected?: boolean;
    selectable?: boolean;
    compact?: boolean;
  }>(),
  {
    selected: false,
    selectable: false,
    compact: false,
  },
);

const emit = defineEmits<{
  toggleSelect: [event: MouseEvent];
}>();

const libraryStore = useLibraryStore();
</script>

<template>
  <article
    class="group relative flex flex-col rounded-xl transition-colors"
    :class="selected ? 'ring-2 ring-[var(--yolk-accent)] bg-[var(--yolk-accent-tint)]/30 p-1.5 -m-1.5' : ''"
  >
    <div class="relative">
      <RouterLink :to="{ name: 'work-detail', params: { id: work.id } }" class="block focus:outline-none">
        <WorkCover
          :work-id="work.id"
          :title="work.title"
          :authors="work.authors"
          :book-cover-hash="work.bookCoverHash"
          :audio-cover-hash="work.audioCoverHash"
          :format="work.primaryFormat"
          :progress-percent="work.progressPercent"
          :media-mode="work.mediaMode"
        />
      </RouterLink>

      <!-- Selection checkbox -->
      <button
        v-if="selectable"
        type="button"
        class="absolute top-2 left-2 flex h-6 w-6 items-center justify-center rounded-md border transition-opacity cursor-pointer"
        :class="selected ? 'opacity-100' : 'opacity-0 group-hover:opacity-100 focus:opacity-100'"
        :style="
          selected
            ? { backgroundColor: 'var(--yolk-accent)', borderColor: 'var(--yolk-accent)', color: 'var(--yolk-accent-fg)' }
            : { backgroundColor: 'var(--yolk-surface)', borderColor: 'var(--yolk-border)', color: 'var(--yolk-fg)' }
        "
        :aria-label="`Sélectionner ${work.title}`"
        @click.stop.prevent="emit('toggleSelect', $event)"
      >
        <Check v-if="selected" class="h-3.5 w-3.5" />
      </button>

      <!-- Quick Read hover button -->
      <RouterLink
        v-if="work.primaryFileId && !work.isMissing"
        :to="libraryStore.readerRouteFor(work.primaryFormat, work.primaryFileId, work.id)"
        class="absolute bottom-2.5 right-2 flex h-8 w-8 items-center justify-center rounded-full shadow-md opacity-0 group-hover:opacity-100 focus:opacity-100 transition-opacity"
        :style="{ backgroundColor: 'var(--yolk-accent)', color: 'var(--yolk-accent-fg)' }"
        :title="work.title"
        :aria-label="`Lire ${work.title}`"
      >
        <BookOpen class="h-4 w-4" />
      </RouterLink>
    </div>

    <div class="mt-2 min-w-0 space-y-0.5">
      <RouterLink
        :to="{ name: 'work-detail', params: { id: work.id } }"
        class="block truncate text-sm font-medium text-[var(--yolk-fg)] hover:underline"
        :title="work.title"
      >
        {{ work.title }}
      </RouterLink>
      <p class="truncate text-xs text-[var(--yolk-fg-muted)]" :title="work.authors.join(', ')">
        {{ work.authors.length ? work.authors.join(', ') : '—' }}
      </p>
      <div v-if="!compact" class="flex items-center justify-between gap-1 text-[11px] text-[var(--yolk-fg-muted)] tabular-nums">
        <span v-if="work.seriesName" class="truncate">
          {{ work.seriesName }}<template v-if="work.seriesPosition"> #{{ work.seriesPosition }}</template>
        </span>
        <span v-else-if="work.publishedYear">{{ work.publishedYear }}</span>
        <span v-else />
        <span
          v-if="work.isMissing"
          class="inline-flex items-center gap-0.5 shrink-0"
          :style="{ color: 'var(--yolk-warning-text)' }"
          title="Fichier absent du disque"
        >
          <AlertCircle class="h-3 w-3" />
        </span>
        <span v-else-if="work.progressPercent > 0" class="shrink-0 font-mono">
          {{ Math.round(work.progressPercent) }}%
        </span>
      </div>
    </div>
  </article>
</template>

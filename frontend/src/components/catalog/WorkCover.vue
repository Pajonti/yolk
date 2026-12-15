<script setup lang="ts">
import { computed, ref } from 'vue';
import { BookOpen, Headphones } from 'lucide-vue-next';

const props = withDefaults(
  defineProps<{
    workId: string;
    title: string;
    authors?: string[];
    bookCoverHash?: string | null;
    audioCoverHash?: string | null;
    slot?: 'book' | 'audio';
    size?: 'sm' | 'md' | 'lg';
    format?: string | null;
    progressPercent?: number;
    aspectRatio?: string;
    mediaMode?: string;
  }>(),
  {
    authors: () => [],
    bookCoverHash: null,
    audioCoverHash: null,
    slot: 'book',
    size: 'md',
    format: null,
    progressPercent: 0,
    aspectRatio: '2/3',
    mediaMode: 'EBOOK',
  },
);

const failed = ref(false);

const activeHash = computed(() =>
  props.slot === 'audio' ? props.audioCoverHash || props.bookCoverHash : props.bookCoverHash || props.audioCoverHash,
);

const imgSrc = computed(() => {
  if (!activeHash.value || failed.value) return null;
  return `/api/v1/covers/${encodeURIComponent(props.workId)}?slot=${props.slot}&size=${props.size}&v=${encodeURIComponent(activeHash.value)}`;
});

const aspectClass = computed(() => {
  if (props.aspectRatio === '1/1' || props.slot === 'audio') return 'aspect-square';
  return 'aspect-[2/3]';
});
</script>

<template>
  <div
    class="relative overflow-hidden rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-surface-subtle)] select-none"
    :class="aspectClass"
  >
    <img
      v-if="imgSrc"
      :src="imgSrc"
      :alt="title"
      loading="lazy"
      decoding="async"
      class="h-full w-full object-cover transition-transform duration-200 group-hover:scale-[1.02]"
      @error="failed = true"
    />
    <div
      v-else
      class="flex h-full w-full flex-col justify-between p-3 text-left"
      :style="{ backgroundColor: 'var(--yolk-surface-subtle)' }"
    >
      <div class="flex items-center justify-between text-[var(--yolk-fg-muted)]">
        <Headphones v-if="mediaMode === 'AUDIOBOOK'" class="h-4 w-4" />
        <BookOpen v-else class="h-4 w-4" />
        <span v-if="format" class="font-mono text-[10px] uppercase tracking-wider">{{ format }}</span>
      </div>
      <div class="space-y-1">
        <div class="line-clamp-3 text-xs font-semibold leading-snug text-[var(--yolk-fg)]">{{ title }}</div>
        <div v-if="authors.length" class="line-clamp-1 text-[11px] text-[var(--yolk-fg-muted)]">
          {{ authors.join(', ') }}
        </div>
      </div>
    </div>

    <!-- Format pill -->
    <span
      v-if="format && imgSrc"
      class="absolute top-1.5 right-1.5 rounded px-1.5 py-0.5 text-[10px] font-mono font-semibold uppercase tracking-wide shadow-sm"
      style="background: rgba(18, 19, 22, 0.78); color: #F4F3EF"
    >
      {{ format }}
    </span>

    <!-- Dual-slot BOTH badge -->
    <span
      v-if="mediaMode === 'BOTH'"
      class="absolute top-1.5 left-1.5 rounded px-1.5 py-0.5 text-[10px] font-medium shadow-sm flex items-center gap-1"
      style="background: rgba(4, 120, 87, 0.88); color: #FFFFFF"
      title="E-book + Audiobook"
    >
      <BookOpen class="h-2.5 w-2.5" />+<Headphones class="h-2.5 w-2.5" />
    </span>

    <!-- Reading progress hairline -->
    <div
      v-if="progressPercent > 0"
      class="absolute inset-x-0 bottom-0 h-1 bg-black/25"
      role="progressbar"
      :aria-valuenow="Math.round(progressPercent)"
      aria-valuemin="0"
      aria-valuemax="100"
    >
      <div
        class="h-full transition-all"
        :style="{ width: `${Math.min(100, Math.max(2, progressPercent))}%`, backgroundColor: 'var(--yolk-accent)' }"
      />
    </div>
  </div>
</template>

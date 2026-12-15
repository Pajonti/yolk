<script setup lang="ts">
import { computed } from 'vue';

const props = withDefaults(
  defineProps<{
    tone?: 'neutral' | 'accent' | 'success' | 'warning' | 'danger';
  }>(),
  {
    tone: 'neutral',
  },
);

const toneStyle = computed(() => {
  switch (props.tone) {
    case 'accent':
      return { backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' };
    case 'success':
      return { backgroundColor: 'var(--yolk-success-bg)', color: 'var(--yolk-success-text)' };
    case 'warning':
      return { backgroundColor: 'var(--yolk-warning-bg)', color: 'var(--yolk-warning-text)' };
    case 'danger':
      return { backgroundColor: 'var(--yolk-danger-bg)', color: 'var(--yolk-danger-text)' };
    default:
      return { backgroundColor: 'var(--yolk-surface-subtle)', color: 'var(--yolk-fg-muted)' };
  }
});
</script>

<template>
  <span
    :style="toneStyle"
    class="inline-flex items-center gap-1.5 rounded-full px-2.5 py-0.5 text-xs font-medium tabular-nums"
  >
    <slot />
  </span>
</template>

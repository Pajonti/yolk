<script setup lang="ts">
import { computed } from 'vue';
import { Loader2 } from 'lucide-vue-next';

const props = withDefaults(
  defineProps<{
    variant?: 'primary' | 'secondary' | 'danger' | 'ghost';
    size?: 'sm' | 'md';
    type?: 'button' | 'submit' | 'reset';
    loading?: boolean;
    disabled?: boolean;
  }>(),
  {
    variant: 'primary',
    size: 'md',
    type: 'button',
    loading: false,
    disabled: false,
  },
);

const classes = computed(() => {
  const sizeClass = props.size === 'sm' ? 'px-3 py-1.5 text-xs' : 'px-4 py-2 text-sm';
  switch (props.variant) {
    case 'primary':
      return `${sizeClass} yolk-btn-primary font-medium rounded-lg`;
    case 'secondary':
      return `${sizeClass} yolk-btn-secondary font-medium rounded-lg`;
    case 'danger':
      return `${sizeClass} font-medium rounded-lg border transition-colors bg-[var(--yolk-danger-bg)] text-[var(--yolk-danger-text)] border-[var(--yolk-danger-text)]/30 hover:border-[var(--yolk-danger-text)]`;
    case 'ghost':
      return `${sizeClass} font-medium rounded-lg transition-colors text-[var(--yolk-fg-muted)] hover:text-[var(--yolk-fg)] hover:bg-[var(--yolk-surface-subtle)]`;
  }
});
</script>

<template>
  <button
    :type="type"
    :disabled="disabled || loading"
    :class="[
      classes,
      'inline-flex items-center justify-center gap-2 cursor-pointer disabled:opacity-50 disabled:cursor-not-allowed select-none',
    ]"
  >
    <Loader2 v-if="loading" class="h-4 w-4 animate-spin" aria-hidden="true" />
    <slot />
  </button>
</template>

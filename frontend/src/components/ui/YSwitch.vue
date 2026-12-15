<script setup lang="ts">
import { SwitchRoot, SwitchThumb } from 'reka-ui';

const model = defineModel<boolean>({ default: false });

defineProps<{
  id?: string;
  disabled?: boolean;
  ariaLabel?: string;
}>();
</script>

<template>
  <SwitchRoot
    :id="id"
    v-model="model"
    :disabled="disabled"
    :aria-label="ariaLabel"
    class="relative inline-flex h-6 w-11 shrink-0 cursor-pointer items-center rounded-full border border-[var(--yolk-border)] transition-colors duration-150 disabled:cursor-not-allowed disabled:opacity-50"
    :style="{
      backgroundColor: model ? 'var(--yolk-accent)' : 'var(--yolk-surface-subtle)',
    }"
  >
    <SwitchThumb
      class="pointer-events-none block h-4 w-4 rounded-full shadow-xs transition-transform duration-150"
      :style="{
        backgroundColor: model ? 'var(--yolk-accent-fg)' : 'var(--yolk-fg-muted)',
        transform: model ? 'translateX(22px)' : 'translateX(3px)',
      }"
    />
  </SwitchRoot>
</template>

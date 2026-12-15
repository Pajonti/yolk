<script setup lang="ts">
import { useToastStore, type ToastTone } from '@/stores/toast';
import { X } from 'lucide-vue-next';

const toast = useToastStore();

function toneStyle(tone: ToastTone): Record<string, string> {
  switch (tone) {
    case 'success':
      return {
        backgroundColor: 'var(--yolk-success-bg)',
        color: 'var(--yolk-success-text)',
        borderColor: 'var(--yolk-success-text)',
      };
    case 'warning':
      return {
        backgroundColor: 'var(--yolk-warning-bg)',
        color: 'var(--yolk-warning-text)',
        borderColor: 'var(--yolk-warning-text)',
      };
    case 'danger':
      return {
        backgroundColor: 'var(--yolk-danger-bg)',
        color: 'var(--yolk-danger-text)',
        borderColor: 'var(--yolk-danger-text)',
      };
    default:
      return {
        backgroundColor: 'var(--yolk-surface)',
        color: 'var(--yolk-fg)',
        borderColor: 'var(--yolk-border)',
      };
  }
}
</script>

<template>
  <div
    class="fixed bottom-4 right-4 z-[60] flex flex-col gap-2 max-w-sm w-[calc(100vw-2rem)] pointer-events-none"
    role="status"
    aria-live="polite"
  >
    <div
      v-for="item in toast.items"
      :key="item.id"
      :style="toneStyle(item.tone)"
      class="pointer-events-auto flex items-start justify-between gap-3 rounded-lg border px-4 py-3 text-sm shadow-md"
    >
      <span class="leading-snug">{{ item.message }}</span>
      <button
        type="button"
        class="shrink-0 opacity-75 hover:opacity-100 cursor-pointer"
        aria-label="Dismiss"
        @click="toast.dismiss(item.id)"
      >
        <X class="h-4 w-4" />
      </button>
    </div>
  </div>
</template>

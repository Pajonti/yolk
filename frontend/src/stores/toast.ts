import { ref } from 'vue';
import { defineStore } from 'pinia';

export type ToastTone = 'info' | 'success' | 'warning' | 'danger';

export interface ToastItem {
  id: number;
  message: string;
  tone: ToastTone;
}

export const useToastStore = defineStore('toast', () => {
  const items = ref<ToastItem[]>([]);
  let seq = 1;

  function push(message: string, tone: ToastTone = 'info', durationMs = 4000): void {
    const id = seq++;
    items.value = [...items.value, { id, message, tone }];
    if (durationMs > 0) {
      setTimeout(() => dismiss(id), durationMs);
    }
  }

  function dismiss(id: number): void {
    items.value = items.value.filter((t) => t.id !== id);
  }

  return { items, push, dismiss };
});

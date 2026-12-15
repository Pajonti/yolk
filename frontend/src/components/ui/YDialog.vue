<script setup lang="ts">
import {
  DialogClose,
  DialogContent,
  DialogDescription,
  DialogOverlay,
  DialogPortal,
  DialogRoot,
  DialogTitle,
} from 'reka-ui';
import { X } from 'lucide-vue-next';

const open = defineModel<boolean>('open', { default: false });

defineProps<{
  title: string;
  description?: string;
  maxWidthClass?: string;
}>();
</script>

<template>
  <DialogRoot v-model:open="open">
    <DialogPortal>
      <DialogOverlay class="fixed inset-0 z-50 bg-black/55 backdrop-blur-[1px]" />
      <DialogContent
        :class="[
          maxWidthClass ?? 'max-w-lg',
          'fixed left-1/2 top-1/2 z-50 w-[calc(100vw-2rem)] -translate-x-1/2 -translate-y-1/2 rounded-xl yolk-surface p-6 shadow-xl focus:outline-none max-h-[85vh] overflow-y-auto',
        ]"
      >
        <div class="flex items-start justify-between gap-4">
          <div>
            <DialogTitle class="text-base font-semibold text-[var(--yolk-fg)]">
              {{ title }}
            </DialogTitle>
            <DialogDescription v-if="description" class="mt-1 text-sm text-[var(--yolk-fg-muted)]">
              {{ description }}
            </DialogDescription>
          </div>
          <DialogClose
            class="rounded-md p-1 text-[var(--yolk-fg-muted)] hover:bg-[var(--yolk-surface-subtle)] hover:text-[var(--yolk-fg)] cursor-pointer"
            aria-label="Close"
          >
            <X class="h-4 w-4" />
          </DialogClose>
        </div>
        <div class="mt-4">
          <slot />
        </div>
      </DialogContent>
    </DialogPortal>
  </DialogRoot>
</template>

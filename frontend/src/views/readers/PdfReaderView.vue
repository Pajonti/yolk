<script setup lang="ts">
import { computed, onMounted, onUnmounted } from 'vue';
import { useRoute, useRouter } from 'vue-router';

const route = useRoute();
const router = useRouter();

const fileId = computed(() => String(route.params.fileId ?? ''));
const workId = computed(() => (route.query.workId ? String(route.query.workId) : ''));

const frameUrl = computed(() => {
  const p = new URLSearchParams({ fileId: fileId.value });
  if (workId.value) p.set('workId', workId.value);
  if (route.query.anchor) p.set('anchor', String(route.query.anchor));
  return `/pdf-reader-frame?${p.toString()}`;
});

function onMessage(ev: MessageEvent): void {
  if (ev.origin !== window.location.origin) return;
  const data = ev.data as { type?: string } | null;
  if (data?.type === 'YOLK_PDF_EXIT') {
    if (workId.value) {
      void router.push({ name: 'work-detail', params: { id: workId.value } });
    } else {
      router.back();
    }
  }
}

onMounted(() => window.addEventListener('message', onMessage));
onUnmounted(() => window.removeEventListener('message', onMessage));
</script>

<template>
  <div class="fixed inset-0 bg-black">
    <iframe
      :src="frameUrl"
      title="Yolk PDFium Reader"
      class="h-full w-full border-0"
      allow="fullscreen"
    />
  </div>
</template>
